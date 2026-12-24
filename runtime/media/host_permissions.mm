// andropkg: iOS's permissions for camera, microphone, location, notifications and Bluetooth, as Android's.
#include "host_permissions.h"
#include "attached_env.h"

#import <AVFoundation/AVFoundation.h>
#include <TargetConditionals.h>
#include <stdlib.h>
#include <string.h>

#include <atomic>

namespace andropkg_permissions {
namespace {

JavaVM* gVm;
jclass gClass;
jmethodID gOnAnswer;  // static void onAnswer(int kind)
std::atomic<bool> gTestAsked[kKinds];

const char* TestValue(Kind kind) { return getenv(kind == kCamera ? "ANDROPKG_TEST_CAMERA" : "ANDROPKG_TEST_MIC"); }

bool IsLocation(Kind kind) { return kind == kLocation || kind == kPreciseLocation; }

AVMediaType MediaType(Kind kind) { return kind == kCamera ? AVMediaTypeVideo : AVMediaTypeAudio; }

void Answer(int kind) {
  AttachedEnv env(gVm);
  if (env) env->CallStaticVoidMethod(gClass, gOnAnswer, kind);
}

jboolean p_allowed(JNIEnv*, jclass, jint kind) { return Allowed(static_cast<Kind>(kind)); }
// (asked only for these two: HostPermissions)
jboolean p_denied(JNIEnv*, jclass, jint kind) {
  return (kind == kNotifications && andropkg_notifications_denied()) || (kind == kBluetooth && andropkg_bluetooth_denied());
}

void p_request(JNIEnv*, jclass, jint kind) {
  if (kind == kNotifications) return andropkg_notifications_ask();
  if (kind == kBluetooth) return andropkg_bluetooth_ask();
  if (kind == kSpeech) return andropkg_speech_ask();
  if (kind == kContacts) return andropkg_contacts_ask();
  if (kind == kCalendar) return andropkg_calendar_ask();
  if (IsLocation(static_cast<Kind>(kind))) {
    andropkg_location_ask(static_cast<Kind>(kind));
    return;
  }
  if (UseTest(static_cast<Kind>(kind))) {
    gTestAsked[kind] = true;
    Answer(kind);
    return;
  }
  [AVCaptureDevice requestAccessForMediaType:MediaType(static_cast<Kind>(kind)) completionHandler:^(BOOL) { Answer(kind); }];
}

}  // namespace

void Answered(Kind kind) { Answer(kind); }

bool UseTest(Kind kind) {
#if TARGET_OS_IPHONE
  return TestValue(kind) != nullptr;
#else
  return true;
#endif
}

bool Allowed(Kind kind) {
  if (kind == kNotifications) return andropkg_notifications_allowed();
  if (kind == kBluetooth) return andropkg_bluetooth_allowed();
  if (kind == kSpeech) return andropkg_speech_allowed();
  if (kind == kContacts) return andropkg_contacts_allowed();
  if (kind == kCalendar) return andropkg_calendar_allowed();
  if (IsLocation(kind)) return andropkg_location_allowed(kind == kPreciseLocation);
  if (UseTest(kind)) {
    const char* v = TestValue(kind);
    return v == nullptr || strcmp(v, "ask") != 0 || gTestAsked[kind];
  }
  return [AVCaptureDevice authorizationStatusForMediaType:MediaType(kind)] == AVAuthorizationStatusAuthorized;
}

bool AllowedOrAsk(Kind kind) {
  if (Allowed(kind)) return true;
  if (kind == kNotifications || kind == kBluetooth || kind == kSpeech || kind == kContacts || kind == kCalendar) return false;  // (asked for with the first one, or the first use)
  if (IsLocation(kind)) {
    andropkg_location_ask(kind);
    return false;
  }
  if (!UseTest(kind) &&
      [AVCaptureDevice authorizationStatusForMediaType:MediaType(kind)] == AVAuthorizationStatusNotDetermined) {
    [AVCaptureDevice requestAccessForMediaType:MediaType(kind) completionHandler:^(BOOL) {}];
  }
  return false;
}

}  // namespace andropkg_permissions

void andropkg_bind_permissions(JNIEnv* env, jclass c) {
  using namespace andropkg_permissions;
  env->GetJavaVM(&gVm);
  static const JNINativeMethod kMethods[] = {
      {const_cast<char*>("nativeAllowed"), const_cast<char*>("(I)Z"), reinterpret_cast<void*>(p_allowed)},
      {const_cast<char*>("nativeDenied"), const_cast<char*>("(I)Z"), reinterpret_cast<void*>(p_denied)},
      {const_cast<char*>("nativeRequest"), const_cast<char*>("(I)V"), reinterpret_cast<void*>(p_request)},
  };
  if (env->RegisterNatives(c, kMethods, 3) != JNI_OK) {
    env->ExceptionClear();
    return;
  }
  gClass = static_cast<jclass>(env->NewGlobalRef(c));
  gOnAnswer = env->GetStaticMethodID(c, "onAnswer", "(I)V");
}
