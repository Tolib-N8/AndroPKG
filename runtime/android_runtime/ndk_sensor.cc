// andropkg: the NDK's sensors (libandroid ASensorManager, ASensorEventQueue, ASensor) on the same
// sensors SensorManager has (sensor_jni.cc). Game engines read them this way.
//
// A queue's samples wait in it until the app reads them; a pipe tells the app's Looper that
// there are some, as the real queue's socket does.
#include "bionic_availability.h"
#include <android/looper.h>
#include <android/sensor.h>
#include <errno.h>
#include <fcntl.h>
#include <log/log.h>
#include <string.h>
#include <unistd.h>
#include <utils/Looper.h>

#include <deque>
#include <map>
#include <mutex>
#include <vector>

#include "sensors.h"

#define EXPORT extern "C" __attribute__((visibility("default")))

struct ASensor {
  int handle;
  const andropkg_sensors::Sensor* is;
};
struct ASensorManager {
  std::mutex lock;
  std::vector<ASensorRef> list;  // what ASensorManager_getSensorList points an app at
};

namespace {

// An ASensorRef stays valid for good.
const ASensor* Ref(int handle) {
  static std::mutex lock;
  static std::map<int, ASensor*> all;
  const andropkg_sensors::Sensor* s = andropkg_sensors::AtHandle(handle);
  if (s == nullptr) return nullptr;
  std::lock_guard<std::mutex> l(lock);
  ASensor*& r = all[handle];
  if (r == nullptr) r = new ASensor{handle, s};
  return r;
}

ASensorManager* Manager() {
  static ASensorManager* m = [] {
    auto* m = new ASensorManager();
    for (int handle : andropkg_sensors::Handles()) m->list.push_back(Ref(handle));
    return m;
  }();
  return m;
}

}  // namespace

struct ASensorEventQueue : public andropkg_sensors::Listener {
  ASensorEventQueue(android::sp<android::Looper> l) : looper(std::move(l)) {
    if (pipe(fds) != 0) fds[0] = fds[1] = -1;
    for (int fd : fds) {
      if (fd < 0) continue;
      fcntl(fd, F_SETFL, O_NONBLOCK);
      fcntl(fd, F_SETFD, FD_CLOEXEC);
    }
  }
  ~ASensorEventQueue() override {
    for (int fd : fds) if (fd >= 0) close(fd);
  }

  void Post(const andropkg_sensors::Event& e) override {
    if (e.handle < 0) return;
    ASensorEvent a{};
    a.version = sizeof a;
    a.sensor = e.handle;
    a.type = e.sensor->type;
    a.timestamp = e.timestamp;
    memcpy(a.data, e.values, sizeof e.values);
    if (a.type == ASENSOR_TYPE_STEP_COUNTER) {
      a.u64.step_counter = static_cast<uint64_t>(e.values[0]);
    } else if (e.sensor->values == 3) {
      a.vector.status = static_cast<int8_t>(e.accuracy);  // (the vector types carry their accuracy)
    }
    std::lock_guard<std::mutex> l(lock);
    if (waiting.size() >= 256) waiting.pop_front();  // nobody reads: the latest are kept
    waiting.push_back(a);
    if (waiting.size() == 1 && fds[1] >= 0) (void)!write(fds[1], "s", 1);
  }

  ssize_t Read(ASensorEvent* out, size_t count) {
    std::lock_guard<std::mutex> l(lock);
    size_t n = 0;
    for (; n < count && !waiting.empty(); n++) {
      out[n] = waiting.front();
      waiting.pop_front();
    }
    if (n > 0 && waiting.empty() && fds[0] >= 0) {
      char c[16];
      while (read(fds[0], c, sizeof c) > 0) {}
    }
    return static_cast<ssize_t>(n);
  }

  int fds[2];
  android::sp<android::Looper> looper;
  std::mutex lock;
  std::deque<ASensorEvent> waiting;
};

// ---- ASensorManager ------------------------------------------------------------------------------

EXPORT ASensorManager* ASensorManager_getInstance() { return Manager(); }
EXPORT ASensorManager* ASensorManager_getInstanceForPackage(const char*) { return Manager(); }

EXPORT int ASensorManager_getSensorList(ASensorManager* m, ASensorList* list) {
  if (m == nullptr) return -EINVAL;
  if (list != nullptr) *list = m->list.data();
  return static_cast<int>(m->list.size());
}
EXPORT ssize_t ASensorManager_getDynamicSensorList(ASensorManager* m, ASensorList* list) {
  if (m == nullptr) return -EINVAL;
  if (list != nullptr) *list = nullptr;
  return 0;
}
EXPORT const ASensor* ASensorManager_getDefaultSensorEx(ASensorManager* m, int type, bool wake_up) {
  if (m == nullptr) return nullptr;
  for (ASensorRef s : m->list) if (s->is->type == type && s->is->wake_up == wake_up) return s;
  return nullptr;
}
EXPORT const ASensor* ASensorManager_getDefaultSensor(ASensorManager* m, int type) {
  // (the types whose usual sensor wakes the device: proximity here)
  return ASensorManager_getDefaultSensorEx(m, type, type == ASENSOR_TYPE_PROXIMITY);
}

EXPORT ASensorEventQueue* ASensorManager_createEventQueue(ASensorManager* m, ALooper* looper, int ident,
                                                          ALooper_callbackFunc callback, void* data) {
  if (m == nullptr || looper == nullptr) return nullptr;
  auto* l = reinterpret_cast<android::Looper*>(looper);
  auto* q = new ASensorEventQueue(android::sp<android::Looper>(l));
  if (q->fds[0] < 0 || l->addFd(q->fds[0], ident, ALOOPER_EVENT_INPUT, callback, data) != 1) {
    delete q;
    return nullptr;
  }
  andropkg_sensors::Add(q);
  return q;
}
EXPORT int ASensorManager_destroyEventQueue(ASensorManager* m, ASensorEventQueue* q) {
  if (m == nullptr || q == nullptr) return -EINVAL;
  andropkg_sensors::Remove(q);
  q->looper->removeFd(q->fds[0]);
  delete q;
  return 0;
}

// Direct channels (samples written into shared memory): no sensor here offers one.
EXPORT int ASensorManager_createSharedMemoryDirectChannel(ASensorManager*, int, size_t) { return -EINVAL; }
EXPORT int ASensorManager_createHardwareBufferDirectChannel(ASensorManager*, const AHardwareBuffer*, size_t) {
  return -EINVAL;
}
EXPORT void ASensorManager_destroyDirectChannel(ASensorManager*, int) {}
EXPORT int ASensorManager_configureDirectReport(ASensorManager*, const ASensor*, int, int) { return -EINVAL; }

// ---- ASensorEventQueue -----------------------------------------------------------------------------

EXPORT int ASensorEventQueue_registerSensor(ASensorEventQueue* q, const ASensor* s, int32_t period_us, int64_t) {
  if (q == nullptr || s == nullptr || period_us < 0) return -EINVAL;
  return andropkg_sensors::Enable(q, s->handle, period_us) ? 0 : -EINVAL;
}
EXPORT int ASensorEventQueue_enableSensor(ASensorEventQueue* q, const ASensor* s) {
  return ASensorEventQueue_registerSensor(q, s, 200000 /* SENSOR_DELAY_NORMAL */, 0);
}
EXPORT int ASensorEventQueue_disableSensor(ASensorEventQueue* q, const ASensor* s) {
  if (q == nullptr || s == nullptr) return -EINVAL;
  andropkg_sensors::Disable(q, s->handle);
  return 0;
}
EXPORT int ASensorEventQueue_setEventRate(ASensorEventQueue* q, const ASensor* s, int32_t period_us) {
  return ASensorEventQueue_registerSensor(q, s, period_us, 0);
}
EXPORT int ASensorEventQueue_hasEvents(ASensorEventQueue* q) {
  if (q == nullptr) return -EINVAL;
  std::lock_guard<std::mutex> l(q->lock);
  return q->waiting.empty() ? 0 : 1;
}
EXPORT ssize_t ASensorEventQueue_getEvents(ASensorEventQueue* q, ASensorEvent* events, size_t count) {
  if (q == nullptr || events == nullptr) return -EINVAL;
  return q->Read(events, count);
}
EXPORT int ASensorEventQueue_requestAdditionalInfoEvents(ASensorEventQueue*, bool) { return 0; }

// ---- ASensor ---------------------------------------------------------------------------------------

EXPORT const char* ASensor_getName(const ASensor* s) { return s ? s->is->name : nullptr; }
EXPORT const char* ASensor_getVendor(const ASensor* s) { return s ? "andropkg" : nullptr; }
EXPORT const char* ASensor_getStringType(const ASensor* s) { return s ? s->is->string_type : nullptr; }
EXPORT int ASensor_getType(const ASensor* s) { return s ? s->is->type : ASENSOR_TYPE_INVALID; }
EXPORT float ASensor_getResolution(const ASensor* s) { return s ? s->is->resolution : ASENSOR_RESOLUTION_INVALID; }
EXPORT int ASensor_getMinDelay(const ASensor* s) { return s ? s->is->min_delay_us : ASENSOR_DELAY_INVALID; }
EXPORT int ASensor_getFifoMaxEventCount(const ASensor* s) { return s ? 0 : ASENSOR_FIFO_COUNT_INVALID; }
EXPORT int ASensor_getFifoReservedEventCount(const ASensor* s) { return s ? 0 : ASENSOR_FIFO_COUNT_INVALID; }
EXPORT int ASensor_getReportingMode(const ASensor* s) { return s ? s->is->reporting : AREPORTING_MODE_INVALID; }
EXPORT bool ASensor_isWakeUpSensor(const ASensor* s) { return s && s->is->wake_up; }
EXPORT bool ASensor_isDirectChannelTypeSupported(const ASensor*, int) { return false; }
EXPORT int ASensor_getHighestDirectReportRateLevel(const ASensor*) { return ASENSOR_DIRECT_RATE_STOP; }
EXPORT int ASensor_getHandle(const ASensor* s) { return s ? s->handle : ASENSOR_INVALID; }
