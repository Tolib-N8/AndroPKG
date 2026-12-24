// andropkg: the device's sensors, shared by the framework's SensorManager (sensor_jni.cc) and
// the NDK's ASensorManager (ndk_sensor.cc).
#pragma once

#include <cstdint>
#include <map>
#include <vector>

namespace andropkg_sensors {

// Android Sensor.TYPE_* / ASENSOR_TYPE_*
enum {
  kAccelerometer = 1, kMagneticField = 2, kOrientation = 3, kGyroscope = 4, kPressure = 6, kProximity = 8,
  kGravity = 9, kLinearAcceleration = 10, kRotationVector = 11, kMagneticFieldUncalibrated = 14,
  kGameRotationVector = 15, kGyroscopeUncalibrated = 16, kStepDetector = 18, kStepCounter = 19,
  kGeomagneticRotationVector = 20,
};

enum Reporting { kContinuous = 0, kOnChange = 1, kOneShot = 2, kSpecial = 3 };

struct Sensor {
  int type;
  const char* name;
  const char* string_type;
  float range, resolution, power;
  int min_delay_us;  // 0: on change
  Reporting reporting;
  bool wake_up;
  int values;  // how many a sample has
};

struct Event {
  int handle;  // > 0; negative: the end of a flush of sensor -handle
  const Sensor* sensor;
  int accuracy;  // SENSOR_STATUS_*
  int64_t timestamp;  // elapsedRealtimeNano
  float values[16];
};

// Someone who gets samples: a Java SensorEventQueue, an ASensorEventQueue.
class Listener {
 public:
  virtual ~Listener() = default;
  virtual void Post(const Event& e) = 0;  // from any thread, under the sensors' lock

 private:
  friend struct Registry;
  std::map<int, int> rates_;  // sensor handle -> period, microseconds
};

// The sensors this device has: handles are 1..n. nullptr: no such sensor.
const Sensor* AtHandle(int handle);
std::vector<int> Handles();

void Add(Listener* l);
void Remove(Listener* l);  // turns its sensors off too
bool Enable(Listener* l, int handle, int period_us);  // also a new rate for one it listens to
void Disable(Listener* l, int handle);
void Flush(Listener* l);

}  // namespace andropkg_sensors
