// andropkg: NDK platform APIs (libandroid / libjnigraphics) implemented in the runtime.
//
// Android code calls these by name (ndk-libs resolves libandroid/libjnigraphics/libnativewindow
// symbols to the runtime's): plain C functions, so the Darwin build has the right ABI. AAsset*
// and AConfiguration* are AOSP's own (frameworks/base/native/android); this file adds the
// rest that the framework pieces here can back.
#include "bionic_availability.h"
#include <android/bitmap.h>
#include <android/graphics/bitmap.h>
#include <android/looper.h>
#include <android/permission_manager.h>
#include <android/storage_manager.h>
#include <android_runtime/AndroidRuntime.h>
#include <errno.h>
#include <fcntl.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>
#include <utils/Log.h>
#include <utils/Looper.h>

#include <string>
#include <thread>

#define EXPORT extern "C" __attribute__((visibility("default")))

using android::Looper;
using android::sp;

// ---- ALooper -------------------------------------------------------------------------------------

static Looper* L(ALooper* l) { return reinterpret_cast<Looper*>(l); }

EXPORT ALooper* ALooper_forThread() { return reinterpret_cast<ALooper*>(Looper::getForThread().get()); }
EXPORT ALooper* ALooper_prepare(int opts) {
  return reinterpret_cast<ALooper*>(Looper::prepare(opts).get());
}
EXPORT void ALooper_acquire(ALooper* l) { L(l)->incStrong(reinterpret_cast<void*>(ALooper_acquire)); }
EXPORT void ALooper_release(ALooper* l) { L(l)->decStrong(reinterpret_cast<void*>(ALooper_acquire)); }
EXPORT int ALooper_pollOnce(int timeoutMillis, int* outFd, int* outEvents, void** outData) {
  sp<Looper> looper = Looper::getForThread();
  if (looper == nullptr) return ALOOPER_POLL_ERROR;
  return looper->pollOnce(timeoutMillis, outFd, outEvents, outData);
}
EXPORT int ALooper_pollAll(int timeoutMillis, int* outFd, int* outEvents, void** outData) {
  sp<Looper> looper = Looper::getForThread();
  if (looper == nullptr) return ALOOPER_POLL_ERROR;
  return looper->pollAll(timeoutMillis, outFd, outEvents, outData);
}
EXPORT void ALooper_wake(ALooper* l) { L(l)->wake(); }
EXPORT int ALooper_addFd(ALooper* l, int fd, int ident, int events, ALooper_callbackFunc callback, void* data) {
  return L(l)->addFd(fd, ident, events, callback, data);
}
EXPORT int ALooper_removeFd(ALooper* l, int fd) { return L(l)->removeFd(fd); }

// ---- AndroidBitmap (libjnigraphics) over hwui's ABitmap ------------------------------------------

EXPORT int AndroidBitmap_getInfo(JNIEnv* env, jobject jbitmap, AndroidBitmapInfo* info) {
  if (env == nullptr || jbitmap == nullptr) return ANDROID_BITMAP_RESULT_BAD_PARAMETER;
  ABitmap* b = ABitmap_acquireBitmapFromJava(env, jbitmap);
  if (b == nullptr) return ANDROID_BITMAP_RESULT_JNI_EXCEPTION;
  if (info) *info = ABitmap_getInfo(b);
  ABitmap_releaseRef(b);
  return ANDROID_BITMAP_RESULT_SUCCESS;
}

EXPORT int32_t AndroidBitmap_getDataSpace(JNIEnv* env, jobject jbitmap) {
  ABitmap* b = env && jbitmap ? ABitmap_acquireBitmapFromJava(env, jbitmap) : nullptr;
  if (b == nullptr) return 0;  // ADATASPACE_UNKNOWN
  int32_t ds = ABitmap_getDataSpace(b);
  ABitmap_releaseRef(b);
  return ds;
}

EXPORT int AndroidBitmap_lockPixels(JNIEnv* env, jobject jbitmap, void** addr) {
  if (env == nullptr || jbitmap == nullptr) return ANDROID_BITMAP_RESULT_BAD_PARAMETER;
  ABitmap* b = ABitmap_acquireBitmapFromJava(env, jbitmap);  // the reference is the lock
  void* pixels = b ? ABitmap_getPixels(b) : nullptr;
  if (pixels == nullptr) {
    if (b) ABitmap_releaseRef(b);
    return ANDROID_BITMAP_RESULT_JNI_EXCEPTION;
  }
  if (addr) *addr = pixels;
  return ANDROID_BITMAP_RESULT_SUCCESS;
}

EXPORT int AndroidBitmap_unlockPixels(JNIEnv* env, jobject jbitmap) {
  if (env == nullptr || jbitmap == nullptr) return ANDROID_BITMAP_RESULT_BAD_PARAMETER;
  ABitmap* b = ABitmap_acquireBitmapFromJava(env, jbitmap);
  if (b == nullptr) return ANDROID_BITMAP_RESULT_JNI_EXCEPTION;
  ABitmap_notifyPixelsChanged(b);
  ABitmap_releaseRef(b);  // this call's reference
  ABitmap_releaseRef(b);  // the lock's
  return ANDROID_BITMAP_RESULT_SUCCESS;
}

EXPORT int AndroidBitmap_getHardwareBuffer(JNIEnv* env, jobject jbitmap, AHardwareBuffer** out) {
  if (env == nullptr || jbitmap == nullptr || out == nullptr) return ANDROID_BITMAP_RESULT_BAD_PARAMETER;
  ABitmap* b = ABitmap_acquireBitmapFromJava(env, jbitmap);
  *out = b ? ABitmap_getHardwareBuffer(b) : nullptr;  // (null: a mutable bitmap)
  if (b) ABitmap_releaseRef(b);
  return *out ? ANDROID_BITMAP_RESULT_SUCCESS : ANDROID_BITMAP_RESULT_BAD_PARAMETER;
}

// ---- ATrace (libandroid): no systrace here ---------------------------------------------------

EXPORT void ATrace_beginSection(const char*) {}
EXPORT void ATrace_endSection() {}
EXPORT bool ATrace_isEnabled() { return false; }
EXPORT void ATrace_beginAsyncSection(const char*, int32_t) {}
EXPORT void ATrace_endAsyncSection(const char*, int32_t) {}
EXPORT void ATrace_setCounter(const char*, int64_t) {}

// ---- ASharedMemory: an unlinked temporary file stands in for ashmem -----------------------------

EXPORT int ASharedMemory_create(const char*, size_t size) {
  char path[1024];
  const char* tmp = getenv("TMPDIR");
  snprintf(path, sizeof path, "%s/andropkg-ashmem-XXXXXX", tmp ? tmp : "/tmp");
  int fd = mkstemp(path);
  if (fd < 0) return -1;
  unlink(path);
  if (ftruncate(fd, static_cast<off_t>(size)) != 0) {
    close(fd);
    return -1;
  }
  return fd;
}
EXPORT size_t ASharedMemory_getSize(int fd) {
  struct stat st;
  return fstat(fd, &st) == 0 ? static_cast<size_t>(st.st_size) : 0;
}
EXPORT int ASharedMemory_setProt(int, int) { return 0; }
EXPORT int ASharedMemory_dupFromJava(JNIEnv* env, jobject sharedMemory) {
  jclass c = env->GetObjectClass(sharedMemory);
  jmethodID getFd = env->GetMethodID(c, "getFd", "()I");
  env->DeleteLocalRef(c);
  if (getFd == nullptr) {
    env->ExceptionClear();
    return -1;
  }
  int fd = env->CallIntMethodA(sharedMemory, getFd, nullptr);
  return fd >= 0 ? fcntl(fd, F_DUPFD_CLOEXEC, 0) : -1;
}

// ---- APermissionManager: the app's own permissions, as Context.checkPermission says ------------

EXPORT int32_t APermissionManager_checkPermission(const char* permission, pid_t pid, uid_t uid, int32_t* out) {
  if (permission == nullptr || out == nullptr) return PERMISSION_MANAGER_STATUS_ERROR_UNKNOWN;
  JavaVM* vm = android::AndroidRuntime::getJavaVM();
  JNIEnv* env = android::AndroidRuntime::getJNIEnv();
  bool attached = env == nullptr;
  if (attached && (vm == nullptr || vm->AttachCurrentThread(&env, nullptr) != JNI_OK))
    return PERMISSION_MANAGER_STATUS_SERVICE_UNAVAILABLE;
  int32_t status = PERMISSION_MANAGER_STATUS_SERVICE_UNAVAILABLE;
  env->PushLocalFrame(8);
  jclass at = env->FindClass("android/app/ActivityThread");
  jmethodID current = at ? env->GetStaticMethodID(at, "currentApplication", "()Landroid/app/Application;") : nullptr;
  jobject app = current ? env->CallStaticObjectMethod(at, current) : nullptr;
  if (app != nullptr) {
    jmethodID check = env->GetMethodID(env->GetObjectClass(app), "checkPermission", "(Ljava/lang/String;II)I");
    *out = env->CallIntMethod(app, check, env->NewStringUTF(permission), static_cast<jint>(pid), static_cast<jint>(uid));
    status = PERMISSION_MANAGER_STATUS_OK;
  }
  if (env->ExceptionCheck()) {
    env->ExceptionClear();
    status = PERMISSION_MANAGER_STATUS_ERROR_UNKNOWN;
  }
  env->PopLocalFrame(nullptr);
  if (attached) vm->DetachCurrentThread();
  return status;
}

// ---- APerformanceHint: as on a device whose power HAL has no hints ---------------------------------

struct APerformanceHintManager;
struct APerformanceHintSession;
EXPORT APerformanceHintManager* APerformanceHint_getManager() {
  static char it;
  return reinterpret_cast<APerformanceHintManager*>(&it);
}
EXPORT APerformanceHintSession* APerformanceHint_createSession(APerformanceHintManager*, const int32_t*, size_t,
                                                               int64_t) {
  return nullptr;
}
EXPORT int64_t APerformanceHint_getPreferredUpdateRateNanos(APerformanceHintManager*) { return -1; }
EXPORT int APerformanceHint_updateTargetWorkDuration(APerformanceHintSession*, int64_t) { return EINVAL; }
EXPORT int APerformanceHint_reportActualWorkDuration(APerformanceHintSession*, int64_t) { return EINVAL; }
EXPORT int APerformanceHint_setThreads(APerformanceHintSession*, const pid_t*, size_t) { return EINVAL; }
EXPORT void APerformanceHint_closeSession(APerformanceHintSession*) {}

// ---- AStorageManager: OBB files are read (AObbScanner_getObbInfo), a file system inside one can't be
// mounted. Apps then fall back to their own copy of the data or say so.

EXPORT AStorageManager* AStorageManager_new() {
  static char it;
  return reinterpret_cast<AStorageManager*>(&it);
}
EXPORT void AStorageManager_delete(AStorageManager*) {}
EXPORT void AStorageManager_mountObb(AStorageManager*, const char* file, const char*, AStorageManager_obbCallbackFunc fn,
                                     void* data) {
  ALOGW("andropkg: no mounting of OBB file systems (%s)", file ? file : "");
  if (fn == nullptr) return;
  std::string name = file ? file : "";
  std::thread([=] { fn(name.c_str(), AOBB_STATE_ERROR_COULD_NOT_MOUNT, data); }).detach();
}
EXPORT void AStorageManager_unmountObb(AStorageManager*, const char* file, int, AStorageManager_obbCallbackFunc fn,
                                       void* data) {
  if (fn == nullptr) return;
  std::string name = file ? file : "";
  std::thread([=] { fn(name.c_str(), AOBB_STATE_ERROR_NOT_MOUNTED, data); }).detach();
}
EXPORT int AStorageManager_isObbMounted(AStorageManager*, const char*) { return 0; }
EXPORT const char* AStorageManager_getMountedObbPath(AStorageManager*, const char*) { return nullptr; }
