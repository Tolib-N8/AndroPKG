// andropkg: a JNIEnv for any thread.
#pragma once
#include <jni.h>

/// The calling thread's JNIEnv. Threads that ART does not know (GCD's workers, iOS's completion
/// handlers) are attached for the scope only: one that ends attached aborts the process.
class AttachedEnv {
 public:
  explicit AttachedEnv(JavaVM* vm) : vm_(vm) {
    if (vm == nullptr || vm->GetEnv(reinterpret_cast<void**>(&env_), JNI_VERSION_1_6) == JNI_OK) return;
    attached_ = vm->AttachCurrentThread(&env_, nullptr) == JNI_OK;
    if (!attached_) env_ = nullptr;
  }
  ~AttachedEnv() {
    if (env_ != nullptr && env_->ExceptionCheck()) {
      env_->ExceptionDescribe();
      env_->ExceptionClear();
    }
    if (attached_) vm_->DetachCurrentThread();
  }
  AttachedEnv(const AttachedEnv&) = delete;
  AttachedEnv& operator=(const AttachedEnv&) = delete;

  explicit operator bool() const { return env_ != nullptr; }
  JNIEnv* operator->() const { return env_; }
  JNIEnv* get() const { return env_; }

 private:
  JavaVM* vm_;
  JNIEnv* env_ = nullptr;
  bool attached_ = false;
};
