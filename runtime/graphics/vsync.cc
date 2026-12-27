// andropkg: the screen's clock (vsync.h).
#include "vsync.h"

#include <pthread.h>
#include <stdlib.h>
#include <utils/Timers.h>

#include <algorithm>
#include <chrono>
#include <condition_variable>
#include <mutex>
#include <utility>
#include <vector>

#define EXPORT extern "C" __attribute__((visibility("default"), used))

namespace andropkg_vsync {
namespace {

constexpr int64_t kSecond = 1000000000;
// Ticks nobody waited for until the screen's stop: a frame is mostly followed by another.
constexpr int kIdle = 12;
// The screen has not ticked for so long: a timer does. (A static ProMotion screen may take 100 ms.)
constexpr int64_t kSilence = 120 * 1000000LL;

int64_t Now() { return systemTime(SYSTEM_TIME_MONOTONIC); }

class Clock {
 public:
  static Clock& Get() {
    static auto* c = new Clock;
    return *c;
  }

  void AtNext(std::function<void(const Tick&)> f) {
    std::unique_lock<std::mutex> g(lock_);
    if (!WaitingLocked()) asked_ = Now();
    waiting_.push_back(std::move(f));
    WaitedForLocked(g);
  }

  int64_t Pace(int64_t last, int interval) {
    std::unique_lock<std::mutex> g(lock_);
    int64_t due = last + period_ * std::max(interval, 1);
    const int64_t now = Now();
    bool late = last == 0 || now >= due;
    // Frames that queue up for the screen are seen later, all of them from then on: it was waited for with
    // the frame done, not before the next was begun. One tick without a frame makes up for that.
    if (std::exchange(full_, false) && late && now - drained_ >= kSecond) {
      drained_ = now;
      due = now + period_ / 2;
      late = false;
    }
    if (late) {
      // It is no less wanted: without the clock the screen would slow down, and the frames with it.
      const int64_t shown = last != 0 && now - due < period_ ? due : now;
      idle_ = 0;
      RunLocked(g);
      return shown;
    }
    // (The screen's ticks are not exactly a period apart.)
    if (!WaitingLocked()) asked_ = now;
    pacing_++;
    while (last_.time < due - period_ / 2) {
      WaitedForLocked(g);
      if (!g.owns_lock()) g.lock();
      const int64_t left = due + kSecond / 4 - Now();
      if (left <= 0) break;
      if (last_.time < due - period_ / 2) ticked_.wait_for(g, std::chrono::nanoseconds(left));
    }
    pacing_--;
    return std::max(last_.time, due - period_ / 2);
  }

  int64_t Period() {
    std::lock_guard<std::mutex> g(lock_);
    return period_;
  }
  void OnRate(std::function<void(int64_t)> f) {
    std::lock_guard<std::mutex> g(lock_);
    listeners_.push_back(std::move(f));
  }

  void SetRate(float hz) { Change([=, this] { rate_ = hz > 0 ? hz : 60; }); }
  void SetSurfaceRate(float hz) { Change([=, this] { surfaces_ = hz; }); }

  void ScreenFull() {
    std::lock_guard<std::mutex> g(lock_);
    full_ = true;
  }

  void SetVisible(bool visible) {
    std::unique_lock<std::mutex> g(lock_);
    if (visible_ == visible) return;
    visible_ = visible;
    running_ = false;  // (the link has stopped, or iOS will stop it)
    asked_ = Now();
    changed_.notify_one();
    if (WaitingLocked()) WaitedForLocked(g);
  }

  void SetSource(void (*run)(float hz)) {
    std::unique_lock<std::mutex> g(lock_);
    source_ = run;
    running_ = false;
    changed_.notify_one();
    if (WaitingLocked()) WaitedForLocked(g);
  }

  // The screen ticks. False: nobody has waited for a while, it may stop.
  bool Ticked(const Tick& t) {
    std::unique_lock<std::mutex> g(lock_);
    if (!running_) return false;
    if (WaitingLocked()) {
      idle_ = 0;
      TickLocked(g, t);
      return true;
    }
    last_ = t;
    if (++idle_ < kIdle) return true;
    return running_ = false;
  }

 private:
  Clock() {
    pthread_attr_t attr;
    pthread_attr_init(&attr);
    pthread_attr_set_qos_class_np(&attr, QOS_CLASS_USER_INTERACTIVE, 0);
    pthread_t t;
    pthread_create(&t, &attr, [](void* c) -> void* { static_cast<Clock*>(c)->Run(); return nullptr; }, this);
    pthread_attr_destroy(&attr);
    pthread_detach(t);
  }

  bool WaitingLocked() const { return !waiting_.empty() || pacing_ > 0; }

  // Somebody waits: the screen or the timer has to tick. (Unlocks to tell the host.)
  void WaitedForLocked(std::unique_lock<std::mutex>& g) {
    if (asleep_) changed_.notify_one();
    RunLocked(g);
  }
  void RunLocked(std::unique_lock<std::mutex>& g) {
    if (source_ == nullptr || !visible_ || running_) return;
    running_ = true;
    idle_ = 0;
    auto run = source_;
    const float hz = HzLocked();
    g.unlock();
    run(hz);
  }

  float HzLocked() const { return surfaces_ > 0 ? std::min(surfaces_, rate_) : rate_; }

  template <class F>
  void Change(F f) {
    std::unique_lock<std::mutex> g(lock_);
    const float before = HzLocked();
    f();
    const float hz = HzLocked();
    if (hz == before) return;
    period_ = static_cast<int64_t>(kSecond / static_cast<double>(hz));
    const int64_t period = period_;
    auto run = running_ ? source_ : nullptr;
    auto listeners = listeners_;
    g.unlock();
    if (run) run(hz);
    for (auto& l : listeners) l(period);
  }

  // With the lock, which is not held while they are called.
  void TickLocked(std::unique_lock<std::mutex>& g, const Tick& t) {
    last_ = {std::max(t.time, last_.time + 1), t.period};
    const Tick now = last_;
    asked_ = now.time;  // (who paces may wait on)
    auto to = std::exchange(waiting_, {});
    if (pacing_ > 0) ticked_.notify_all();
    g.unlock();
    for (auto& f : to) f(now);
  }

  void Run() {
    pthread_setname_np("vsync");
    std::unique_lock<std::mutex> g(lock_);
    for (;;) {
      if (!WaitingLocked()) {
        asleep_ = true;
        changed_.wait(g);
        asleep_ = false;
        continue;
      }
      const int64_t due = running_ ? asked_ + kSilence : (asked_ / period_ + 1) * period_;
      const int64_t left = due - Now();
      if (left > 0) {
        changed_.wait_for(g, std::chrono::nanoseconds(left));
        continue;
      }
      TickLocked(g, {due, period_});
      g.lock();
    }
  }

  std::mutex lock_;
  std::condition_variable changed_, ticked_;
  std::vector<std::function<void(const Tick&)>> waiting_;
  std::vector<std::function<void(int64_t)>> listeners_;
  int pacing_ = 0;      // threads in Pace()
  bool full_ = false;   // (ScreenFull)
  int64_t drained_ = 0;
  int64_t asked_ = 0;   // since when somebody waits
  Tick last_ = {0, kSecond / 60};
  int64_t period_ = kSecond / 60;
  float rate_ = 60, surfaces_ = 0;
  bool visible_ = true;
  bool asleep_ = false;  // the timer, until somebody waits
  void (*source_)(float) = nullptr;
  bool running_ = false;  // the screen ticks, or is about to
  int idle_ = 0;
};

}  // namespace

void AtNext(std::function<void(const Tick&)> f) { Clock::Get().AtNext(std::move(f)); }
int64_t Period() { return Clock::Get().Period(); }
void OnRate(std::function<void(int64_t)> f) { Clock::Get().OnRate(std::move(f)); }
void SetRate(float hz) { Clock::Get().SetRate(hz); }
void SetSurfaceRate(float hz) { Clock::Get().SetSurfaceRate(hz); }
void ScreenFull() { Clock::Get().ScreenFull(); }
void SetVisible(bool visible) { Clock::Get().SetVisible(visible); }

}  // namespace andropkg_vsync

EXPORT int64_t andropkg_vsync_pace(int64_t last, int interval) {
  return andropkg_vsync::Clock::Get().Pace(last, interval);
}

// The host's (main.mm): `run` has the screen tick at up to `hz`, or at another rate from now on
// (any thread; it returns at once). Each tick is andropkg_vsync_tick(when, until the next), until that says no.
EXPORT void andropkg_set_vsync_source(void (*run)(float hz)) { andropkg_vsync::Clock::Get().SetSource(run); }
EXPORT bool andropkg_vsync_tick(int64_t time, int64_t period) {
  return andropkg_vsync::Clock::Get().Ticked({time, period});
}
