// andropkg: natives of framework classes that stand for hardware or kernel facilities iOS doesn't
// give an app: hints for the CPU governor, USB, hardware services behind /dev/hwbinder, predicted
// touches. Each answers as on an Android device that has none of it; what their classes need to load
// at all (finalizers, name formats) is there.
#include <jni.h>
#include <stdint.h>
#include <stdio.h>

#include <iterator>

#include "../media/jni_defaults.h"
#include "jni_util.h"

#define M(name, sig, fn) {name, sig, reinterpret_cast<void*>(fn)}

// ndk_android.cc
struct APerformanceHintManager;
struct APerformanceHintSession;
extern "C" APerformanceHintManager* APerformanceHint_getManager();
extern "C" APerformanceHintSession* APerformanceHint_createSession(APerformanceHintManager*, const int32_t*, size_t,
                                                                   int64_t);
extern "C" int64_t APerformanceHint_getPreferredUpdateRateNanos(APerformanceHintManager*);

namespace {

// The finalizer of native objects that are never made.
void FreeNothing(void*) {}
jlong Destructor(JNIEnv*, jclass) { return static_cast<jlong>(reinterpret_cast<uintptr_t>(FreeNothing)); }

// android.hardware.OverlayProperties: what the display's hardware layers can do (nothing is told).
const JNINativeMethod kOverlayProperties[] = {M("nGetDestructor", "()J", Destructor)};

// android.os.PerformanceHintManager: as with a power HAL that has no hint sessions, createHintSession()
// gives null.
jlong perf_acquire(JNIEnv*, jclass) { return reinterpret_cast<jlong>(APerformanceHint_getManager()); }
jlong perf_rate(JNIEnv*, jclass, jlong manager) {
  return APerformanceHint_getPreferredUpdateRateNanos(reinterpret_cast<APerformanceHintManager*>(manager));
}
jlong perf_create(JNIEnv*, jclass, jlong manager, jintArray, jlong target) {
  return reinterpret_cast<jlong>(
      APerformanceHint_createSession(reinterpret_cast<APerformanceHintManager*>(manager), nullptr, 0, target));
}
const JNINativeMethod kPerformanceHint[] = {
    M("nativeAcquireManager", "()J", perf_acquire),
    M("nativeGetPreferredUpdateRateNanos", "(J)J", perf_rate),
    M("nativeCreateSession", "(J[IJ)J", perf_create),
};

// android.hardware.usb.UsbDevice: a device's number and its name are two spellings of the same.
jint usb_id(JNIEnv* env, jclass, jstring name) {
  int bus = 0, dev = 0;
  if (name != nullptr) {
    const char* n = env->GetStringUTFChars(name, nullptr);
    sscanf(n, "/dev/bus/usb/%d/%d", &bus, &dev);
    env->ReleaseStringUTFChars(name, n);
  }
  return bus * 1000 + dev;
}
jstring usb_name(JNIEnv* env, jclass, jint id) {
  char name[48];
  snprintf(name, sizeof name, "/dev/bus/usb/%03d/%03d", id / 1000, id % 1000);
  return env->NewStringUTF(name);
}
const JNINativeMethod kUsbDevice[] = {
    M("native_get_device_id", "(Ljava/lang/String;)I", usb_id),
    M("native_get_device_name", "(I)Ljava/lang/String;", usb_name),
};

// android.os.HwBinder: no hardware service is registered. (MediaCas, the radio and others ask, and take
// this exception for "not on this device".)
jobject hw_none(JNIEnv* env, jclass) {
  env->ThrowNew(env->FindClass("java/util/NoSuchElementException"), "no hardware services");
  return nullptr;
}
const JNINativeMethod kHwBinder[] = {
    M("native_init", "()J", Destructor),
    M("getService", "(Ljava/lang/String;Ljava/lang/String;Z)Landroid/os/IHwBinder;", hw_none),
    M("getService", "(Ljava/lang/String;Ljava/lang/String;)Landroid/os/IHwBinder;", hw_none),
};
const JNINativeMethod kHwObject[] = {M("native_init", "()J", Destructor)};

// android.view.MotionPredictor: never available.
jlong mp_new(JNIEnv*, jclass, jint) { return 1; }
const JNINativeMethod kMotionPredictor[] = {
    M("nativeInitialize", "(I)J", mp_new),
    M("nativeGetNativeMotionPredictorFinalizer", "()J", Destructor),
};

// android.drm.DrmManagerClient (OMA's forward lock of the 2000s): no agent knows any format.
jint drm_new(JNIEnv*, jobject) { return 1; }
jint drm_error(JNIEnv*, jobject) { return -2000; /* ERROR_UNKNOWN */ }
jint drm_rights(JNIEnv*, jobject) { return 1; /* RIGHTS_INVALID */ }
jobjectArray drm_agents(JNIEnv* env, jobject, jint) {
  return env->NewObjectArray(0, env->FindClass("android/drm/DrmSupportInfo"), nullptr);
}
jstring drm_mime(JNIEnv* env, jobject, jint, jstring, jobject) { return env->NewStringUTF(""); }
const JNINativeMethod kDrmManager[] = {
    M("_initialize", "()I", drm_new),
    M("_getAllSupportInfo", "(I)[Landroid/drm/DrmSupportInfo;", drm_agents),
    M("_getOriginalMimeType", "(ILjava/lang/String;Ljava/io/FileDescriptor;)Ljava/lang/String;", drm_mime),
    M("_checkRightsStatus", "(ILjava/lang/String;I)I", drm_rights),
    M("_saveRights", "(ILandroid/drm/DrmRights;Ljava/lang/String;Ljava/lang/String;)I", drm_error),
    M("_removeRights", "(ILjava/lang/String;)I", drm_error),
    M("_openConvertSession", "(ILjava/lang/String;)I", drm_error),
};

}  // namespace

void andropkg_load_drm_manager(JNIEnv* env) {
  andropkg_media::RegisterNativeDefaults(env, "android/drm/DrmManagerClient");
  andropkg_media::RegisterDeclared(env, "android/drm/DrmManagerClient", kDrmManager, std::size(kDrmManager));
}

/// (MediaParser is all Java; its one native tells the statistics service what was played.)
void andropkg_load_media_parser(JNIEnv* env) {
  andropkg_media::RegisterNativeDefaults(env, "android/media/MediaParser");
}

namespace android {
int register_andropkg_absent_devices(JNIEnv* env) {
  using andropkg::RegisterIfDeclared;
  const struct {
    const char* name;
    const JNINativeMethod* methods;
    size_t count;
  } kClasses[] = {
      {"android/hardware/OverlayProperties", kOverlayProperties, std::size(kOverlayProperties)},
      {"android/os/PerformanceHintManager", kPerformanceHint, std::size(kPerformanceHint)},
      {"android/hardware/usb/UsbDevice", kUsbDevice, std::size(kUsbDevice)},
      {"android/hardware/usb/UsbDeviceConnection", nullptr, 0},
      {"android/hardware/usb/UsbRequest", nullptr, 0},
      {"android/os/HwBinder", kHwBinder, std::size(kHwBinder)},
      {"android/os/HwRemoteBinder", kHwObject, std::size(kHwObject)},
      {"android/os/HwParcel", kHwObject, std::size(kHwObject)},
      {"android/os/HwBlob", kHwObject, std::size(kHwObject)},
      {"android/view/MotionPredictor", kMotionPredictor, std::size(kMotionPredictor)},
  };
  for (const auto& c : kClasses) {
    andropkg_media::RegisterNativeDefaults(env, c.name);
    if (c.count) RegisterIfDeclared(env, c.name, c.methods, static_cast<int>(c.count));
  }
  return 0;
}
}  // namespace android
