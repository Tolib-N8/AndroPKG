// andropkg: the player of films, and of what AVFoundation doesn't know (player.h), with our own readers (demuxer.h) and
// decoders (codecs.h).
//
//   the loader     a thread that reads packets of the tracks that play, a second ahead; 15 if they come from afar
//   the sound      is decoded when its queue asks for it (SoundOut::Feed). What is heard sets the time
//   the pictures   a thread that decodes a few frames ahead and shows each when its time has come
//
// A film that loops goes on without a gap: time is a line on which one round follows another. Where a round ends, the
// sound knows to the frame, once it has got there. A film without sound has a clock.
#import <Foundation/Foundation.h>
#include <mach/mach_time.h>
#include <pthread.h>
#include <time.h>

#include <algorithm>
#include <condition_variable>
#include <deque>
#include <mutex>
#include <optional>
#include <thread>

#include "audio_session.h"
#include "channels.h"
#include "codecs.h"
#include "media_extractor.h"
#include "player.h"

namespace andropkg_media {
namespace {

constexpr int64_t kNear = 1000000, kFar = 15000000;  // so much is loaded ahead (all times are in microseconds)
constexpr int64_t kEnough = 1500000;                 // of what comes from afar, to begin with
constexpr size_t kMost = 48 << 20;                   // bytes
constexpr int64_t kEarly = 2000;                     // a frame may be shown so much before its time
constexpr size_t kFrames = 3;                        // that are decoded ahead

int64_t Ns() { return int64_t(clock_gettime_nsec_np(CLOCK_UPTIME_RAW)); }

/// The time of a film without sound.
struct Clock {
  int64_t at = 0, since = 0;  // since: in nanoseconds; 0: it stands still
  double speed = 1;
  int64_t Now() const { return since ? at + int64_t(double(std::max<int64_t>(0, Ns() - since)) * speed / 1000) : at; }
  void Set(int64_t us) {
    at = us;
    if (since) since = Ns();
  }
  void Run(bool on, int64_t from) {
    if (on == (since != 0)) return;
    at = Now();
    since = on ? std::max(from, Ns()) : 0;
  }
};

struct Packet {
  Bytes data;
  int64_t us = 0;  // in its round
  int round = 0;
  bool first = false;  // of its track
  bool end = false;    // there is none: the track is over in this round
};

/// A track that plays, on its way from the loader to its decoder.
struct Lane {
  int track = -1;
  bool on = false;
  std::deque<Packet> packets;
  size_t bytes = 0;
  int jumps = 0;  // counts where its packets begin anew
  // The loader's place:
  int round = 0;
  bool begun = false, ended = false;  // in that round
  int64_t loaded = 0;                 // the last packet's time
  int64_t most = 0, before = 0;       // the two latest (frames don't come in the order in which they are shown)

  void Restart(int from) {
    packets.clear();
    bytes = 0;
    jumps++;
    Round(from);
  }
  void Round(int number) {
    round = number;
    begun = ended = false;
    loaded = most = before = 0;
  }
  bool Behind(const Lane& l) const {
    if (packets.empty() != l.packets.empty()) return packets.empty();
    return round != l.round ? round < l.round : loaded < l.loaded;
  }
};

/// Sound that isn't compressed.
class RawSound : public Decoder {
 public:
  explicit RawSound(int encoding) : encoding_(encoding) {}
  bool Init(const Format& f) override {
    rate = int(f.Int("sample-rate", 0));
    channels = int(f.Int("channel-count", 0));
    return rate > 0 && channels > 0;
  }
  bool Decode(const uint8_t* d, size_t size, std::vector<float>* out) override {
    switch (encoding_) {  // AudioFormat.ENCODING_PCM_*
      case 3: Each<1>(d, size, out, [](const uint8_t* p) { return (p[0] - 128) / 128.f; }); break;
      case 4: Each<4>(d, size, out, [](const uint8_t* p) { float v; memcpy(&v, p, 4); return v; }); break;
      case 21: Each<3>(d, size, out, [](const uint8_t* p) { return float(int32_t(uint32_t(p[0]) << 8 | uint32_t(p[1]) << 16 | uint32_t(p[2]) << 24)) / 2147483648.f; }); break;
      case 22: Each<4>(d, size, out, [](const uint8_t* p) { return float(int32_t(Le32(p))) / 2147483648.f; }); break;
      default: Each<2>(d, size, out, [](const uint8_t* p) { return int16_t(Le16(p)) / 32768.f; });
    }
    return true;
  }

 private:
  template <size_t N, class F>
  static void Each(const uint8_t* d, size_t size, std::vector<float>* out, F value) {
    for (size_t i = 0; i + N <= size; i += N) out->push_back(value(d + i));
  }
  const int encoding_;
};

class Film : public Engine, public SoundOut::Feed {
 public:
  Film(ListenerRef listener, Effects effects, InputRef in)
      : listener_(std::move(listener)), effects_(std::move(effects)), input_(std::move(in)) {}

  // ---- the engine's side

  int Prepare() override {
    // (A thread of its own, which nobody waits for: an app's source may never answer.)
    std::thread([self = Self()] { self->Load(); }).detach();
    std::unique_lock<std::mutex> l(lock_);
    changed_.wait(l, [&] { return prepared_ || quit_; });
    if (quit_) return kErrorIo;
    if (!error_ && picture_.track >= 0) pictures_ = std::thread([this] { Show(); });
    return error_;
  }
  void Close() override {
    std::shared_ptr<SoundOut> out;
    {
      std::lock_guard<std::mutex> l(lock_);
      quit_ = true;
      out.swap(out_);
      changed_.notify_all();
    }
    if (out) out->Close();
    if (pictures_.joinable()) pictures_.join();
  }

  void Start() override { StartAt(0); }
  bool StartAt(uint64_t host) override {
    {
      std::lock_guard<std::mutex> l(lock_);
      if (ended_) Want({0, 0, false});
      playing_ = seen_ = true;
      start_at_ = host;
    }
    Apply();
    return true;
  }
  void Pause() override {
    {
      std::lock_guard<std::mutex> l(lock_);
      playing_ = false;
    }
    Apply();
  }
  void Hold(bool on) override {
    {
      std::lock_guard<std::mutex> l(lock_);
      held_ = on;
    }
    Apply();
  }
  void Seek(int64_t ms, int mode) override {
    {
      std::lock_guard<std::mutex> l(lock_);
      Want({ms * 1000, mode, true});
      seen_ = true;
    }
    Apply();
  }
  int64_t PositionMs() override {
    const int64_t now = Now();
    std::lock_guard<std::mutex> l(lock_);
    const int64_t at = now - At(now).start;
    return std::max<int64_t>(0, length_ > 0 ? std::min(at, length_) : at) / 1000;
  }
  void SetVolume(float v) override {
    std::lock_guard<std::mutex> c(control_);
    volume_ = v;
    if (auto out = Out()) out->SetVolume(v);
  }
  void SetSpeed(float speed, float pitch) override {
    std::lock_guard<std::mutex> c(control_);
    speed_ = speed;
    pitch_ = pitch;
    const auto out = Out();
    if (out) {
      speed = std::clamp(speed, 0.5f, 2.f);
      out->SetSpeed(speed, pitch);
    }
    std::lock_guard<std::mutex> l(lock_);
    clock_.Set(clock_.Now());
    clock_.speed = double(speed);
    changed_.notify_all();
  }
  void SetLooping(bool on) override {
    std::lock_guard<std::mutex> l(lock_);
    looping_ = on;
    changed_.notify_all();
  }
  void SetSurface(int64_t surface) override {
    std::lock_guard<std::mutex> l(lock_);
    if (surface == surface_) return;
    // (Without one, no picture is read or decoded.)
    if (!surface) {
      picture_.on = false;
      picture_.Restart(0);
    } else if (surface_) {
      once_more_ = true;
    } else {
      pictures_again_ = true;
    }
    surface_ = surface;
    changed_.notify_all();
  }
  std::vector<Track> Tracks() override {
    std::vector<Track> all;
    for (const TrackFormat& t : formats_) all.push_back({TypeOf(t), t.mime, t.language.empty() ? "und" : t.language});
    return all;
  }
  int Selected(int type) override {
    std::lock_guard<std::mutex> l(lock_);
    return type == Track::kAudio ? Chosen() : type == Track::kVideo ? picture_.track : -1;
  }
  bool Select(int track, bool on) override {
    if (track < 0 || size_t(track) >= formats_.size() || !on || TypeOf(formats_[size_t(track)]) != Track::kAudio) return false;
    if (!MakeSound(formats_[size_t(track)])) return false;
    const int64_t now = Now();
    {
      std::lock_guard<std::mutex> l(lock_);
      if (Chosen() == track) return true;
      if (sound_.track < 0) return false;
      chosen_ = track;
      const bool told = jump_ && jump_->told;
      Want({jump_ ? jump_->us : now - At(now).start, 3, told, track});
    }
    Apply();
    return true;
  }

 private:
  struct Round {
    int number;
    int64_t start;  // on the line
  };
  struct Jump {
    int64_t us;
    int mode;    // SeekMode; 3: exactly there
    bool told;   // Seeked()
    int track = -1;  // with this sound
  };
  enum Waits { kJumping = 1, kForPicture = 2, kForData = 4 };

  std::shared_ptr<Film> Self() { return std::static_pointer_cast<Film>(shared_from_this()); }

  static Track::Type TypeOf(const TrackFormat& t) {
    return !t.mime.compare(0, 6, "video/") ? Track::kVideo : !t.mime.compare(0, 6, "audio/") ? Track::kAudio
         : !t.mime.compare(0, 5, "text/") ? Track::kTimedText : Track::kUnknown;
  }

  template <class F>
  void Tell(F f) {
    {
      std::lock_guard<std::mutex> l(lock_);
      if (quit_) return;
    }
    if (auto l = listener_.lock()) f(*l);
  }
  void TellSeeked() {
    int n;
    {
      std::lock_guard<std::mutex> l(lock_);
      n = std::exchange(seeked_, 0);
    }
    while (n-- > 0) Tell([](Listener& l) { l.Seeked(); });
  }

  std::shared_ptr<SoundOut> Out() {
    std::lock_guard<std::mutex> l(lock_);
    return out_;
  }

  /// Has the sound, or the clock, do what lock_'s state says. (Without locks: the sound's queue may be waiting for them.)
  void Apply() {
    std::lock_guard<std::mutex> c(control_);
    std::shared_ptr<SoundOut> out;
    bool plays, waits, held;
    uint64_t host;
    {
      std::lock_guard<std::mutex> l(lock_);
      out = out_;
      plays = playing_ && !ended_;
      waits = waits_;
      held = held_;
      host = std::exchange(start_at_, 0);
      if (!out) clock_.Run(plays && !waits && !held, int64_t(HostNs(host)));
      changed_.notify_all();
    }
    if (!out) return;
    out->Hold(SoundOut::kSession, held);
    out->Hold(SoundOut::kWaiting, waits);
    if (plays == out->playing()) return;
    if (!plays) out->Pause();
    else if (host) out->StartAt(host);
    else out->Start();
  }

  // ---- time

  int64_t FramesOf(int64_t us) const { return Scale(us, rate_, 1000000); }
  int64_t UsOf(int64_t frames) const { return Scale(frames, 1000000, rate_); }

  /// What is seen and heard now, on the line. (Without lock_.)
  int64_t Now() {
    std::shared_ptr<SoundOut> out;
    int64_t from;
    double speed;
    bool ended;
    {
      std::lock_guard<std::mutex> l(lock_);
      if (!out_) return clock_.Now();
      out = out_;
      from = from_;
      speed = clock_.speed;
      ended = ended_;
    }
    const int64_t now = UsOf(out->Now());
    return ended ? now : std::max(from, now - int64_t(andropkg_audio::api().latency() * speed));
  }
  /// The round that a time is in. (With lock_.)
  Round At(int64_t us) {
    while (rounds_.size() > 1 && rounds_[1].start <= us) rounds_.pop_front();
    return rounds_.front();
  }
  /// When a round begins. (With lock_.)
  int64_t StartOf(int round) const {
    if (round < rounds_.front().number) return INT64_MIN / 2;
    for (const Round& r : rounds_) if (r.number == round) return r.start;
    return INT64_MAX / 2;  // (not known yet)
  }

  // ---- the loader

  void Load() {
    pthread_setname_np("MediaPlayer loader");
    JNIEnv* env = nullptr;
    JavaVMAttachArgs args{JNI_VERSION_1_6, const_cast<char*>("MediaPlayer"), nullptr};
    input_->vm->AttachCurrentThreadAsDaemon(&env, &args);
    const int error = Open(env);
    {
      std::lock_guard<std::mutex> l(lock_);
      error_ = error;
      prepared_ = true;
      changed_.notify_all();
    }
    while (!error) {
      Lane* lane = nullptr;
      std::optional<Jump> jump;
      bool again;
      {
        std::unique_lock<std::mutex> l(lock_);
        changed_.wait(l, [&] { return quit_ || jump_ || pictures_again_ || (lane = Next()); });
        if (quit_) break;
        jump.swap(jump_);
        again = std::exchange(pictures_again_, false);
      }
      if (jump) Go(*jump);
      else if (again) PicturesAgain();
      else LoadOne(lane);
    }
    demuxer_.reset();
    in_.reset();
    input_->vm->DetachCurrentThread();
  }

  int Open(JNIEnv* env) {
    auto source = input_->Open(env);
    if (env->ExceptionCheck()) {
      env->ExceptionDescribe();
      env->ExceptionClear();
      return kErrorIo;
    }
    if (!source) return kErrorIo;
    far_ = !source->local();
    in_ = std::make_shared<Reader>(std::move(source));
    demuxer_ = OpenAny(in_);
    if (!demuxer_ || demuxer_->tracks.empty()) return in_->failed() ? kErrorIo : kErrorUnsupported;
    formats_ = demuxer_->tracks;
    int sound = -1, picture = -1;
    bool sounds = false, shows = false;
    for (size_t i = 0; i < formats_.size(); i++) {
      const TrackFormat& t = formats_[i];
      length_ = std::max(length_, t.duration_us);
      const auto type = TypeOf(t);
      sounds |= type == Track::kAudio;
      shows |= type == Track::kVideo;
      if (type == Track::kAudio && sound < 0 && MakeSound(t)) sound = int(i);
      if (type == Track::kVideo && picture < 0 && VideoDecoder::Knows(t.mime)) picture = int(i);
    }
    if (sound < 0 && picture < 0) return kErrorUnsupported;
    if (length_ >= 0) duration_ms = length_ / 1000;
    if (picture >= 0) std::tie(width, height) = ShownSize(formats_[size_t(picture)], formats_[size_t(picture)].width, formats_[size_t(picture)].height);
    {
      std::lock_guard<std::mutex> l(lock_);
      picture_.track = picture;
      silent_ = sound < 0;
    }
    Go({0, 0, false, sound});
    if (sounds && sound_.track < 0) Tell([](Listener& l) { l.Info(kInfoNoSound, 0); });
    if (shows && picture < 0) Tell([](Listener& l) { l.Info(kInfoNoPictures, 0); });
    if (sound_.track < 0 && picture < 0) return kErrorUnsupported;
    // Something to begin with.
    for (;;) {
      Lane* lane;
      {
        std::lock_guard<std::mutex> l(lock_);
        if (quit_ || Enough() || !(lane = Next())) break;
      }
      LoadOne(lane);
    }
    return error_;
  }

  static std::unique_ptr<Decoder> MakeSound(const TrackFormat& t) {
    auto d = t.mime == "audio/raw" ? std::make_unique<RawSound>(t.pcm_encoding) : MakeDecoder(t.mime);
    if (!d || !d->Init(FormatOf(t))) return nullptr;
    d->Flush();  // (Opus' leaves out the beginning by itself else: that is done here, for all alike.)
    return d;
  }

  /// (With lock_.) The sound that plays, or will once the loader has got to it.
  int Chosen() const { return sound_.track >= 0 && chosen_ >= 0 ? chosen_ : sound_.track; }

  /// (With lock_.) A jump that is wanted; the newest counts.
  void Want(Jump j) {
    if (jump_) {
      if (jump_->told) seeked_++;  // (it is told of all the same)
      if (j.track < 0) j.track = jump_->track;
    }
    jump_ = j;
    waits_ |= kJumping;
    ended_ = false;
    changed_.notify_all();
  }

  /// To another place, or to the same with another sound.
  void Go(const Jump& j) {
    int64_t us = std::max<int64_t>(0, j.us);
    if (length_ > 0) us = std::min(us, length_);
    if (picture_.track >= 0) {
      Demuxer::Sample s;
      demuxer_->Seek(picture_.track, us, j.mode > 2 ? SeekMode::kPrevious : SeekMode(j.mode));
      if (j.mode < 3 && demuxer_->At(picture_.track, &s)) us = std::max<int64_t>(0, s.time_us);
    }
    std::shared_ptr<SoundOut> out = Out();
    if (out) out->Reset(FramesOf(us));  // (It goes on when Apply() says so.)
    std::unique_ptr<Decoder> decoder;
    int64_t first_us = 0;
    if (j.track >= 0 && (decoder = MakeSound(formats_[size_t(j.track)]))) {
      Demuxer::Sample s;
      demuxer_->Seek(j.track, 0, SeekMode::kPrevious);
      if (demuxer_->At(j.track, &s)) first_us = s.time_us;
      if (out) out->Close();
      out = nullptr;
    }
    {
      std::lock_guard<std::mutex> s(sound_lock_);
      std::lock_guard<std::mutex> l(lock_);
      if (decoder) {
        const TrackFormat& t = formats_[size_t(j.track)];
        out_ = nullptr;
        rate_ = 0;
        decoder_ = std::move(decoder);
        sound_.track = j.track;
        first_us_ = first_us;
        Delays(t);
      } else if (decoder_) {
        decoder_->Flush();
      }
      sound_.on = sound_.track >= 0;
      picture_.on = picture_.track >= 0 && surface_ && !blind_;
      sound_.Restart(0);
      picture_.Restart(0);
      rounds_ = {{0, 0}};
      from_ = us;
      clock_.Set(us);
      ended_ = pictures_again_ = false;
      if (std::exchange(failed_, 0)) pictures_end_ = -1;
      waits_ = kJumping | (picture_.on ? kForPicture : 0) | (far_ ? kForData : 0);
      pieces_.clear();
      ready_ = round_at_ = 0;
      next_ = rate_ ? FramesOf(us) : 0;
      placed_ = drained_ = false;
      held_us_.reset();
      if (j.told) seeked_++;
      changed_.notify_all();
    }
    if (sound_.track >= 0) demuxer_->Seek(sound_.track, std::max<int64_t>(0, us - preroll_), SeekMode::kPrevious);
    if (sound_.track >= 0 && !out) OpenOut();
    {
      std::lock_guard<std::mutex> l(lock_);
      if (!jump_) waits_ &= ~kJumping;
    }
    Loaded();
    Apply();
    if (!picture_.on) TellSeeked();
  }

  /// There is a surface again, or a decoder: the pictures go on from where the film is.
  void PicturesAgain() {
    const int64_t now = Now();
    Round round;
    {
      std::lock_guard<std::mutex> l(lock_);
      if (picture_.track < 0 || !surface_ || blind_) return;
      round = At(now);
    }
    demuxer_->Seek(picture_.track, std::max<int64_t>(0, now - round.start), SeekMode::kPrevious);
    std::lock_guard<std::mutex> l(lock_);
    picture_.Restart(round.number);
    picture_.on = surface_ != 0;
    changed_.notify_all();
  }

  /// (With lock_.) The track that is read next: the one that is behind. Null: there is enough of all.
  Lane* Next() {
    Lane* next = nullptr;
    for (Lane* l : {&sound_, &picture_}) {
      if (!l->on || (l->ended && (!looping_ || !l->begun || failed_))) continue;
      if (!next || l->Behind(*next)) next = l;
    }
    if (!next || next->packets.empty()) return next;
    const bool more = sound_.bytes + picture_.bytes < kMost && next->packets.size() < 5000 && Ahead(*next) < (far_ ? kFar : kNear);
    return more ? next : nullptr;
  }
  /// (With lock_.) How much of a track is there.
  int64_t Ahead(const Lane& l) const {
    if (l.packets.empty()) return 0;
    const Packet &a = l.packets.front(), &b = l.packets.back();
    return (b.round - a.round) * std::max(length_, l.most) + b.us - a.us;
  }
  /// (With lock_.) Whether it can begin, or go on after it had run dry.
  bool Enough() const {
    if (sound_.bytes + picture_.bytes >= kMost) return true;
    for (const Lane* l : {&sound_, &picture_}) {
      if (!l->on || l->ended || l->packets.size() >= 5000) continue;
      if (l->packets.empty() || (far_ && Ahead(*l) < kEnough)) return false;
    }
    return true;
  }

  void LoadOne(Lane* lane) {
    bool round;
    {
      std::lock_guard<std::mutex> l(lock_);
      if (!lane->on) return;
      round = lane->ended;  // (it loops)
    }
    if (round) demuxer_->Seek(lane->track, 0, SeekMode::kPrevious);
    Packet p;
    Demuxer::Sample s;
    p.end = !demuxer_->At(lane->track, &s) || !demuxer_->Read(lane->track, &p.data);
    if (!p.end) demuxer_->Next(lane->track);
    int percent = -1;
    {
      std::lock_guard<std::mutex> l(lock_);
      if (!lane->on) return;
      if (round) lane->Round(lane->round + 1);
      p.round = lane->round;
      if (p.end) {
        p.us = lane->loaded;
        p.data.clear();
        lane->ended = true;
        if (in_->failed()) failed_ = kErrorIo;
        if (lane == &picture_) {
          // How long the last frame is shown, the file may know, or it is as long as the others.
          const int64_t said = formats_[size_t(lane->track)].duration_us;
          pictures_end_ = failed_ ? lane->most : lane->most <= said ? said : lane->most + std::clamp<int64_t>(lane->most - lane->before, 0, 1000000);
        }
      } else {
        p.us = s.time_us;
        p.first = lane == &sound_ && !lane->begun && s.time_us <= first_us_;
        lane->begun = true;
        lane->loaded = p.us;
        if (p.us > lane->most) lane->before = std::exchange(lane->most, p.us);
        else lane->before = std::max(lane->before, p.us);
      }
      lane->bytes += p.data.size();
      lane->packets.push_back(std::move(p));
      changed_.notify_all();
      if (far_ && length_ > 0) {
        int64_t all = length_;
        for (const Lane* k : {&sound_, &picture_}) if (k->on && !k->ended && !k->round) all = std::min(all, k->loaded);
        percent = int(all * 100 / length_);
        if (percent == std::exchange(percent_, percent)) percent = -1;
      }
    }
    Loaded();
    if (percent >= 0) Tell([percent](Listener& l) { l.Buffered(percent); });
  }

  /// There is more: what waited for it goes on.
  void Loaded() {
    bool goes_on = false, refill = false, told = false;
    std::shared_ptr<SoundOut> out;
    {
      std::lock_guard<std::mutex> l(lock_);
      if (waits_ & kForData && Enough()) {
        waits_ &= ~kForData;
        goes_on = true;
        told = std::exchange(short_, false);
      }
      if (starved_ && !(waits_ & kForData)) {
        starved_ = false;
        refill = true;
        out = out_;
      }
    }
    if (goes_on) Apply();
    if (refill && out) out->Refill();
    if (told) Tell([](Listener& l) { l.Info(kInfoBuffered, 0); });
  }

  // ---- the sound. It is decoded on the queue's thread, with sound_lock_.

  /// What the sound of a track has too much at its ends.
  void Delays(const TrackFormat& t) {
    delay_ = std::max(0, t.delay);
    if (t.mime == "audio/opus" && t.csd.size() > 1 && t.csd[1].size() == 8) {
      int64_t ns;
      memcpy(&ns, t.csd[1].data(), 8);
      delay_ = Scale(ns, 48000, 1000000000);
    }
    padding_ = std::max(0, t.padding);
    delay_rate_ = t.mime == "audio/opus" ? 48000 : std::max(1, t.rate);
    // An MP4's times leave it out already; an Ogg's too, but for the first packet, whose time isn't below 0.
    const std::string container = demuxer_->container();
    times_late_ = container.find("mp4") == std::string::npos && container.find("ogg") == std::string::npos;
    first_late_ = times_late_ || container.find("ogg") != std::string::npos;
    // The first packets after a jump don't sound right: what they build upon is missing.
    preroll_ = t.mime == "audio/raw" || t.mime == "audio/flac" || t.mime == "audio/alac" ? 0 : t.mime == "audio/mpeg" ? 250000 : 100000;
  }

  /// Opens the way out, once the decoder has said how the sound is. (The loader; it isn't open.)
  void OpenOut() {
    std::shared_ptr<SoundOut> out;
    for (int packets = 0; packets < 300; packets++) {
      {
        std::lock_guard<std::mutex> s(sound_lock_);
        More more = More::kSome;
        while (ready_ == 0 && more == More::kSome) more = Decode();
        if (ready_ > 0) {
          out = SoundOut::Open(effects_, this, rate_, channels_);
          break;
        }
        if (more == More::kOver) break;
      }
      Lane* lane;
      {
        std::lock_guard<std::mutex> l(lock_);
        if (quit_ || !(lane = Next())) break;
      }
      LoadOne(lane);
    }
    {
      std::lock_guard<std::mutex> c(control_);
      if (out) {
        out->Reset(FramesOf(from_));
        out->SetVolume(volume_);
        if (speed_ != 1 || pitch_ != 1) out->SetSpeed(speed_, pitch_);
      }
      std::lock_guard<std::mutex> l(lock_);
      clock_.speed = double(out ? std::clamp(speed_, 0.5f, 2.f) : speed_);
      if (!quit_) out_ = out;
      if (!out) {  // (there is nothing to be heard)
        silent_ = true;
        sound_.on = false;
        sound_.track = -1;
        sound_.Restart(0);
      }
    }
    if (out && !Out()) out->Close();
  }

  int Pull(float* to, int n) override {
    std::lock_guard<std::mutex> s(sound_lock_);
    for (;;) {
      const int64_t sure = ready_ - (drained_ ? 0 : Padding());  // (what may be the end's waits)
      if (sure > 0) return Take(to, int(std::min<int64_t>(n, sure)));
      const More more = Decode();
      if (more != More::kSome) return more == More::kOver ? 0 : -1;
    }
  }
  void Ending(uint64_t host) override {
    Later([host](Film* f) { f->Tell([host](Listener& l) { l.Ending(host); }); });
  }
  void Dry(bool over) override {
    {
      std::lock_guard<std::mutex> l(lock_);
      if (waits_ & kJumping) return;
      if (over) ended_ = true;
      else waits_ |= kForData;
      changed_.notify_all();
    }
    Later(over ? [](Film* f) { f->Over(); } : [](Film* f) { f->Short(); });
  }
  template <class F>
  void Later(F f) {
    dispatch_async(events_, [self = Self(), f] { f(self.get()); });
  }

  /// The end has been heard, or seen.
  void Over() {
    int failed;
    bool again;
    {
      std::lock_guard<std::mutex> l(lock_);
      if (!ended_) return;
      failed = failed_;
      again = looping_ && !failed;  // (it has only just been told to)
      if (again) Want({0, 0, false});
      else playing_ = false;
    }
    Apply();
    if (!again) Tell([failed](Listener& l) { failed ? l.Failed(failed) : l.Completed(); });
  }
  /// It has to wait for what isn't there yet.
  void Short() {
    bool told;
    {
      std::lock_guard<std::mutex> l(lock_);
      told = waits_ & kForData && far_ && !std::exchange(short_, true);
    }
    if (told) Tell([](Listener& l) { l.Info(kInfoBuffering, 0); });
    Loaded();  // (it may have come meanwhile)
  }

  struct Piece {
    int64_t silence = 0;  // frames; or
    std::vector<float> pcm;
    size_t at = 0;
  };
  enum class More { kSome, kNotYet, kOver };

  int64_t Padding() const { return rate_ ? Scale(padding_, rate_, delay_rate_) : 0; }

  /// Hands out what is ready.
  int Take(float* to, int n) {
    int done = 0;
    while (done < n && !pieces_.empty()) {
      Piece& p = pieces_.front();
      const int64_t has = p.silence ? p.silence : int64_t(p.pcm.size() - p.at) / channels_;
      const int now = int(std::min<int64_t>(n - done, has));
      if (p.silence) {
        std::fill_n(to + done * channels_, now * channels_, 0.f);
        p.silence -= now;
      } else {
        std::copy_n(p.pcm.begin() + ptrdiff_t(p.at), now * channels_, to + done * channels_);
        p.at += size_t(now * channels_);
      }
      if (now == has) pieces_.pop_front();
      done += now;
    }
    next_ += done;
    ready_ -= done;
    return done;
  }

  /// Decodes a packet, or does what is to be done at the end of a round.
  More Decode() {
    Packet p;
    {
      std::lock_guard<std::mutex> l(lock_);
      if (sound_.packets.empty()) {
        starved_ = true;
        return More::kNotYet;
      }
      if (sound_.packets.front().end) {
        p.end = true;
      } else {
        p = std::move(sound_.packets.front());
        sound_.packets.pop_front();
        sound_.bytes -= p.data.size();
        changed_.notify_all();
      }
    }
    if (p.end) return End();
    pcm_.clear();
    decoder_->Decode(p.data.data(), p.data.size(), &pcm_);
    if (pcm_.empty()) {
      if (decoder_->Holds() && !held_us_) held_us_ = {p.us, p.first};
      return More::kSome;
    }
    Place(p.us, p.first);
    return More::kSome;
  }

  /// The decoder's sound, which began with that packet.
  void Place(int64_t us, bool first) {
    if (held_us_) std::tie(us, first) = *held_us_;
    held_us_.reset();
    if (!rate_) {
      rate_ = decoder_->rate;
      channels_ = std::min(decoder_->channels, 2);
      mix_ = StereoMix(decoder_->channels);
      next_ = FramesOf(from_);
    }
    // Where on the line it belongs. (Times are rounded: what nearly follows, follows.)
    const int64_t delay = Scale(delay_, rate_, delay_rate_), follows = next_ + ready_;
    const int64_t at = round_at_ + (first && first_late_ ? -delay : FramesOf(us) - (times_late_ ? delay : 0));
    const int64_t gap = placed_ && std::llabs(at - follows) < rate_ / 10 ? 0 : at - follows;
    if (gap > 0) {
      pieces_.push_back({gap, {}, 0});
      ready_ += gap;
    }
    Add(gap < 0 ? -gap : 0);
  }

  /// The decoder's sound, but for the first `skip` frames.
  void Add(int64_t skip) {
    const int from = decoder_->channels;
    const int64_t n = int64_t(pcm_.size()) / from;
    if (skip >= n) return;
    Piece p;
    if (from <= 2) {
      p.pcm.assign(pcm_.begin() + ptrdiff_t(skip * from), pcm_.end());
    } else {
      p.pcm.resize(size_t((n - skip) * channels_));
      for (int64_t i = skip; i < n; i++) mix_.Frame(&pcm_[size_t(i * from)], &p.pcm[size_t((i - skip) * channels_)]);
    }
    pieces_.push_back(std::move(p));
    ready_ += n - skip;
    placed_ = true;
  }

  More End() {
    if (!drained_) {
      drained_ = true;
      pcm_.clear();
      decoder_->Finish(&pcm_);
      if (placed_) Add(0);
      else if (held_us_) Place(0, true);
      for (int64_t cut = std::min(Padding(), ready_); cut > 0 && !pieces_.empty() && !pieces_.back().silence;) {
        Piece& p = pieces_.back();
        const int64_t now = std::min<int64_t>(cut, int64_t(p.pcm.size() - p.at) / channels_);
        p.pcm.resize(p.pcm.size() - size_t(now * channels_));
        if (p.at == p.pcm.size()) pieces_.pop_back();
        cut -= now;
        ready_ -= now;
      }
      return More::kSome;
    }
    if (!rate_) return More::kOver;
    // Silence, until the pictures are over as well.
    std::lock_guard<std::mutex> l(lock_);
    int64_t until = 0;
    bool known = true;
    if (picture_.track >= 0 && !blind_) {
      if (pictures_end_ >= 0) {
        until = pictures_end_;
      } else if (picture_.on) {
        known = false;
        until = picture_.loaded;
      } else {
        until = formats_[size_t(picture_.track)].duration_us;
      }
    }
    const int64_t follows = next_ + ready_, missing = round_at_ + FramesOf(until) - follows;
    if (missing > 0) {
      pieces_.push_back({std::min<int64_t>(missing, rate_), {}, 0});
      ready_ += pieces_.back().silence;
      return More::kSome;
    }
    if (!known) {
      starved_ = true;
      return More::kNotYet;
    }
    if (!looping_ || failed_ || follows == round_at_) return More::kOver;
    // The next round follows.
    sound_.packets.pop_front();
    rounds_.push_back({rounds_.back().number + 1, UsOf(follows)});
    round_at_ = follows;
    placed_ = drained_ = false;
    decoder_->Flush();
    changed_.notify_all();
    return More::kSome;
  }

  // ---- the pictures

  struct Frame {
    CVPixelBufferRef buffer;
    int round;
    int64_t us;
  };

  void Show() {
    pthread_setname_np("MediaPlayer pictures");
    pthread_set_qos_class_self_np(QOS_CLASS_USER_INTERACTIVE, 0);
    const TrackFormat& format = formats_[size_t(picture_.track)];
    std::unique_ptr<VideoDecoder> decoder;
    std::deque<Frame> ready;
    CVPixelBufferRef last = nullptr;  // that was shown
    int64_t last_at = 0;
    int jumps = -1, bad = 0;
    bool fresh = true;     // nothing has been shown since it jumped
    bool drained = false;  // the decoder has given all of the last round
    bool showing = false;  // told
    const auto drop = [&] {
      for (const Frame& f : ready) CVPixelBufferRelease(f.buffer);
      ready.clear();
    };
    const auto take = [&](int round) {
      CVPixelBufferRef b;
      for (int64_t us; decoder->Take(&b, &us);) ready.push_back({b, round, us});
    };

    for (;;) {
      const int64_t now = Now();
      std::unique_lock<std::mutex> l(lock_);
      if (quit_) break;
      if (seeked_ && !(waits_ & (kJumping | kForPicture))) {
        l.unlock();
        TellSeeked();
        continue;
      }
      const bool moving = playing_ && !ended_ && !held_ && !(waits_ & ~kForPicture);

      if (!picture_.on) {
        const bool waited = waits_ & kForPicture;
        if (waited || decoder || last) {
          waits_ &= ~kForPicture;
          l.unlock();
          jumps = -1;
          drop();
          decoder.reset();
          if (last) CVPixelBufferRelease(std::exchange(last, nullptr));
          if (waited) Apply();
        } else if (!silent_ || !moving) {
          changed_.wait(l);
        } else if (!SilentEnd(now, length_)) {
          changed_.wait_for(l, std::chrono::milliseconds(20));
        }
        continue;
      }
      if (picture_.jumps != jumps) {
        jumps = picture_.jumps;
        l.unlock();
        drop();
        if (decoder) decoder->Flush();
        fresh = true;
        drained = false;
        last_at = now;
        continue;
      }
      if (std::exchange(once_more_, false) && last && !fresh) {  // (another surface)
        const int64_t surface = surface_;
        l.unlock();
        PostToSurface(surface, last, format.rotation, -1);
        continue;
      }

      // Which frame is it now? After a jump the ones before the place are only decoded.
      const auto at = [&](const Frame& f) { return StartOf(f.round) + f.us; };
      if (ready.size() >= 2 && at(ready[1]) <= now + kEarly) {
        const Frame f = ready.front();
        ready.pop_front();
        l.unlock();
        CVPixelBufferRelease(f.buffer);
        continue;
      }
      if (ready.empty() ? fresh && drained : !fresh || ready.size() >= 2 || drained) {
        const bool waited = waits_ & kForPicture, due = !ready.empty() && at(ready[0]) <= now + kEarly;
        waits_ &= ~kForPicture;
        if (seen_ && (due || (fresh && !moving && !ready.empty()))) {
          const Frame f = ready.front();
          ready.pop_front();
          last_at = at(f);
          fresh = once_more_ = false;
          const bool told = moving && !std::exchange(showing, moving || showing);
          const int64_t surface = surface_;
          l.unlock();
          PostToSurface(surface, f.buffer, format.rotation, -1);
          if (last) CVPixelBufferRelease(last);
          last = f.buffer;
          if (waited) Apply();
          if (told) Tell([](Listener& l) { l.Info(kInfoRendering, 0); });
          continue;
        }
        if (waited) {  // (it is still to come, or there is none)
          l.unlock();
          Apply();
          continue;
        }
      }

      const bool over = silent_ && drained && !looping_;  // (whatever has been read of another round)
      if (ready.size() < kFrames && !picture_.packets.empty() && !over) {
        Packet p = std::move(picture_.packets.front());
        picture_.packets.pop_front();
        picture_.bytes -= p.data.size();
        if (silent_ && p.round > rounds_.back().number) rounds_.push_back({p.round, rounds_.back().start + pictures_end_});
        changed_.notify_all();
        l.unlock();
        drained = p.end;
        if (p.end) {
          if (decoder) {
            decoder->Drain();
            take(p.round);
            decoder->Flush();
          }
          continue;
        }
        if (!decoder) {
          decoder = std::make_unique<VideoDecoder>(format.mime);
          decoder->Init(FormatOf(format));
        }
        const bool good = decoder->Decode(p.data.data(), p.data.size(), p.us);
        take(p.round);
        if (decoder->Lost()) {
          // iOS takes it away from an app in the background: from a key frame on, when it gives it back.
          l.lock();
          changed_.wait_for(l, std::chrono::milliseconds(300), [&] { return quit_ || picture_.jumps != jumps; });
          if (picture_.jumps == jumps) pictures_again_ = true;
          changed_.notify_all();
          changed_.wait_for(l, std::chrono::seconds(1), [&] { return quit_ || picture_.jumps != jumps; });
          continue;
        }
        if (std::exchange(decoder->sizeChanged, false)) {
          const auto [w, h] = ShownSize(format, decoder->width, decoder->height);
          if (w != width_told_ || h != height_told_) {
            if (width_told_ || w != width || h != height) Tell([w = w, h = h](Listener& l) { l.Resized(w, h); });
            width_told_ = w;
            height_told_ = h;
          }
        }
        if (good && !ready.empty()) bad = 0;
        else if (!good && ++bad >= 50 && ready.empty()) Blind();
        continue;
      }

      // There is nothing to do before the next one's time.
      if (moving && far_ && ready.empty() && !drained && !failed_ && now > last_at + 300000) {
        waits_ |= kForData;
        l.unlock();
        Apply();
        Short();
        continue;
      }
      if (silent_ && drained && ready.empty() && (over || picture_.packets.empty()) && SilentEnd(now, pictures_end_)) continue;
      if (!moving) {
        changed_.wait(l);
        continue;
      }
      int64_t left = 100000;
      if (!ready.empty()) left = at(ready[0]) - now - kEarly / 2;
      else if (silent_ && drained) left = rounds_.back().start + pictures_end_ - now;
      changed_.wait_for(l, std::chrono::microseconds(std::clamp<int64_t>(int64_t(double(left) / clock_.speed), 500, 100000)));
    }
    drop();
    if (last) CVPixelBufferRelease(last);
  }

  /// A film without sound: is it at the end of a round of that length? (With lock_.) True: something has changed.
  bool SilentEnd(int64_t now, int64_t length) {
    if (ended_ || length < 0 || !playing_ || waits_ & kJumping) return false;
    const int64_t end = rounds_.back().start + length;
    if (now < end) return false;
    if (looping_ && !failed_ && length > 0) {
      if (picture_.on) return false;  // (its frames follow)
      rounds_.push_back({rounds_.back().number + 1, end});
      return true;
    }
    clock_.Run(false, 0);
    clock_.Set(end);
    ended_ = true;
    Later([](Film* f) { f->Over(); });
    return true;
  }

  /// The pictures can't be decoded.
  void Blind() {
    bool silent;
    {
      std::lock_guard<std::mutex> l(lock_);
      blind_ = true;
      picture_.on = false;
      picture_.Restart(0);
      silent = silent_;
      if (silent) playing_ = false;
    }
    Apply();
    Tell([silent](Listener& l) { silent ? l.Failed(kErrorUnsupported) : l.Info(kInfoNoPictures, 0); });
  }

  const ListenerRef listener_;
  const Effects effects_;
  const InputRef input_;
  const dispatch_queue_t events_ = dispatch_queue_create("andropkg.player.events", DISPATCH_QUEUE_SERIAL);
  std::thread pictures_;

  // The loader's.
  std::shared_ptr<Reader> in_;
  std::unique_ptr<Demuxer> demuxer_;
  std::vector<TrackFormat> formats_;  // (these stay as they are)
  int64_t length_ = -1;
  bool far_ = false;

  // Locks are taken in this order; the sound's own come between control_ and sound_lock_.
  std::mutex control_;
  float volume_ = 1, speed_ = 1, pitch_ = 1;

  std::mutex sound_lock_;
  std::unique_ptr<Decoder> decoder_;
  int rate_ = 0, channels_ = 0;        // as it goes out (0: not known yet)
  StereoMix mix_{2};
  int64_t delay_ = 0, padding_ = 0;    // frames at delay_rate_
  int delay_rate_ = 1;
  bool times_late_ = false, first_late_ = false;  // the times don't know of the delay
  int64_t preroll_ = 0, first_us_ = 0;
  std::vector<float> pcm_;
  std::deque<Piece> pieces_;           // that wait for the queue
  int64_t next_ = 0, ready_ = 0;       // the frame that they begin with, how many they have
  int64_t round_at_ = 0;               // where the round begins
  bool placed_ = false;                // the round's sound has begun
  bool drained_ = false;               // the round's sound has ended
  std::optional<std::pair<int64_t, bool>> held_us_;  // of the first packet that the decoder keeps to itself

  std::mutex lock_;
  std::condition_variable changed_;
  std::shared_ptr<SoundOut> out_;      // null: a film without sound
  bool quit_ = false, prepared_ = false;
  int error_ = 0, failed_ = 0;         // failed_: the rest can't be read
  Lane sound_, picture_;
  std::deque<Round> rounds_{{0, 0}};
  int64_t from_ = 0;                   // where the last jump went
  int64_t pictures_end_ = -1;          // in a round; -1: not known yet
  Clock clock_;                        // (its speed is the sound's as well)
  std::optional<Jump> jump_;
  int chosen_ = -1;  // by Select()
  bool pictures_again_ = false, once_more_ = false;
  int waits_ = 0, seeked_ = 0, percent_ = -1;
  bool playing_ = false, held_ = false, ended_ = false, looping_ = false;
  bool seen_ = false;                  // it was started or sought: until then no frame is shown
  bool silent_ = false, blind_ = false;
  bool starved_ = false;               // the sound's queue wants more
  bool short_ = false;                 // told that it waits for data
  uint64_t start_at_ = 0;
  int64_t surface_ = 0;
  int width_told_ = 0, height_told_ = 0;  // (the pictures' thread)
};

}  // namespace

std::shared_ptr<Engine> MakeFilmEngine(ListenerRef listener, Effects effects, InputRef in) {
  return std::make_shared<Film>(std::move(listener), std::move(effects), std::move(in));
}

}  // namespace andropkg_media
