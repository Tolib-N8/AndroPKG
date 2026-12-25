// andropkg: libframework-connectivity-jni (Connectivity module). iOS has one network view per
// process and no per-network sockets or BPF; binding to a network succeeds with no effect, which
// matches a device that only has the default network. DnsResolver's questions are asked by the NDK
// layer's android_res_* (ndk-libs/libc_net.c).
#include <dlfcn.h>
#include <errno.h>
#include <jni.h>

#include <atomic>
#include <string>
#include <vector>

#include "jni_util.h"

namespace {
std::atomic<jlong> gProcessNetwork{0};

jboolean bindProcessToNetworkHandle(JNIEnv*, jclass, jlong handle) {
  gProcessNetwork = handle;
  return JNI_TRUE;
}
jlong getBoundNetworkHandleForProcess(JNIEnv*, jclass) { return gProcessNetwork; }
jboolean bindProcessToNetworkForHostResolution(JNIEnv*, jclass, jint) { return JNI_TRUE; }
jint bindSocketToNetworkHandle(JNIEnv*, jclass, jobject, jlong) { return 0; }
void noopFd(JNIEnv*, jclass, jobject) {}

template <typename F>
F Ndk(const char* name) {
  static void* const h = dlopen("@rpath/libandropkg_ndk.dylib", RTLD_NOW | RTLD_GLOBAL);
  return h ? reinterpret_cast<F>(dlsym(h, name)) : nullptr;
}

void ThrowErrno(JNIEnv* env, const char* function, int linux_error) {
  int e = linux_error;
  switch (linux_error) {  // (those the NDK layer gives; the others have the same number)
    case 11: e = EAGAIN; break;
    case 90: e = EMSGSIZE; break;
    case 110: e = ETIMEDOUT; break;
  }
  jclass c = env->FindClass("android/system/ErrnoException");
  jobject x = env->NewObject(c, env->GetMethodID(c, "<init>", "(Ljava/lang/String;I)V"), env->NewStringUTF(function), e);
  if (x) env->Throw(static_cast<jthrowable>(x));
}

jfieldID DescriptorField(JNIEnv* env) {
  jclass c = env->FindClass("java/io/FileDescriptor");
  jfieldID f = env->GetFieldID(c, "descriptor", "I");
  env->DeleteLocalRef(c);
  return f;
}
jobject NewDescriptor(JNIEnv* env, const char* function, int fd) {
  if (fd < 0) {
    ThrowErrno(env, function, -fd);
    return nullptr;
  }
  jclass c = env->FindClass("java/io/FileDescriptor");
  jobject o = env->NewObject(c, env->GetMethodID(c, "<init>", "()V"));
  if (o) env->SetIntField(o, DescriptorField(env), fd);
  return o;
}
int TakeDescriptor(JNIEnv* env, jobject o) {
  jfieldID f = DescriptorField(env);
  int fd = env->GetIntField(o, f);
  env->SetIntField(o, f, -1);
  return fd;
}

jobject resNetworkQuery(JNIEnv* env, jclass, jlong network, jstring name, jint cls, jint type, jint flags) {
  const char* n = env->GetStringUTFChars(name, nullptr);
  static const auto ask = Ndk<int (*)(uint64_t, const char*, int, int, uint32_t)>("bionic_android_res_nquery");
  int fd = ask ? ask(static_cast<uint64_t>(network), n, cls, type, static_cast<uint32_t>(flags)) : -5;
  env->ReleaseStringUTFChars(name, n);
  return NewDescriptor(env, "resNetworkQuery", fd);
}
jobject resNetworkSend(JNIEnv* env, jclass, jlong network, jbyteArray message, jint length, jint flags) {
  std::vector<uint8_t> m(static_cast<size_t>(length));
  env->GetByteArrayRegion(message, 0, length, reinterpret_cast<jbyte*>(m.data()));
  if (env->ExceptionCheck()) return nullptr;
  static const auto send = Ndk<int (*)(uint64_t, const uint8_t*, size_t, uint32_t)>("bionic_android_res_nsend");
  return NewDescriptor(env, "resNetworkSend",
                       send ? send(static_cast<uint64_t>(network), m.data(), m.size(), static_cast<uint32_t>(flags)) : -5);
}
jobject resNetworkResult(JNIEnv* env, jclass, jobject descriptor) {
  std::vector<uint8_t> answer(8192);
  int code = 0;
  static const auto result = Ndk<int (*)(int, int*, uint8_t*, size_t)>("bionic_android_res_nresult");
  int n = result ? result(TakeDescriptor(env, descriptor), &code, answer.data(), answer.size()) : -5;
  if (n < 0) {
    ThrowErrno(env, "resNetworkResult", -n);
    return nullptr;
  }
  jbyteArray bytes = env->NewByteArray(n);
  if (bytes == nullptr) return nullptr;
  env->SetByteArrayRegion(bytes, 0, n, reinterpret_cast<const jbyte*>(answer.data()));
  jclass c = env->FindClass("android/net/DnsResolver$DnsResponse");
  return env->NewObject(c, env->GetMethodID(c, "<init>", "([BI)V"), bytes, code);
}
void resNetworkCancel(JNIEnv* env, jclass, jobject descriptor) {
  static const auto cancel = Ndk<void (*)(int)>("bionic_android_res_cancel");
  if (cancel) cancel(TakeDescriptor(env, descriptor));
}
jobject getDnsNetwork(JNIEnv* env, jclass) {  // (the one ConnectivityImpl.java has, unless the app chose)
  constexpr jlong kNetwork = 100ll << 32 | 0xcafed00d;
  const jlong chosen = gProcessNetwork;
  jclass c = env->FindClass("android/net/Network");
  jmethodID from = env->GetStaticMethodID(c, "fromNetworkHandle", "(J)Landroid/net/Network;");
  return env->CallStaticObjectMethod(c, from, chosen ? chosen : kNetwork);
}
jobject getTcpRepairWindow(JNIEnv* env, jclass, jobject) {  // (TCP_REPAIR: Linux's, for a process with CAP_NET_ADMIN)
  ThrowErrno(env, "getsockopt : TCP_REPAIR", EPERM);
  return nullptr;
}

const JNINativeMethod kMethods[] = {
    {"bindProcessToNetworkHandle", "(J)Z", reinterpret_cast<void*>(bindProcessToNetworkHandle)},
    {"getBoundNetworkHandleForProcess", "()J", reinterpret_cast<void*>(getBoundNetworkHandleForProcess)},
    {"bindProcessToNetworkForHostResolution", "(I)Z",
     reinterpret_cast<void*>(bindProcessToNetworkForHostResolution)},
    {"bindSocketToNetworkHandle", "(Ljava/io/FileDescriptor;J)I", reinterpret_cast<void*>(bindSocketToNetworkHandle)},
    {"attachDropAllBPFFilter", "(Ljava/io/FileDescriptor;)V", reinterpret_cast<void*>(noopFd)},
    {"detachBPFFilter", "(Ljava/io/FileDescriptor;)V", reinterpret_cast<void*>(noopFd)},
    {"resNetworkQuery", "(JLjava/lang/String;III)Ljava/io/FileDescriptor;", reinterpret_cast<void*>(resNetworkQuery)},
    {"resNetworkSend", "(J[BII)Ljava/io/FileDescriptor;", reinterpret_cast<void*>(resNetworkSend)},
    {"resNetworkResult", "(Ljava/io/FileDescriptor;)Landroid/net/DnsResolver$DnsResponse;",
     reinterpret_cast<void*>(resNetworkResult)},
    {"resNetworkCancel", "(Ljava/io/FileDescriptor;)V", reinterpret_cast<void*>(resNetworkCancel)},
    {"getDnsNetwork", "()Landroid/net/Network;", reinterpret_cast<void*>(getDnsNetwork)},
    {"getTcpRepairWindow", "(Ljava/io/FileDescriptor;)Landroid/net/connectivity/android/net/TcpRepairWindow;",
     reinterpret_cast<void*>(getTcpRepairWindow)},
};
}  // namespace

extern "C" jint JNI_OnLoad(JavaVM* vm, void*) {
  JNIEnv* env = nullptr;
  if (vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK) return JNI_ERR;
  andropkg::RegisterIfDeclared(env, "android/net/NetworkUtils", kMethods, sizeof kMethods / sizeof kMethods[0]);
  return JNI_VERSION_1_6;
}
