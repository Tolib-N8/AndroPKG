// andropkg: the NDK's AChoreographer (libandroid): frame callbacks on the calling thread's
// Looper, in step with the framework's Choreographer (window_jni.cc: the same 60 Hz grid).
// Game engines pace their own render threads with it (Swappy, Unity, Unreal).
#include "bionic_availability.h"
#include <android/choreographer.h>
#include <time.h>
#include <utils/Looper.h>
#include <utils/Timers.h>

#include <algorithm>
#include <mutex>
#include <vector>

#define EXPORT extern "C" __attribute__((visibility("default")))

using android::Looper;
using android::sp;

struct AChoreographerFrameCallbackData {
  int64_t frame_time, period;
  AVsyncId vsync;
};

namespace {

constexpr nsecs_t kVsyncPeriod = 1000000000LL / 60;  // window_jni.cc

class Choreographer : public android::MessageHandler {
 public:
  explicit Choreographer(sp<Looper> looper) : looper_(std::move(looper)) {}

  struct Callback {
    AChoreographer_frameCallback fn;
    AChoreographer_frameCallback64 fn64;
    AChoreographer_vsyncCallback vsync;
    void* data;
    nsecs_t due;
  };

  // From any thread: "postFrameCallback" on another thread's instance is allowed.
  void Post(Callback c, int64_t delay_ms) {
    std::lock_guard<std::mutex> l(lock_);
    c.due = systemTime(SYSTEM_TIME_MONOTONIC) + std::max<int64_t>(delay_ms, 0) * 1000000;
    callbacks_.push_back(c);
    ScheduleLocked();
  }

  struct Refresh {
    AChoreographer_refreshRateCallback fn;
    void* data;
    bool told;
  };
  void Watch(AChoreographer_refreshRateCallback fn, void* data) {
    std::lock_guard<std::mutex> l(lock_);
    for (const Refresh& r : refresh_) if (r.fn == fn && r.data == data) return;
    refresh_.push_back({fn, data, false});
    looper_->sendMessage(this, android::Message(kRefresh));
  }
  void Unwatch(AChoreographer_refreshRateCallback fn, void* data) {
    std::lock_guard<std::mutex> l(lock_);
    refresh_.erase(std::remove_if(refresh_.begin(), refresh_.end(),
                                  [&](const Refresh& r) { return r.fn == fn && r.data == data; }),
                   refresh_.end());
  }

  void handleMessage(const android::Message& m) override {
    if (m.what == kRefresh) {  // a new listener hears the rate once: it never changes here
      std::vector<Refresh> tell;
      {
        std::lock_guard<std::mutex> l(lock_);
        for (Refresh& r : refresh_) if (!r.told) r.told = true, tell.push_back(r);
      }
      for (const Refresh& r : tell) r.fn(kVsyncPeriod, r.data);
      return;
    }
    std::vector<Callback> now;
    {
      std::lock_guard<std::mutex> l(lock_);
      scheduled_ = 0;
      nsecs_t t = systemTime(SYSTEM_TIME_MONOTONIC);
      auto later = std::stable_partition(callbacks_.begin(), callbacks_.end(),
                                         [&](const Callback& c) { return c.due <= t; });
      now.assign(callbacks_.begin(), later);
      callbacks_.erase(callbacks_.begin(), later);
      if (!callbacks_.empty()) ScheduleLocked();
    }
    timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);  // the clock an app compares it with (System.nanoTime)
    AChoreographerFrameCallbackData d{ts.tv_sec * 1000000000LL + ts.tv_nsec, kVsyncPeriod, ++frame_};
    for (const Callback& c : now) {
      if (c.vsync) c.vsync(&d, c.data);
      else if (c.fn64) c.fn64(d.frame_time, c.data);
      else if (c.fn) c.fn(static_cast<long>(d.frame_time), c.data);
    }
  }

 private:
  enum { kFrame, kRefresh };

  // The tick after the earliest callback's time.
  void ScheduleLocked() {
    nsecs_t due = callbacks_.front().due;
    for (const Callback& c : callbacks_) due = std::min(due, c.due);
    nsecs_t at = (std::max(due, systemTime(SYSTEM_TIME_MONOTONIC)) / kVsyncPeriod + 1) * kVsyncPeriod;
    if (scheduled_ != 0 && scheduled_ <= at) return;
    if (scheduled_ != 0) looper_->removeMessages(this, kFrame);
    scheduled_ = at;
    looper_->sendMessageAtTime(at, this, android::Message(kFrame));
  }

  sp<Looper> looper_;
  std::mutex lock_;
  std::vector<Callback> callbacks_;
  std::vector<Refresh> refresh_;
  nsecs_t scheduled_ = 0;
  int64_t frame_ = 0;
};

Choreographer* C(AChoreographer* c) { return reinterpret_cast<Choreographer*>(c); }

}  // namespace

EXPORT AChoreographer* AChoreographer_getInstance() {
  thread_local sp<Choreographer> mine;
  if (mine == nullptr) {
    sp<Looper> looper = Looper::getForThread();
    if (looper == nullptr) return nullptr;  // (the thread has to have an ALooper)
    mine = new Choreographer(looper);
  }
  return reinterpret_cast<AChoreographer*>(mine.get());
}

EXPORT void AChoreographer_postFrameCallback(AChoreographer* c, AChoreographer_frameCallback fn, void* data) {
  C(c)->Post({fn, nullptr, nullptr, data, 0}, 0);
}
EXPORT void AChoreographer_postFrameCallbackDelayed(AChoreographer* c, AChoreographer_frameCallback fn, void* data,
                                                    long ms) {
  C(c)->Post({fn, nullptr, nullptr, data, 0}, ms);
}
EXPORT void AChoreographer_postFrameCallback64(AChoreographer* c, AChoreographer_frameCallback64 fn, void* data) {
  C(c)->Post({nullptr, fn, nullptr, data, 0}, 0);
}
EXPORT void AChoreographer_postFrameCallbackDelayed64(AChoreographer* c, AChoreographer_frameCallback64 fn,
                                                      void* data, uint32_t ms) {
  C(c)->Post({nullptr, fn, nullptr, data, 0}, ms);
}
EXPORT void AChoreographer_postVsyncCallback(AChoreographer* c, AChoreographer_vsyncCallback fn, void* data) {
  C(c)->Post({nullptr, nullptr, fn, data, 0}, 0);
}
EXPORT void AChoreographer_registerRefreshRateCallback(AChoreographer* c, AChoreographer_refreshRateCallback fn,
                                                       void* data) {
  C(c)->Watch(fn, data);
}
EXPORT void AChoreographer_unregisterRefreshRateCallback(AChoreographer* c, AChoreographer_refreshRateCallback fn,
                                                         void* data) {
  C(c)->Unwatch(fn, data);
}

// One timeline: the next frame is shown a period after this one.
EXPORT int64_t AChoreographerFrameCallbackData_getFrameTimeNanos(const AChoreographerFrameCallbackData* d) {
  return d->frame_time;
}
EXPORT size_t AChoreographerFrameCallbackData_getFrameTimelinesLength(const AChoreographerFrameCallbackData*) {
  return 1;
}
EXPORT size_t AChoreographerFrameCallbackData_getPreferredFrameTimelineIndex(const AChoreographerFrameCallbackData*) {
  return 0;
}
EXPORT AVsyncId AChoreographerFrameCallbackData_getFrameTimelineVsyncId(const AChoreographerFrameCallbackData* d,
                                                                        size_t) {
  return d->vsync;
}
EXPORT int64_t AChoreographerFrameCallbackData_getFrameTimelineExpectedPresentationTimeNanos(
    const AChoreographerFrameCallbackData* d, size_t) {
  return d->frame_time + d->period;
}
EXPORT int64_t AChoreographerFrameCallbackData_getFrameTimelineDeadlineNanos(const AChoreographerFrameCallbackData* d,
                                                                             size_t) {
  return d->frame_time + d->period;
}
