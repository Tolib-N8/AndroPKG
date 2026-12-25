// andropkg: framework natives whose subsystem doesn't exist in a single iOS process. Each
// answers the way a device without that feature would.
#include <errno.h>
#include <mach/mach.h>
#include <malloc/malloc.h>
#include <fcntl.h>
#include <jni.h>
#include <sys/event.h>
#include <unistd.h>

#include <algorithm>
#include <string>
#include <utility>

#include "jni_util.h"

#define M(name, sig, fn) {name, sig, reinterpret_cast<void*>(fn)}
#define N(arr) static_cast<int>(sizeof arr / sizeof arr[0])

namespace {

// android.os.GraphicsEnvironment: GPU driver/layer selection (libgraphicsenv). There's one
// driver (the host's), no debug layers, no ANGLE switching.
jboolean ge_isDebuggable(JNIEnv*, jclass) { return JNI_FALSE; }
void ge_SS(JNIEnv*, jclass, jstring, jstring) {}
void ge_setGpuStats(JNIEnv*, jclass, jstring, jstring, jlong, jlong, jstring, jint) {}
jboolean ge_setInjectLayersPrSetDumpable(JNIEnv*, jclass) { return JNI_FALSE; }
void ge_setAngleInfo(JNIEnv*, jclass, jstring, jboolean, jstring, jobjectArray) {}
void ge_setLayerPaths(JNIEnv*, jclass, jobject, jstring) {}
void ge_S(JNIEnv*, jclass, jstring) {}
void ge_V(JNIEnv*, jclass) {}
void ge_Z(JNIEnv*, jclass, jboolean) {}

const JNINativeMethod kGraphicsEnvironment[] = {
    M("isDebuggable", "()Z", ge_isDebuggable),
    M("setDriverPathAndSphalLibraries", "(Ljava/lang/String;Ljava/lang/String;)V", ge_SS),
    M("setGpuStats", "(Ljava/lang/String;Ljava/lang/String;JJLjava/lang/String;I)V", ge_setGpuStats),
    M("setInjectLayersPrSetDumpable", "()Z", ge_setInjectLayersPrSetDumpable),
    M("nativeSetAngleInfo", "(Ljava/lang/String;ZLjava/lang/String;[Ljava/lang/String;)V", ge_setAngleInfo),
    M("setLayerPaths", "(Ljava/lang/ClassLoader;Ljava/lang/String;)V", ge_setLayerPaths),
    M("setDebugLayers", "(Ljava/lang/String;)V", ge_S),
    M("setDebugLayersGLES", "(Ljava/lang/String;)V", ge_S),
    M("hintActivityLaunch", "()V", ge_V),
    M("nativeToggleAngleAsSystemDriver", "(Z)V", ge_Z),
    M("setAngleInfo", "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;[Ljava/lang/String;)V", ge_V),
    M("getShouldUseAngle", "(Ljava/lang/String;)Z", ge_isDebuggable),
};

// android.app.Activity: what the dynamic linker had to say about a debuggable app's libraries.
jstring ac_getDlWarning(JNIEnv*, jobject) { return nullptr; }
const JNINativeMethod kActivity[] = {M("getDlWarning", "()Ljava/lang/String;", ac_getDlWarning)};

// android.app.ActivityThread: heap profiling after a zygote fork (there is no zygote) and the
// purge of hwui caches between activities (nothing cached outside the renderer).
const JNINativeMethod kActivityThread[] = {
    M("nPurgePendingResources", "()V", ge_V),
    M("nInitZygoteChildHeapProfiling", "()V", ge_V),
};

// android.os.FileObserver: inotify on Linux, kqueue vnode events here. kqueue reports changes
// to a watched file or directory but not which entry changed, so events carry a null path.
int fo_init(JNIEnv*, jobject) { return kqueue(); }

void fo_observe(JNIEnv* env, jobject thiz, jint kq) {
  jclass c = env->GetObjectClass(thiz);
  jmethodID onEvent = env->GetMethodID(c, "onEvent", "(IIILjava/lang/String;)V");
  env->DeleteLocalRef(c);
  struct kevent ev[16];
  for (;;) {
    int n = kevent(kq, nullptr, 0, ev, 16, nullptr);
    if (n < 0) {
      if (errno == EINTR) continue;
      return;
    }
    for (int i = 0; i < n; i++) {
      unsigned f = ev[i].fflags;
      int mask = 0;
      if (f & (NOTE_WRITE | NOTE_EXTEND)) mask |= 0x2;  // MODIFY
      if (f & NOTE_ATTRIB) mask |= 0x4;                 // ATTRIB
      if (f & NOTE_DELETE) mask |= 0x400;               // DELETE_SELF
      if (f & NOTE_RENAME) mask |= 0x800;               // MOVE_SELF
      if (mask == 0) continue;
      env->CallVoidMethod(thiz, onEvent, static_cast<jint>(ev[i].ident), mask, 0, nullptr);
      if (env->ExceptionCheck()) env->ExceptionClear();
    }
  }
}

void fo_startWatching(JNIEnv* env, jobject, jint kq, jobjectArray paths, jint, jintArray wfds) {
  for (jsize i = 0, n = env->GetArrayLength(paths); i < n; i++) {
    jint wfd = -1;
    if (auto js = static_cast<jstring>(env->GetObjectArrayElement(paths, i))) {
      const char* p = env->GetStringUTFChars(js, nullptr);
      wfd = open(p, O_EVTONLY | O_CLOEXEC);
      env->ReleaseStringUTFChars(js, p);
      env->DeleteLocalRef(js);
    }
    if (wfd >= 0) {
      struct kevent ev;
      EV_SET(&ev, wfd, EVFILT_VNODE, EV_ADD | EV_CLEAR,
             NOTE_WRITE | NOTE_EXTEND | NOTE_ATTRIB | NOTE_DELETE | NOTE_RENAME, 0, nullptr);
      if (kevent(kq, &ev, 1, nullptr, 0, nullptr) != 0) {
        close(wfd);
        wfd = -1;
      }
    }
    env->SetIntArrayRegion(wfds, i, 1, &wfd);
  }
}

void fo_stopWatching(JNIEnv* env, jobject, jint, jintArray wfds) {
  jsize n = env->GetArrayLength(wfds);
  for (jsize i = 0; i < n; i++) {
    jint wfd;
    env->GetIntArrayRegion(wfds, i, 1, &wfd);
    if (wfd >= 0) close(wfd);  // closing the fd removes its kevent
  }
}

const JNINativeMethod kFileObserverThread[] = {
    M("init", "()I", fo_init),
    M("observe", "(I)V", fo_observe),
    M("startWatching", "(I[Ljava/lang/String;I[I)V", fo_startWatching),
    M("stopWatching", "(I[I)V", fo_stopWatching),
};

// android.os.incremental.IncrementalManager (libservices.core on a device): no incremental file
// system, so no file is incremental and none has a v4 signature (ApkSignatureVerifier then reads
// the v3/v2/v1 signatures, as for any installed APK).
jboolean im_false(JNIEnv*, jclass) { return JNI_FALSE; }
jboolean im_isIncrementalFd(JNIEnv*, jclass, jint) { return JNI_FALSE; }
jboolean im_isIncrementalPath(JNIEnv*, jclass, jstring) { return JNI_FALSE; }
jbyteArray im_unsafeGetFileSignature(JNIEnv*, jclass, jstring) { return nullptr; }

const JNINativeMethod kIncrementalManager[] = {
    M("nativeIsEnabled", "()Z", im_false),
    M("nativeIsV2Available", "()Z", im_false),
    M("nativeIsIncrementalFd", "(I)Z", im_isIncrementalFd),
    M("nativeIsIncrementalPath", "(Ljava/lang/String;)Z", im_isIncrementalPath),
    M("nativeUnsafeGetFileSignature", "(Ljava/lang/String;)[B", im_unsafeGetFileSignature),
};

// android.os.Debug (android_os_Debug.cpp reads /proc and mallinfo): the native heap from
// Darwin's malloc zones, the process footprint from task_info. Apps show these (Mindustry's
// HUD) or log them.
malloc_statistics_t HeapStats() {
  malloc_statistics_t st = {};
  malloc_zone_statistics(nullptr, &st);  // all zones
  return st;
}
jlong dbg_heapSize(JNIEnv*, jclass) { return static_cast<jlong>(HeapStats().size_allocated); }
jlong dbg_heapAllocated(JNIEnv*, jclass) { return static_cast<jlong>(HeapStats().size_in_use); }
jlong dbg_heapFree(JNIEnv*, jclass) {
  malloc_statistics_t st = HeapStats();
  return static_cast<jlong>(st.size_allocated - st.size_in_use);
}
jlong FootprintKb() {
  task_vm_info_data_t info = {};
  mach_msg_type_number_t count = TASK_VM_INFO_COUNT;
  if (task_info(mach_task_self(), TASK_VM_INFO, reinterpret_cast<task_info_t>(&info), &count) != KERN_SUCCESS) {
    return 0;
  }
  return static_cast<jlong>(info.phys_footprint / 1024);
}
jlong dbg_getPss(JNIEnv*, jclass) { return FootprintKb(); }
jlong dbg_getRss(JNIEnv*, jclass) { return FootprintKb(); }
jlong dbg_getPssPid(JNIEnv* env, jclass, jint, jlongArray uss, jlongArray memtrack) {
  jlong kb = FootprintKb();
  if (uss != nullptr && env->GetArrayLength(uss) > 0) env->SetLongArrayRegion(uss, 0, 1, &kb);
  return kb;
}
jlong dbg_getRssPid(JNIEnv*, jclass, jint, jlongArray) { return FootprintKb(); }
// The Java heap, malloc's, and the rest of the footprint. (All of it is this process's own.)
void dbg_getMemoryInfo(JNIEnv* env, jclass, jobject info) {
  jclass runtime = env->FindClass("java/lang/Runtime");
  jobject r = env->CallStaticObjectMethod(runtime, env->GetStaticMethodID(runtime, "getRuntime", "()Ljava/lang/Runtime;"));
  jlong java = env->CallLongMethod(r, env->GetMethodID(runtime, "totalMemory", "()J")) -
               env->CallLongMethod(r, env->GetMethodID(runtime, "freeMemory", "()J"));
  const jint dalvik = static_cast<jint>(java / 1024), native = static_cast<jint>(HeapStats().size_in_use / 1024);
  const jint other = std::max<jint>(static_cast<jint>(FootprintKb()) - dalvik - native, 0);
  jclass c = env->GetObjectClass(info);
  const std::pair<const char*, jint> kParts[] = {{"dalvik", dalvik}, {"native", native}, {"other", other}};
  for (const auto& [part, kb] : kParts) {
    for (const char* kind : {"Pss", "PrivateDirty", "Rss"}) {
      env->SetIntField(info, env->GetFieldID(c, (std::string(part) + kind).c_str(), "I"), kb);
    }
  }
}
jboolean dbg_getMemoryInfoPid(JNIEnv* env, jclass c, jint pid, jobject info) {
  if (pid != getpid()) return JNI_FALSE;
  dbg_getMemoryInfo(env, c, info);
  return JNI_TRUE;
}
void dbg_getMemInfo(JNIEnv*, jclass, jlongArray) {}
jlong dbg_minusOne(JNIEnv*, jclass) { return -1; }
jboolean dbg_false(JNIEnv*, jclass) { return JNI_FALSE; }
jint dbg_zero(JNIEnv*, jclass) { return 0; }
void dbg_nothing(JNIEnv*, jclass) {}
jstring dbg_unreachable(JNIEnv* env, jclass, jint, jboolean) { return env->NewStringUTF(""); }

const JNINativeMethod kDebug[] = {
    M("getNativeHeapSize", "()J", dbg_heapSize),
    M("getNativeHeapAllocatedSize", "()J", dbg_heapAllocated),
    M("getNativeHeapFreeSize", "()J", dbg_heapFree),
    M("getPss", "()J", dbg_getPss),
    M("getRss", "()J", dbg_getRss),
    M("getPss", "(I[J[J)J", dbg_getPssPid),
    M("getRss", "(I[J)J", dbg_getRssPid),
    M("getMemoryInfo", "(Landroid/os/Debug$MemoryInfo;)V", dbg_getMemoryInfo),
    M("getMemoryInfo", "(ILandroid/os/Debug$MemoryInfo;)Z", dbg_getMemoryInfoPid),
    M("getMemInfo", "([J)V", dbg_getMemInfo),
    M("getZramFreeKb", "()J", dbg_minusOne),
    M("isVmapStack", "()Z", dbg_false),
    // (No binder driver: its counters stay where they start.)
    M("getBinderSentTransactions", "()I", dbg_zero),
    M("getBinderReceivedTransactions", "()I", dbg_zero),
    M("getBinderLocalObjectCount", "()I", dbg_zero),
    M("getBinderProxyObjectCount", "()I", dbg_zero),
    M("getBinderDeathObjectCount", "()I", dbg_zero),
    // (Of kernel and GPU memory a device without these drivers answers -1; there are no dumps.)
    M("getIonHeapsSizeKb", "()J", dbg_minusOne),
    M("getIonPoolsSizeKb", "()J", dbg_minusOne),
    M("getDmabufTotalExportedKb", "()J", dbg_minusOne),
    M("getDmabufHeapTotalExportedKb", "()J", dbg_minusOne),
    M("getDmabufHeapPoolsSizeKb", "()J", dbg_minusOne),
    M("getDmabufMappedSizeKb", "()J", dbg_minusOne),
    M("getGpuTotalUsageKb", "()J", dbg_minusOne),
    M("getGpuPrivateMemoryKb", "()J", dbg_minusOne),
    M("dumpNativeHeap", "(Ljava/io/FileDescriptor;)V", dbg_nothing),
    M("dumpNativeMallocInfo", "(Ljava/io/FileDescriptor;)V", dbg_nothing),
    M("dumpJavaBacktraceToFileTimeout", "(ILjava/lang/String;I)Z", dbg_false),
    M("dumpNativeBacktraceToFileTimeout", "(ILjava/lang/String;I)Z", dbg_false),
    M("getUnreachableMemory", "(IZ)Ljava/lang/String;", dbg_unreachable),
};

// android.os.SELinux: what an app of the store sees of itself and of its files; the policy is iOS's.
constexpr char kAppContext[] = "u:r:untrusted_app:s0:c1,c256,c512,c768";
constexpr char kFileContext[] = "u:object_r:app_data_file:s0:c1,c256,c512,c768";
jboolean se_true(JNIEnv*, jclass) { return JNI_TRUE; }
jstring se_app(JNIEnv* env, jclass) { return env->NewStringUTF(kAppContext); }
jstring se_file(JNIEnv* env, jclass) { return env->NewStringUTF(kFileContext); }

const JNINativeMethod kSELinux[] = {
    M("isSELinuxEnabled", "()Z", se_true),
    M("isSELinuxEnforced", "()Z", se_true),
    M("getContext", "()Ljava/lang/String;", se_app),
    M("getPidContext", "(I)Ljava/lang/String;", se_app),
    M("getPeerContext", "(Ljava/io/FileDescriptor;)Ljava/lang/String;", se_app),
    M("getFileContext", "(Ljava/lang/String;)Ljava/lang/String;", se_file),
    M("getFileContext", "(Ljava/io/FileDescriptor;)Ljava/lang/String;", se_file),
    M("fileSelabelLookup", "(Ljava/lang/String;)Ljava/lang/String;", se_file),
    M("setFSCreateContext", "(Ljava/lang/String;)Z", dbg_false),
    M("setFileContext", "(Ljava/lang/String;Ljava/lang/String;)Z", dbg_false),
    M("checkSELinuxAccess", "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)Z", dbg_false),
    M("native_restorecon", "(Ljava/lang/String;I)Z", se_true),
};

// A service that isn't there yet won't come: there is no other process that could bring it.
jobject sm_waitForService(JNIEnv* env, jclass c, jstring name) {
  jmethodID get = env->GetStaticMethodID(c, "getService", "(Ljava/lang/String;)Landroid/os/IBinder;");
  return env->CallStaticObjectMethod(c, get, name);
}
const JNINativeMethod kServiceManager[] = {
    M("waitForServiceNative", "(Ljava/lang/String;)Landroid/os/IBinder;", sm_waitForService)};

// Statistics' name of a metric (farmhash on a device; nobody collects them here).
jlong st_hashString(JNIEnv* env, jclass, jstring s) {
  uint64_t h = 14695981039346656037ull;  // FNV-1a
  const char* p = env->GetStringUTFChars(s, nullptr);
  for (const char* c = p; *c; c++) h = (h ^ static_cast<unsigned char>(*c)) * 1099511628211ull;
  env->ReleaseStringUTFChars(s, p);
  return static_cast<jlong>(h);
}
const JNINativeMethod kStatistics[] = {M("hashString", "(Ljava/lang/String;)J", st_hashString)};
const JNINativeMethod kSecurityLog[] = {M("isLoggingEnabled", "()Z", dbg_false)};
const JNINativeMethod kNetworkUtils[] = {  // (no VPN of ours that a socket would have to go around)
    M("protectFromVpn", "(I)Z", se_true),
    M("protectFromVpn", "(Ljava/io/FileDescriptor;)Z", se_true),
};

}  // namespace

namespace android {
int register_andropkg_framework_stubs(JNIEnv* env) {
  andropkg::RegisterIfDeclared(env, "android/os/Debug", kDebug, N(kDebug));
  andropkg::RegisterIfDeclared(env, "android/os/GraphicsEnvironment", kGraphicsEnvironment,
                               N(kGraphicsEnvironment));
  andropkg::RegisterIfDeclared(env, "android/app/Activity", kActivity, N(kActivity));
  andropkg::RegisterIfDeclared(env, "android/app/ActivityThread", kActivityThread, N(kActivityThread));
  andropkg::RegisterIfDeclared(env, "android/app/admin/SecurityLog", kSecurityLog, N(kSecurityLog));
  andropkg::RegisterIfDeclared(env, "android/os/SELinux", kSELinux, N(kSELinux));
  andropkg::RegisterIfDeclared(env, "android/os/ServiceManager", kServiceManager, N(kServiceManager));
  andropkg::RegisterIfDeclared(env, "com/android/internal/net/NetworkUtilsInternal", kNetworkUtils, N(kNetworkUtils));
  andropkg::RegisterIfDeclared(env, "com/android/modules/expresslog/Utils", kStatistics, N(kStatistics));
  andropkg::RegisterIfDeclared(env, "android/os/FileObserver$ObserverThread", kFileObserverThread,
                               N(kFileObserverThread));
  andropkg::RegisterIfDeclared(env, "android/os/incremental/IncrementalManager", kIncrementalManager,
                               N(kIncrementalManager));
  return 0;
}
}  // namespace android
