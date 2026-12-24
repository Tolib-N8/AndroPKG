// andropkg: for NDK functions that are implemented on Java classes (ndk_media.cc, ndk_camera.cc):
// the calling thread's JNIEnv, whatever thread it is, and calls whose exceptions become statuses.
#pragma once

#include <dlfcn.h>
#include <jni.h>
#include <pthread.h>

#include <string>

namespace ndk_env {

inline JavaVM* Vm() {
  static JavaVM* vm = [] {
    JavaVM* v = nullptr;
    jsize n = 0;
    auto get = reinterpret_cast<jint (*)(JavaVM**, jsize, jsize*)>(dlsym(RTLD_DEFAULT, "JNI_GetCreatedJavaVMs"));
    if (get) get(&v, 1, &n);
    return v;
  }();
  return vm;
}

// A thread of the app's own that Java does not know is attached with the first call and until it
// ends (codec loops call often; attaching each time would cost more than the calls).
inline JNIEnv* ThreadEnv() {
  static pthread_key_t key;
  static pthread_once_t once = PTHREAD_ONCE_INIT;
  pthread_once(&once, [] { pthread_key_create(&key, [](void*) { Vm()->DetachCurrentThread(); }); });
  JNIEnv* env = nullptr;
  if (Vm() == nullptr) return nullptr;
  if (Vm()->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) == JNI_OK) return env;
  if (Vm()->AttachCurrentThreadAsDaemon(&env, nullptr) != JNI_OK) return nullptr;
  pthread_setspecific(key, env);
  return env;
}

inline std::string Text(JNIEnv* env, jobject s) {
  if (!s) return "";
  const char* c = env->GetStringUTFChars(static_cast<jstring>(s), nullptr);
  std::string r = c ? c : "";
  if (c) env->ReleaseStringUTFChars(static_cast<jstring>(s), c);
  return r;
}

// A class of services.dex, which an app's class loader (the caller's, for FindClass) does not
// see. A global reference.
inline jclass ServicesClass(JNIEnv* env, const char* name) {
  jclass loader = env->FindClass("java/lang/ClassLoader");
  jobject system = env->CallStaticObjectMethod(
      loader, env->GetStaticMethodID(loader, "getSystemClassLoader", "()Ljava/lang/ClassLoader;"));
  jobject c = env->CallObjectMethod(
      system, env->GetMethodID(loader, "loadClass", "(Ljava/lang/String;)Ljava/lang/Class;"), env->NewStringUTF(name));
  return static_cast<jclass>(env->NewGlobalRef(c));
}

// One call into Java: a frame for its references; an exception is taken out and kept.
class JavaCall {
 public:
  JavaCall() : env(ThreadEnv()) {
    if (env) env->PushLocalFrame(32);
  }
  ~JavaCall() {
    if (!env) return;
    if (env->ExceptionCheck()) env->ExceptionClear();
    env->PopLocalFrame(nullptr);
  }
  JavaCall(const JavaCall&) = delete;
  JavaCall& operator=(const JavaCall&) = delete;
  JNIEnv* operator->() const { return env; }

  // The exception of the calls so far, null if there was none.
  jthrowable Thrown() {
    if (env && env->ExceptionCheck()) {
      thrown_ = env->ExceptionOccurred();
      env->ExceptionClear();
    }
    return thrown_;
  }
  bool Is(const char* cls) { return thrown_ && env->IsInstanceOf(thrown_, env->FindClass(cls)); }
  std::string Message() {
    if (!thrown_) return "";
    jclass object = env->FindClass("java/lang/Object");
    jobject s = env->CallObjectMethod(thrown_, env->GetMethodID(object, "toString", "()Ljava/lang/String;"));
    if (env->ExceptionCheck()) {
      env->ExceptionClear();
      return "";
    }
    return Text(env, s);
  }

  JNIEnv* env;

 private:
  jthrowable thrown_ = nullptr;
};

}  // namespace ndk_env
