// andropkg: android.hardware.SystemSensorManager natives without sensorservice.
//
// The host (iOS: CoreMotion) declares which sensor types it can feed and is told when apps
// start or stop listening; it pushes samples with andropkg_sensor_push() from any thread.
// Each SensorEventQueue gets them on its own Looper, like the real Receiver does.
// Without a host, the device has an accelerometer that only test scripts move (with
// ANDROPKG_TEST_SENSORS every sensor a phone has). The NDK's side is ndk_sensor.cc.
#include <android_runtime/AndroidRuntime.h>
#include <jni.h>
#include <log/log.h>
#include <nativehelper/JNIHelp.h>
#include <utils/Looper.h>
#include <utils/SystemClock.h>

#include <algorithm>
#include <deque>
#include <map>
#include <mutex>
#include <vector>

#include "android_os_MessageQueue.h"
#include "sensors.h"

extern "C" {
typedef void (*andropkg_sensor_toggle_fn)(int type, int enabled, int period_us);
// Sensor types the host can feed (Android Sensor.TYPE_* values), and its callback: a sensor goes
// on, off, or (on again) gets another rate.
void andropkg_sensors_set_host(const int* types, int count, andropkg_sensor_toggle_fn toggle);
// One sample for everyone listening to `type` (values in Android units and axes).
void andropkg_sensor_push(int type, const float* values, int count);
void andropkg_sensor_push_accuracy(int type, const float* values, int count, int accuracy);
}

namespace andropkg_sensors {

// Ranges/resolutions of a typical phone.
static const Sensor kKnown[] = {
    {kAccelerometer, "Accelerometer", "android.sensor.accelerometer", 78.4532f, 0.0023942f, 0.17f, 10000,
     kContinuous, false, 3},
    {kGyroscope, "Gyroscope", "android.sensor.gyroscope", 34.906586f, 0.0010652f, 0.5f, 10000, kContinuous, false, 3},
    {kMagneticField, "Magnetic field", "android.sensor.magnetic_field", 4912.0f, 0.15f, 0.6f, 20000, kContinuous,
     false, 3},
    {kGravity, "Gravity", "android.sensor.gravity", 19.6133f, 0.0023942f, 0.6f, 10000, kContinuous, false, 3},
    {kLinearAcceleration, "Linear acceleration", "android.sensor.linear_acceleration", 78.4532f, 0.0023942f, 0.6f,
     10000, kContinuous, false, 3},
    {kRotationVector, "Rotation vector", "android.sensor.rotation_vector", 1.0f, 5.9604645e-8f, 0.6f, 10000,
     kContinuous, false, 5},
    {kGameRotationVector, "Game rotation vector", "android.sensor.game_rotation_vector", 1.0f, 5.9604645e-8f, 0.6f,
     10000, kContinuous, false, 4},
    {kGeomagneticRotationVector, "Geomagnetic rotation vector", "android.sensor.geomagnetic_rotation_vector", 1.0f,
     5.9604645e-8f, 0.6f, 10000, kContinuous, false, 5},
    {kOrientation, "Orientation", "android.sensor.orientation", 360.0f, 0.00390625f, 0.6f, 10000, kContinuous, false,
     3},
    {kGyroscopeUncalibrated, "Gyroscope (uncalibrated)", "android.sensor.gyroscope_uncalibrated", 34.906586f,
     0.0010652f, 0.5f, 10000, kContinuous, false, 6},
    {kMagneticFieldUncalibrated, "Magnetic field (uncalibrated)", "android.sensor.magnetic_field_uncalibrated",
     4912.0f, 0.15f, 0.6f, 20000, kContinuous, false, 6},
    {kPressure, "Barometer", "android.sensor.pressure", 1100.0f, 0.01f, 0.01f, 1000000, kContinuous, false, 1},
    {kProximity, "Proximity", "android.sensor.proximity", 5.0f, 5.0f, 0.1f, 0, kOnChange, true, 1},
    {kStepCounter, "Step counter", "android.sensor.step_counter", 4294967295.0f, 1.0f, 0.01f, 0, kOnChange, false, 1},
    {kStepDetector, "Step detector", "android.sensor.step_detector", 1.0f, 1.0f, 0.01f, 0, kSpecial, false, 1},
};

static const Sensor* Known(int type) {
  for (const Sensor& s : kKnown) if (s.type == type) return &s;
  return nullptr;
}

// Everything under one lock: samples come from the host's threads, listeners from the app's.
struct Registry {
  std::mutex lock;
  std::vector<int> types{kAccelerometer};  // index + 1 == handle
  andropkg_sensor_toggle_fn toggle = nullptr;
  std::vector<Listener*> listeners;
  std::map<int, int> periods;  // handle -> the rate it runs at now (absent: off)
  std::map<int, Event> last;   // handle -> latest sample of an on-change sensor that is on

  const Sensor* At(int handle) {
    return handle >= 1 && handle <= static_cast<int>(types.size()) ? Known(types[handle - 1]) : nullptr;
  }

  // A sensor runs as fast as its most demanding listener asks.
  void Update(int handle) {
    int period = -1;
    for (Listener* l : listeners) {
      auto r = l->rates_.find(handle);
      if (r != l->rates_.end() && (period < 0 || r->second < period)) period = r->second;
    }
    auto now = periods.find(handle);
    if (period < 0) {
      if (now == periods.end()) return;
      periods.erase(now);
      last.erase(handle);
    } else {
      if (now != periods.end() && now->second == period) return;
      periods[handle] = period;
    }
    if (toggle != nullptr) toggle(At(handle)->type, period >= 0, std::max(period, 0));
  }

  static std::map<int, int>& Rates(Listener* l) { return l->rates_; }
};

static Registry& R() {
  static Registry* r = new Registry();
  static std::once_flag once;
  std::call_once(once, [] {
    if (getenv("ANDROPKG_TEST_SENSORS") == nullptr) return;
    r->types.clear();  // tests: a phone with every sensor, fed by the script
    for (const Sensor& s : kKnown) r->types.push_back(s.type);
    r->toggle = [](int type, int on, int period) {
      ALOGI("test: sensor %d %s %d", type, on ? "on" : "off", period);
    };
  });
  return *r;
}

const Sensor* AtHandle(int handle) {
  Registry& r = R();
  std::lock_guard<std::mutex> l(r.lock);
  return r.At(handle);
}

std::vector<int> Handles() {
  Registry& r = R();
  std::lock_guard<std::mutex> l(r.lock);
  std::vector<int> all;
  for (size_t i = 1; i <= r.types.size(); i++) all.push_back(static_cast<int>(i));
  return all;
}

void Add(Listener* l) {
  Registry& r = R();
  std::lock_guard<std::mutex> g(r.lock);
  r.listeners.push_back(l);
}

void Remove(Listener* l) {
  Registry& r = R();
  std::lock_guard<std::mutex> g(r.lock);
  r.listeners.erase(std::remove(r.listeners.begin(), r.listeners.end(), l), r.listeners.end());
  std::map<int, int> had;
  had.swap(Registry::Rates(l));
  for (const auto& [handle, rate] : had) r.Update(handle);
}

bool Enable(Listener* l, int handle, int period_us) {
  Registry& r = R();
  std::lock_guard<std::mutex> g(r.lock);
  if (r.At(handle) == nullptr) return false;
  bool first = Registry::Rates(l).count(handle) == 0;
  Registry::Rates(l)[handle] = std::max(period_us, 0);
  r.Update(handle);
  auto known = r.last.find(handle);  // a new listener learns what an on-change sensor says now
  if (first && known != r.last.end()) l->Post(known->second);
  return true;
}

void Disable(Listener* l, int handle) {
  Registry& r = R();
  std::lock_guard<std::mutex> g(r.lock);
  if (Registry::Rates(l).erase(handle) > 0) r.Update(handle);
}

void Flush(Listener* l) {
  Registry& r = R();
  std::lock_guard<std::mutex> g(r.lock);
  for (const auto& [handle, rate] : Registry::Rates(l)) {
    Event e{};
    e.handle = -handle;
    l->Post(e);
  }
}

}  // namespace andropkg_sensors

namespace {

using andropkg_sensors::Event;
using andropkg_sensors::Sensor;

jmethodID gWeakRefGet;
jmethodID gDispatchSensorEvent;
jmethodID gDispatchFlushComplete;

class EventQueue : public android::MessageHandler, public andropkg_sensors::Listener {
 public:
  EventQueue(JNIEnv* env, jobject weak, android::sp<android::MessageQueue> mq)
      : weak_(env->NewGlobalRef(weak)), queue_(std::move(mq)) {
    scratch_ = static_cast<jfloatArray>(env->NewGlobalRef(env->NewFloatArray(16)));
  }

  void Post(const Event& e) override {
    {
      std::lock_guard<std::mutex> l(pending_lock_);
      if (pending_.size() > 64) pending_.pop_front();  // a stalled Looper keeps the latest
      pending_.push_back(e);
    }
    queue_->getLooper()->sendMessage(this, android::Message(0));
  }

  void Destroy(JNIEnv* env) {
    queue_->getLooper()->removeMessages(this);
    env->DeleteGlobalRef(weak_);
    env->DeleteGlobalRef(scratch_);
    weak_ = nullptr;
  }

  void handleMessage(const android::Message&) override {
    std::deque<Event> batch;
    {
      std::lock_guard<std::mutex> l(pending_lock_);
      batch.swap(pending_);
    }
    if (batch.empty() || weak_ == nullptr) return;
    JNIEnv* env = android::AndroidRuntime::getJNIEnv();
    // weak_ is a java.lang.ref.WeakReference to the BaseEventQueue.
    jobject receiver = env->CallObjectMethod(weak_, gWeakRefGet);
    if (receiver == nullptr) return;
    for (const Event& e : batch) {
      if (e.handle < 0) {
        env->CallVoidMethod(receiver, gDispatchFlushComplete, -e.handle);
      } else {
        env->SetFloatArrayRegion(scratch_, 0, 16, e.values);
        env->CallVoidMethod(receiver, gDispatchSensorEvent, e.handle, scratch_, e.accuracy, e.timestamp);
      }
      if (env->ExceptionCheck()) {
        ALOGE("andropkg: exception dispatching a sensor event");
        env->ExceptionDescribe();
        env->ExceptionClear();
      }
    }
    env->DeleteLocalRef(receiver);
  }

 private:
  jobject weak_;
  jfloatArray scratch_;
  android::sp<android::MessageQueue> queue_;
  std::mutex pending_lock_;
  std::deque<Event> pending_;
};

// ---- SystemSensorManager -------------------------------------------------------------------

void ssm_classInit(JNIEnv*, jclass) {}
jlong ssm_create(JNIEnv*, jclass, jstring) { return 1; }

jboolean ssm_getSensorAtIndex(JNIEnv* env, jclass, jlong, jobject sensor, jint index) {
  const Sensor* d = andropkg_sensors::AtHandle(index + 1);
  if (d == nullptr) return JNI_FALSE;
  jclass c = env->GetObjectClass(sensor);
  auto setStr = [&](const char* f, const char* v) {
    jstring s = env->NewStringUTF(v);
    env->SetObjectField(sensor, env->GetFieldID(c, f, "Ljava/lang/String;"), s);
    env->DeleteLocalRef(s);
  };
  setStr("mName", d->name);
  setStr("mVendor", "andropkg");
  env->SetIntField(sensor, env->GetFieldID(c, "mVersion", "I"), 1);
  env->SetIntField(sensor, env->GetFieldID(c, "mHandle", "I"), index + 1);
  env->SetFloatField(sensor, env->GetFieldID(c, "mMaxRange", "F"), d->range);
  env->SetFloatField(sensor, env->GetFieldID(c, "mResolution", "F"), d->resolution);
  env->SetFloatField(sensor, env->GetFieldID(c, "mPower", "F"), d->power);
  env->SetIntField(sensor, env->GetFieldID(c, "mMinDelay", "I"), d->min_delay_us);
  env->SetIntField(sensor, env->GetFieldID(c, "mMaxDelay", "I"),
                   d->reporting == andropkg_sensors::kContinuous ? 1000000 : 0);
  // Sensor.mFlags: bit 0 wakes the device, bits 1-3 the reporting mode
  env->SetIntField(sensor, env->GetFieldID(c, "mFlags", "I"), (d->wake_up ? 1 : 0) | d->reporting << 1);
  // setType() also fills mStringType ("android.sensor.accelerometer", ...).
  env->CallBooleanMethod(sensor, env->GetMethodID(c, "setType", "(I)Z"), d->type);
  env->DeleteLocalRef(c);
  return JNI_TRUE;
}

void ssm_getDynamicSensors(JNIEnv*, jclass, jlong, jobject) {}
void ssm_getRuntimeSensors(JNIEnv*, jclass, jlong, jint, jobject) {}
jboolean ssm_isDataInjectionEnabled(JNIEnv*, jclass, jlong) { return JNI_FALSE; }
jint ssm_createDirectChannel(JNIEnv*, jclass, jlong, jint, jlong, jint, jint, jobject) { return -1; }
void ssm_destroyDirectChannel(JNIEnv*, jclass, jlong, jint) {}
jint ssm_configDirectChannel(JNIEnv*, jclass, jlong, jint, jint, jint) { return -1; }
jint ssm_setOperationParameter(JNIEnv*, jclass, jlong, jint, jint, jfloatArray, jintArray) { return -1; }

// ---- SystemSensorManager.BaseEventQueue ----------------------------------------------------

jlong q_init(JNIEnv* env, jclass, jlong, jobject weak, jobject msgQ, jstring, jint, jstring, jstring) {
  android::sp<android::MessageQueue> mq = android::android_os_MessageQueue_getMessageQueue(env, msgQ);
  if (mq == nullptr) {
    jniThrowRuntimeException(env, "MessageQueue is not initialized.");
    return 0;
  }
  auto* q = new EventQueue(env, weak, mq);
  q->incStrong(nullptr);
  andropkg_sensors::Add(q);
  return reinterpret_cast<jlong>(q);
}

jint q_enable(JNIEnv*, jclass, jlong ptr, jint handle, jint rate_us, jint) {
  return andropkg_sensors::Enable(reinterpret_cast<EventQueue*>(ptr), handle, rate_us) ? 0 : -22;  // BAD_VALUE
}

jint q_disable(JNIEnv*, jclass, jlong ptr, jint handle) {
  andropkg_sensors::Disable(reinterpret_cast<EventQueue*>(ptr), handle);
  return 0;
}

void q_destroy(JNIEnv* env, jclass, jlong ptr) {
  auto* q = reinterpret_cast<EventQueue*>(ptr);
  andropkg_sensors::Remove(q);
  q->Destroy(env);
  q->decStrong(nullptr);
}

jint q_flush(JNIEnv*, jclass, jlong ptr) {
  andropkg_sensors::Flush(reinterpret_cast<EventQueue*>(ptr));
  return 0;
}

jint q_inject(JNIEnv*, jclass, jlong, jint, jfloatArray, jint, jlong) { return -38; /* INVALID_OPERATION */ }

#define M(name, sig, fn) {name, sig, reinterpret_cast<void*>(fn)}
const JNINativeMethod kManager[] = {
    M("nativeClassInit", "()V", ssm_classInit),
    M("nativeCreate", "(Ljava/lang/String;)J", ssm_create),
    M("nativeGetSensorAtIndex", "(JLandroid/hardware/Sensor;I)Z", ssm_getSensorAtIndex),
    M("nativeGetDynamicSensors", "(JLjava/util/List;)V", ssm_getDynamicSensors),
    M("nativeGetRuntimeSensors", "(JILjava/util/List;)V", ssm_getRuntimeSensors),
    M("nativeIsDataInjectionEnabled", "(J)Z", ssm_isDataInjectionEnabled),
    M("nativeCreateDirectChannel", "(JIJIILandroid/hardware/HardwareBuffer;)I", ssm_createDirectChannel),
    M("nativeDestroyDirectChannel", "(JI)V", ssm_destroyDirectChannel),
    M("nativeConfigDirectChannel", "(JIII)I", ssm_configDirectChannel),
    M("nativeSetOperationParameter", "(JII[F[I)I", ssm_setOperationParameter),
};
const JNINativeMethod kQueue[] = {
    M("nativeInitBaseEventQueue",
      "(JLjava/lang/ref/WeakReference;Landroid/os/MessageQueue;Ljava/lang/String;ILjava/lang/String;"
      "Ljava/lang/String;)J",
      q_init),
    M("nativeEnableSensor", "(JIII)I", q_enable),
    M("nativeDisableSensor", "(JI)I", q_disable),
    M("nativeDestroySensorEventQueue", "(J)V", q_destroy),
    M("nativeFlushSensor", "(J)I", q_flush),
    M("nativeInjectSensorData", "(JI[FIJ)I", q_inject),
};
#undef M

}  // namespace

#define EXPORT extern "C" __attribute__((visibility("default")))

EXPORT void andropkg_sensors_set_host(const int* types, int count, andropkg_sensor_toggle_fn toggle) {
  auto& r = andropkg_sensors::R();
  std::lock_guard<std::mutex> l(r.lock);
  r.types.clear();
  for (const Sensor& s : andropkg_sensors::kKnown) {  // (in this file's order, like the real list)
    if (std::find(types, types + count, s.type) != types + count) r.types.push_back(s.type);
  }
  r.toggle = toggle;
}

EXPORT void andropkg_sensor_push_accuracy(int type, const float* values, int count, int accuracy) {
  Event e{};
  e.accuracy = accuracy;
  e.timestamp = android::elapsedRealtimeNano();
  std::copy(values, values + std::min(count, 16), e.values);
  auto& r = andropkg_sensors::R();
  std::lock_guard<std::mutex> l(r.lock);
  auto it = std::find(r.types.begin(), r.types.end(), type);
  if (it == r.types.end()) return;
  e.handle = static_cast<int>(it - r.types.begin()) + 1;
  if (r.periods.count(e.handle) == 0) return;  // nobody listens (any more)
  e.sensor = r.At(e.handle);
  if (e.sensor->reporting == andropkg_sensors::kOnChange) r.last[e.handle] = e;
  for (auto* listener : r.listeners) {
    if (andropkg_sensors::Registry::Rates(listener).count(e.handle)) listener->Post(e);
  }
}

EXPORT void andropkg_sensor_push(int type, const float* values, int count) {
  andropkg_sensor_push_accuracy(type, values, count, 3 /* SENSOR_STATUS_ACCURACY_HIGH */);
}

namespace android {
int register_andropkg_sensors(JNIEnv* env) {
  jclass m = env->FindClass("android/hardware/SystemSensorManager");
  jclass q = env->FindClass("android/hardware/SystemSensorManager$BaseEventQueue");
  if (m == nullptr || q == nullptr) return -1;
  if (env->RegisterNatives(m, kManager, sizeof kManager / sizeof kManager[0]) < 0) return -1;
  if (env->RegisterNatives(q, kQueue, sizeof kQueue / sizeof kQueue[0]) < 0) return -1;
  jclass wr = env->FindClass("java/lang/ref/Reference");
  gWeakRefGet = env->GetMethodID(wr, "get", "()Ljava/lang/Object;");
  gDispatchSensorEvent = env->GetMethodID(q, "dispatchSensorEvent", "(I[FIJ)V");
  gDispatchFlushComplete = env->GetMethodID(q, "dispatchFlushCompleteEvent", "(I)V");
  return gDispatchSensorEvent != nullptr && gDispatchFlushComplete != nullptr ? 0 : -1;
}
}  // namespace android
