// andropkg: iOS's permissions for the camera and the microphone, as Android's.
#include "host_permissions.h"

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
std::atomic<bool> gTestAsked[2];

const char* TestValue(Kind kind) { return getenv(kind == kCamera ? "ANDROPKG_TEST_CAMERA" : "ANDROPKG_TEST_MIC"); }

AVMediaType MediaType(Kind kind) { return kind == kCamera ? AVMediaTypeVideo : AVMediaTypeAudio; }

void Answer(int kind) {
  JNIEnv* env = nullptr;
  bool attached = false;
  if (!gVm) return;
  if (gVm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK) {
    if (gVm->AttachCurrentThread(&env, nullptr) != JNI_OK) return;
    attached = true;
  }
  env->CallStaticVoidMethod(gClass, gOnAnswer, kind);
  if (env->ExceptionCheck()) {
    env->ExceptionDescribe();
    env->ExceptionClear();
  }
  if (attached) gVm->DetachCurrentThread();
}

jboolean p_allowed(JNIEnv*, jclass, jint kind) { return Allowed(static_cast<Kind>(kind)); }

void p_request(JNIEnv*, jclass, jint kind) {
  if (UseTest(static_cast<Kind>(kind))) {
    gTestAsked[kind] = true;
    Answer(kind);
    return;
  }
  [AVCaptureDevice requestAccessForMediaType:MediaType(static_cast<Kind>(kind)) completionHandler:^(BOOL) { Answer(kind); }];
}

}  // namespace

bool UseTest(Kind kind) {
#if TARGET_OS_IPHONE
  return TestValue(kind) != nullptr;
#else
  return true;
#endif
}

bool Allowed(Kind kind) {
  if (UseTest(kind)) {
    const char* v = TestValue(kind);
    return v == nullptr || strcmp(v, "ask") != 0 || gTestAsked[kind];
  }
  return [AVCaptureDevice authorizationStatusForMediaType:MediaType(kind)] == AVAuthorizationStatusAuthorized;
}

bool AllowedOrAsk(Kind kind) {
  if (Allowed(kind)) return true;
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
      {const_cast<char*>("nativeRequest"), const_cast<char*>("(I)V"), reinterpret_cast<void*>(p_request)},
  };
  if (env->RegisterNatives(c, kMethods, 2) != JNI_OK) {
    env->ExceptionClear();
    return;
  }
  gClass = static_cast<jclass>(env->NewGlobalRef(c));
  gOnAnswer = env->GetStaticMethodID(c, "onAnswer", "(I)V");
}
