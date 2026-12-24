// CoreMotion -> Android's sensors (runtime/android_runtime/sensor_jni.cc), each running only while
// an app listens and as fast as it asks.
//
// Both systems have the same device axes (x right, y up, z out of the screen). iOS reports
// acceleration in g along gravity, Android in m/s^2 against it. What Android calls gravity,
// rotation vector and so on is CMDeviceMotion here: accelerometer, gyroscope and compass put
// together. The compass itself is taken from there too: the magnetometer's raw field is mostly the
// phone's own.
#import "Sensors.h"

#import <CoreMotion/CoreMotion.h>
#import <UIKit/UIKit.h>

#include <dlfcn.h>
#include <math.h>
#include <sys/sysctl.h>

#include <algorithm>
#include <atomic>
#include <map>
#include <vector>

namespace {

// Android's Sensor.TYPE_*
enum {
  kAccelerometer = 1, kMagneticField = 2, kOrientation = 3, kGyroscope = 4, kPressure = 6, kProximity = 8,
  kGravity = 9, kLinearAcceleration = 10, kRotationVector = 11, kMagneticFieldRaw = 14, kGameRotationVector = 15,
  kGyroscopeRaw = 16, kStepDetector = 18, kStepCounter = 19, kGeomagneticRotationVector = 20,
};
constexpr uint32_t Bit(int type) { return 1u << type; }
constexpr uint32_t kNeedNorth = Bit(kMagneticField) | Bit(kOrientation) | Bit(kRotationVector) |
                                Bit(kMagneticFieldRaw) | Bit(kGeomagneticRotationVector);
constexpr uint32_t kFused = kNeedNorth | Bit(kGyroscope) | Bit(kGravity) | Bit(kLinearAcceleration) |
                            Bit(kGameRotationVector) | Bit(kGyroscopeRaw);
constexpr double kG = 9.80665;

void (*g_push)(int type, const float* values, int count, int accuracy);
CMMotionManager* g_motion;
NSOperationQueue* g_queue;  // one sample after another
CMAltimeter* g_altimeter;
CMPedometer* g_pedometer;
id g_near;          // the proximity observer
bool g_near_locked;  // an Android wake lock turns the screen off at the ear (iOS does that itself)

std::map<int, int> g_periods;     // what apps listen to: type -> microseconds (main thread)
std::atomic<uint32_t> g_wanted;   // the same types, for the samples' thread
bool g_fusing, g_north;           // (main thread)

// On g_queue only: the last calibrated samples and the difference the raw ones have to them.
struct Bias {
  bool known = false, some = false;
  double calibrated[3], bias[3];
  void Calibrated(double x, double y, double z) { calibrated[0] = x, calibrated[1] = y, calibrated[2] = z, known = true; }
  void Push(int type, double x, double y, double z) {
    double raw[3] = {x, y, z};
    for (int i = 0; known && i < 3; i++) {
      double now = raw[i] - calibrated[i];
      bias[i] = some ? bias[i] + (now - bias[i]) * 0.02 : now;  // (the two are not of the same moment)
    }
    some |= known;
    float v[6] = {float(x), float(y), float(z)};
    if (some) for (int i = 0; i < 3; i++) v[3 + i] = float(bias[i]);
    g_push(type, v, 6, 3);
  }
} g_gyro_bias, g_field_bias;

NSTimeInterval Interval(int period_us) { return MAX(period_us, 10000) / 1e6; }  // (100 Hz at most)

void Push3(int type, double x, double y, double z, int accuracy = 3) {
  float v[3] = {float(x), float(y), float(z)};
  g_push(type, v, 3, accuracy);
}

void Fused(CMDeviceMotion* d, bool north) {
  uint32_t wanted = g_wanted;
  if (wanted & Bit(kGravity)) Push3(kGravity, -d.gravity.x * kG, -d.gravity.y * kG, -d.gravity.z * kG);
  if (wanted & Bit(kLinearAcceleration))
    Push3(kLinearAcceleration, -d.userAcceleration.x * kG, -d.userAcceleration.y * kG, -d.userAcceleration.z * kG);
  CMRotationRate r = d.rotationRate;
  g_gyro_bias.Calibrated(r.x, r.y, r.z);
  if (wanted & Bit(kGyroscope)) Push3(kGyroscope, r.x, r.y, r.z);

  CMQuaternion q = d.attitude.quaternion;  // turns the device's axes into the world's (z up)
  if (wanted & Bit(kGameRotationVector)) {
    float s = q.w < 0 ? -1 : 1, v[4] = {float(q.x) * s, float(q.y) * s, float(q.z) * s, float(q.w) * s};
    g_push(kGameRotationVector, v, 4, 3);
  }
  if (!north) return;
  CMCalibratedMagneticField m = d.magneticField;
  if (m.accuracy == CMMagneticFieldCalibrationAccuracyUncalibrated) return;  // (north isn't known yet)
  int accuracy = m.accuracy == CMMagneticFieldCalibrationAccuracyHigh ? 3 : m.accuracy == CMMagneticFieldCalibrationAccuracyMedium ? 2 : 1;
  g_field_bias.Calibrated(m.field.x, m.field.y, m.field.z);
  if (wanted & Bit(kMagneticField)) Push3(kMagneticField, m.field.x, m.field.y, m.field.z, accuracy);

  // iOS's world has x to the north, Android's y (x to the east): a quarter turn about z.
  const double c = M_SQRT1_2;
  double w = c * (q.w - q.z), x = c * (q.x - q.y), y = c * (q.y + q.x), z = c * (q.z + q.w);
  if (w < 0) w = -w, x = -x, y = -y, z = -z;
  if (wanted & (Bit(kRotationVector) | Bit(kGeomagneticRotationVector))) {
    const float error[] = {0, 0.52f, 0.26f, 0.087f};  // how far north may be off, radians
    float v[5] = {float(x), float(y), float(z), float(w), error[accuracy]};
    if (wanted & Bit(kRotationVector)) g_push(kRotationVector, v, 5, accuracy);
    if (wanted & Bit(kGeomagneticRotationVector)) g_push(kGeomagneticRotationVector, v, 5, accuracy);
  }
  if (wanted & Bit(kOrientation)) {  // degrees from north, pitch, roll, as the old sensor had them
    double xEast = 1 - 2 * (y * y + z * z), xNorth = 2 * (x * y + w * z), xUp = 2 * (x * z - w * y),
           yUp = 2 * (y * z + w * x), zUp = 1 - 2 * (x * x + y * y), deg = 180 / M_PI;
    double azimuth = atan2(-xNorth, xEast) * deg;
    Push3(kOrientation, azimuth < 0 ? azimuth + 360 : azimuth, atan2(-yUp, zUp) * deg,
          asin(MAX(-1, MIN(1, xUp))) * deg, accuracy);
  }
}

// CMDeviceMotion for everything made from it, with a compass only if something needs north.
void UpdateFusion() {
  int period = -1;
  uint32_t types = 0;
  for (const auto& [type, us] : g_periods) {
    if (!(kFused & Bit(type))) continue;
    types |= Bit(type);
    if (period < 0 || us < period) period = us;
  }
  bool north = (types & kNeedNorth) && (CMMotionManager.availableAttitudeReferenceFrames & CMAttitudeReferenceFrameXMagneticNorthZVertical);
  if (g_fusing && (types == 0 || north != g_north)) {
    [g_motion stopDeviceMotionUpdates];
    g_fusing = false;
  }
  if (types == 0) return;
  g_motion.deviceMotionUpdateInterval = Interval(period);
  if (g_fusing) return;
  g_fusing = true;
  g_north = north;
  [g_motion startDeviceMotionUpdatesUsingReferenceFrame:north ? CMAttitudeReferenceFrameXMagneticNorthZVertical : CMAttitudeReferenceFrameXArbitraryZVertical
                                                toQueue:g_queue
                                            withHandler:^(CMDeviceMotion* d, NSError*) { if (d) Fused(d, north); }];
}

void Near() {
  float v = UIDevice.currentDevice.proximityState ? 0 : 5;  // centimetres: at the ear, or not
  g_push(kProximity, &v, 1, 3);
}

NSDate* BootTime() {
  timeval t{};
  size_t size = sizeof t;
  int name[] = {CTL_KERN, KERN_BOOTTIME};
  return sysctl(name, 2, &t, &size, nullptr, 0) == 0 && t.tv_sec ? [NSDate dateWithTimeIntervalSince1970:t.tv_sec] : NSDate.date;
}

// Steps since the phone was started, as Android counts them; iOS asks the user (Motion & Fitness).
void UpdateSteps() {
  bool want = g_periods.count(kStepCounter) || g_periods.count(kStepDetector);
  if (!want) {
    [g_pedometer stopPedometerUpdates];
    g_pedometer = nil;
    return;
  }
  if (g_pedometer) return;
  g_pedometer = [[CMPedometer alloc] init];
  __block long before = -1;
  [g_pedometer startPedometerUpdatesFromDate:BootTime() withHandler:^(CMPedometerData* d, NSError*) {
    if (!d) return;
    long steps = d.numberOfSteps.longValue;
    [g_queue addOperationWithBlock:^{
      float count = steps, one = 1;
      if (g_wanted & Bit(kStepCounter)) g_push(kStepCounter, &count, 1, 3);
      for (long i = before; before >= 0 && i < steps && (g_wanted & Bit(kStepDetector)); i++) g_push(kStepDetector, &one, 1, 3);
      before = steps;
    }];
  }];
}

void Toggled(int type, bool on, int period_us) {
  if (on) g_periods[type] = period_us;
  else g_periods.erase(type);
  g_wanted = on ? g_wanted | Bit(type) : g_wanted & ~Bit(type);
  NSTimeInterval interval = Interval(period_us);
  switch (type) {
    case kAccelerometer:
      if (!on) { [g_motion stopAccelerometerUpdates]; break; }
      g_motion.accelerometerUpdateInterval = interval;
      if (g_motion.accelerometerActive) break;
      [g_motion startAccelerometerUpdatesToQueue:g_queue withHandler:^(CMAccelerometerData* d, NSError*) {
        if (d) Push3(kAccelerometer, -d.acceleration.x * kG, -d.acceleration.y * kG, -d.acceleration.z * kG);
      }];
      break;
    case kGyroscopeRaw:
      if (!on) { [g_motion stopGyroUpdates]; break; }
      g_motion.gyroUpdateInterval = interval;
      if (g_motion.gyroActive) break;
      [g_motion startGyroUpdatesToQueue:g_queue withHandler:^(CMGyroData* d, NSError*) {
        if (d) g_gyro_bias.Push(kGyroscopeRaw, d.rotationRate.x, d.rotationRate.y, d.rotationRate.z);
      }];
      break;
    case kMagneticFieldRaw:
      if (!on) { [g_motion stopMagnetometerUpdates]; break; }
      g_motion.magnetometerUpdateInterval = interval;
      if (g_motion.magnetometerActive) break;
      [g_motion startMagnetometerUpdatesToQueue:g_queue withHandler:^(CMMagnetometerData* d, NSError*) {
        if (d) g_field_bias.Push(kMagneticFieldRaw, d.magneticField.x, d.magneticField.y, d.magneticField.z);
      }];
      break;
    case kPressure:
      if (!on) { [g_altimeter stopRelativeAltitudeUpdates]; g_altimeter = nil; break; }
      if (g_altimeter) break;
      g_altimeter = [[CMAltimeter alloc] init];  // (iOS asks the user: Motion & Fitness)
      [g_altimeter startRelativeAltitudeUpdatesToQueue:g_queue withHandler:^(CMAltitudeData* d, NSError*) {
        float hpa = d.pressure.floatValue * 10;  // (kPa)
        if (d) g_push(kPressure, &hpa, 1, 3);
      }];
      break;
    case kProximity:
      if (g_near) [NSNotificationCenter.defaultCenter removeObserver:g_near];
      g_near = nil;
      UIDevice.currentDevice.proximityMonitoringEnabled = on || g_near_locked;
      if (!on) break;
      g_near = [NSNotificationCenter.defaultCenter addObserverForName:UIDeviceProximityStateDidChangeNotification object:nil
                                                                queue:NSOperationQueue.mainQueue
                                                           usingBlock:^(NSNotification*) { Near(); }];
      Near();
      break;
    case kStepCounter: case kStepDetector: UpdateSteps(); break;
  }
  if (kFused & Bit(type)) UpdateFusion();
  NSLog(@"andropkg: sensor %d %@", type, on ? [NSString stringWithFormat:@"on %d", period_us] : @"off");
}

}  // namespace

// From runtime/media/device.mm, on the main thread.
extern "C" __attribute__((visibility("default"), used)) void andropkg_host_proximity_lock(bool on) {
  g_near_locked = on;
  UIDevice.currentDevice.proximityMonitoringEnabled = on || g_near != nil;
}

void InstallSensors(void) {
  using SetHost = void (*)(const int*, int, void (*)(int, int, int));
  auto set_host = reinterpret_cast<SetHost>(dlsym(RTLD_DEFAULT, "andropkg_sensors_set_host"));
  g_push = reinterpret_cast<decltype(g_push)>(dlsym(RTLD_DEFAULT, "andropkg_sensor_push_accuracy"));
  if (!set_host || !g_push) return;
  g_motion = [[CMMotionManager alloc] init];
  g_queue = [[NSOperationQueue alloc] init];
  g_queue.maxConcurrentOperationCount = 1;
  bool may_ask = [NSBundle.mainBundle objectForInfoDictionaryKey:@"NSMotionUsageDescription"] != nil;
  std::vector<int> types;
  if (g_motion.accelerometerAvailable) types.push_back(kAccelerometer);
  if (g_motion.deviceMotionAvailable) {
    types.insert(types.end(), {kGyroscope, kGyroscopeRaw, kGravity, kLinearAcceleration, kGameRotationVector});
    if (CMMotionManager.availableAttitudeReferenceFrames & CMAttitudeReferenceFrameXMagneticNorthZVertical)
      types.insert(types.end(), {kMagneticField, kMagneticFieldRaw, kRotationVector, kGeomagneticRotationVector, kOrientation});
  }
  if (UIDevice.currentDevice.userInterfaceIdiom == UIUserInterfaceIdiomPhone) types.push_back(kProximity);
  if (may_ask && CMAltimeter.isRelativeAltitudeAvailable) types.push_back(kPressure);
  if (may_ask && CMPedometer.isStepCountingAvailable) types.insert(types.end(), {kStepCounter, kStepDetector});
  set_host(types.data(), int(types.size()), [](int type, int on, int period_us) {
    dispatch_async(dispatch_get_main_queue(), ^{ Toggled(type, on != 0, period_us); });
  });
}
