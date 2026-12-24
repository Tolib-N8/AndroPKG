// andropkg: libmediandk (AMediaFormat, AMediaCodec, AMediaExtractor, AMediaMuxer) for native code,
// on the framework's own MediaCodec, MediaExtractor and MediaMuxer, whose natives are media_codec.mm
// and container_writer.mm. AImageReader is in ndk_image.mm. There is no DRM: no scheme is supported.
#include "ndk_media.h"

#include "ndk_env.h"

#include <dlfcn.h>
#include <fcntl.h>
#include <jni.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

#include <map>
#include <mutex>
#include <string>
#include <variant>
#include <vector>

#define NDK_EXPORT extern "C" __attribute__((visibility("default")))
extern "C" int __android_log_print(int priority, const char* tag, const char* format, ...);
#define LOGW(...) __android_log_print(5, "andropkg", __VA_ARGS__)

#define K(name, value) NDK_EXPORT const char* name; const char* name = value;
#include "ndk_keys.inc"
#undef K

// ---- Java ------------------------------------------------------------------------------------------

namespace {

using ndk_env::Text;

// The classes and members used, looked up once.
struct Ids {
  jclass format, codec, info, extractor, muxer, bytes, integer, number, string, longs, floats, fd, bundle, helper;
  jmethodID formatNew, formatMap, putInt, putLong, putFloat, putString, putBytes;
  jmethodID wrap, duplicate, rewind, remaining, getBytes;
  jmethodID intValue, longValue, floatValue;
  jmethodID entrySet, toArray, getKey, getValue;
  jmethodID byName, decoder, encoder, configure, start, stop, flush, release, getInput, getOutput, dequeueInput,
      queueInput, dequeueOutput, outputFormat, outputFormatAt, inputFormat, releaseOutput, releaseOutputAt,
      setOutputSurface, createSurface, createPersistent, setInputSurface, setParameters, signalEnd, getName;
  jmethodID infoNew, infoSet;
  jfieldID infoOffset, infoSize, infoTime, infoFlags;
  jmethodID exNew, exFd, exPath, exCount, exFormat, exSelect, exUnselect, exRead, exFlags, exTrack, exTime, exAdvance,
      exSeek, exFileFormat, exSize, exCached, exRelease;
  jmethodID muxNew, muxLocation, muxRotation, muxAdd, muxStart, muxStop, muxWrite, muxRelease;
  jmethodID fdNew, fdSet;
  jmethodID bundleNew, bundleInt, bundleLong, bundleFloat, bundleString, bundleBytes;
  jmethodID helperNew, helperListen, helperRendered, helperClose;
};
void RegisterHelper(JNIEnv* env, jclass helper);

const Ids& J(JNIEnv* env) {
  static Ids ids = [env] {
    Ids i{};
    auto cls = [env](const char* name) {
      jclass c = env->FindClass(name);
      auto g = static_cast<jclass>(env->NewGlobalRef(c));
      env->DeleteLocalRef(c);
      return g;
    };
    auto m = [env](jclass c, const char* name, const char* sig) { return env->GetMethodID(c, name, sig); };
    auto s = [env](jclass c, const char* name, const char* sig) { return env->GetStaticMethodID(c, name, sig); };
    i.format = cls("android/media/MediaFormat");
    i.formatNew = m(i.format, "<init>", "()V");
    i.formatMap = m(i.format, "getMap", "()Ljava/util/Map;");
    i.putInt = m(i.format, "setInteger", "(Ljava/lang/String;I)V");
    i.putLong = m(i.format, "setLong", "(Ljava/lang/String;J)V");
    i.putFloat = m(i.format, "setFloat", "(Ljava/lang/String;F)V");
    i.putString = m(i.format, "setString", "(Ljava/lang/String;Ljava/lang/String;)V");
    i.putBytes = m(i.format, "setByteBuffer", "(Ljava/lang/String;Ljava/nio/ByteBuffer;)V");
    i.bytes = cls("java/nio/ByteBuffer");
    i.wrap = s(i.bytes, "wrap", "([B)Ljava/nio/ByteBuffer;");
    i.duplicate = m(i.bytes, "duplicate", "()Ljava/nio/ByteBuffer;");
    i.remaining = m(i.bytes, "remaining", "()I");
    i.getBytes = m(i.bytes, "get", "([B)Ljava/nio/ByteBuffer;");
    i.integer = cls("java/lang/Integer");
    i.longs = cls("java/lang/Long");
    i.floats = cls("java/lang/Float");
    i.string = cls("java/lang/String");
    i.number = cls("java/lang/Number");
    i.intValue = m(i.number, "intValue", "()I");
    i.longValue = m(i.number, "longValue", "()J");
    i.floatValue = m(i.number, "floatValue", "()F");
    jclass map = env->FindClass("java/util/Map"), set = env->FindClass("java/util/Set"),
           entry = env->FindClass("java/util/Map$Entry");
    i.entrySet = m(map, "entrySet", "()Ljava/util/Set;");
    i.toArray = m(set, "toArray", "()[Ljava/lang/Object;");
    i.getKey = m(entry, "getKey", "()Ljava/lang/Object;");
    i.getValue = m(entry, "getValue", "()Ljava/lang/Object;");

    i.codec = cls("android/media/MediaCodec");
    i.byName = s(i.codec, "createByCodecName", "(Ljava/lang/String;)Landroid/media/MediaCodec;");
    i.decoder = s(i.codec, "createDecoderByType", "(Ljava/lang/String;)Landroid/media/MediaCodec;");
    i.encoder = s(i.codec, "createEncoderByType", "(Ljava/lang/String;)Landroid/media/MediaCodec;");
    i.configure = m(i.codec, "configure",
                    "(Landroid/media/MediaFormat;Landroid/view/Surface;Landroid/media/MediaCrypto;I)V");
    i.start = m(i.codec, "start", "()V");
    i.stop = m(i.codec, "stop", "()V");
    i.flush = m(i.codec, "flush", "()V");
    i.release = m(i.codec, "release", "()V");
    i.getInput = m(i.codec, "getInputBuffer", "(I)Ljava/nio/ByteBuffer;");
    i.getOutput = m(i.codec, "getOutputBuffer", "(I)Ljava/nio/ByteBuffer;");
    i.dequeueInput = m(i.codec, "dequeueInputBuffer", "(J)I");
    i.queueInput = m(i.codec, "queueInputBuffer", "(IIIJI)V");
    i.dequeueOutput = m(i.codec, "dequeueOutputBuffer", "(Landroid/media/MediaCodec$BufferInfo;J)I");
    i.outputFormat = m(i.codec, "getOutputFormat", "()Landroid/media/MediaFormat;");
    i.outputFormatAt = m(i.codec, "getOutputFormat", "(I)Landroid/media/MediaFormat;");
    i.inputFormat = m(i.codec, "getInputFormat", "()Landroid/media/MediaFormat;");
    i.releaseOutput = m(i.codec, "releaseOutputBuffer", "(IZ)V");
    i.releaseOutputAt = m(i.codec, "releaseOutputBuffer", "(IJ)V");
    i.setOutputSurface = m(i.codec, "setOutputSurface", "(Landroid/view/Surface;)V");
    i.createSurface = m(i.codec, "createInputSurface", "()Landroid/view/Surface;");
    i.createPersistent = s(i.codec, "createPersistentInputSurface", "()Landroid/view/Surface;");
    i.setInputSurface = m(i.codec, "setInputSurface", "(Landroid/view/Surface;)V");
    i.setParameters = m(i.codec, "setParameters", "(Landroid/os/Bundle;)V");
    i.signalEnd = m(i.codec, "signalEndOfInputStream", "()V");
    i.getName = m(i.codec, "getName", "()Ljava/lang/String;");
    i.info = cls("android/media/MediaCodec$BufferInfo");
    i.infoNew = m(i.info, "<init>", "()V");
    i.infoSet = m(i.info, "set", "(IIJI)V");
    i.infoOffset = env->GetFieldID(i.info, "offset", "I");
    i.infoSize = env->GetFieldID(i.info, "size", "I");
    i.infoTime = env->GetFieldID(i.info, "presentationTimeUs", "J");
    i.infoFlags = env->GetFieldID(i.info, "flags", "I");
    i.bundle = cls("android/os/Bundle");
    i.bundleNew = m(i.bundle, "<init>", "()V");
    i.bundleInt = m(i.bundle, "putInt", "(Ljava/lang/String;I)V");
    i.bundleLong = m(i.bundle, "putLong", "(Ljava/lang/String;J)V");
    i.bundleFloat = m(i.bundle, "putFloat", "(Ljava/lang/String;F)V");
    i.bundleString = m(i.bundle, "putString", "(Ljava/lang/String;Ljava/lang/String;)V");
    i.bundleBytes = m(i.bundle, "putByteArray", "(Ljava/lang/String;[B)V");

    i.extractor = cls("android/media/MediaExtractor");
    i.exNew = m(i.extractor, "<init>", "()V");
    i.exFd = m(i.extractor, "setDataSource", "(Ljava/io/FileDescriptor;JJ)V");
    i.exPath = m(i.extractor, "setDataSource", "(Ljava/lang/String;)V");
    i.exCount = m(i.extractor, "getTrackCount", "()I");
    i.exFormat = m(i.extractor, "getTrackFormat", "(I)Landroid/media/MediaFormat;");
    i.exSelect = m(i.extractor, "selectTrack", "(I)V");
    i.exUnselect = m(i.extractor, "unselectTrack", "(I)V");
    i.exRead = m(i.extractor, "readSampleData", "(Ljava/nio/ByteBuffer;I)I");
    i.exFlags = m(i.extractor, "getSampleFlags", "()I");
    i.exTrack = m(i.extractor, "getSampleTrackIndex", "()I");
    i.exTime = m(i.extractor, "getSampleTime", "()J");
    i.exAdvance = m(i.extractor, "advance", "()Z");
    i.exSeek = m(i.extractor, "seekTo", "(JI)V");
    i.exFileFormat = m(i.extractor, "getFileFormatNative", "()Ljava/util/Map;");
    i.exSize = m(i.extractor, "getSampleSize", "()J");
    i.exCached = m(i.extractor, "getCachedDuration", "()J");
    i.exRelease = m(i.extractor, "release", "()V");

    i.muxer = cls("android/media/MediaMuxer");
    i.muxNew = m(i.muxer, "<init>", "(Ljava/io/FileDescriptor;I)V");
    i.muxLocation = m(i.muxer, "setLocation", "(FF)V");
    i.muxRotation = m(i.muxer, "setOrientationHint", "(I)V");
    i.muxAdd = m(i.muxer, "addTrack", "(Landroid/media/MediaFormat;)I");
    i.muxStart = m(i.muxer, "start", "()V");
    i.muxStop = m(i.muxer, "stop", "()V");
    i.muxWrite = m(i.muxer, "writeSampleData", "(ILjava/nio/ByteBuffer;Landroid/media/MediaCodec$BufferInfo;)V");
    i.muxRelease = m(i.muxer, "release", "()V");
    i.fd = cls("java/io/FileDescriptor");
    i.fdNew = m(i.fd, "<init>", "()V");
    i.fdSet = m(i.fd, "setInt$", "(I)V");

    i.helper = ndk_env::ServicesClass(env, "dev.andropkg.system.NdkCodec");
    i.helperNew = m(i.helper, "<init>", "(J)V");
    i.helperListen = m(i.helper, "listen", "(Landroid/media/MediaCodec;Z)V");
    i.helperRendered = m(i.helper, "listenRendered", "(Landroid/media/MediaCodec;Z)V");
    i.helperClose = m(i.helper, "close", "()V");
    RegisterHelper(env, i.helper);
    return i;
  }();
  return ids;
}

// One call into Java; an exception becomes a status.
class Call : public ndk_env::JavaCall {
 public:
  // Whether a call threw.
  bool Failed() {
    if (status_ == AMEDIA_OK && Thrown()) {
      status_ = Is("java/io/IOException")                       ? AMEDIA_ERROR_IO
                : Is("java/lang/IllegalArgumentException")      ? AMEDIA_ERROR_INVALID_PARAMETER
                : Is("android/media/MediaCodec$CodecException") ? AMEDIA_ERROR_UNKNOWN
                : Is("java/lang/IllegalStateException")         ? AMEDIA_ERROR_INVALID_OPERATION
                                                                : AMEDIA_ERROR_UNKNOWN;
      LOGW("libmediandk: %s", Message().c_str());
    }
    return status_ != AMEDIA_OK;
  }
  media_status_t Status() {
    Failed();
    return status_;
  }

 private:
  media_status_t status_ = AMEDIA_OK;
};

jobject Global(Call& c, jobject o) { return c.Failed() || !o ? nullptr : c->NewGlobalRef(o); }
void Drop(JNIEnv* env, jobject* o) {
  if (*o) env->DeleteGlobalRef(*o);
  *o = nullptr;
}

}  // namespace

// ---- AMediaFormat --------------------------------------------------------------------------------

namespace {
struct Size { size_t value; };
struct Rect { int32_t left, top, right, bottom; };
using Bytes = std::vector<uint8_t>;
using Value = std::variant<int32_t, int64_t, float, double, Size, std::string, Bytes, Rect>;
}  // namespace

struct AMediaFormat {
  std::map<std::string, Value> values;
  std::string text;  // AMediaFormat_toString's
};

namespace {

template <typename T>
const T* Find(const AMediaFormat* f, const char* name) {
  if (!f || !name) return nullptr;
  auto it = f->values.find(name);
  return it == f->values.end() ? nullptr : std::get_if<T>(&it->second);
}
template <typename T>
bool Get(const AMediaFormat* f, const char* name, T* out) {
  const T* v = Find<T>(f, name);
  if (v && out) *out = *v;
  return v != nullptr;
}

jbyteArray Array(JNIEnv* env, const Bytes& b) {
  jbyteArray a = env->NewByteArray(static_cast<jsize>(b.size()));
  if (a) env->SetByteArrayRegion(a, 0, static_cast<jsize>(b.size()), reinterpret_cast<const jbyte*>(b.data()));
  return a;
}

// From a java.util.Map<String, Object> as MediaFormat keeps it.
void Read(Call& c, jobject map, AMediaFormat* out) {
  const Ids& j = J(c.env);
  out->values.clear();
  jobject set = map ? c->CallObjectMethod(map, j.entrySet) : nullptr;
  auto entries = set ? static_cast<jobjectArray>(c->CallObjectMethod(set, j.toArray)) : nullptr;
  if (c.Failed() || !entries) return;
  for (jsize n = c->GetArrayLength(entries), i = 0; i < n; i++) {
    c->PushLocalFrame(16);
    jobject e = c->GetObjectArrayElement(entries, i);
    std::string key = Text(c.env, c->CallObjectMethod(e, j.getKey));
    jobject v = c->CallObjectMethod(e, j.getValue);
    if (v == nullptr) {
    } else if (c->IsInstanceOf(v, j.integer)) {
      out->values[key] = static_cast<int32_t>(c->CallIntMethod(v, j.intValue));
    } else if (c->IsInstanceOf(v, j.longs)) {
      out->values[key] = static_cast<int64_t>(c->CallLongMethod(v, j.longValue));
    } else if (c->IsInstanceOf(v, j.floats)) {
      out->values[key] = c->CallFloatMethod(v, j.floatValue);
    } else if (c->IsInstanceOf(v, j.string)) {
      out->values[key] = Text(c.env, v);
    } else if (c->IsInstanceOf(v, j.bytes)) {
      jobject copy = c->CallObjectMethod(v, j.duplicate);  // (its position is the app's)
      Bytes b(static_cast<size_t>(c->CallIntMethod(copy, j.remaining)));
      jbyteArray a = c->NewByteArray(static_cast<jsize>(b.size()));
      c->CallObjectMethod(copy, j.getBytes, a);
      c->GetByteArrayRegion(a, 0, static_cast<jsize>(b.size()), reinterpret_cast<jbyte*>(b.data()));
      out->values[key] = std::move(b);
    }
    c->PopLocalFrame(nullptr);
  }
}

// From a MediaFormat; null when the call before it failed.
AMediaFormat* FromJava(Call& c, jobject format) {
  if (c.Failed() || !format) return nullptr;
  jobject map = c->CallObjectMethod(format, J(c.env).formatMap);
  if (c.Failed()) return nullptr;
  auto* f = new AMediaFormat;
  Read(c, map, f);
  return f;
}

jobject ToJava(Call& c, const AMediaFormat* f) {
  const Ids& j = J(c.env);
  jobject o = c->NewObject(j.format, j.formatNew);
  for (const auto& [key, value] : f->values) {
    c->PushLocalFrame(8);
    jstring k = c->NewStringUTF(key.c_str());
    if (auto* v = std::get_if<int32_t>(&value)) c->CallVoidMethod(o, j.putInt, k, *v);
    if (auto* v = std::get_if<int64_t>(&value)) c->CallVoidMethod(o, j.putLong, k, static_cast<jlong>(*v));
    if (auto* v = std::get_if<Size>(&value)) c->CallVoidMethod(o, j.putInt, k, static_cast<jint>(v->value));
    if (auto* v = std::get_if<float>(&value)) c->CallVoidMethod(o, j.putFloat, k, static_cast<jdouble>(*v));
    if (auto* v = std::get_if<double>(&value)) c->CallVoidMethod(o, j.putFloat, k, *v);
    if (auto* v = std::get_if<std::string>(&value)) c->CallVoidMethod(o, j.putString, k, c->NewStringUTF(v->c_str()));
    if (auto* v = std::get_if<Bytes>(&value)) {
      c->CallVoidMethod(o, j.putBytes, k, c->CallStaticObjectMethod(j.bytes, j.wrap, Array(c.env, *v)));
    }
    if (auto* v = std::get_if<Rect>(&value)) {
      const std::pair<const char*, int32_t> sides[] = {
          {"-left", v->left}, {"-top", v->top}, {"-right", v->right}, {"-bottom", v->bottom}};
      for (auto& s : sides) c->CallVoidMethod(o, j.putInt, c->NewStringUTF((key + s.first).c_str()), s.second);
    }
    c->PopLocalFrame(nullptr);
  }
  return o;
}

}  // namespace

NDK_EXPORT AMediaFormat* AMediaFormat_new() { return new AMediaFormat; }
NDK_EXPORT media_status_t AMediaFormat_delete(AMediaFormat* f) {
  delete f;
  return AMEDIA_OK;
}
NDK_EXPORT void AMediaFormat_clear(AMediaFormat* f) { f->values.clear(); }
NDK_EXPORT media_status_t AMediaFormat_copy(AMediaFormat* to, AMediaFormat* from) {
  if (!to || !from) return AMEDIA_ERROR_INVALID_PARAMETER;
  if (to != from) to->values = from->values;
  return AMEDIA_OK;
}

NDK_EXPORT const char* AMediaFormat_toString(AMediaFormat* f) {
  std::string& s = f->text;
  s.clear();
  char n[96];
  for (const auto& [key, value] : f->values) {
    if (!s.empty()) s += ", ";
    s += key + ": ";
    n[0] = 0;
    if (auto* v = std::get_if<int32_t>(&value)) snprintf(n, sizeof n, "int32(%d)", *v);
    if (auto* v = std::get_if<int64_t>(&value)) snprintf(n, sizeof n, "int64(%lld)", static_cast<long long>(*v));
    if (auto* v = std::get_if<Size>(&value)) snprintf(n, sizeof n, "size_t(%zu)", v->value);
    if (auto* v = std::get_if<float>(&value)) snprintf(n, sizeof n, "float(%f)", static_cast<double>(*v));
    if (auto* v = std::get_if<double>(&value)) snprintf(n, sizeof n, "double(%f)", *v);
    if (auto* v = std::get_if<Rect>(&value))
      snprintf(n, sizeof n, "Rect(%d, %d, %d, %d)", v->left, v->top, v->right, v->bottom);
    if (std::get_if<Bytes>(&value)) snprintf(n, sizeof n, "data");
    s += n;
    if (auto* v = std::get_if<std::string>(&value)) s += "string(" + *v + ")";
  }
  return s.c_str();
}

NDK_EXPORT bool AMediaFormat_getInt32(AMediaFormat* f, const char* name, int32_t* out) { return Get(f, name, out); }
NDK_EXPORT bool AMediaFormat_getInt64(AMediaFormat* f, const char* name, int64_t* out) { return Get(f, name, out); }
NDK_EXPORT bool AMediaFormat_getFloat(AMediaFormat* f, const char* name, float* out) { return Get(f, name, out); }
NDK_EXPORT bool AMediaFormat_getDouble(AMediaFormat* f, const char* name, double* out) { return Get(f, name, out); }
NDK_EXPORT bool AMediaFormat_getSize(AMediaFormat* f, const char* name, size_t* out) {
  const Size* v = Find<Size>(f, name);
  if (v && out) *out = v->value;
  return v != nullptr;
}
NDK_EXPORT bool AMediaFormat_getString(AMediaFormat* f, const char* name, const char** out) {
  const std::string* v = Find<std::string>(f, name);
  if (v && out) *out = v->c_str();  // (valid while the value is not replaced)
  return v != nullptr;
}
NDK_EXPORT bool AMediaFormat_getBuffer(AMediaFormat* f, const char* name, void** data, size_t* size) {
  const Bytes* v = Find<Bytes>(f, name);
  if (v && data) *data = const_cast<uint8_t*>(v->data());
  if (v && size) *size = v->size();
  return v != nullptr;
}
NDK_EXPORT bool AMediaFormat_getRect(AMediaFormat* f, const char* name, int32_t* left, int32_t* top, int32_t* right,
                                     int32_t* bottom) {
  Rect r{};
  if (!Get(f, name, &r)) {  // from Java: four numbers
    std::string k = name;
    if (!Get(f, (k + "-left").c_str(), &r.left) || !Get(f, (k + "-top").c_str(), &r.top) ||
        !Get(f, (k + "-right").c_str(), &r.right) || !Get(f, (k + "-bottom").c_str(), &r.bottom)) {
      return false;
    }
  }
  if (left) *left = r.left;
  if (top) *top = r.top;
  if (right) *right = r.right;
  if (bottom) *bottom = r.bottom;
  return true;
}
NDK_EXPORT void AMediaFormat_setInt32(AMediaFormat* f, const char* name, int32_t v) { f->values[name] = v; }
NDK_EXPORT void AMediaFormat_setInt64(AMediaFormat* f, const char* name, int64_t v) { f->values[name] = v; }
NDK_EXPORT void AMediaFormat_setFloat(AMediaFormat* f, const char* name, float v) { f->values[name] = v; }
NDK_EXPORT void AMediaFormat_setDouble(AMediaFormat* f, const char* name, double v) { f->values[name] = v; }
NDK_EXPORT void AMediaFormat_setSize(AMediaFormat* f, const char* name, size_t v) { f->values[name] = Size{v}; }
NDK_EXPORT void AMediaFormat_setString(AMediaFormat* f, const char* name, const char* v) {
  if (v) f->values[name] = std::string(v);
}
NDK_EXPORT void AMediaFormat_setBuffer(AMediaFormat* f, const char* name, const void* data, size_t size) {
  auto* p = static_cast<const uint8_t*>(data);
  f->values[name] = Bytes(p, p + size);
}
NDK_EXPORT void AMediaFormat_setRect(AMediaFormat* f, const char* name, int32_t left, int32_t top, int32_t right,
                                     int32_t bottom) {
  f->values[name] = Rect{left, top, right, bottom};
}

// ---- AMediaCodec ---------------------------------------------------------------------------------

struct AMediaCodec {
  jobject codec = nullptr, info = nullptr;  // (global) MediaCodec, its BufferInfo for dequeueing
  jobject surface = nullptr, input = nullptr;  // Surfaces in use
  jobject helper = nullptr;                    // NdkCodec, once there is a callback
  AMediaCodecOnAsyncNotifyCallback async{};
  void* asyncData = nullptr;
  AMediaCodecOnFrameRendered rendered = nullptr;
  void* renderedData = nullptr;
};

namespace {

constexpr jint kTryAgain = -1;

std::mutex gPersistentLock;
std::map<ANativeWindow*, jobject>& Persistent() {  // createPersistentInputSurface's Surfaces
  static auto* m = new std::map<ANativeWindow*, jobject>;
  return *m;
}

jobject WindowSurface(JNIEnv* env, ANativeWindow* w) {
  if (!w) return nullptr;
  {
    std::lock_guard<std::mutex> g(gPersistentLock);
    auto it = Persistent().find(w);
    if (it != Persistent().end()) return env->NewLocalRef(it->second);
  }
  static auto toSurface =
      reinterpret_cast<jobject (*)(JNIEnv*, ANativeWindow*)>(dlsym(RTLD_DEFAULT, "ANativeWindow_toSurface"));
  return toSurface ? toSurface(env, w) : nullptr;
}
ANativeWindow* SurfaceWindow(JNIEnv* env, jobject surface) {
  static auto fromSurface =
      reinterpret_cast<ANativeWindow* (*)(JNIEnv*, jobject)>(dlsym(RTLD_DEFAULT, "ANativeWindow_fromSurface"));
  return surface && fromSurface ? fromSurface(env, surface) : nullptr;
}

AMediaCodec* MakeCodec(jmethodID Ids::* how, const char* name) {
  if (!name) return nullptr;
  Call c;
  if (!c.env) return nullptr;
  const Ids& j = J(c.env);
  jobject codec = Global(c, c->CallStaticObjectMethod(j.codec, j.*how, c->NewStringUTF(name)));
  if (!codec) return nullptr;
  auto* m = new AMediaCodec;
  m->codec = codec;
  m->info = c->NewGlobalRef(c->NewObject(j.info, j.infoNew));
  return m;
}

template <typename... Args>
media_status_t CodecCall(AMediaCodec* m, jmethodID Ids::* method, Args... args) {
  if (!m) return AMEDIA_ERROR_INVALID_OBJECT;
  Call c;
  c->CallVoidMethod(m->codec, J(c.env).*method, args...);
  return c.Status();
}

uint8_t* CodecBuffer(AMediaCodec* m, jmethodID Ids::* method, size_t index, size_t* size) {
  if (size) *size = 0;
  if (!m) return nullptr;
  Call c;
  jobject b = c->CallObjectMethod(m->codec, J(c.env).*method, static_cast<jint>(index));
  if (c.Failed() || !b) return nullptr;
  if (size) *size = static_cast<size_t>(c->GetDirectBufferCapacity(b));
  return static_cast<uint8_t*>(c->GetDirectBufferAddress(b));
}

jobject Helper(Call& c, AMediaCodec* m) {
  if (!m->helper) m->helper = Global(c, c->NewObject(J(c.env).helper, J(c.env).helperNew, reinterpret_cast<jlong>(m)));
  return m->helper;
}

AMediaCodec* M(jlong p) { return reinterpret_cast<AMediaCodec*>(p); }
void h_input(JNIEnv*, jclass, jlong p, jint index) {
  AMediaCodec* m = M(p);
  if (m->async.onAsyncInputAvailable) m->async.onAsyncInputAvailable(m, m->asyncData, index);
}
void h_output(JNIEnv*, jclass, jlong p, jint index, jint offset, jint size, jlong time, jint flags) {
  AMediaCodec* m = M(p);
  AMediaCodecBufferInfo info = {offset, size, time, static_cast<uint32_t>(flags)};
  if (m->async.onAsyncOutputAvailable) m->async.onAsyncOutputAvailable(m, m->asyncData, index, &info);
}
void h_format(JNIEnv*, jclass, jlong p, jobject format) {
  AMediaCodec* m = M(p);
  if (!m->async.onAsyncFormatChanged) return;
  AMediaFormat* f;
  {
    Call c;
    f = FromJava(c, format);
  }
  m->async.onAsyncFormatChanged(m, m->asyncData, f ? f : new AMediaFormat);
}
void h_error(JNIEnv* env, jclass, jlong p, jint, jint action, jstring detail) {
  AMediaCodec* m = M(p);
  std::string text = Text(env, detail);
  if (m->async.onAsyncError) m->async.onAsyncError(m, m->asyncData, AMEDIA_ERROR_UNKNOWN, action, text.c_str());
}
void h_rendered(JNIEnv*, jclass, jlong p, jlong time, jlong nano) {
  AMediaCodec* m = M(p);
  if (m->rendered) m->rendered(m, m->renderedData, time, nano);
}

void RegisterHelper(JNIEnv* env, jclass helper) {
#define N(name, sig, fn) {const_cast<char*>(name), const_cast<char*>(sig), reinterpret_cast<void*>(fn)}
  const JNINativeMethod natives[] = {
      N("nativeInput", "(JI)V", h_input),
      N("nativeOutput", "(JIIIJI)V", h_output),
      N("nativeFormat", "(JLandroid/media/MediaFormat;)V", h_format),
      N("nativeError", "(JIILjava/lang/String;)V", h_error),
      N("nativeRendered", "(JJJ)V", h_rendered),
  };
#undef N
  env->RegisterNatives(helper, natives, sizeof natives / sizeof *natives);
}

}  // namespace

NDK_EXPORT AMediaCodec* AMediaCodec_createCodecByName(const char* name) { return MakeCodec(&Ids::byName, name); }
NDK_EXPORT AMediaCodec* AMediaCodec_createDecoderByType(const char* mime) { return MakeCodec(&Ids::decoder, mime); }
NDK_EXPORT AMediaCodec* AMediaCodec_createEncoderByType(const char* mime) { return MakeCodec(&Ids::encoder, mime); }

NDK_EXPORT media_status_t AMediaCodec_delete(AMediaCodec* m) {
  if (!m) return AMEDIA_OK;
  Call c;
  if (m->helper) c->CallVoidMethod(m->helper, J(c.env).helperClose);
  c->CallVoidMethod(m->codec, J(c.env).release);
  media_status_t status = c.Status();
  for (jobject* o : {&m->codec, &m->info, &m->surface, &m->input, &m->helper}) Drop(c.env, o);
  delete m;
  return status;
}

NDK_EXPORT media_status_t AMediaCodec_configure(AMediaCodec* m, const AMediaFormat* format, ANativeWindow* window,
                                                AMediaCrypto* crypto, uint32_t flags) {
  if (!m) return AMEDIA_ERROR_INVALID_OBJECT;
  if (!format) return AMEDIA_ERROR_INVALID_PARAMETER;
  if (crypto) return AMEDIA_ERROR_UNSUPPORTED;
  Call c;
  jobject surface = WindowSurface(c.env, window);
  c->CallVoidMethod(m->codec, J(c.env).configure, ToJava(c, format), surface, nullptr, static_cast<jint>(flags));
  if (c.Failed()) return c.Status();
  Drop(c.env, &m->surface);
  m->surface = Global(c, surface);
  return AMEDIA_OK;
}

NDK_EXPORT media_status_t AMediaCodec_start(AMediaCodec* m) { return CodecCall(m, &Ids::start); }
NDK_EXPORT media_status_t AMediaCodec_stop(AMediaCodec* m) { return CodecCall(m, &Ids::stop); }
NDK_EXPORT media_status_t AMediaCodec_flush(AMediaCodec* m) { return CodecCall(m, &Ids::flush); }
NDK_EXPORT uint8_t* AMediaCodec_getInputBuffer(AMediaCodec* m, size_t index, size_t* size) {
  return CodecBuffer(m, &Ids::getInput, index, size);
}
NDK_EXPORT uint8_t* AMediaCodec_getOutputBuffer(AMediaCodec* m, size_t index, size_t* size) {
  return CodecBuffer(m, &Ids::getOutput, index, size);
}

NDK_EXPORT ssize_t AMediaCodec_dequeueInputBuffer(AMediaCodec* m, int64_t timeoutUs) {
  if (!m) return AMEDIA_ERROR_INVALID_OBJECT;
  Call c;
  jint r = c->CallIntMethod(m->codec, J(c.env).dequeueInput, static_cast<jlong>(timeoutUs));
  return c.Failed() ? c.Status() : r;
}
NDK_EXPORT media_status_t AMediaCodec_queueInputBuffer(AMediaCodec* m, size_t index, int64_t offset, size_t size,
                                                       uint64_t time, uint32_t flags) {
  return CodecCall(m, &Ids::queueInput, static_cast<jint>(index), static_cast<jint>(offset), static_cast<jint>(size),
                   static_cast<jlong>(time), static_cast<jint>(flags));
}
NDK_EXPORT ssize_t AMediaCodec_dequeueOutputBuffer(AMediaCodec* m, AMediaCodecBufferInfo* info, int64_t timeoutUs) {
  if (!m) return AMEDIA_ERROR_INVALID_OBJECT;
  Call c;
  const Ids& j = J(c.env);
  jint r = c->CallIntMethod(m->codec, j.dequeueOutput, m->info, static_cast<jlong>(timeoutUs));
  if (c.Failed()) return c.Status();
  if (r >= 0 && info) {
    info->offset = c->GetIntField(m->info, j.infoOffset);
    info->size = c->GetIntField(m->info, j.infoSize);
    info->presentationTimeUs = c->GetLongField(m->info, j.infoTime);
    info->flags = static_cast<uint32_t>(c->GetIntField(m->info, j.infoFlags));
  }
  return r;
}
NDK_EXPORT media_status_t AMediaCodec_releaseOutputBuffer(AMediaCodec* m, size_t index, bool render) {
  return CodecCall(m, &Ids::releaseOutput, static_cast<jint>(index), static_cast<jint>(render));
}
NDK_EXPORT media_status_t AMediaCodec_releaseOutputBufferAtTime(AMediaCodec* m, size_t index, int64_t timestampNs) {
  return CodecCall(m, &Ids::releaseOutputAt, static_cast<jint>(index), static_cast<jlong>(timestampNs));
}

NDK_EXPORT AMediaFormat* AMediaCodec_getOutputFormat(AMediaCodec* m) {
  if (!m) return nullptr;
  Call c;
  return FromJava(c, c->CallObjectMethod(m->codec, J(c.env).outputFormat));
}
NDK_EXPORT AMediaFormat* AMediaCodec_getInputFormat(AMediaCodec* m) {
  if (!m) return nullptr;
  Call c;
  return FromJava(c, c->CallObjectMethod(m->codec, J(c.env).inputFormat));
}
NDK_EXPORT AMediaFormat* AMediaCodec_getBufferFormat(AMediaCodec* m, size_t index) {
  if (!m) return nullptr;
  Call c;
  return FromJava(c, c->CallObjectMethod(m->codec, J(c.env).outputFormatAt, static_cast<jint>(index)));
}

NDK_EXPORT media_status_t AMediaCodec_setOutputSurface(AMediaCodec* m, ANativeWindow* window) {
  if (!m) return AMEDIA_ERROR_INVALID_OBJECT;
  Call c;
  jobject surface = WindowSurface(c.env, window);
  c->CallVoidMethod(m->codec, J(c.env).setOutputSurface, surface);
  if (c.Failed()) return c.Status();
  Drop(c.env, &m->surface);
  m->surface = Global(c, surface);
  return AMEDIA_OK;
}
NDK_EXPORT media_status_t AMediaCodec_createInputSurface(AMediaCodec* m, ANativeWindow** out) {
  if (!m || !out) return AMEDIA_ERROR_INVALID_OBJECT;
  *out = nullptr;
  Call c;
  jobject surface = c->CallObjectMethod(m->codec, J(c.env).createSurface);
  if (c.Failed()) return c.Status();
  Drop(c.env, &m->input);
  m->input = Global(c, surface);
  *out = SurfaceWindow(c.env, surface);
  return *out ? AMEDIA_OK : AMEDIA_ERROR_UNKNOWN;
}
NDK_EXPORT media_status_t AMediaCodec_createPersistentInputSurface(ANativeWindow** out) {
  if (!out) return AMEDIA_ERROR_INVALID_PARAMETER;
  *out = nullptr;
  Call c;
  if (!c.env) return AMEDIA_ERROR_UNKNOWN;
  jobject surface = c->CallStaticObjectMethod(J(c.env).codec, J(c.env).createPersistent);
  if (c.Failed()) return c.Status();
  *out = SurfaceWindow(c.env, surface);
  if (!*out) return AMEDIA_ERROR_UNKNOWN;
  std::lock_guard<std::mutex> g(gPersistentLock);
  Persistent()[*out] = c->NewGlobalRef(surface);
  return AMEDIA_OK;
}
NDK_EXPORT media_status_t AMediaCodec_setInputSurface(AMediaCodec* m, ANativeWindow* window) {
  if (!m) return AMEDIA_ERROR_INVALID_OBJECT;
  Call c;
  c->CallVoidMethod(m->codec, J(c.env).setInputSurface, WindowSurface(c.env, window));
  return c.Status();
}
NDK_EXPORT media_status_t AMediaCodec_setParameters(AMediaCodec* m, const AMediaFormat* params) {
  if (!m) return AMEDIA_ERROR_INVALID_OBJECT;
  if (!params) return AMEDIA_ERROR_INVALID_PARAMETER;
  Call c;
  const Ids& j = J(c.env);
  jobject b = c->NewObject(j.bundle, j.bundleNew);
  for (const auto& [key, value] : params->values) {
    c->PushLocalFrame(4);
    jstring k = c->NewStringUTF(key.c_str());
    if (auto* v = std::get_if<int32_t>(&value)) c->CallVoidMethod(b, j.bundleInt, k, *v);
    if (auto* v = std::get_if<int64_t>(&value)) c->CallVoidMethod(b, j.bundleLong, k, static_cast<jlong>(*v));
    if (auto* v = std::get_if<float>(&value)) c->CallVoidMethod(b, j.bundleFloat, k, static_cast<jdouble>(*v));
    if (auto* v = std::get_if<std::string>(&value)) c->CallVoidMethod(b, j.bundleString, k, c->NewStringUTF(v->c_str()));
    if (auto* v = std::get_if<Bytes>(&value)) c->CallVoidMethod(b, j.bundleBytes, k, Array(c.env, *v));
    c->PopLocalFrame(nullptr);
  }
  c->CallVoidMethod(m->codec, j.setParameters, b);
  return c.Status();
}
NDK_EXPORT media_status_t AMediaCodec_signalEndOfInputStream(AMediaCodec* m) { return CodecCall(m, &Ids::signalEnd); }

NDK_EXPORT media_status_t AMediaCodec_getName(AMediaCodec* m, char** out) {
  if (!m) return AMEDIA_ERROR_INVALID_OBJECT;
  if (!out) return AMEDIA_ERROR_INVALID_PARAMETER;
  Call c;
  jobject name = c->CallObjectMethod(m->codec, J(c.env).getName);
  if (c.Failed()) return c.Status();
  *out = strdup(Text(c.env, name).c_str());
  return AMEDIA_OK;
}
NDK_EXPORT void AMediaCodec_releaseName(AMediaCodec*, char* name) { free(name); }

NDK_EXPORT media_status_t AMediaCodec_setAsyncNotifyCallback(AMediaCodec* m, AMediaCodecOnAsyncNotifyCallback callback,
                                                             void* userdata) {
  if (!m) return AMEDIA_ERROR_INVALID_OBJECT;
  Call c;
  bool on = callback.onAsyncInputAvailable || callback.onAsyncOutputAvailable || callback.onAsyncFormatChanged ||
            callback.onAsyncError;
  m->async = callback;
  m->asyncData = userdata;
  if (jobject helper = Helper(c, m)) c->CallVoidMethod(helper, J(c.env).helperListen, m->codec, static_cast<jint>(on));
  return c.Status();
}
NDK_EXPORT media_status_t AMediaCodec_setOnFrameRenderedCallback(AMediaCodec* m, AMediaCodecOnFrameRendered callback,
                                                                 void* userdata) {
  if (!m) return AMEDIA_ERROR_INVALID_OBJECT;
  Call c;
  m->rendered = callback;
  m->renderedData = userdata;
  if (jobject helper = Helper(c, m)) {
    c->CallVoidMethod(helper, J(c.env).helperRendered, m->codec, static_cast<jint>(callback != nullptr));
  }
  return c.Status();
}
NDK_EXPORT media_status_t AMediaCodec_releaseCrypto(AMediaCodec* m) {
  return m ? AMEDIA_OK : AMEDIA_ERROR_INVALID_OBJECT;
}
NDK_EXPORT bool AMediaCodecActionCode_isTransient(int32_t action) { return action == 1; }
NDK_EXPORT bool AMediaCodecActionCode_isRecoverable(int32_t action) { return action == 2; }

struct AMediaCodecCryptoInfo {
  uint8_t key[16], iv[16];
  int mode;
  cryptoinfo_pattern_t pattern;
  std::vector<size_t> clear, encrypted;
};
NDK_EXPORT AMediaCodecCryptoInfo* AMediaCodecCryptoInfo_new(int n, uint8_t key[16], uint8_t iv[16], int mode,
                                                            size_t* clear, size_t* encrypted) {
  auto* i = new AMediaCodecCryptoInfo{};
  if (key) memcpy(i->key, key, 16);
  if (iv) memcpy(i->iv, iv, 16);
  i->mode = mode;
  i->clear.assign(clear, clear + n);
  i->encrypted.assign(encrypted, encrypted + n);
  return i;
}
NDK_EXPORT media_status_t AMediaCodecCryptoInfo_delete(AMediaCodecCryptoInfo* i) {
  delete i;
  return AMEDIA_OK;
}
NDK_EXPORT void AMediaCodecCryptoInfo_setPattern(AMediaCodecCryptoInfo* i, cryptoinfo_pattern_t* p) { i->pattern = *p; }
NDK_EXPORT size_t AMediaCodecCryptoInfo_getNumSubSamples(AMediaCodecCryptoInfo* i) { return i ? i->clear.size() : 0; }
NDK_EXPORT int AMediaCodecCryptoInfo_getMode(AMediaCodecCryptoInfo* i) { return i ? i->mode : 0; }
namespace {
media_status_t CopyOut(const void* from, size_t n, void* dst) {
  if (!dst) return AMEDIA_ERROR_INVALID_PARAMETER;
  memcpy(dst, from, n);
  return AMEDIA_OK;
}
}  // namespace
NDK_EXPORT media_status_t AMediaCodecCryptoInfo_getKey(AMediaCodecCryptoInfo* i, uint8_t* dst) {
  return i ? CopyOut(i->key, 16, dst) : AMEDIA_ERROR_INVALID_OBJECT;
}
NDK_EXPORT media_status_t AMediaCodecCryptoInfo_getIV(AMediaCodecCryptoInfo* i, uint8_t* dst) {
  return i ? CopyOut(i->iv, 16, dst) : AMEDIA_ERROR_INVALID_OBJECT;
}
NDK_EXPORT media_status_t AMediaCodecCryptoInfo_getClearBytes(AMediaCodecCryptoInfo* i, size_t* dst) {
  return i ? CopyOut(i->clear.data(), i->clear.size() * sizeof *dst, dst) : AMEDIA_ERROR_INVALID_OBJECT;
}
NDK_EXPORT media_status_t AMediaCodecCryptoInfo_getEncryptedBytes(AMediaCodecCryptoInfo* i, size_t* dst) {
  return i ? CopyOut(i->encrypted.data(), i->encrypted.size() * sizeof *dst, dst) : AMEDIA_ERROR_INVALID_OBJECT;
}
// Samples that are not encrypted after all may come this way too.
NDK_EXPORT media_status_t AMediaCodec_queueSecureInputBuffer(AMediaCodec* m, size_t index, int64_t offset,
                                                             AMediaCodecCryptoInfo* i, uint64_t time, uint32_t flags) {
  if (!m) return AMEDIA_ERROR_INVALID_OBJECT;
  if (!i) return AMEDIA_ERROR_INVALID_PARAMETER;
  size_t size = 0;
  for (size_t n : i->clear) size += n;
  for (size_t n : i->encrypted) {
    if (n && i->mode != 0) return AMEDIA_ERROR_UNSUPPORTED;
    size += n;
  }
  return AMediaCodec_queueInputBuffer(m, index, offset, size, time, flags);
}

// ---- AMediaDataSource, AMediaExtractor -----------------------------------------------------------

struct AMediaDataSource {
  void* data = nullptr;
  AMediaDataSourceReadAt readAt = nullptr;
  AMediaDataSourceGetSize getSize = nullptr;
  AMediaDataSourceClose close = nullptr;
  AMediaDataSourceGetAvailableSize available = nullptr;
  std::string uri;
};
NDK_EXPORT AMediaDataSource* AMediaDataSource_new() { return new AMediaDataSource; }
NDK_EXPORT AMediaDataSource* AMediaDataSource_newUri(const char* uri, int, const char* const*) {
  auto* s = new AMediaDataSource;
  s->uri = uri ? uri : "";
  return s;
}
NDK_EXPORT void AMediaDataSource_delete(AMediaDataSource* s) { delete s; }
NDK_EXPORT void AMediaDataSource_setUserdata(AMediaDataSource* s, void* data) { s->data = data; }
NDK_EXPORT void AMediaDataSource_setReadAt(AMediaDataSource* s, AMediaDataSourceReadAt f) { s->readAt = f; }
NDK_EXPORT void AMediaDataSource_setGetSize(AMediaDataSource* s, AMediaDataSourceGetSize f) { s->getSize = f; }
NDK_EXPORT void AMediaDataSource_setClose(AMediaDataSource* s, AMediaDataSourceClose f) { s->close = f; }
NDK_EXPORT void AMediaDataSource_setGetAvailableSize(AMediaDataSource* s, AMediaDataSourceGetAvailableSize f) {
  s->available = f;
}
NDK_EXPORT void AMediaDataSource_close(AMediaDataSource* s) {
  if (s->close) s->close(s->data);
}

struct AMediaExtractor {
  jobject it;  // (global) MediaExtractor
};

namespace {

jobject Descriptor(Call& c, int fd) {
  const Ids& j = J(c.env);
  jobject o = c->NewObject(j.fd, j.fdNew);
  c->CallVoidMethod(o, j.fdSet, fd);
  return o;
}

template <typename... Args>
jlong ExtractorLong(AMediaExtractor* x, jmethodID Ids::* method, jlong failed) {
  if (!x) return failed;
  Call c;
  jlong r = c->CallLongMethod(x->it, J(c.env).*method);
  return c.Failed() ? failed : r;
}
jint ExtractorInt(AMediaExtractor* x, jmethodID Ids::* method, jint failed) {
  if (!x) return failed;
  Call c;
  jint r = c->CallIntMethod(x->it, J(c.env).*method);
  return c.Failed() ? failed : r;
}
template <typename... Args>
media_status_t ExtractorCall(AMediaExtractor* x, jmethodID Ids::* method, Args... args) {
  if (!x) return AMEDIA_ERROR_INVALID_OBJECT;
  Call c;
  c->CallVoidMethod(x->it, J(c.env).*method, args...);
  return c.Status();
}

}  // namespace

NDK_EXPORT AMediaExtractor* AMediaExtractor_new() {
  Call c;
  if (!c.env) return nullptr;
  jobject it = Global(c, c->NewObject(J(c.env).extractor, J(c.env).exNew));
  return it ? new AMediaExtractor{it} : nullptr;
}
NDK_EXPORT media_status_t AMediaExtractor_delete(AMediaExtractor* x) {
  if (!x) return AMEDIA_OK;
  media_status_t status = ExtractorCall(x, &Ids::exRelease);
  Call c;
  Drop(c.env, &x->it);
  delete x;
  return status;
}
NDK_EXPORT media_status_t AMediaExtractor_setDataSourceFd(AMediaExtractor* x, int fd, int64_t offset, int64_t length) {
  if (!x) return AMEDIA_ERROR_INVALID_OBJECT;
  Call c;
  c->CallVoidMethod(x->it, J(c.env).exFd, Descriptor(c, fd), static_cast<jlong>(offset), static_cast<jlong>(length));
  return c.Status();
}
NDK_EXPORT media_status_t AMediaExtractor_setDataSource(AMediaExtractor* x, const char* location) {
  if (!x) return AMEDIA_ERROR_INVALID_OBJECT;
  if (!location) return AMEDIA_ERROR_INVALID_PARAMETER;
  Call c;
  c->CallVoidMethod(x->it, J(c.env).exPath, c->NewStringUTF(location));
  return c.Status();
}
// Read whole into a temporary file, as the Java extractor does with a MediaDataSource.
NDK_EXPORT media_status_t AMediaExtractor_setDataSourceCustom(AMediaExtractor* x, AMediaDataSource* s) {
  if (!x) return AMEDIA_ERROR_INVALID_OBJECT;
  if (!s) return AMEDIA_ERROR_INVALID_PARAMETER;
  if (!s->readAt) return AMediaExtractor_setDataSource(x, s->uri.c_str());
  char path[1024];
  const char* tmp = getenv("TMPDIR");
  snprintf(path, sizeof path, "%s/andropkg-extractor-XXXXXX", tmp ? tmp : "/tmp");
  int fd = mkstemp(path);
  if (fd < 0) return AMEDIA_ERROR_IO;
  unlink(path);
  ssize_t size = s->getSize ? s->getSize(s->data) : -1;
  std::vector<uint8_t> chunk(1 << 16);
  bool ok = true;
  for (int64_t at = 0; ok && (size < 0 || at < size);) {
    ssize_t n = s->readAt(s->data, at, chunk.data(), chunk.size());
    if (n <= 0) break;
    ok = pwrite(fd, chunk.data(), static_cast<size_t>(n), at) == n;
    at += n;
  }
  media_status_t status =
      ok ? AMediaExtractor_setDataSourceFd(x, fd, 0, lseek(fd, 0, SEEK_END)) : AMEDIA_ERROR_IO;
  close(fd);
  return status;
}

NDK_EXPORT size_t AMediaExtractor_getTrackCount(AMediaExtractor* x) {
  return static_cast<size_t>(ExtractorInt(x, &Ids::exCount, 0));
}
NDK_EXPORT AMediaFormat* AMediaExtractor_getTrackFormat(AMediaExtractor* x, size_t index) {
  if (!x) return nullptr;
  Call c;
  return FromJava(c, c->CallObjectMethod(x->it, J(c.env).exFormat, static_cast<jint>(index)));
}
NDK_EXPORT AMediaFormat* AMediaExtractor_getFileFormat(AMediaExtractor* x) {
  if (!x) return nullptr;
  Call c;
  jobject map = c->CallObjectMethod(x->it, J(c.env).exFileFormat);
  if (c.Failed()) return nullptr;
  auto* f = new AMediaFormat;
  Read(c, map, f);
  return f;
}
NDK_EXPORT media_status_t AMediaExtractor_selectTrack(AMediaExtractor* x, size_t index) {
  return ExtractorCall(x, &Ids::exSelect, static_cast<jint>(index));
}
NDK_EXPORT media_status_t AMediaExtractor_unselectTrack(AMediaExtractor* x, size_t index) {
  return ExtractorCall(x, &Ids::exUnselect, static_cast<jint>(index));
}
NDK_EXPORT ssize_t AMediaExtractor_readSampleData(AMediaExtractor* x, uint8_t* buffer, size_t capacity) {
  if (!x) return -1;
  Call c;
  jobject b = c->NewDirectByteBuffer(buffer, static_cast<jlong>(capacity));
  jint n = b ? c->CallIntMethod(x->it, J(c.env).exRead, b, 0) : -1;
  return c.Failed() ? c.Status() : n;
}
NDK_EXPORT ssize_t AMediaExtractor_getSampleSize(AMediaExtractor* x) {
  return static_cast<ssize_t>(ExtractorLong(x, &Ids::exSize, -1));
}
NDK_EXPORT uint32_t AMediaExtractor_getSampleFlags(AMediaExtractor* x) {
  return static_cast<uint32_t>(ExtractorInt(x, &Ids::exFlags, -1));
}
NDK_EXPORT int AMediaExtractor_getSampleTrackIndex(AMediaExtractor* x) { return ExtractorInt(x, &Ids::exTrack, -1); }
NDK_EXPORT int64_t AMediaExtractor_getSampleTime(AMediaExtractor* x) { return ExtractorLong(x, &Ids::exTime, -1); }
NDK_EXPORT int64_t AMediaExtractor_getCachedDuration(AMediaExtractor* x) {
  return ExtractorLong(x, &Ids::exCached, -1);
}
NDK_EXPORT bool AMediaExtractor_advance(AMediaExtractor* x) {
  if (!x) return false;
  Call c;
  bool more = c->CallBooleanMethod(x->it, J(c.env).exAdvance) != JNI_FALSE;
  return !c.Failed() && more;
}
NDK_EXPORT media_status_t AMediaExtractor_seekTo(AMediaExtractor* x, int64_t timeUs, int mode) {
  return ExtractorCall(x, &Ids::exSeek, static_cast<jlong>(timeUs), static_cast<jint>(mode));
}
NDK_EXPORT media_status_t AMediaExtractor_getSampleFormat(AMediaExtractor* x, AMediaFormat* f) {
  if (!x) return AMEDIA_ERROR_INVALID_OBJECT;
  if (!f) return AMEDIA_ERROR_INVALID_PARAMETER;
  int64_t time = AMediaExtractor_getSampleTime(x);
  if (time < 0) return AMEDIA_ERROR_END_OF_STREAM;
  f->values.clear();
  f->values[AMEDIAFORMAT_KEY_TIME_US] = time;
  f->values[AMEDIAFORMAT_KEY_TRACK_INDEX] = static_cast<int32_t>(AMediaExtractor_getSampleTrackIndex(x));
  f->values[AMEDIAFORMAT_KEY_IS_SYNC_FRAME] = static_cast<int32_t>(AMediaExtractor_getSampleFlags(x) & 1);
  return AMEDIA_OK;
}
NDK_EXPORT void* AMediaExtractor_getPsshInfo(AMediaExtractor*) { return nullptr; }
NDK_EXPORT AMediaCodecCryptoInfo* AMediaExtractor_getSampleCryptoInfo(AMediaExtractor*) { return nullptr; }

// ---- AMediaMuxer ---------------------------------------------------------------------------------

struct AMediaMuxer {
  jobject it;  // (global) MediaMuxer
  std::vector<AMediaFormat> tracks;
};

namespace {
template <typename... Args>
media_status_t MuxerCall(AMediaMuxer* m, jmethodID Ids::* method, Args... args) {
  if (!m) return AMEDIA_ERROR_INVALID_OBJECT;
  Call c;
  c->CallVoidMethod(m->it, J(c.env).*method, args...);
  return c.Status();
}
}  // namespace

NDK_EXPORT AMediaMuxer* AMediaMuxer_new(int fd, int format) {
  Call c;
  if (!c.env) return nullptr;
  jobject it = Global(c, c->NewObject(J(c.env).muxer, J(c.env).muxNew, Descriptor(c, fd), static_cast<jint>(format)));
  return it ? new AMediaMuxer{it, {}} : nullptr;
}
NDK_EXPORT AMediaMuxer* AMediaMuxer_append(int, int) {
  LOGW("libmediandk: AMediaMuxer_append: files cannot be continued");
  return nullptr;
}
NDK_EXPORT media_status_t AMediaMuxer_delete(AMediaMuxer* m) {
  if (!m) return AMEDIA_OK;
  media_status_t status = MuxerCall(m, &Ids::muxRelease);
  Call c;
  Drop(c.env, &m->it);
  delete m;
  return status;
}
NDK_EXPORT media_status_t AMediaMuxer_setLocation(AMediaMuxer* m, float latitude, float longitude) {
  return MuxerCall(m, &Ids::muxLocation, static_cast<jdouble>(latitude), static_cast<jdouble>(longitude));
}
NDK_EXPORT media_status_t AMediaMuxer_setOrientationHint(AMediaMuxer* m, int degrees) {
  return MuxerCall(m, &Ids::muxRotation, static_cast<jint>(degrees));
}
NDK_EXPORT ssize_t AMediaMuxer_addTrack(AMediaMuxer* m, const AMediaFormat* format) {
  if (!m) return AMEDIA_ERROR_INVALID_OBJECT;
  if (!format) return AMEDIA_ERROR_INVALID_PARAMETER;
  Call c;
  jint track = c->CallIntMethod(m->it, J(c.env).muxAdd, ToJava(c, format));
  if (c.Failed()) return c.Status();
  m->tracks.push_back(*format);
  return track;
}
NDK_EXPORT ssize_t AMediaMuxer_getTrackCount(AMediaMuxer* m) {
  return m ? static_cast<ssize_t>(m->tracks.size()) : AMEDIA_ERROR_INVALID_OBJECT;
}
NDK_EXPORT AMediaFormat* AMediaMuxer_getTrackFormat(AMediaMuxer* m, size_t index) {
  return m && index < m->tracks.size() ? new AMediaFormat(m->tracks[index]) : nullptr;
}
NDK_EXPORT media_status_t AMediaMuxer_start(AMediaMuxer* m) { return MuxerCall(m, &Ids::muxStart); }
NDK_EXPORT media_status_t AMediaMuxer_stop(AMediaMuxer* m) { return MuxerCall(m, &Ids::muxStop); }
NDK_EXPORT media_status_t AMediaMuxer_writeSampleData(AMediaMuxer* m, size_t track, const uint8_t* data,
                                                      const AMediaCodecBufferInfo* info) {
  if (!m) return AMEDIA_ERROR_INVALID_OBJECT;
  if (!data || !info) return AMEDIA_ERROR_INVALID_PARAMETER;
  Call c;
  const Ids& j = J(c.env);
  jobject i = c->NewObject(j.info, j.infoNew);
  c->CallVoidMethod(i, j.infoSet, info->offset, info->size, static_cast<jlong>(info->presentationTimeUs),
                    static_cast<jint>(info->flags));
  jobject b = c->NewDirectByteBuffer(const_cast<uint8_t*>(data), static_cast<jlong>(info->offset) + info->size);
  c->CallVoidMethod(m->it, j.muxWrite, static_cast<jint>(track), b, i);
  return c.Status();
}

// ---- AMediaCrypto, AMediaDrm: no scheme ----------------------------------------------------------

NDK_EXPORT bool AMediaCrypto_isCryptoSchemeSupported(const uint8_t*) { return false; }
NDK_EXPORT bool AMediaCrypto_requiresSecureDecoderComponent(const char*) { return false; }
NDK_EXPORT AMediaCrypto* AMediaCrypto_new(const uint8_t*, const void*, size_t) { return nullptr; }
NDK_EXPORT void AMediaCrypto_delete(AMediaCrypto*) {}
NDK_EXPORT bool AMediaDrm_isCryptoSchemeSupported(const uint8_t*, const char*) { return false; }
NDK_EXPORT AMediaDrm* AMediaDrm_createByUUID(const uint8_t*) { return nullptr; }
NDK_EXPORT void AMediaDrm_release(AMediaDrm*) {}
#define NO_DRM(name) \
  NDK_EXPORT media_status_t name(AMediaDrm*) { return AMEDIA_ERROR_INVALID_OBJECT; }
NO_DRM(AMediaDrm_closeSession)
NO_DRM(AMediaDrm_decrypt)
NO_DRM(AMediaDrm_encrypt)
NO_DRM(AMediaDrm_getKeyRequest)
NO_DRM(AMediaDrm_getKeyRequestWithDefaultUrlAndType)
NO_DRM(AMediaDrm_getPropertyByteArray)
NO_DRM(AMediaDrm_getPropertyString)
NO_DRM(AMediaDrm_getProvisionRequest)
NO_DRM(AMediaDrm_getSecureStops)
NO_DRM(AMediaDrm_openSession)
NO_DRM(AMediaDrm_provideKeyResponse)
NO_DRM(AMediaDrm_provideProvisionResponse)
NO_DRM(AMediaDrm_queryKeyStatus)
NO_DRM(AMediaDrm_releaseSecureStops)
NO_DRM(AMediaDrm_removeKeys)
NO_DRM(AMediaDrm_restoreKeys)
NO_DRM(AMediaDrm_setOnEventListener)
NO_DRM(AMediaDrm_setOnExpirationUpdateListener)
NO_DRM(AMediaDrm_setOnKeysChangeListener)
NO_DRM(AMediaDrm_setPropertyByteArray)
NO_DRM(AMediaDrm_setPropertyString)
NO_DRM(AMediaDrm_sign)
NO_DRM(AMediaDrm_verify)
