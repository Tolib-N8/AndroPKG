// andropkg: what the android.media natives (media_codec.mm, codec_encoder.mm, media_muxer.mm,
// media_recorder.mm) share: byte strings, MediaFormat's maps, exceptions, the log.
#pragma once

#include <jni.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include <algorithm>
#include <map>
#include <string>
#include <vector>

namespace andropkg_media {

using Bytes = std::vector<uint8_t>;

inline void Throw(JNIEnv* env, const char* cls, const std::string& msg) {
  if (env->ExceptionCheck()) return;
  if (jclass c = env->FindClass(cls)) env->ThrowNew(c, msg.c_str());
}

// ANDROPKG_LOG_MEDIA=1: log MediaCodec / MediaExtractor calls.
inline bool MediaTrace() {
  static const bool on = getenv("ANDROPKG_LOG_MEDIA") != nullptr;
  return on;
}
inline void MediaLog(const char* fmt, ...) {
  char buf[512];
  va_list ap;
  va_start(ap, fmt);
  vsnprintf(buf, sizeof buf, fmt, ap);
  va_end(ap);
  fprintf(stderr, "andropkg-media I %s\n", buf);
}
#define MLOG(...) do { if (MediaTrace()) MediaLog(__VA_ARGS__); } while (0)

inline std::string Str(JNIEnv* env, jstring s) {
  if (!s) return {};
  const char* c = env->GetStringUTFChars(s, nullptr);
  std::string r(c ? c : "");
  if (c) env->ReleaseStringUTFChars(s, c);
  return r;
}

inline jobject NewInteger(JNIEnv* env, int v) {
  jclass c = env->FindClass("java/lang/Integer");
  jobject o = env->CallStaticObjectMethod(c, env->GetStaticMethodID(c, "valueOf", "(I)Ljava/lang/Integer;"), v);
  env->DeleteLocalRef(c);
  return o;
}
inline jobject NewLong(JNIEnv* env, int64_t v) {
  jclass c = env->FindClass("java/lang/Long");
  jobject o = env->CallStaticObjectMethod(c, env->GetStaticMethodID(c, "valueOf", "(J)Ljava/lang/Long;"), (jlong)v);
  env->DeleteLocalRef(c);
  return o;
}
inline jobject NewDirect(JNIEnv* env, const Bytes& b) {  // a copy in a Java-heap direct buffer
  jclass c = env->FindClass("java/nio/ByteBuffer");
  jobject buf = env->CallStaticObjectMethod(c, env->GetStaticMethodID(c, "allocateDirect", "(I)Ljava/nio/ByteBuffer;"),
                                            (jint)b.size());
  if (buf && !b.empty()) memcpy(env->GetDirectBufferAddress(buf), b.data(), b.size());
  env->DeleteLocalRef(c);
  return buf;
}

/// A java.util.HashMap<String, Object> (MediaFormat's map).
class JMap {
 public:
  explicit JMap(JNIEnv* env) : env_(env) {
    jclass c = env->FindClass("java/util/HashMap");
    map_ = env->NewObject(c, env->GetMethodID(c, "<init>", "()V"));
    put_ = env->GetMethodID(c, "put", "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;");
    env->DeleteLocalRef(c);
  }
  void Put(const char* k, jobject v) {
    jstring key = env_->NewStringUTF(k);
    jobject old = env_->CallObjectMethod(map_, put_, key, v);
    if (old) env_->DeleteLocalRef(old);
    env_->DeleteLocalRef(key);
    env_->DeleteLocalRef(v);
  }
  void PutInt(const char* k, int v) { Put(k, NewInteger(env_, v)); }
  void PutFloat(const char* k, float v) {
    jclass c = env_->FindClass("java/lang/Float");
    Put(k, env_->CallStaticObjectMethod(c, env_->GetStaticMethodID(c, "valueOf", "(F)Ljava/lang/Float;"), v));
    env_->DeleteLocalRef(c);
  }
  void PutLong(const char* k, int64_t v) { Put(k, NewLong(env_, v)); }
  void PutString(const char* k, const std::string& v) { Put(k, env_->NewStringUTF(v.c_str())); }
  void PutBuffer(const char* k, const Bytes& v) { Put(k, NewDirect(env_, v)); }
  jobject get() const { return map_; }

 private:
  JNIEnv* env_;
  jobject map_;
  jmethodID put_;
};

/// What a getMetrics() returns.
class Metrics {
 public:
  explicit Metrics(JNIEnv* env) : env_(env) {
    jclass c = env->FindClass("android/os/PersistableBundle");
    bundle_ = env->NewObject(c, env->GetMethodID(c, "<init>", "()V"));
    put_int_ = env->GetMethodID(c, "putInt", "(Ljava/lang/String;I)V");
    put_string_ = env->GetMethodID(c, "putString", "(Ljava/lang/String;Ljava/lang/String;)V");
    env->DeleteLocalRef(c);
  }
  void Put(const char* k, int v) {
    jstring key = env_->NewStringUTF(k);
    env_->CallVoidMethod(bundle_, put_int_, key, jint(v));
    env_->DeleteLocalRef(key);
  }
  void Put(const char* k, const std::string& v) {
    jstring key = env_->NewStringUTF(k), value = env_->NewStringUTF(v.c_str());
    env_->CallVoidMethod(bundle_, put_string_, key, value);
    env_->DeleteLocalRef(key);
    env_->DeleteLocalRef(value);
  }
  jobject get() const { return bundle_; }

 private:
  JNIEnv* env_;
  jobject bundle_;
  jmethodID put_int_, put_string_;
};

/// MediaFormat keys/values (as native_configure / setParameters pass them).
struct Format {
  std::map<std::string, int64_t> ints;    // (a float: its whole part)
  std::map<std::string, float> floats;
  std::map<std::string, std::string> strings;
  std::map<std::string, Bytes> buffers;

  static Format From(JNIEnv* env, jobjectArray keys, jobjectArray values) {
    Format f;
    jclass integer = env->FindClass("java/lang/Integer"), lng = env->FindClass("java/lang/Long");
    jclass flt = env->FindClass("java/lang/Float"), str = env->FindClass("java/lang/String");
    jclass bb = env->FindClass("java/nio/ByteBuffer");
    jmethodID intValue = env->GetMethodID(integer, "intValue", "()I");
    jmethodID longValue = env->GetMethodID(lng, "longValue", "()J");
    jmethodID floatValue = env->GetMethodID(flt, "floatValue", "()F");
    jmethodID position = env->GetMethodID(bb, "position", "()I"), limit = env->GetMethodID(bb, "limit", "()I");
    for (jsize i = 0, n = keys ? env->GetArrayLength(keys) : 0; i < n; i++) {
      jstring k = static_cast<jstring>(env->GetObjectArrayElement(keys, i));
      jobject v = env->GetObjectArrayElement(values, i);
      std::string key = Str(env, k);
      if (!v) {
      } else if (env->IsInstanceOf(v, integer)) {
        f.ints[key] = env->CallIntMethod(v, intValue);
      } else if (env->IsInstanceOf(v, lng)) {
        f.ints[key] = env->CallLongMethod(v, longValue);
      } else if (env->IsInstanceOf(v, flt)) {
        f.floats[key] = env->CallFloatMethod(v, floatValue);
        f.ints[key] = (int64_t)f.floats[key];
      } else if (env->IsInstanceOf(v, str)) {
        f.strings[key] = Str(env, static_cast<jstring>(v));
      } else if (env->IsInstanceOf(v, bb)) {
        int pos = env->CallIntMethod(v, position), lim = env->CallIntMethod(v, limit);
        Bytes data(std::max(0, lim - pos));
        if (auto* p = static_cast<uint8_t*>(env->GetDirectBufferAddress(v))) {
          memcpy(data.data(), p + pos, data.size());
        } else {  // a heap buffer: through its array
          jmethodID array = env->GetMethodID(bb, "array", "()[B");
          jmethodID arrayOffset = env->GetMethodID(bb, "arrayOffset", "()I");
          jbyteArray a = static_cast<jbyteArray>(env->CallObjectMethod(v, array));
          int off = env->CallIntMethod(v, arrayOffset);
          if (a) env->GetByteArrayRegion(a, off + pos, (jsize)data.size(), reinterpret_cast<jbyte*>(data.data()));
          env->ExceptionClear();
        }
        f.buffers[key] = std::move(data);
      }
      env->DeleteLocalRef(k);
      if (v) env->DeleteLocalRef(v);
    }
    return f;
  }
  int64_t Int(const char* k, int64_t def) const {
    auto it = ints.find(k);
    return it == ints.end() ? def : it->second;
  }
  float Float(const char* k, float def) const {  // (apps set numbers as either)
    auto it = floats.find(k);
    return it == floats.end() ? (float)Int(k, (int64_t)def) : it->second;
  }
  bool Has(const char* k) const { return ints.count(k) != 0; }
  std::string String(const char* k) const {
    auto it = strings.find(k);
    return it == strings.end() ? std::string() : it->second;
  }
  const Bytes* Buffer(const char* k) const {
    auto it = buffers.find(k);
    return it == buffers.end() ? nullptr : &it->second;
  }
};

}  // namespace andropkg_media
