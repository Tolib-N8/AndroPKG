// andropkg: the device itself, for dev.andropkg.system.Device: the pasteboard, haptics, the
// battery, the idle timer, Face ID / Touch ID, location and geocoding.
//
// On the Mac, and on a phone with ANDROPKG_TEST_DEVICE set, a pretend device answers, and what is
// asked of it is logged as "device: ...":
//   ANDROPKG_TEST_DEVICE="battery=42,charging;biometry=ok;location=41.3111,69.2797;clip=text"
//     biometry=ok|cancel|fallback|fail|none; location=denied; location-ask=1 (iOS has not asked yet);
//     location-coarse=1; clip=<text> was copied in another app
#include <TargetConditionals.h>
#import <Foundation/Foundation.h>
#if TARGET_OS_IPHONE
#import <CoreHaptics/CoreHaptics.h>
#import <CoreLocation/CoreLocation.h>
#import <LocalAuthentication/LocalAuthentication.h>
#import <MapKit/MapKit.h>
#import <UIKit/UIKit.h>
#endif

#include <jni.h>

#include <dlfcn.h>
#include <net/if.h>
#include <net/if_dl.h>
#include <sys/socket.h>
#include <sys/sysctl.h>

#include <atomic>
#include <errno.h>
#include <math.h>
#include <algorithm>
#include <map>
#include <mutex>
#include <string>
#include <string_view>
#include <vector>

#include "host_permissions.h"
#include "objc_log.h"

namespace {

JavaVM* gVm;
jclass gDevice;  // dev.andropkg.system.Device (global)
struct {
  jmethodID authenticated;  // static void onAuthenticated(int id, int result)
  jmethodID location;       // static void onLocation(double[] values, long timeMs)
  jmethodID geocoded;       // static void onGeocoded(int id, String[] places, double[] points)
  jmethodID battery;        // static void onBattery()
  jmethodID clip;           // static void onClipChanged()
} gCall;

template <typename F>
void WithEnv(F f) {
  JNIEnv* env = nullptr;
  bool attached = false;
  if (!gVm || !gDevice) return;
  if (gVm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK) {
    if (gVm->AttachCurrentThread(&env, nullptr) != JNI_OK) return;
    attached = true;
  }
  f(env);
  if (env->ExceptionCheck()) {
    env->ExceptionDescribe();
    env->ExceptionClear();
  }
  if (attached) gVm->DetachCurrentThread();
}

NSString* Str(JNIEnv* env, jstring s) {
  if (s == nullptr) return nil;
  const jchar* c = env->GetStringChars(s, nullptr);
  NSString* r = [NSString stringWithCharacters:reinterpret_cast<const unichar*>(c) length:NSUInteger(env->GetStringLength(s))];
  env->ReleaseStringChars(s, c);
  return r;
}
jstring JavaString(JNIEnv* env, NSString* s) {
  if (s == nil) return nullptr;
  std::vector<unichar> c(s.length + 1);
  [s getCharacters:c.data() range:NSMakeRange(0, s.length)];
  return env->NewString(reinterpret_cast<const jchar*>(c.data()), jsize(s.length));
}
jbyteArray JavaBytes(JNIEnv* env, NSData* d) {
  if (d == nil) return nullptr;
  jbyteArray a = env->NewByteArray(jsize(d.length));
  env->SetByteArrayRegion(a, 0, jsize(d.length), static_cast<const jbyte*>(d.bytes));
  return a;
}

// ---- the pretend device

bool Pretend() {
#if TARGET_OS_IPHONE
  static const bool pretend = getenv("ANDROPKG_TEST_DEVICE") != nullptr;
  return pretend;
#else
  return true;
#endif
}
NSString* Setting(NSString* name) {
  static NSDictionary<NSString*, NSString*>* settings;
  static std::once_flag once;
  std::call_once(once, [] {
    NSMutableDictionary* d = [NSMutableDictionary dictionary];
    for (NSString* s in [@(getenv("ANDROPKG_TEST_DEVICE") ?: "") componentsSeparatedByString:@";"]) {
      NSRange eq = [s rangeOfString:@"="];
      if (eq.location != NSNotFound) d[[s substringToIndex:eq.location]] = [s substringFromIndex:eq.location + 1];
    }
    settings = d;
  });
  return settings[name];
}
void Said(NSString* what) { fprintf(stderr, "andropkg I device: %s\n", what.UTF8String); }

// ---- the pasteboard. What it holds can be asked freely; reading what another app copied makes iOS
// ask the user (or say so), so that happens only when the Android app pastes.

constexpr int kText = 1, kHtml = 2, kUrl = 4, kImage = 8;

struct {
  std::mutex lock;
  NSString *text, *html;
  NSData* image;
  int count = 0;
} gClip;  // (the pretend one)

void InitPretendClip() {
  static std::once_flag once;
  std::call_once(once, [] {
    gClip.text = Setting(@"clip");
    if (gClip.text) gClip.count++;
  });
}

jint d_clipCount(JNIEnv*, jclass) {
#if TARGET_OS_IPHONE
  if (!Pretend()) return jint(UIPasteboard.generalPasteboard.changeCount);
#endif
  InitPretendClip();
  std::lock_guard<std::mutex> g(gClip.lock);
  return gClip.count;
}
jint d_clipKinds(JNIEnv*, jclass) {
#if TARGET_OS_IPHONE
  if (!Pretend()) {
    UIPasteboard* p = UIPasteboard.generalPasteboard;
    return (p.hasStrings ? kText : 0) | (p.hasURLs ? kUrl : 0) | (p.hasImages ? kImage : 0) |
           ([p containsPasteboardTypes:@[ @"public.html" ]] ? kHtml : 0);
  }
#endif
  InitPretendClip();
  std::lock_guard<std::mutex> g(gClip.lock);
  return (gClip.text ? kText : 0) | (gClip.html ? kHtml : 0) | (gClip.image ? kImage : 0);
}
jstring d_clipText(JNIEnv* env, jclass, jboolean html) {
  @autoreleasepool {
#if TARGET_OS_IPHONE
    if (!Pretend()) {
      UIPasteboard* p = UIPasteboard.generalPasteboard;
      if (!html) return JavaString(env, p.string ?: p.URL.absoluteString);
      NSData* d = [p dataForPasteboardType:@"public.html"];
      return JavaString(env, d ? [[NSString alloc] initWithData:d encoding:NSUTF8StringEncoding] : nil);
    }
#endif
    InitPretendClip();
    std::lock_guard<std::mutex> g(gClip.lock);
    return JavaString(env, html ? gClip.html : gClip.text);
  }
}
jbyteArray d_clipImage(JNIEnv* env, jclass) {
  @autoreleasepool {
#if TARGET_OS_IPHONE
    if (!Pretend()) {
      UIPasteboard* p = UIPasteboard.generalPasteboard;
      for (NSString* type in @[ @"public.png", @"public.jpeg", @"com.compuserve.gif" ]) {
        if (NSData* d = [p dataForPasteboardType:type]) return JavaBytes(env, d);
      }
      UIImage* image = p.image;
      return JavaBytes(env, image ? UIImagePNGRepresentation(image) : nil);
    }
#endif
    std::lock_guard<std::mutex> g(gClip.lock);
    return JavaBytes(env, gClip.image);
  }
}
// The count it has then.
jint d_setClip(JNIEnv* env, jclass, jstring jtext, jstring jhtml, jbyteArray jimage, jboolean sensitive) {
  @autoreleasepool {
    NSString *text = Str(env, jtext), *html = Str(env, jhtml);
    NSMutableData* image = nil;
    if (jimage) {
      image = [NSMutableData dataWithLength:NSUInteger(env->GetArrayLength(jimage))];
      env->GetByteArrayRegion(jimage, 0, jsize(image.length), static_cast<jbyte*>(image.mutableBytes));
    }
#if TARGET_OS_IPHONE
    if (!Pretend()) {
      NSMutableDictionary* item = [NSMutableDictionary dictionary];
      if (text) item[@"public.utf8-plain-text"] = text;
      if (html) item[@"public.html"] = [html dataUsingEncoding:NSUTF8StringEncoding];
      if (image) {
        const auto* b = static_cast<const uint8_t*>(image.bytes);
        bool jpeg = image.length > 2 && b[0] == 0xff && b[1] == 0xd8;
        item[jpeg ? @"public.jpeg" : @"public.png"] = image;
      }
      // Passwords do not go to the user's other devices, and not for long.
      NSDictionary* options = sensitive ? @{UIPasteboardOptionLocalOnly : @YES,
                                            UIPasteboardOptionExpirationDate : [NSDate dateWithTimeIntervalSinceNow:120]}
                                        : @{};
      [UIPasteboard.generalPasteboard setItems:item.count ? @[ item ] : @[] options:options];
      return jint(UIPasteboard.generalPasteboard.changeCount);
    }
#endif
    InitPretendClip();
    std::lock_guard<std::mutex> g(gClip.lock);
    gClip.text = text;
    gClip.html = html;
    gClip.image = image;
    Said([NSString stringWithFormat:@"copied %@%@%@%@", text ?: @"-", html ? @" html" : @"", image ? @" image" : @"",
                                    sensitive ? @" sensitive" : @""]);
    return ++gClip.count;
  }
}

// ---- haptics. An effect is a list of (kind, start s, length s, strength 0..1, sharpness 0..1);
// kind 0: a tap, 1: continuous.

#if TARGET_OS_IPHONE
struct Haptics {
  CHHapticEngine* engine;
  id<CHHapticAdvancedPatternPlayer> player;
};
std::mutex gHapticsLock;
std::map<int, Haptics> gHaptics;  // by device: 0 is the iPhone, others are game controllers

// A game controller's engine: the host has the controllers (main.mm).
CHHapticEngine* ControllerEngine(int device) {
  auto engine = reinterpret_cast<void* (*)(int)>(dlsym(RTLD_DEFAULT, "andropkg_host_haptic_engine"));
  return engine ? (__bridge_transfer CHHapticEngine*)engine(device) : nil;
}

bool HasHaptics() {
  static const bool has = CHHapticEngine.capabilitiesForHardware.supportsHaptics;
  return has;
}
#endif

jboolean d_hasVibrator(JNIEnv*, jclass) {
#if TARGET_OS_IPHONE
  if (!Pretend()) return HasHaptics();
#endif
  return JNI_TRUE;
}
void d_cancelVibration(JNIEnv*, jclass, jint device) {
#if TARGET_OS_IPHONE
  if (!Pretend()) {
    std::lock_guard<std::mutex> g(gHapticsLock);
    Haptics& h = gHaptics[device];
    [h.player stopAtTime:CHHapticTimeImmediate error:nil];
    h.player = nil;
    return;
  }
#endif
  Said(device ? [NSString stringWithFormat:@"vibration of %d cancelled", device] : @"vibration cancelled");
}
// loopFrom, loopTo (s): what repeats until it is cancelled; loopTo 0: nothing.
void d_vibrate(JNIEnv* env, jclass, jint device, jfloatArray jevents, jfloat loopFrom, jfloat loopTo) {
  std::vector<float> e(size_t(env->GetArrayLength(jevents)));
  env->GetFloatArrayRegion(jevents, 0, jsize(e.size()), e.data());
  @autoreleasepool {
#if TARGET_OS_IPHONE
    if (!Pretend()) {
      if (!device && !HasHaptics()) return;
      NSMutableArray<CHHapticEvent*>* events = [NSMutableArray array];
      for (size_t i = 0; i + 5 <= e.size(); i += 5) {
        NSArray* parameters = @[
          [[CHHapticEventParameter alloc] initWithParameterID:CHHapticEventParameterIDHapticIntensity value:e[i + 3]],
          [[CHHapticEventParameter alloc] initWithParameterID:CHHapticEventParameterIDHapticSharpness value:e[i + 4]]
        ];
        [events addObject:e[i] == 0 ? [[CHHapticEvent alloc] initWithEventType:CHHapticEventTypeHapticTransient
                                                                    parameters:parameters relativeTime:e[i + 1]]
                                    : [[CHHapticEvent alloc] initWithEventType:CHHapticEventTypeHapticContinuous
                                                                    parameters:parameters relativeTime:e[i + 1]
                                                                      duration:e[i + 2]]];
      }
      std::lock_guard<std::mutex> g(gHapticsLock);
      Haptics& h = gHaptics[device];
      NSError* error = nil;
      if (device) {  // (another one may have its id by now: the host gives the same engine again if not)
        h.engine = ControllerEngine(device);
        if (!h.engine) return;
      } else if (!h.engine) {
        h.engine = [[CHHapticEngine alloc] initAndReturnError:&error];
        h.engine.playsHapticsOnly = YES;  // (the app's sound is not its business)
        h.engine.autoShutdownEnabled = YES;
      }
      [h.player stopAtTime:CHHapticTimeImmediate error:nil];
      h.player = nil;
      CHHapticPattern* pattern = [[CHHapticPattern alloc] initWithEvents:events parameters:@[] error:&error];
      if (!pattern || ![h.engine startAndReturnError:&error]) {
        ALog(@"vibration: %@", error.localizedDescription);
        return;
      }
      h.player = [h.engine createAdvancedPlayerWithPattern:pattern error:&error];
      if (loopTo > loopFrom) {
        h.player.loopEnabled = YES;
        h.player.loopEnd = loopTo;
      }
      [h.player startAtTime:CHHapticTimeImmediate error:&error];
      return;
    }
#endif
    NSMutableString* s = [NSMutableString stringWithFormat:device ? @"vibrate %d" : @"vibrate", device];
    for (size_t i = 0; i + 5 <= e.size(); i += 5) {
      [s appendFormat:@" %@@%.0f", e[i] == 0 ? @"tap" : @"buzz", e[i + 1] * 1000];
      if (e[i] != 0) [s appendFormat:@"+%.0f", e[i + 2] * 1000];
      [s appendFormat:@"*%.2f", e[i + 3]];
    }
    if (loopTo > loopFrom) [s appendFormat:@" loop %.0f-%.0f", loopFrom * 1000, loopTo * 1000];
    Said(s);
  }
}

// ---- power: {level 0..100 (-1: unknown), charging, full, low power mode, thermal state 0..3}

jintArray d_power(JNIEnv* env, jclass) {
  jint v[5] = {-1, 0, 0, NSProcessInfo.processInfo.lowPowerModeEnabled, jint(NSProcessInfo.processInfo.thermalState)};
#if TARGET_OS_IPHONE
  if (!Pretend()) {
    UIDevice* d = UIDevice.currentDevice;
    static std::once_flag once;
    std::call_once(once, [d] {
      d.batteryMonitoringEnabled = YES;
      NSNotificationCenter* center = NSNotificationCenter.defaultCenter;
      for (NSNotificationName n in @[ UIDeviceBatteryLevelDidChangeNotification, UIDeviceBatteryStateDidChangeNotification,
                                      NSProcessInfoPowerStateDidChangeNotification ]) {
        [center addObserverForName:n object:nil queue:nil usingBlock:^(NSNotification*) {
          WithEnv([](JNIEnv* env) { env->CallStaticVoidMethod(gDevice, gCall.battery); });
        }];
      }
    });
    if (d.batteryLevel >= 0) v[0] = jint(lroundf(d.batteryLevel * 100));
    v[1] = d.batteryState == UIDeviceBatteryStateCharging || d.batteryState == UIDeviceBatteryStateFull;
    v[2] = d.batteryState == UIDeviceBatteryStateFull;
  } else
#endif
  {
    NSArray* parts = [Setting(@"battery") ?: @"80" componentsSeparatedByString:@","];
    v[0] = [parts[0] intValue];
    v[1] = [parts containsObject:@"charging"];
    v[2] = v[1] && v[0] == 100;
    v[3] = [parts containsObject:@"low-power"];
    v[4] = 0;
  }
  jintArray r = env->NewIntArray(5);
  env->SetIntArrayRegion(r, 0, 5, v);
  return r;
}

void d_keepScreenOn(JNIEnv*, jclass, jboolean on) {
#if TARGET_OS_IPHONE
  if (!Pretend()) {
    dispatch_async(dispatch_get_main_queue(), ^{ UIApplication.sharedApplication.idleTimerDisabled = on; });
    return;
  }
#endif
  Said(on ? @"screen stays on" : @"screen may turn off");
}
void d_proximity(JNIEnv*, jclass, jboolean on) {  // off at the ear (PROXIMITY_SCREEN_OFF_WAKE_LOCK)
#if TARGET_OS_IPHONE
  if (!Pretend()) {
    dispatch_async(dispatch_get_main_queue(), ^{
      static auto host = reinterpret_cast<void (*)(bool)>(dlsym(RTLD_DEFAULT, "andropkg_host_proximity_lock"));
      if (host) host(on);  // (an app may listen to the sensor as well)
      else UIDevice.currentDevice.proximityMonitoringEnabled = on;
    });
    return;
  }
#endif
  Said(on ? @"proximity on" : @"proximity off");
}
void d_brightness(JNIEnv*, jclass, jfloat value) {  // a window's own; < 0: the user's again
#if TARGET_OS_IPHONE
  if (!Pretend()) {
    dispatch_async(dispatch_get_main_queue(), ^{
      static CGFloat users = -1;
      UIScreen* screen = UIScreen.mainScreen;
      if (value < 0) {
        if (users >= 0) screen.brightness = users;
        users = -1;
        return;
      }
      if (users < 0) users = screen.brightness;
      screen.brightness = value;
    });
    return;
  }
#endif
  Said([NSString stringWithFormat:@"brightness %.2f", value]);
}

// ---- Face ID, Touch ID

// Results for Device.onAuthenticated, and its status: 0 ready, or BiometricManager's reasons.
constexpr int kOk = 0, kCancelled = 1, kFallback = 2, kLockedOut = 3, kNone = 4, kFailed = 5, kSystemCancelled = 6;

void Authenticated(int id, int result) {
  WithEnv([=](JNIEnv* env) { env->CallStaticVoidMethod(gDevice, gCall.authenticated, id, result); });
}

#if TARGET_OS_IPHONE
LAContext* gAuthentication;  // on the main queue
#endif

// 0: there is one; 1: no such hardware; 2: nothing is enrolled; 3: locked out. *face: Face ID.
jint d_biometry(JNIEnv*, jclass, jboolean credential) {
#if TARGET_OS_IPHONE
  if (!Pretend()) {
    NSError* error = nil;
    LAContext* c = [[LAContext alloc] init];
    if ([c canEvaluatePolicy:credential ? LAPolicyDeviceOwnerAuthentication : LAPolicyDeviceOwnerAuthenticationWithBiometrics
                       error:&error]) {
      return 0;
    }
    switch (error.code) {
      case LAErrorBiometryNotEnrolled: case LAErrorPasscodeNotSet: return 2;
      case LAErrorBiometryLockout: return 3;
      default: return 1;
    }
  }
#endif
  return [Setting(@"biometry") ?: @"none" isEqualToString:@"none"] ? 1 : 0;
}
void d_authenticate(JNIEnv* env, jclass, jint id, jstring jreason, jstring jfallback, jstring jcancel, jboolean credential) {
  NSString *reason = Str(env, jreason), *fallback = Str(env, jfallback), *cancel = Str(env, jcancel);
  if (!reason.length) reason = @"Android";  // (iOS wants one)
#if TARGET_OS_IPHONE
  if (!Pretend()) {
    dispatch_async(dispatch_get_main_queue(), ^{
      [gAuthentication invalidate];
      LAContext* c = gAuthentication = [[LAContext alloc] init];
      c.localizedFallbackTitle = fallback ?: @"";  // ("": no such button)
      if (cancel.length) c.localizedCancelTitle = cancel;
      LAPolicy policy = credential ? LAPolicyDeviceOwnerAuthentication : LAPolicyDeviceOwnerAuthenticationWithBiometrics;
      [c evaluatePolicy:policy localizedReason:reason reply:^(BOOL ok, NSError* error) {
        int r = kOk;
        if (!ok) {
          switch (error.code) {
            case LAErrorUserCancel: r = kCancelled; break;
            case LAErrorUserFallback: r = kFallback; break;
            case LAErrorBiometryLockout: r = kLockedOut; break;
            case LAErrorAuthenticationFailed: r = kFailed; break;
            case LAErrorAppCancel: case LAErrorSystemCancel: r = kSystemCancelled; break;
            default: r = kNone;
          }
        }
        Authenticated(id, r);
      }];
    });
    return;
  }
#endif
  Said([NSString stringWithFormat:@"authenticate reason=%@ fallback=%@ cancel=%@ credential=%d", reason, fallback ?: @"-",
                                  cancel ?: @"-", credential]);
  NSString* answer = Setting(@"biometry");
  NSDictionary* results = @{@"ok" : @(kOk), @"cancel" : @(kCancelled), @"fallback" : @(kFallback), @"fail" : @(kFailed)};
  int r = results[answer] ? [results[answer] intValue] : kNone;
  dispatch_after(dispatch_time(DISPATCH_TIME_NOW, 100 * NSEC_PER_MSEC), dispatch_get_global_queue(0, 0), ^{
    Authenticated(id, r);
  });
}
void d_cancelAuthentication(JNIEnv*, jclass) {
#if TARGET_OS_IPHONE
  if (!Pretend()) dispatch_async(dispatch_get_main_queue(), ^{ [gAuthentication invalidate]; });
#endif
}

// ---- location

void Located(double lat, double lon, double altitude, double accuracy, double verticalAccuracy, double speed,
             double speedAccuracy, double course, double courseAccuracy, int64_t timeMs) {
  WithEnv([=](JNIEnv* env) {
    jdouble v[] = {lat, lon, altitude, accuracy, verticalAccuracy, speed, speedAccuracy, course, courseAccuracy};
    jdoubleArray a = env->NewDoubleArray(9);
    env->SetDoubleArrayRegion(a, 0, 9, v);
    env->CallStaticVoidMethod(gDevice, gCall.location, a, jlong(timeMs));
    env->DeleteLocalRef(a);
  });
}

dispatch_source_t gPretendLocation;

// Name, street, number, city, its part, region, its part, postal code, country, its code, the full address.
jstring PlaceString(JNIEnv* env, NSArray<NSString*>* parts) {
  NSMutableArray* lines = [NSMutableArray array];
  for (NSString* p in parts) [lines addObject:[p stringByReplacingOccurrencesOfString:@"\n" withString:@", "]];
  return JavaString(env, [lines componentsJoinedByString:@"\n"]);
}
void Geocoded(int id, NSArray<NSArray<NSString*>*>* places, std::vector<double> points) {
  WithEnv([&](JNIEnv* env) {
    jobjectArray a = env->NewObjectArray(jsize(places.count), env->FindClass("java/lang/String"), nullptr);
    for (NSUInteger i = 0; i < places.count; i++) env->SetObjectArrayElement(a, jsize(i), PlaceString(env, places[i]));
    jdoubleArray p = env->NewDoubleArray(jsize(points.size()));
    env->SetDoubleArrayRegion(p, 0, jsize(points.size()), points.data());
    env->CallStaticVoidMethod(gDevice, gCall.geocoded, id, a, p);
  });
}

}  // namespace

#if TARGET_OS_IPHONE
@interface AndropkgLocation : NSObject <CLLocationManagerDelegate>
@property(nonatomic, strong) CLLocationManager* manager;  // made on the main thread, whose run loop calls back
@property(nonatomic) int asking;  // the permission, or -1
@end
@implementation AndropkgLocation
+ (AndropkgLocation*)shared {
  static AndropkgLocation* shared;
  static dispatch_once_t once;
  dispatch_once(&once, ^{
    shared = [[AndropkgLocation alloc] init];
    shared.asking = -1;
    void (^make)(void) = ^{
      shared.manager = [[CLLocationManager alloc] init];
      shared.manager.delegate = shared;
    };
    if (NSThread.isMainThread) make();
    else dispatch_sync(dispatch_get_main_queue(), make);
  });
  return shared;
}
- (void)locationManager:(CLLocationManager*)m didUpdateLocations:(NSArray<CLLocation*>*)locations {
  for (CLLocation* l in locations) {
    Located(l.coordinate.latitude, l.coordinate.longitude, l.altitude, l.horizontalAccuracy, l.verticalAccuracy, l.speed,
            l.speedAccuracy, l.course, l.courseAccuracy, int64_t(l.timestamp.timeIntervalSince1970 * 1000));
  }
}
- (void)locationManager:(CLLocationManager*)m didFailWithError:(NSError*)error {
  ALog(@"location: %@", error.localizedDescription);
}
- (void)locationManagerDidChangeAuthorization:(CLLocationManager*)m {
  if (_asking < 0 || m.authorizationStatus == kCLAuthorizationStatusNotDetermined) return;
  auto kind = static_cast<andropkg_permissions::Kind>(_asking);
  _asking = -1;
  andropkg_permissions::Answered(kind);
}
@end

namespace {
CLGeocoder* gGeocoder;
NSArray<NSString*>* Place(CLPlacemark* m, NSString* name, NSString* city, NSString* country, NSString* code, NSString* full) {
  return @[ name ?: m.name ?: @"", m.thoroughfare ?: @"", m.subThoroughfare ?: @"", m.locality ?: city ?: @"",
            m.subLocality ?: @"", m.administrativeArea ?: @"", m.subAdministrativeArea ?: @"", m.postalCode ?: @"",
            m.country ?: country ?: @"", m.ISOcountryCode ?: code ?: @"", full ?: @"" ];
}
void OnPlaces(int id, NSArray<CLPlacemark*>* marks, NSError* error) {
  if (error) ALog(@"geocoder: %@", error.localizedDescription);
  NSMutableArray* places = [NSMutableArray array];
  std::vector<double> points;
  for (CLPlacemark* m in marks) {
    [places addObject:Place(m, nil, nil, nil, nil, nil)];
    points.push_back(m.location.coordinate.latitude);
    points.push_back(m.location.coordinate.longitude);
  }
  Geocoded(id, places, points);
}
API_AVAILABLE(ios(26.0)) void OnMapItems(int id, NSArray<MKMapItem*>* items, NSError* error) {
  if (error) ALog(@"geocoder: %@", error.localizedDescription);
  NSMutableArray* places = [NSMutableArray array];
  std::vector<double> points;
  for (MKMapItem* i in items) {
    MKAddressRepresentations* a = i.addressRepresentations;
    [places addObject:Place(i.placemark, i.name, a.cityName, a.regionName, a.regionCode,
                            [a fullAddressIncludingRegion:YES singleLine:YES])];
    points.push_back(i.location.coordinate.latitude);
    points.push_back(i.location.coordinate.longitude);
  }
  Geocoded(id, places, points);
}
}  // namespace
#endif

namespace {
std::atomic<bool> gPretendAsked{false};
}

bool andropkg_location_allowed(bool precise) {
#if TARGET_OS_IPHONE
  if (!Pretend()) {
    CLLocationManager* m = AndropkgLocation.shared.manager;
    CLAuthorizationStatus s = m.authorizationStatus;
    return (s == kCLAuthorizationStatusAuthorizedWhenInUse || s == kCLAuthorizationStatusAuthorizedAlways) &&
           (!precise || m.accuracyAuthorization == CLAccuracyAuthorizationFullAccuracy);
  }
#endif
  if ([Setting(@"location") isEqualToString:@"denied"]) return false;
  if (precise && Setting(@"location-coarse")) return false;
  return Setting(@"location-ask") == nil || gPretendAsked;
}
void andropkg_location_ask(andropkg_permissions::Kind kind) {
#if TARGET_OS_IPHONE
  if (!Pretend()) {
    dispatch_async(dispatch_get_main_queue(), ^{
      AndropkgLocation* l = AndropkgLocation.shared;
      if (l.manager.authorizationStatus != kCLAuthorizationStatusNotDetermined) {
        andropkg_permissions::Answered(kind);
        return;
      }
      l.asking = kind;
      [l.manager requestWhenInUseAuthorization];
    });
    return;
  }
#endif
  Said(@"location permission asked");
  gPretendAsked = true;
  andropkg_permissions::Answered(kind);
}

namespace {

void d_startLocation(JNIEnv*, jclass, jboolean precise, jdouble distance) {
#if TARGET_OS_IPHONE
  if (!Pretend()) {
    dispatch_async(dispatch_get_main_queue(), ^{
      CLLocationManager* m = AndropkgLocation.shared.manager;
      m.desiredAccuracy = precise ? kCLLocationAccuracyBest : kCLLocationAccuracyHundredMeters;
      m.distanceFilter = distance > 0 ? distance : kCLDistanceFilterNone;
      m.pausesLocationUpdatesAutomatically = NO;
      [m startUpdatingLocation];
    });
    return;
  }
#endif
  Said([NSString stringWithFormat:@"location on precise=%d distance=%.0f", precise, distance]);
  NSArray* at = [Setting(@"location") componentsSeparatedByString:@","];
  if (at.count < 2 || gPretendLocation) return;
  double lat = [at[0] doubleValue], lon = [at[1] doubleValue];
  gPretendLocation = dispatch_source_create(DISPATCH_SOURCE_TYPE_TIMER, 0, 0, dispatch_get_global_queue(0, 0));
  dispatch_source_set_timer(gPretendLocation, dispatch_time(DISPATCH_TIME_NOW, 50 * NSEC_PER_MSEC), 200 * NSEC_PER_MSEC, 0);
  __block int n = 0;
  dispatch_source_set_event_handler(gPretendLocation, ^{
    Located(lat + n++ * 0.0001, lon, 455, 5, 3, 1.5, 0.5, 90, 10, int64_t(NSDate.date.timeIntervalSince1970 * 1000));
  });
  dispatch_resume(gPretendLocation);
}
void d_stopLocation(JNIEnv*, jclass) {
#if TARGET_OS_IPHONE
  if (!Pretend()) {
    dispatch_async(dispatch_get_main_queue(), ^{ [AndropkgLocation.shared.manager stopUpdatingLocation]; });
    return;
  }
#endif
  if (gPretendLocation) {
    dispatch_source_cancel(gPretendLocation);
    gPretendLocation = nil;
  }
  Said(@"location off");
}

// As onLocation's nine numbers, then the time in ms; null: none known.
jdoubleArray d_lastLocation(JNIEnv* env, jclass) {
  jdouble v[10];
#if TARGET_OS_IPHONE
  if (!Pretend()) {
    CLLocation* l = AndropkgLocation.shared.manager.location;
    if (l == nil) return nullptr;
    const jdouble real[] = {l.coordinate.latitude, l.coordinate.longitude, l.altitude, l.horizontalAccuracy,
                            l.verticalAccuracy, l.speed, l.speedAccuracy, l.course, l.courseAccuracy,
                            l.timestamp.timeIntervalSince1970 * 1000};
    memcpy(v, real, sizeof v);
  } else
#endif
  {
    NSArray* at = [Setting(@"location") componentsSeparatedByString:@","];
    if (at.count < 2) return nullptr;
    const jdouble pretend[] = {[at[0] doubleValue], [at[1] doubleValue], 455, 20, -1, -1, -1, -1, -1,
                               NSDate.date.timeIntervalSince1970 * 1000 - 60000};
    memcpy(v, pretend, sizeof v);
  }
  jdoubleArray a = env->NewDoubleArray(10);
  env->SetDoubleArrayRegion(a, 0, 10, v);
  return a;
}

// Places by a point (name null) or a name; answered through onGeocoded, by nothing on errors.
void d_geocode(JNIEnv* env, jclass, jint id, jdouble lat, jdouble lon, jstring jname, jstring jlocale) {
  NSString *name = Str(env, jname), *locale = Str(env, jlocale);
#if TARGET_OS_IPHONE
  if (!Pretend()) {
    dispatch_async(dispatch_get_main_queue(), ^{
      NSLocale* l = locale ? [NSLocale localeWithLocaleIdentifier:locale] : nil;
      if (@available(iOS 26.0, *)) {  // (CLGeocoder finds nothing there any more)
        void (^found)(NSArray<MKMapItem*>*, NSError*) = ^(NSArray<MKMapItem*>* items, NSError* error) { OnMapItems(id, items, error); };
        if (name) {
          MKGeocodingRequest* r = [[MKGeocodingRequest alloc] initWithAddressString:name];
          r.preferredLocale = l;
          if (r) [r getMapItemsWithCompletionHandler:found];
          else found(nil, nil);
        } else {
          MKReverseGeocodingRequest* r =
              [[MKReverseGeocodingRequest alloc] initWithLocation:[[CLLocation alloc] initWithLatitude:lat longitude:lon]];
          r.preferredLocale = l;
          if (r) [r getMapItemsWithCompletionHandler:found];
          else found(nil, nil);
        }
        return;
      }
      if (!gGeocoder) gGeocoder = [[CLGeocoder alloc] init];
      CLGeocodeCompletionHandler done = ^(NSArray<CLPlacemark*>* marks, NSError* error) { OnPlaces(id, marks, error); };
      if (name) [gGeocoder geocodeAddressString:name inRegion:nil preferredLocale:l completionHandler:done];
      else [gGeocoder reverseGeocodeLocation:[[CLLocation alloc] initWithLatitude:lat longitude:lon] preferredLocale:l
                           completionHandler:done];
    });
    return;
  }
#endif
  dispatch_async(dispatch_get_global_queue(0, 0), ^{
    Geocoded(id, @[ @[ name ?: @"Place", @"Street", @"1", @"City", @"", @"Region", @"", @"100000", @"Country", @"UZ", @"" ] ],
             {name ? 41.3 : lat, name ? 69.2 : lon});
  });
}

// ---- the network's counters -----------------------------------------------------------------------

struct Traffic {
  int64_t all[4] = {}, mobile[4] = {};  // bytes in, packets in, bytes out, packets out
};

// Of Wi-Fi (and cables) and the mobile network; what a VPN takes goes through these too.
Traffic CountTraffic() {
  Traffic t;
  // (iOS's SDK is without <net/route.h>, and getifaddrs' counters have 32 bits.)
  constexpr int kInterfaces2 = 6 /* NET_RT_IFLIST2 */, kInfo2 = 0x12 /* RTM_IFINFO2 */;
  int what[] = {CTL_NET, PF_ROUTE, 0, 0, kInterfaces2, 0};
  size_t size = 0;
  if (sysctl(what, 6, nullptr, &size, nullptr, 0) != 0) return t;
  std::vector<char> list(size += size / 8);
  if (sysctl(what, 6, list.data(), &size, nullptr, 0) != 0) return t;
  for (size_t at = 0; at + sizeof(if_msghdr) <= size;) {
    if_msghdr head;
    memcpy(&head, &list[at], sizeof head);
    if (head.ifm_msglen == 0) break;
    if (head.ifm_type == kInfo2 && head.ifm_msglen >= sizeof(if_msghdr2) && at + sizeof(if_msghdr2) <= size) {
      if_msghdr2 m;
      memcpy(&m, &list[at], sizeof m);
      // (Its name comes right after. if_indextoname() would ask for all interfaces again, for each.)
      sockaddr_dl link = {};
      memcpy(&link, list.data() + at + sizeof m, std::min(sizeof link, std::min(size - at, size_t{head.ifm_msglen}) - sizeof m));
      const std::string_view name(link.sdl_data, std::min(size_t{link.sdl_nlen}, sizeof link.sdl_data));
      const bool mobile = name.substr(0, 6) == "pdp_ip";
      if (mobile || name.substr(0, 2) == "en") {
        const int64_t n[4] = {(int64_t)m.ifm_data.ifi_ibytes, (int64_t)m.ifm_data.ifi_ipackets,
                              (int64_t)m.ifm_data.ifi_obytes, (int64_t)m.ifm_data.ifi_opackets};
        for (int i = 0; i < 4; i++) {
          t.all[i] += n[i];
          if (mobile) t.mobile[i] += n[i];
        }
      }
    }
    at += head.ifm_msglen;
  }
  return t;
}

Traffic gTrafficAtStart;

// Where it is counted: it takes milliseconds, and the start does not wait for it.
dispatch_queue_t TrafficQueue() {
  static dispatch_queue_t q = dispatch_queue_create("andropkg.traffic", DISPATCH_QUEUE_SERIAL);
  return q;
}

jlongArray d_traffic(JNIEnv* env, jclass, jboolean since_start) {
  __block Traffic t;
  dispatch_sync(TrafficQueue(), ^{ t = CountTraffic(); });
  jlong n[8];
  for (int i = 0; i < 4; i++) {
    n[i] = t.all[i] - (since_start ? gTrafficAtStart.all[i] : 0);
    n[4 + i] = t.mobile[i] - (since_start ? gTrafficAtStart.mobile[i] : 0);
  }
  jlongArray a = env->NewLongArray(8);
  env->SetLongArrayRegion(a, 0, 8, n);
  return a;
}

#define M(name, sig, fn) \
  { const_cast<char*>(name), const_cast<char*>(sig), reinterpret_cast<void*>(fn) }
const JNINativeMethod kMethods[] = {
    M("traffic", "(Z)[J", d_traffic),
    M("clipCount", "()I", d_clipCount),
    M("clipKinds", "()I", d_clipKinds),
    M("clipText", "(Z)Ljava/lang/String;", d_clipText),
    M("clipImage", "()[B", d_clipImage),
    M("setClip", "(Ljava/lang/String;Ljava/lang/String;[BZ)I", d_setClip),
    M("hasVibrator", "()Z", d_hasVibrator),
    M("vibrate", "(I[FFF)V", d_vibrate),
    M("cancelVibration", "(I)V", d_cancelVibration),
    M("power", "()[I", d_power),
    M("keepScreenOn", "(Z)V", d_keepScreenOn),
    M("proximity", "(Z)V", d_proximity),
    M("brightness", "(F)V", d_brightness),
    M("biometry", "(Z)I", d_biometry),
    M("authenticate", "(ILjava/lang/String;Ljava/lang/String;Ljava/lang/String;Z)V", d_authenticate),
    M("cancelAuthentication", "()V", d_cancelAuthentication),
    M("lastLocation", "()[D", d_lastLocation),
    M("startLocation", "(ZD)V", d_startLocation),
    M("stopLocation", "()V", d_stopLocation),
    M("geocode", "(IDDLjava/lang/String;Ljava/lang/String;)V", d_geocode),
};
#undef M

}  // namespace

void andropkg_bind_device(JNIEnv* env, jclass c) {
  if (env->RegisterNatives(c, kMethods, sizeof kMethods / sizeof *kMethods) != JNI_OK) {
    env->ExceptionDescribe();
    env->ExceptionClear();
    return;
  }
  gCall.authenticated = env->GetStaticMethodID(c, "onAuthenticated", "(II)V");
  gCall.location = env->GetStaticMethodID(c, "onLocation", "([DJ)V");
  gCall.geocoded = env->GetStaticMethodID(c, "onGeocoded", "(I[Ljava/lang/String;[D)V");
  gCall.battery = env->GetStaticMethodID(c, "onBattery", "()V");
  gCall.clip = env->GetStaticMethodID(c, "onClipChanged", "()V");
  env->GetJavaVM(&gVm);
  gDevice = static_cast<jclass>(env->NewGlobalRef(c));
  dispatch_async(TrafficQueue(), ^{ gTrafficAtStart = CountTraffic(); });
#if TARGET_OS_IPHONE
  if (Pretend()) return;
  [NSNotificationCenter.defaultCenter addObserverForName:UIPasteboardChangedNotification object:nil queue:nil
                                              usingBlock:^(NSNotification*) {
    WithEnv([](JNIEnv* env) { env->CallStaticVoidMethod(gDevice, gCall.clip); });
  }];
#endif
}

// ---- the NDK's AThermal (libandroid): iOS's four states -------------------------------------------

#define EXPORT extern "C" __attribute__((visibility("default")))
typedef void (*AThermal_StatusCallback)(void* data, int status);

namespace {
struct ThermalListener {
  AThermal_StatusCallback fn;
  void* data;
  bool operator==(const ThermalListener& o) const { return fn == o.fn && data == o.data; }
};
struct ThermalManager {
  std::mutex lock;
  std::vector<ThermalListener> listeners;
};
ThermalManager& Thermals() {
  static ThermalManager* m = new ThermalManager();
  return *m;
}
int ThermalStatus() {  // PowerManager.THERMAL_STATUS_NONE, LIGHT, SEVERE, CRITICAL (PowerImpl.Thermal)
  static const int kStatus[] = {0, 1, 3, 4};
  return kStatus[MIN(MAX(NSInteger(NSProcessInfo.processInfo.thermalState), 0), 3)];
}
}  // namespace

EXPORT void* AThermal_acquireManager() { return &Thermals(); }
EXPORT void AThermal_releaseManager(void*) {}
EXPORT int AThermal_getCurrentThermalStatus(void* m) { return m ? ThermalStatus() : -1; }
EXPORT float AThermal_getThermalHeadroom(void*, int) { return NAN; }  // (not known: apps go by the status)
EXPORT int AThermal_registerThermalStatusListener(void* m, AThermal_StatusCallback fn, void* data) {
  if (m == nullptr || fn == nullptr) return EINVAL;
  static std::once_flag once;
  std::call_once(once, [] {
    [NSNotificationCenter.defaultCenter addObserverForName:NSProcessInfoThermalStateDidChangeNotification object:nil
                                                     queue:nil usingBlock:^(NSNotification*) {
      std::vector<ThermalListener> tell;
      {
        std::lock_guard<std::mutex> l(Thermals().lock);
        tell = Thermals().listeners;
      }
      for (const ThermalListener& t : tell) t.fn(t.data, ThermalStatus());
    }];
  });
  {
    std::lock_guard<std::mutex> l(Thermals().lock);
    ThermalListener it{fn, data};
    auto& all = Thermals().listeners;
    if (std::find(all.begin(), all.end(), it) != all.end()) return EINVAL;
    all.push_back(it);
  }
  int now = ThermalStatus();  // a new listener hears the state at once
  dispatch_async(dispatch_get_global_queue(QOS_CLASS_DEFAULT, 0), ^{ fn(data, now); });
  return 0;
}
EXPORT int AThermal_unregisterThermalStatusListener(void* m, AThermal_StatusCallback fn, void* data) {
  if (m == nullptr) return EINVAL;
  std::lock_guard<std::mutex> l(Thermals().lock);
  auto& all = Thermals().listeners;
  auto it = std::find(all.begin(), all.end(), ThermalListener{fn, data});
  if (it == all.end()) return EINVAL;
  all.erase(it);
  return 0;
}
