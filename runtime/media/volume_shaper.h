// andropkg: android.media.VolumeShaper: curves that a player's volume follows while it plays (fades, ducking).
// Of AudioTrack (libandroid_runtime) and MediaPlayer (libmedia_jni).
#pragma once
#include <dispatch/dispatch.h>
#include <jni.h>
#include <math.h>
#include <time.h>

#include <algorithm>
#include <functional>
#include <mutex>
#include <utility>
#include <vector>

namespace andropkg_media {

class VolumeShapers {
 public:
  /// What the player's volume is to be multiplied with from now on; on any thread.
  using Set = std::function<void(float)>;
  explicit VolumeShapers(Set set) : set_(std::move(set)) {}
  ~VolumeShapers() { Stop(); }
  VolumeShapers(const VolumeShapers&) = delete;

  /// (No call of `set` follows.)
  void Stop() {
    dispatch_source_t timer;
    {
      std::lock_guard<std::mutex> l(lock_);
      timer = std::exchange(timer_, nil);
      stopped_ = true;
    }
    if (timer) dispatch_source_cancel(timer);
    dispatch_sync(queue_, ^{});
  }

  /// The curves go on while the player does.
  void Playing(bool on) {
    std::lock_guard<std::mutex> l(lock_);
    if (playing_ == on) return;
    AdvanceLocked();
    playing_ = on;
    TimerLocked();
  }

  /// native_applyVolumeShaper: the shaper's id, or an error (which VolumeShaper makes exceptions of).
  jint Apply(JNIEnv* env, jobject configuration, jobject operation) {
    constexpr jint kBadValue = -22, kInvalidOperation = -38;
    if (!configuration || !operation) return kBadValue;
    jclass c = env->GetObjectClass(configuration), o = env->GetObjectClass(operation);
    auto field = [env](jobject of, jclass in, const char* name) { return env->GetIntField(of, env->GetFieldID(in, name, "I")); };
    const jint flags = field(operation, o, "mFlags"), replaces = field(operation, o, "mReplaceId");
    const jfloat at = env->GetFloatField(operation, env->GetFieldID(o, "mXOffset", "F"));
    jint id = field(configuration, c, "mId");
    float volume;
    {
      std::lock_guard<std::mutex> l(lock_);
      AdvanceLocked();
      if (field(configuration, c, "mType") == 1 /* TYPE_SCALE */) {
        Shaper s;
        s.options = field(configuration, c, "mOptionFlags");
        s.how = field(configuration, c, "mInterpolatorType");
        s.seconds = env->GetDoubleField(configuration, env->GetFieldID(c, "mDurationMs", "D")) / 1000;
        s.x = Floats(env, configuration, env->GetFieldID(c, "mTimes", "[F"));
        s.y = Floats(env, configuration, env->GetFieldID(c, "mVolumes", "[F"));
        if (s.x.size() < 2 || s.x.size() != s.y.size() || !(s.seconds > 0)) return kBadValue;
        if (Shaper* old = FindLocked(replaces)) {
          if ((flags & kJoin) && old->started) s.StartWith(old->Volume());
          EraseLocked(replaces);
        }
        if (id < 0) id = next_++;
        if (!(flags & kCreateIfNeeded) || !FindLocked(id)) {
          EraseLocked(id);
          if (shapers_.size() >= 16) return kInvalidOperation;
          s.id = id;
          shapers_.push_back(std::move(s));
        }
      }
      Shaper* s = FindLocked(id);
      if (!s) return kInvalidOperation;
      if (flags & kTerminate) {
        EraseLocked(id);
      } else {
        if (!isnan(at)) s->at = std::clamp(double(at), 0., 1.);
        if (!(flags & kDefer)) s->started = true;
        s->backwards = flags & kReverse;
      }
      volume = VolumeLocked();
      TimerLocked();
    }
    env->DeleteLocalRef(c);
    env->DeleteLocalRef(o);
    set_(volume);
    return id;
  }

  /// native_getVolumeShaperState.
  jobject State(JNIEnv* env, jint id) {
    float volume, at;
    {
      std::lock_guard<std::mutex> l(lock_);
      AdvanceLocked();
      Shaper* s = FindLocked(id);
      if (!s) return nullptr;
      volume = s->Volume();
      at = s->started ? float(s->at) : -1;
    }
    jclass c = env->FindClass("android/media/VolumeShaper$State");
    return c ? env->NewObject(c, env->GetMethodID(c, "<init>", "(FF)V"), volume, at) : nullptr;
  }

 private:
  enum { kReverse = 1, kTerminate = 2, kJoin = 4, kDefer = 8, kCreateIfNeeded = 16 };  // Operation.FLAG_*
  enum { kStep = 0, kLinear = 1, kCubic = 2, kMonotonic = 3 };  // Configuration.INTERPOLATOR_TYPE_*

  struct Shaper {
    int id = 0, options = 0, how = kCubic;
    double seconds = 1, at = 0;  // the whole curve; where on it, 0 to 1
    std::vector<float> x, y;
    bool started = false, backwards = false;

    bool Goes() const { return started && (backwards ? at > 0 : at < 1); }

    /// Between the points, as AOSP's Interpolator: flat at both ends.
    float Volume() const {
      size_t i = size_t(std::upper_bound(x.begin(), x.end(), float(at)) - x.begin());
      float v;
      if (i == 0) {
        v = y.front();
      } else if (i == x.size()) {
        v = y.back();
      } else {
        float wide = x[i] - x[i - 1], t = (float(at) - x[i - 1]) / wide;
        if (how == kStep) {
          v = y[i - 1];
        } else if (how == kLinear) {
          v = y[i - 1] + (y[i] - y[i - 1]) * t;
        } else {
          float m0 = Slope(i - 1) * wide, m1 = Slope(i) * wide, t2 = t * t, t3 = t2 * t;
          v = (2 * t3 - 3 * t2 + 1) * y[i - 1] + (t3 - 2 * t2 + t) * m0 + (3 * t2 - 2 * t3) * y[i] + (t3 - t2) * m1;
        }
      }
      if (options & 1 /* OPTION_FLAG_VOLUME_IN_DBFS */) v = powf(10.f, std::min(v, 0.f) / 20);
      return std::clamp(v, 0.f, 1.f);
    }

    float Slope(size_t i) const {
      if (i == 0 || i + 1 == x.size()) return 0;
      float left = (y[i] - y[i - 1]) / (x[i] - x[i - 1]), right = (y[i + 1] - y[i]) / (x[i + 1] - x[i]), m = (left + right) / 2;
      if (how != kMonotonic) return m;
      if (left * right <= 0) return 0;
      float most = 3 * std::min(fabsf(left), fabsf(right));
      return std::clamp(m, -most, most);
    }

    /// Joins the curve to one that is at `volume`; it ends where it did.
    void StartWith(float volume) {
      if (options & 1) volume = 20 * log10f(std::max(volume, 1e-5f));
      const float first = y.front(), last = y.back();
      for (size_t i = 0; i < x.size(); i++) {
        y[i] = first == last ? y[i] + (volume - first) * (1 - x[i]) : (y[i] - last) * (volume - last) / (first - last) + last;
      }
    }
  };

  static std::vector<float> Floats(JNIEnv* env, jobject of, jfieldID field) {
    auto a = static_cast<jfloatArray>(env->GetObjectField(of, field));
    if (!a) return {};
    std::vector<float> v(size_t(env->GetArrayLength(a)));
    env->GetFloatArrayRegion(a, 0, jsize(v.size()), v.data());
    env->DeleteLocalRef(a);
    return v;
  }

  Shaper* FindLocked(int id) {
    for (Shaper& s : shapers_) if (s.id == id) return &s;
    return nullptr;
  }
  void EraseLocked(int id) {
    shapers_.erase(std::remove_if(shapers_.begin(), shapers_.end(), [id](const Shaper& s) { return s.id == id; }), shapers_.end());
  }

  float VolumeLocked() const {
    float v = 1;
    for (const Shaper& s : shapers_) v *= s.Volume();
    return v;
  }

  void AdvanceLocked() {
    int64_t now = int64_t(clock_gettime_nsec_np(CLOCK_UPTIME_RAW)), since = now - std::exchange(clock_, now);
    if (!playing_) return;
    for (Shaper& s : shapers_) {
      if (s.started) s.at = std::clamp(s.at + (s.backwards ? -1 : 1) * double(since) * 1e-9 / s.seconds, 0., 1.);
    }
  }

  void TimerLocked() {
    bool goes = false;
    for (const Shaper& s : shapers_) goes |= s.Goes();
    goes &= playing_ && !stopped_;
    if (goes == (timer_ != nil)) return;
    if (!goes) {
      dispatch_source_cancel(timer_);
      timer_ = nil;
      return;
    }
    dispatch_source_t timer = timer_ = dispatch_source_create(DISPATCH_SOURCE_TYPE_TIMER, 0, 0, queue_);
    dispatch_source_set_timer(timer, DISPATCH_TIME_NOW, 10 * NSEC_PER_MSEC, NSEC_PER_MSEC);
    dispatch_source_set_event_handler(timer, ^{
      float volume;
      {
        std::lock_guard<std::mutex> l(lock_);
        if (timer_ != timer) return;
        AdvanceLocked();
        volume = VolumeLocked();
        TimerLocked();
      }
      set_(volume);
    });
    dispatch_resume(timer);
  }

  const Set set_;
  const dispatch_queue_t queue_ = dispatch_queue_create("andropkg.volumeshaper", DISPATCH_QUEUE_SERIAL);
  std::mutex lock_;
  std::vector<Shaper> shapers_;
  int next_ = 16;
  bool playing_ = false, stopped_ = false;
  int64_t clock_ = 0;
  dispatch_source_t timer_ = nil;
};

}  // namespace andropkg_media
