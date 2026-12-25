// andropkg: libmedia_jni: android.media.MediaPlayer. What plays are the engines (player.h); this is what AOSP's client
// and service do between them and the app: states, one seek after another, the next player at the end of this one.
//
// A call that comes at a wrong time is answered as Android does: by an exception, or by an error event after which the
// player is of no use until reset(). Events go through MediaPlayer.postEventFromNative. Those of an engine that was given
// up are not listened to.
#import <Foundation/Foundation.h>
#include <jni.h>

#include <atomic>
#include <condition_variable>
#include <functional>
#include <memory>
#include <mutex>
#include <vector>

#include "attached_env.h"
#include "audio_effects.h"
#include "audio_session.h"
#include "jni_defaults.h"
#include "media_extractor.h"
#include "media_util.h"
#include "player.h"
#include "volume_shaper.h"

namespace andropkg_media {
namespace {

JavaVM* gVm;
jclass gMediaPlayerClass;
jfieldID gNativeContext;  // MediaPlayer.mNativeContext
jmethodID gPostEvent;     // static postEventFromNative(Object, int, int, int, Object)

enum Event {
  kEventPrepared = 1, kEventComplete = 2, kEventBuffered = 3, kEventSought = 4, kEventSize = 5, kEventStarted = 6,
  kEventPaused = 7, kEventStopped = 8, kEventTime = 98, kEventError = 100, kEventInfo = 200, kEventRoute = 10000,
};
constexpr int kErrorUnknown = 1;  // MEDIA_ERROR's first number

/// What AOSP's functions return (utils/Errors.h).
enum Status { kOk = 0, kNoInit = -19, kBadValue = -22, kInvalid = -38, kUnknown = INT32_MIN };

enum State {
  kError = 0, kIdle = 1, kInitialized = 2, kPreparing = 4, kPrepared = 8, kStarted = 16, kPaused = 32, kStopped = 64, kComplete = 128,
  kStartable = kPrepared | kPaused | kComplete,
  kReady = kStartable | kStarted,  // its engine does what it is told
};

class Player;

/// How an engine reaches its player.
class Ear : public Engine::Listener {
 public:
  explicit Ear(std::weak_ptr<Player> player) : player_(std::move(player)) {}
  void Completed() override;
  void Failed(int extra) override;
  void Info(int what, int extra) override;
  void Resized(int width, int height) override;
  void Buffered(int percent) override;
  void Seeked() override;
  void Ending(uint64_t host) override;

 private:
  const std::weak_ptr<Player> player_;
};

class Player : public std::enable_shared_from_this<Player> {
 public:
  Player(JNIEnv* env, jobject weak, int session)
      : session_(session > 0 ? session : andropkg_effects::api().new_session()),
        effects_(andropkg_effects::api().source(session_, 0), andropkg_effects::api().source_free),
        weak_(env->NewGlobalRef(weak)) {}

  /// (Once somebody has it.)
  void Join() {
    self_ = new std::weak_ptr<Player>(weak_from_this());
    shapers_ = std::make_unique<VolumeShapers>([weak = *self_](float v) {
      const auto p = weak.lock();
      if (!p) return;
      p->shaped_ = v;
      p->ApplyVolume();
    });
    andropkg_effects::api().watch(&Player::EffectMade, self_);
    member_ = andropkg_audio::api().join(0, &Player::SessionSays, self_);
  }

  void Release(JNIEnv* env) {
    {
      std::lock_guard<std::mutex> l(lock_);
      if (std::exchange(released_, true)) return;
    }
    Reset();
    andropkg_effects::api().unwatch(self_);
    andropkg_audio::api().leave(member_);
    shapers_->Stop();
    delete self_;
    std::lock_guard<std::mutex> l(lock_);
    env->DeleteGlobalRef(std::exchange(weak_, nullptr));
  }

  void Reset() {
    std::shared_ptr<Engine> engine;
    std::shared_ptr<Player> next, following;
    {
      std::lock_guard<std::mutex> l(lock_);
      if (state_ & kReady) Silent();
      engine.swap(engine_);
      next.swap(next_);
      following = Unfollow();
      ear_ = nullptr;
      input_ = nullptr;
      state_ = kIdle;
      looping_ = false;
      speed_ = pitch_ = 1;
      duration_ = -1;
      width_ = height_ = 0;
      seeks_ = 0;
      target_ = {};
      notify_us_ = -1;
      changed_.notify_all();
    }
    {
      std::lock_guard<std::mutex> v(volume_lock_);
      loud_ = nullptr;
    }
    if (following) following->DontFollow();
    if (engine) engine->Close();
  }

  int SetInput(InputRef in) {
    std::shared_ptr<Engine> engine;
    {
      std::lock_guard<std::mutex> l(lock_);
      if (released_ || !(state_ == kIdle || state_ == kError)) return kInvalid;
      engine.swap(engine_);  // (of before an error)
      ear_ = nullptr;
      input_ = std::move(in);
      state_ = kInitialized;
    }
    if (engine) engine->Close();
    return kOk;
  }

  /// `wait`: it is prepared when this returns. Otherwise an event says so, or what is wrong.
  int Prepare(bool wait) {
    std::shared_ptr<Ear> ear;
    {
      std::unique_lock<std::mutex> l(lock_);
      if (state_ == kStopped) {  // to the beginning
        state_ = kPreparing;
        tells_ = !wait;
        seeks_++;
        engine_->Seek(0, 0);
        if (wait) changed_.wait(l, [&] { return state_ != kPreparing; });
        return wait && state_ != kPrepared ? kErrorUnknown : kOk;
      }
      if (state_ != kInitialized) return kInvalid;
      state_ = kPreparing;
      tells_ = !wait;
      ear = ear_ = std::make_shared<Ear>(weak_from_this());
    }
    if (wait) return Open(ear) ? kErrorUnknown : kOk;
    dispatch_async(dispatch_get_global_queue(QOS_CLASS_USER_INITIATED, 0), [self = shared_from_this(), ear] { self->Open(ear); });
    return kOk;
  }

  int Start() {
    std::lock_guard<std::mutex> l(lock_);
    if (state_ == kStarted) return kOk;
    if (!(state_ & kStartable)) return kInvalid;
    StartLocked();
    return kOk;
  }
  int Pause() {
    std::shared_ptr<Player> following;
    {
      std::lock_guard<std::mutex> l(lock_);
      if (state_ & (kPaused | kComplete)) return kOk;
      if (state_ != kStarted) return kInvalid;
      following = PauseLocked();
    }
    if (following) following->DontFollow();
    return kOk;
  }
  int Stop() {
    std::shared_ptr<Player> following;
    {
      std::lock_guard<std::mutex> l(lock_);
      if (state_ == kStopped) return kOk;
      if (!(state_ & kReady)) return kInvalid;
      if (state_ == kStarted) Silent();
      state_ = kStopped;
      engine_->Pause();
      following = Unfollow();
      Post(kEventStopped);
    }
    if (following) following->DontFollow();
    return kOk;
  }

  int SeekTo(int64_t ms, int mode) {
    std::shared_ptr<Player> following;
    {
      std::lock_guard<std::mutex> l(lock_);
      if (!(state_ & kReady)) return kInvalid;
      ms = std::max<int64_t>(0, ms);
      if (duration_ >= 0) ms = std::min(ms, duration_);
      target_ = {ms, mode};
      if (seeks_ == 0) SeekLocked();  // (else when that one is done)
      following = Unfollow();
    }
    if (following) following->DontFollow();
    return kOk;
  }

  int Position(int64_t* ms) {
    std::lock_guard<std::mutex> l(lock_);
    if (state_ == kIdle) return kInvalid;
    *ms = target_.ms >= 0 ? target_.ms : engine_ && state_ & (kReady | kStopped) ? engine_->PositionMs() : 0;
    return kOk;
  }
  int Duration(int64_t* ms) {
    std::lock_guard<std::mutex> l(lock_);
    if (!(state_ & (kReady | kStopped))) return kInvalid;
    *ms = duration_;
    return kOk;
  }
  std::pair<int, int> Size() {
    std::lock_guard<std::mutex> l(lock_);
    return {width_, height_};
  }
  bool Playing() {
    std::lock_guard<std::mutex> l(lock_);
    return state_ == kStarted;
  }

  void SetVolume(float v) {
    {
      std::lock_guard<std::mutex> l(volume_lock_);
      volume_ = v;
    }
    ApplyVolume();
  }
  void SetLooping(bool on) {
    std::shared_ptr<Player> following;
    {
      std::lock_guard<std::mutex> l(lock_);
      looping_ = on;
      if (state_ & (kReady | kStopped)) engine_->SetLooping(on);
      if (on) following = Unfollow();
    }
    if (following) following->DontFollow();
  }
  bool Looping() {
    std::lock_guard<std::mutex> l(lock_);
    return looping_;
  }

  /// Speed 0 is a pause; any other starts one that is prepared. (Null: leave it as it is.)
  int SetSpeed(const float* speed, const float* pitch) {
    std::shared_ptr<Player> following;
    {
      std::lock_guard<std::mutex> l(lock_);
      if (state_ == kIdle || state_ == kStopped || state_ == kError) return kInvalid;
      const float to = speed ? *speed : state_ == kPaused ? 0 : speed_;
      if (!(to >= 0) || (pitch && !(*pitch > 0))) return kBadValue;
      if (to > 0) speed_ = to;
      if (pitch) pitch_ = *pitch;
      if (state_ & kReady) {
        engine_->SetSpeed(speed_, pitch_);
        if (to > 0 && state_ & kStartable) StartLocked();
        else if (to == 0 && state_ == kStarted) following = PauseLocked();
        Arm();
      }
    }
    if (following) following->DontFollow();
    return kOk;
  }
  int Speed(float* speed, float* pitch) {
    std::lock_guard<std::mutex> l(lock_);
    if (state_ == kIdle || state_ == kError) return kInvalid;
    *speed = state_ == kPaused ? 0 : speed_;
    *pitch = pitch_;
    return kOk;
  }

  void SetSurface(int64_t surface) {
    std::lock_guard<std::mutex> l(lock_);
    surface_ = surface;
    if (state_ & (kReady | kStopped)) engine_->SetSurface(surface);
  }

  int SetNext(std::shared_ptr<Player> next) {
    if (next) {
      std::lock_guard<std::mutex> l(next->lock_);
      if (!(next->state_ & kStartable)) return kInvalid;
    }
    std::shared_ptr<Player> following;
    uint64_t ending;
    std::shared_ptr<Ear> ear;
    {
      std::lock_guard<std::mutex> l(lock_);
      if (state_ == kIdle || state_ == kError) return kNoInit;
      next_.swap(next);
      ending = ending_;
      following = Unfollow();
      ear = ear_;
    }
    if (following) following->DontFollow();
    if (ending) Ending(*ear, ending);
    return kOk;
  }

  int SetSession(int session) {
    std::lock_guard<std::mutex> l(lock_);
    if (state_ != kIdle) return kInvalid;
    if (session < 0) return kBadValue;
    session_ = session ? session : andropkg_effects::api().new_session();
    andropkg_effects::api().source_session(effects_.get(), session_);
    return kOk;
  }
  int Session() {
    std::lock_guard<std::mutex> l(lock_);
    return session_;
  }
  int SendTo(int effect) {
    std::lock_guard<std::mutex> l(lock_);
    if (state_ == kIdle || state_ == kError) return kInvalid;
    if (!andropkg_effects::api().source_send(effects_.get(), effect, level_)) return kBadValue;
    effect_ = effect;
    if (state_ & kReady) engine_->EffectsChanged();
    return kOk;
  }
  void SetSendLevel(float level) {
    std::lock_guard<std::mutex> l(lock_);
    level_ = level;
    if (effect_) andropkg_effects::api().source_send(effects_.get(), effect_, level);
  }

  /// The engine, for its tracks. Null: there are none (yet).
  int Prepared(std::shared_ptr<Engine>* engine) {
    std::lock_guard<std::mutex> l(lock_);
    if (state_ & (kReady | kStopped)) *engine = engine_;
    return state_ == kIdle || state_ == kError ? kInvalid : kOk;
  }
  VolumeShapers& shapers() { return *shapers_; }
  void WatchRoute(bool on) {
    std::lock_guard<std::mutex> l(lock_);
    watches_route_ = on;
  }

  /// An event when the film is there (for MediaPlayer's subtitles).
  void NotifyAt(int64_t us) {
    std::lock_guard<std::mutex> l(lock_);
    notify_us_ = us;
    Arm();
  }

  /// A call at a wrong time.
  void Fail(int status) {
    std::lock_guard<std::mutex> l(lock_);
    if (state_ == kStarted) Silent();
    state_ = kError;
    Post(kEventError, status);
  }

  // ---- what the engine says, on threads of its own

  void Completed(const Ear& ear) {
    std::shared_ptr<Player> next;
    {
      std::lock_guard<std::mutex> l(lock_);
      if (ear_.get() != &ear || state_ != kStarted) return;
      Silent();
      state_ = kComplete;
      next = next_;
      following_ = nullptr;
      ending_ = 0;
    }
    if (next) next->StartAsNext();
    std::lock_guard<std::mutex> l(lock_);
    if (ear_.get() == &ear) Post(kEventComplete);
  }
  void Failed(const Ear& ear, int extra) {
    std::shared_ptr<Player> following;
    {
      std::lock_guard<std::mutex> l(lock_);
      if (ear_.get() != &ear || !(state_ & (kReady | kPreparing))) return;
      if (state_ == kStarted) Silent();
      const bool told = state_ != kPreparing || tells_;
      state_ = kError;
      changed_.notify_all();
      following = Unfollow();
      if (told) Post(kEventError, kErrorUnknown, extra);
    }
    if (following) following->DontFollow();
  }
  void Info(const Ear& ear, int what, int extra) {
    std::lock_guard<std::mutex> l(lock_);
    if (ear_.get() == &ear) Post(kEventInfo, what, extra);
  }
  void Resized(const Ear& ear, int width, int height) {
    std::lock_guard<std::mutex> l(lock_);
    if (ear_.get() != &ear) return;
    width_ = width;
    height_ = height;
    Post(kEventSize, width, height);
  }
  void Buffered(const Ear& ear, int percent) {
    std::lock_guard<std::mutex> l(lock_);
    if (ear_.get() == &ear) Post(kEventBuffered, percent);
  }
  void Seeked(const Ear& ear) {
    std::lock_guard<std::mutex> l(lock_);
    if (ear_.get() != &ear || --seeks_ > 0) return;
    if (state_ == kPreparing) {
      target_ = {};
      state_ = kPrepared;
      changed_.notify_all();
      if (tells_) Post(kEventPrepared);
      return;
    }
    if (state_ & kReady && target_.ms >= 0 && !(target_ == running_)) SeekLocked();
    else target_ = {};
    Post(kEventSought);
    Arm();
  }
  /// The end of the sound is known: the next player's is to follow right then.
  void Ending(const Ear& ear, uint64_t host) {
    std::shared_ptr<Player> next, before;
    {
      std::lock_guard<std::mutex> l(lock_);
      if (ear_.get() != &ear || state_ != kStarted || looping_) return;
      ending_ = host;
      before = std::move(following_);
      next = next_;
    }
    if (before) before->DontFollow();
    if (!next || !next->Follow(host)) return;
    {
      std::lock_guard<std::mutex> l(lock_);
      if (ending_ == host && next_ == next && !following_) {
        following_ = next;
        return;
      }
    }
    next->DontFollow();
  }

 private:
  struct Place {
    int64_t ms = -1;
    int mode = 0;
    bool operator==(const Place& p) const { return ms == p.ms && mode == p.mode; }
  };

  // ---- (from here on lock_ is held, if nothing else is said)

  void Post(int what, int a1 = 0, int a2 = 0) {
    if (!weak_) return;
    MLOG("player %p event %d %d %d", static_cast<void*>(this), what, a1, a2);
    AttachedEnv env(gVm);
    if (env) env->CallStaticVoidMethod(gMediaPlayerClass, gPostEvent, weak_, jint(what), jint(a1), jint(a2), nullptr);
  }

  void StartLocked() {
    state_ = kStarted;
    HoldLocked(!andropkg_audio::api().start(member_));
    shapers_->Playing(!held_);
    engine_->Start();
    Post(kEventStarted);
    Arm();
  }
  std::shared_ptr<Player> PauseLocked() {
    Silent();
    state_ = kPaused;
    engine_->Pause();
    Post(kEventPaused);
    return Unfollow();
  }
  void Silent() {
    shapers_->Playing(false);
    andropkg_audio::api().stop(member_);
  }
  void HoldLocked(bool on) {
    if (std::exchange(held_, on) == on) return;
    shapers_->Playing(!on && state_ == kStarted);
    if (state_ & kReady) engine_->Hold(on);
    Arm();
  }
  void SeekLocked() {
    running_ = target_;
    seeks_++;
    engine_->Seek(target_.ms, target_.mode);
  }

  /// The end is another one now, or none: the player that was to follow then is not to. (For the caller to tell, without
  /// lock_: two players may follow each other.)
  std::shared_ptr<Player> Unfollow() {
    ending_ = 0;
    return std::exchange(following_, nullptr);
  }

  /// The sound begins at `host`, when another's ends. False: it can't. (Without lock_, as the next two.)
  bool Follow(uint64_t host) {
    std::lock_guard<std::mutex> l(lock_);
    if (!(state_ & kStartable)) return false;
    if (!andropkg_audio::api().start(member_)) {
      andropkg_audio::api().stop(member_);
      return false;
    }
    HoldLocked(false);
    if (engine_->StartAt(host)) return true;
    Silent();
    return false;
  }
  void DontFollow() {
    std::lock_guard<std::mutex> l(lock_);
    if (!(state_ & kStartable)) return;
    engine_->Pause();
    Silent();
  }
  void StartAsNext() {
    std::lock_guard<std::mutex> l(lock_);
    if (!(state_ & kStartable)) return;
    StartLocked();
    Post(kEventInfo, kInfoStartedAsNext);
  }

  /// Sees to notify_us_.
  void Arm() {
    const int turn = ++turn_;
    if (notify_us_ < 0 || state_ != kStarted || held_ || seeks_) return;
    const double left = (double(notify_us_) / 1000 - double(engine_->PositionMs())) / double(speed_) / 1000;
    std::weak_ptr<Player> weak = weak_from_this();
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, int64_t(std::max(left, 0.) * NSEC_PER_SEC)), queue_, ^{
      if (auto p = weak.lock()) p->Arrived(turn);
    });
  }
  void Arrived(int turn) {
    std::lock_guard<std::mutex> l(lock_);
    if (turn != turn_ || !(state_ & kReady)) return;
    if (engine_->PositionMs() * 1000 + 5000 < notify_us_) return Arm();
    Post(kEventTime, int(std::exchange(notify_us_, -1) / 1000));
  }

  // ---- opening (without lock_)

  using Make = std::function<std::shared_ptr<Engine>()>;

  /// Those that may be able to play it, the best one first.
  std::vector<Make> Engines(const InputRef& in, const ListenerRef& ear) const {
    const Make film = [=] { return MakeFilmEngine(ear, effects_, in); };
    const Make av = [=] { return MakeAvEngine(ear, effects_, in); };
    const Make sound = [=] { return MakeSoundEngine(ear, effects_, in, false); };
    const Make alone = [=] { return MakeSoundEngine(ear, effects_, in, true); };
    if (in->kind == Input::kApp) return {film};
    if (in->kind == Input::kNetwork) {
      std::string path = in->url.substr(0, in->url.find_first_of("?#"));
      std::transform(path.begin(), path.end(), path.begin(), [](char c) { return char(tolower(c)); });
      const std::string ending = path.substr(path.find_last_of("./") + 1);
      for (const char* ours : {"webm", "mkv", "mka", "ogg", "oga", "opus"}) if (ending == ours) return {film, av};
      return {av, film};
    }
    if (in->mime == "video/x-matroska") return {film};
    if (in->mime.compare(0, 6, "audio/") == 0 || (in->mime == "video/mp4" && !HasPictures(*in))) return {sound, av, alone, film};
    return {av, film};
  }
  static bool HasPictures(const Input& in) {
    auto source = in.Open(nullptr);  // (a file's)
    if (!source) return true;
    const auto demuxer = OpenMp4(std::make_shared<Reader>(std::move(source)));
    if (!demuxer) return true;
    for (const TrackFormat& t : demuxer->tracks) if (t.mime.compare(0, 6, "video/") == 0) return true;
    return false;
  }

  /// Finds the engine that plays it. 0, or one of the errors.
  int Open(const std::shared_ptr<Ear>& ear) {
    InputRef in;
    {
      std::lock_guard<std::mutex> l(lock_);
      if (ear_ != ear) return kErrorIo;
      in = input_;
    }
    int error = kErrorUnsupported;
    for (const Make& make : Engines(in, ear)) {
      std::shared_ptr<Engine> engine = make();
      {
        std::lock_guard<std::mutex> l(lock_);
        if (ear_ != ear) return kErrorIo;
        engine_ = engine;  // (reset() closes it: then the next line doesn't wait any more)
      }
      error = engine->Prepare();
      {
        std::lock_guard<std::mutex> l(lock_);
        if (ear_ != ear) return kErrorIo;
        if (!error) {
          OpenedLocked();
          return 0;
        }
        engine_ = nullptr;
      }
      engine->Close();
      if (error == kErrorIo) break;
    }
    fprintf(stderr, "andropkg-media W MediaPlayer can't play %s: %d\n", in->kind == Input::kFile ? in->mime.c_str() : in->url.c_str(), error);
    std::lock_guard<std::mutex> l(lock_);
    if (ear_ != ear) return kErrorIo;
    state_ = kError;
    if (tells_) Post(kEventError, kErrorUnknown, error);
    return error;
  }

  void OpenedLocked() {
    duration_ = engine_->duration_ms;
    width_ = engine_->width;
    height_ = engine_->height;
    if (speed_ != 1 || pitch_ != 1) engine_->SetSpeed(speed_, pitch_);
    if (looping_) engine_->SetLooping(true);
    if (surface_) engine_->SetSurface(surface_);
    if (held_) engine_->Hold(true);
    {
      std::lock_guard<std::mutex> v(volume_lock_);
      loud_ = engine_;
    }
    ApplyVolume();
    state_ = kPrepared;
    if (width_ > 0 && height_ > 0) Post(kEventSize, width_, height_);
    if (tells_) Post(kEventPrepared);
  }

  void ApplyVolume() {
    std::lock_guard<std::mutex> v(volume_lock_);
    if (loud_) loud_->SetVolume(volume_ * shaped_);
  }

  // ---- what the audio session and the effects say. (They may hold locks of their own: so not here and now.)

  static void SessionSays(void* self, int event) {
    const auto p = static_cast<std::weak_ptr<Player>*>(self)->lock();
    if (p) dispatch_async(p->queue_, [p, event] { p->OnSession(event); });
  }
  void OnSession(int event) {
    std::shared_ptr<Player> following;
    {
      std::lock_guard<std::mutex> l(lock_);
      if (event == ANDROPKG_AUDIO_ROUTE) {
        if (watches_route_) Post(kEventRoute);
        return;
      }
      HoldLocked(event == ANDROPKG_AUDIO_LOST);
      if (held_) following = Unfollow();
    }
    if (following) following->DontFollow();
  }
  static void EffectMade(void* self) {
    const auto p = static_cast<std::weak_ptr<Player>*>(self)->lock();
    if (!p) return;
    dispatch_async(p->queue_, [p] {
      std::lock_guard<std::mutex> l(p->lock_);
      if (p->state_ & kReady) p->engine_->EffectsChanged();
    });
  }

  int session_;
  const Effects effects_;
  const dispatch_queue_t queue_ = dispatch_queue_create("andropkg.mediaplayer", DISPATCH_QUEUE_SERIAL);
  std::weak_ptr<Player>* self_ = nullptr;  // what the audio session and the effects know of it
  void* member_ = nullptr;                 // of the audio session
  std::unique_ptr<VolumeShapers> shapers_;

  std::mutex lock_;  // Never held while an engine is closed, or another player called.
  std::condition_variable changed_;
  jobject weak_;  // the WeakReference<MediaPlayer>; null: released
  State state_ = kIdle;
  InputRef input_;
  std::shared_ptr<Engine> engine_;  // from kPreparing on
  std::shared_ptr<Ear> ear_;        // that engine's
  int64_t duration_ = -1;
  int width_ = 0, height_ = 0;
  bool released_ = false, looping_ = false, held_ = false, watches_route_ = false;
  bool tells_ = false;  // that it is prepared
  float speed_ = 1, pitch_ = 1;
  int64_t surface_ = 0;
  int effect_ = 0;      // the auxiliary one that gets its sound, and how much
  float level_ = 0;

  Place target_;           // where the app wants to be, until it is there
  Place running_;          // where the engine is going
  int seeks_ = 0;          // that the engine hasn't answered
  uint64_t ending_ = 0;    // when the sound ends (mach_absolute_time()); 0: not known
  std::shared_ptr<Player> next_, following_;  // following_: next_, which starts at ending_
  int64_t notify_us_ = -1;
  int turn_ = 0;

  std::mutex volume_lock_;
  std::shared_ptr<Engine> loud_;
  float volume_ = 1;
  std::atomic<float> shaped_{1};
};

void Ear::Completed() { if (auto p = player_.lock()) p->Completed(*this); }
void Ear::Failed(int extra) { if (auto p = player_.lock()) p->Failed(*this, extra); }
void Ear::Info(int what, int extra) { if (auto p = player_.lock()) p->Info(*this, what, extra); }
void Ear::Resized(int width, int height) { if (auto p = player_.lock()) p->Resized(*this, width, height); }
void Ear::Buffered(int percent) { if (auto p = player_.lock()) p->Buffered(*this, percent); }
void Ear::Seeked() { if (auto p = player_.lock()) p->Seeked(*this); }
void Ear::Ending(uint64_t host) { if (auto p = player_.lock()) p->Ending(*this, host); }

// ---- android.media.MediaPlayer

using PlayerRef = std::shared_ptr<Player>;
std::mutex gContexts;  // (release() may come from another thread)

/// Field and method ids are looked up on first use, not in JNI_OnLoad: that initializes the class, whose static
/// initializer loads this very library (another media class may be the one loading it).
void EnsureIds(JNIEnv* env) {
  if (gNativeContext) return;
  gPostEvent = env->GetStaticMethodID(gMediaPlayerClass, "postEventFromNative", "(Ljava/lang/Object;IIILjava/lang/Object;)V");
  gNativeContext = env->GetFieldID(gMediaPlayerClass, "mNativeContext", "J");
}

PlayerRef Get(JNIEnv* env, jobject thiz) {
  EnsureIds(env);
  std::lock_guard<std::mutex> g(gContexts);
  auto* p = reinterpret_cast<PlayerRef*>(env->GetLongField(thiz, gNativeContext));
  return p ? *p : nullptr;
}

void ThrowNull(JNIEnv* env, const char* exception) { env->ThrowNew(env->FindClass(exception), nullptr); }

PlayerRef GetOrThrow(JNIEnv* env, jobject thiz) {
  PlayerRef p = Get(env, thiz);
  if (!p) ThrowNull(env, "java/lang/IllegalStateException");
  return p;
}

/// As AOSP's process_media_player_call(). Without an `exception` the app gets an event.
void Answer(JNIEnv* env, Player& p, int status, const char* exception = nullptr, const char* message = nullptr) {
  if (status == kOk) return;
  if (!exception) return p.Fail(status);
  if (status == kInvalid) return ThrowNull(env, "java/lang/IllegalStateException");
  if (status == kBadValue) return ThrowNull(env, "java/lang/IllegalArgumentException");
  char text[128];
  snprintf(text, sizeof text, "%s: status=0x%X", message, status);
  Throw(env, exception, text);
}

void mp_init(JNIEnv*, jclass) {}

void mp_setup(JNIEnv* env, jobject thiz, jobject weak, jobject /*attribution*/, jint session) {
  EnsureIds(env);
  auto* p = new PlayerRef(std::make_shared<Player>(env, weak, session));
  (*p)->Join();
  env->SetLongField(thiz, gNativeContext, reinterpret_cast<jlong>(p));
}

void mp_release(JNIEnv* env, jobject thiz) {
  EnsureIds(env);
  std::unique_ptr<PlayerRef> p;
  {
    std::lock_guard<std::mutex> g(gContexts);
    p.reset(reinterpret_cast<PlayerRef*>(env->GetLongField(thiz, gNativeContext)));
    env->SetLongField(thiz, gNativeContext, 0);
  }
  if (p) (*p)->Release(env);
}

void mp_reset(JNIEnv* env, jobject thiz) {
  if (const PlayerRef p = GetOrThrow(env, thiz)) p->Reset();
}

void SetInput(JNIEnv* env, Player& p, InputRef in, const char* exception, const char* message) {
  if (env->ExceptionCheck()) return;
  Answer(env, p, in ? p.SetInput(std::move(in)) : int(kUnknown), exception, message);
}
void mp_setDataSourceFd(JNIEnv* env, jobject thiz, jobject fd, jlong offset, jlong length) {
  const PlayerRef p = GetOrThrow(env, thiz);
  if (!p) return;
  if (!fd) return ThrowNull(env, "java/lang/IllegalArgumentException");
  SetInput(env, *p, InputFile(env, fd, offset, length), "java/io/IOException", "setDataSourceFD failed.");
}
void mp_setDataSourceUrl(JNIEnv* env, jobject thiz, jobject service, jstring url, jobjectArray names, jobjectArray values) {
  const PlayerRef p = GetOrThrow(env, thiz);
  if (!p) return;
  if (!url) return ThrowNull(env, "java/lang/IllegalArgumentException");
  SetInput(env, *p, InputUrl(env, service, Str(env, url), names, values), "java/io/IOException", "setDataSource failed.");
}
void mp_setDataSourceApp(JNIEnv* env, jobject thiz, jobject source) {
  const PlayerRef p = GetOrThrow(env, thiz);
  if (!p) return;
  if (!source) return ThrowNull(env, "java/lang/IllegalArgumentException");
  SetInput(env, *p, InputApp(env, source), "java/lang/RuntimeException", "setDataSourceCallback failed.");
}

jint mp_prepare(JNIEnv* env, jobject thiz, jobject) {
  if (const PlayerRef p = GetOrThrow(env, thiz)) Answer(env, *p, p->Prepare(true), "java/io/IOException", "Prepare failed.");
  return 0;
}
jint mp_prepareAsync(JNIEnv* env, jobject thiz, jobject) {
  if (const PlayerRef p = GetOrThrow(env, thiz)) Answer(env, *p, p->Prepare(false), "java/io/IOException", "Prepare Async failed.");
  return 0;
}
void mp_start(JNIEnv* env, jobject thiz) {
  if (const PlayerRef p = GetOrThrow(env, thiz)) Answer(env, *p, p->Start());
}
void mp_pause(JNIEnv* env, jobject thiz) {
  if (const PlayerRef p = GetOrThrow(env, thiz)) Answer(env, *p, p->Pause());
}
void mp_stop(JNIEnv* env, jobject thiz) {
  if (const PlayerRef p = GetOrThrow(env, thiz)) Answer(env, *p, p->Stop());
}
void mp_seekTo(JNIEnv* env, jobject thiz, jlong ms, jint mode) {
  if (const PlayerRef p = GetOrThrow(env, thiz)) Answer(env, *p, p->SeekTo(ms, mode));
}
jboolean mp_isPlaying(JNIEnv* env, jobject thiz) {
  const PlayerRef p = GetOrThrow(env, thiz);
  return p && p->Playing();
}
jint mp_getCurrentPosition(JNIEnv* env, jobject thiz) {
  int64_t ms = 0;
  if (const PlayerRef p = GetOrThrow(env, thiz)) Answer(env, *p, p->Position(&ms));
  return jint(ms);
}
jint mp_getDuration(JNIEnv* env, jobject thiz) {
  int64_t ms = 0;
  if (const PlayerRef p = GetOrThrow(env, thiz)) Answer(env, *p, p->Duration(&ms));
  return jint(ms);
}

void mp_setVolume(JNIEnv* env, jobject thiz, jfloat left, jfloat right) {
  if (const PlayerRef p = GetOrThrow(env, thiz)) p->SetVolume(std::max(left, right));
}
void mp_setLooping(JNIEnv* env, jobject thiz, jboolean on) {
  if (const PlayerRef p = GetOrThrow(env, thiz)) p->SetLooping(on);
}
jboolean mp_isLooping(JNIEnv* env, jobject thiz) {
  const PlayerRef p = GetOrThrow(env, thiz);
  return p && p->Looping();
}

void mp_setPlaybackParams(JNIEnv* env, jobject thiz, jobject params) {
  const PlayerRef p = GetOrThrow(env, thiz);
  if (!p || !params) return;
  jclass c = env->GetObjectClass(params);
  const jint set = env->GetIntField(params, env->GetFieldID(c, "mSet", "I"));  // SET_SPEED = 1, SET_PITCH = 2
  const float speed = env->GetFloatField(params, env->GetFieldID(c, "mSpeed", "F"));
  const float pitch = env->GetFloatField(params, env->GetFieldID(c, "mPitch", "F"));
  env->DeleteLocalRef(c);
  if (set & 3) Answer(env, *p, p->SetSpeed(set & 1 ? &speed : nullptr, set & 2 ? &pitch : nullptr), "java/lang/IllegalStateException", "unexpected error");
}
jobject mp_getPlaybackParams(JNIEnv* env, jobject thiz) {
  const PlayerRef p = GetOrThrow(env, thiz);
  if (!p) return nullptr;
  float speed = 1, pitch = 1;
  if (int status = p->Speed(&speed, &pitch)) {
    Answer(env, *p, status, "java/lang/IllegalStateException", "unexpected error");
    return nullptr;
  }
  jclass c = env->FindClass("android/media/PlaybackParams");
  jobject o = env->NewObject(c, env->GetMethodID(c, "<init>", "()V"));
  const auto call = [&](const char* set, const char* signature, auto value) {
    env->DeleteLocalRef(env->CallObjectMethod(o, env->GetMethodID(c, set, signature), value));
  };
  call("setSpeed", "(F)Landroid/media/PlaybackParams;", speed);
  call("setPitch", "(F)Landroid/media/PlaybackParams;", pitch);
  call("setAudioFallbackMode", "(I)Landroid/media/PlaybackParams;", 0);
  call("setAudioStretchMode", "(I)Landroid/media/PlaybackParams;", 0);
  env->DeleteLocalRef(c);
  return o;
}

void mp_setNext(JNIEnv* env, jobject thiz, jobject other) {
  const PlayerRef p = Get(env, thiz), next = other ? Get(env, other) : nullptr;
  if (!p) return Throw(env, "java/lang/IllegalStateException", "This player has already been released");
  if (other && !next) return Throw(env, "java/lang/IllegalStateException", "That player has already been released");
  if (next == p) return Throw(env, "java/lang/IllegalArgumentException", "Next player can't be self");
  Answer(env, *p, p->SetNext(next), "java/lang/IllegalArgumentException", "setNextMediaPlayer failed.");
}

/// android.os.Parcel, from the beginning.
class Parcel {
 public:
  Parcel(JNIEnv* env, jobject parcel) : env_(env), parcel_(parcel), class_(env->GetObjectClass(parcel)) { Rewind(); }
  ~Parcel() { env_->DeleteLocalRef(class_); }
  void Rewind() { env_->CallVoidMethod(parcel_, env_->GetMethodID(class_, "setDataPosition", "(I)V"), 0); }
  void Expect(const char* interface) {
    jstring s = env_->NewStringUTF(interface);
    env_->CallVoidMethod(parcel_, env_->GetMethodID(class_, "enforceInterface", "(Ljava/lang/String;)V"), s);
    env_->DeleteLocalRef(s);
  }
  int Int() { return env_->CallIntMethod(parcel_, env_->GetMethodID(class_, "readInt", "()I")); }
  void Put(int v) { env_->CallVoidMethod(parcel_, env_->GetMethodID(class_, "writeInt", "(I)V"), jint(v)); }
  void Put(const std::string& v) {
    jstring s = env_->NewStringUTF(v.c_str());
    env_->CallVoidMethod(parcel_, env_->GetMethodID(class_, "writeString", "(Ljava/lang/String;)V"), s);
    env_->DeleteLocalRef(s);
  }

 private:
  JNIEnv* const env_;
  const jobject parcel_;
  const jclass class_;
};

/// Tracks: MediaPlayer.getTrackInfo(), selectTrack(), deselectTrack(), getSelectedTrack(); setVideoScalingMode().
jint mp_invoke(JNIEnv* env, jobject thiz, jobject request, jobject reply) {
  enum { kTracks = 1, kSelect = 4, kDeselect = 5, kScalingMode = 6, kSelected = 7 };
  const PlayerRef p = Get(env, thiz);
  Parcel in(env, request), out(env, reply);
  in.Expect("android.media.IMediaPlayer");
  if (env->ExceptionCheck()) return kUnknown;
  const int what = in.Int(), argument = what == kTracks ? 0 : in.Int();
  std::shared_ptr<Engine> engine;
  int status = p ? p->Prepared(&engine) : kInvalid;
  if (status != kOk || what == kScalingMode) return status;
  if (!engine && what != kTracks) return kInvalid;
  switch (what) {
    case kTracks: {
      const std::vector<Engine::Track> tracks = engine ? engine->Tracks() : std::vector<Engine::Track>();
      out.Put(int(tracks.size()));
      for (const Engine::Track& t : tracks) {
        out.Put(1);  // (there is one)
        out.Put(int(t.type));
        out.Put(t.mime);
        out.Put(t.language);
        if (t.type == Engine::Track::kAudio) out.Put(0);  // (no channels that vibrate)
        if (t.type == Engine::Track::kSubtitle) for (int i = 0; i < 3; i++) out.Put(0);  // chosen by itself, default, forced
      }
      break;
    }
    case kSelect:
    case kDeselect: status = engine->Select(argument, what == kSelect) ? kOk : kInvalid; break;
    case kSelected: out.Put(engine->Selected(argument)); break;
    default: status = kInvalid;
  }
  out.Rewind();
  return status;
}

jobject mp_getMetrics(JNIEnv* env, jobject thiz) {
  const PlayerRef p = GetOrThrow(env, thiz);
  if (!p) return nullptr;
  Metrics m(env);
  const std::string prefix = "android.media.mediaplayer.";
  std::shared_ptr<Engine> engine;
  p->Prepared(&engine);
  if (engine) {
    for (const auto& t : engine->Tracks()) {
      if (t.type == Engine::Track::kVideo) m.Put((prefix + "video.mime").c_str(), t.mime);
      if (t.type == Engine::Track::kAudio) m.Put((prefix + "audio.mime").c_str(), t.mime);
    }
    const auto [w, h] = p->Size();
    if (w > 0) m.Put((prefix + "width").c_str(), w), m.Put((prefix + "height").c_str(), h);
  }
  return m.get();
}

jint mp_applyShaper(JNIEnv* env, jobject thiz, jobject configuration, jobject operation) {
  const PlayerRef p = Get(env, thiz);
  return p ? p->shapers().Apply(env, configuration, operation) : jint(kInvalid);
}
jobject mp_shaperState(JNIEnv* env, jobject thiz, jint id) {
  const PlayerRef p = Get(env, thiz);
  return p ? p->shapers().State(env, id) : nullptr;
}

jint mp_routedDevice(JNIEnv*, jobject) { return andropkg_audio::api().output(); }
jboolean mp_setOutputDevice(JNIEnv*, jobject, jint) { return JNI_TRUE; }  // (iOS has one for all of an app)
void mp_watchRoute(JNIEnv* env, jobject thiz, jboolean on) {
  if (const PlayerRef p = Get(env, thiz)) p->WatchRoute(on);
}
jint mp_getAudioStreamType(JNIEnv*, jobject) { return 3; /* STREAM_MUSIC */ }

void mp_setVideoSurface(JNIEnv* env, jobject thiz, jobject surface) {
  const PlayerRef p = GetOrThrow(env, thiz);
  if (!p) return;
  static const jfieldID native = [env] {  // android.view.Surface.mNativeObject
    jclass c = env->FindClass("android/view/Surface");
    const jfieldID f = env->GetFieldID(c, "mNativeObject", "J");
    env->DeleteLocalRef(c);
    return f;
  }();
  p->SetSurface(surface ? env->GetLongField(surface, native) : 0);
}
jint mp_getVideoWidth(JNIEnv* env, jobject thiz) {
  const PlayerRef p = GetOrThrow(env, thiz);
  return p ? p->Size().first : 0;
}
jint mp_getVideoHeight(JNIEnv* env, jobject thiz) {
  const PlayerRef p = GetOrThrow(env, thiz);
  return p ? p->Size().second : 0;
}

jint mp_getAudioSessionId(JNIEnv* env, jobject thiz) {
  const PlayerRef p = GetOrThrow(env, thiz);
  return p ? p->Session() : 0;
}
void mp_setAudioSessionId(JNIEnv* env, jobject thiz, jint session) {
  if (const PlayerRef p = GetOrThrow(env, thiz)) Answer(env, *p, p->SetSession(session));
}
void mp_attachAuxEffect(JNIEnv* env, jobject thiz, jint effect) {
  if (const PlayerRef p = GetOrThrow(env, thiz)) Answer(env, *p, p->SendTo(effect));
}
void mp_setAuxEffectSendLevel(JNIEnv* env, jobject thiz, jfloat level) {
  if (const PlayerRef p = GetOrThrow(env, thiz)) p->SetSendLevel(level);
}
void mp_notifyAt(JNIEnv* env, jobject thiz, jlong us) {
  if (const PlayerRef p = GetOrThrow(env, thiz)) p->NotifyAt(us);
}

#define M(name, sig, fn) {name, sig, reinterpret_cast<void*>(fn)}
const JNINativeMethod kMediaPlayer[] = {
    M("native_init", "()V", mp_init),
    M("native_setup", "(Ljava/lang/Object;Landroid/os/Parcel;I)V", mp_setup),
    M("_release", "()V", mp_release),
    M("native_finalize", "()V", mp_release),
    M("_reset", "()V", mp_reset),
    M("_setDataSource", "(Ljava/io/FileDescriptor;JJ)V", mp_setDataSourceFd),
    M("nativeSetDataSource", "(Landroid/os/IBinder;Ljava/lang/String;[Ljava/lang/String;[Ljava/lang/String;)V", mp_setDataSourceUrl),
    M("_setDataSource", "(Landroid/media/MediaDataSource;)V", mp_setDataSourceApp),
    M("_prepare", "(Landroid/os/Parcel;)I", mp_prepare),
    M("_prepareAsync", "(Landroid/os/Parcel;)I", mp_prepareAsync),
    M("_start", "()V", mp_start),
    M("_pause", "()V", mp_pause),
    M("_stop", "()V", mp_stop),
    M("_seekTo", "(JI)V", mp_seekTo),
    M("isPlaying", "()Z", mp_isPlaying),
    M("getCurrentPosition", "()I", mp_getCurrentPosition),
    M("getDuration", "()I", mp_getDuration),
    M("_setVolume", "(FF)V", mp_setVolume),
    M("setLooping", "(Z)V", mp_setLooping),
    M("isLooping", "()Z", mp_isLooping),
    M("setPlaybackParams", "(Landroid/media/PlaybackParams;)V", mp_setPlaybackParams),
    M("getPlaybackParams", "()Landroid/media/PlaybackParams;", mp_getPlaybackParams),
    M("setNextMediaPlayer", "(Landroid/media/MediaPlayer;)V", mp_setNext),
    M("native_invoke", "(Landroid/os/Parcel;Landroid/os/Parcel;)I", mp_invoke),
    M("native_getMetrics", "()Landroid/os/PersistableBundle;", mp_getMetrics),
    M("_getAudioStreamType", "()I", mp_getAudioStreamType),
    M("native_applyVolumeShaper", "(Landroid/media/VolumeShaper$Configuration;Landroid/media/VolumeShaper$Operation;)I", mp_applyShaper),
    M("native_getVolumeShaperState", "(I)Landroid/media/VolumeShaper$State;", mp_shaperState),
    M("native_getRoutedDeviceId", "()I", mp_routedDevice),
    M("native_setOutputDevice", "(I)Z", mp_setOutputDevice),
    M("native_enableDeviceCallback", "(Z)V", mp_watchRoute),
    M("getAudioSessionId", "()I", mp_getAudioSessionId),
    M("native_setAudioSessionId", "(I)V", mp_setAudioSessionId),
    M("attachAuxEffect", "(I)V", mp_attachAuxEffect),
    M("_setAuxEffectSendLevel", "(F)V", mp_setAuxEffectSendLevel),
    M("_setVideoSurface", "(Landroid/view/Surface;)V", mp_setVideoSurface),
    M("getVideoWidth", "()I", mp_getVideoWidth),
    M("getVideoHeight", "()I", mp_getVideoHeight),
    M("_notifyAt", "(J)V", mp_notifyAt),
};
#undef M

}  // namespace

void RegisterCodecs(JNIEnv* env);        // media_codec.mm
void RegisterImageReader(JNIEnv* env);   // image_reader.mm
void RegisterImageWriter(JNIEnv* env);   // image_writer.mm
void RegisterRecorder(JNIEnv* env);      // media_recorder.mm
void RegisterRetriever(JNIEnv* env);     // media_retriever.mm
void RegisterMediaNatives(JNIEnv* env);  // media_natives.cc

}  // namespace andropkg_media

extern "C" __attribute__((visibility("default"))) int andropkg_media_ready;
int andropkg_media_ready = 0;  // (as andropkg_runtime_ready)

extern "C" __attribute__((visibility("default"))) jint JNI_OnLoad(JavaVM* vm, void*) {
  using namespace andropkg_media;
  gVm = vm;
  __atomic_store_n(&andropkg_media_ready, 1, __ATOMIC_RELEASE);
  JNIEnv* env = nullptr;
  vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6);
  jclass mp = env->FindClass("android/media/MediaPlayer");
  if (mp == nullptr) {
    env->ExceptionClear();
    return JNI_VERSION_1_6;
  }
  gMediaPlayerClass = static_cast<jclass>(env->NewGlobalRef(mp));
  env->DeleteLocalRef(mp);
  // Everything else libmedia_jni would register answers like a device without that component
  // until it is implemented.
  for (const char* c : {"android/media/MediaPlayer", "android/media/MediaRecorder", "android/media/MediaMetadataRetriever",
                        "android/media/MediaExtractor", "android/media/MediaCodec", "android/media/MediaCodecList",
                        "android/media/MediaMuxer", "android/media/MediaSync", "android/media/MediaScanner",
                        "android/media/MediaDrm", "android/media/MediaCrypto", "android/media/ImageReader",
                        "android/media/ImageWriter", "android/media/MediaDescrambler", "android/media/MediaHTTPConnection",
                        "android/media/ResampleInputStream", "android/media/MediaProfiles", "android/media/Utils",
                        "android/mtp/MtpDatabase", "android/mtp/MtpDevice", "android/mtp/MtpServer"}) {
    RegisterNativeDefaults(env, c);
  }
  RegisterDeclared(env, "android/media/MediaPlayer", kMediaPlayer, sizeof kMediaPlayer / sizeof kMediaPlayer[0]);
  RegisterCodecs(env);  // MediaCodec, MediaCodecList, MediaExtractor
  RegisterImageReader(env);
  RegisterImageWriter(env);
  RegisterRecorder(env);  // MediaMuxer, MediaRecorder
  RegisterRetriever(env);
  RegisterMediaNatives(env);
  return JNI_VERSION_1_6;
}
