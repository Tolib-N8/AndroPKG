// andropkg: android.hardware.camera2.impl.CameraMetadataNative without libcamera_metadata.
//
// Camera metadata (characteristics, capture requests and results) is a map from tag to raw
// values; Java marshals keys' types to and from the bytes. There is no camera HAL to share the
// packed camera_metadata_t layout with: the camera service is in-process (services'
// CameraServiceImpl), so a sorted map does. Tags and types: camera_tags.inc.
//
// Also here: what Camera2 asks about its output surfaces (SurfaceUtils), how public image
// formats map to HAL ones (PublicFormatUtils), and CamcorderProfile (media_profiles.xml).
#include <errno.h>
#include <jni.h>
#include <log/log.h>
#include <nativehelper/JNIHelp.h>
#include <string.h>

#include <map>
#include <memory>
#include <mutex>
#include <string>
#include <unordered_map>
#include <vector>

#include "../graphics/surface_consumer.h"
#include "camera_metadata.h"

using andropkg_camera::EntriesOf;
using andropkg_camera::kTypeSize;
using andropkg_camera::Metadata;
using andropkg_camera::TypeOf;

namespace {

struct TagInfo {
  const char* name;
  uint32_t tag;
  int type;
};
const TagInfo kTags[] = {
#include "camera_tags.inc"
};

// "android.control.aeMode" -> "CONTROL_AE_MODE", "...availableJpegRStreams" -> "..._JPEG_R_STREAMS".
std::string Spelling(const std::string& key) {
  static const std::string kPrefix = "android.";
  std::string k = key.compare(0, kPrefix.size(), kPrefix) == 0 ? key.substr(kPrefix.size()) : key;
  std::string out;
  for (size_t i = 0; i < k.size(); i++) {
    char c = k[i];
    if (c == '.') {
      out += '_';
      continue;
    }
    if (isupper(c) && i > 0 && k[i - 1] != '.' &&
        (!isupper(k[i - 1]) || (i + 1 < k.size() && islower(k[i + 1])))) {
      out += '_';
    }
    out += static_cast<char>(toupper(c));
  }
  return out;
}

const TagInfo* FindByName(const std::string& key) {
  static const auto* byName = [] {
    auto* m = new std::unordered_map<std::string, const TagInfo*>;
    for (const TagInfo& t : kTags) (*m)[t.name] = &t;
    return m;
  }();
  auto it = byName->find(Spelling(key));
  return it == byName->end() ? nullptr : it->second;
}

}  // namespace

int andropkg_camera::TypeOf(uint32_t tag) {
  static const auto* types = [] {
    auto* m = new std::unordered_map<uint32_t, int>;
    for (const TagInfo& t : kTags) (*m)[t.tag] = t.type;
    return m;
  }();
  auto it = types->find(tag);
  return it == types->end() ? -1 : it->second;
}

bool andropkg_camera::TagOf(const std::string& key, uint32_t* tag) {
  const TagInfo* t = FindByName(key);
  if (t) *tag = t->tag;
  return t != nullptr;
}

andropkg_camera::Entries andropkg_camera::EntriesOf(Metadata* m) {
  std::lock_guard<std::mutex> g(m->lock);
  return m->entries;
}

namespace {

Metadata* M(JNIEnv* env, jlong ptr) {
  if (ptr == 0) jniThrowException(env, "java/lang/IllegalStateException", "Metadata object was already closed");
  return reinterpret_cast<Metadata*>(ptr);
}

jlong m_allocate(JNIEnv*, jclass) { return reinterpret_cast<jlong>(new Metadata); }

jlong m_allocateCopy(JNIEnv* env, jclass, jlong other) {
  Metadata* o = M(env, other);
  if (!o) return 0;
  auto* m = new Metadata;
  m->entries = EntriesOf(o);
  return reinterpret_cast<jlong>(m);
}

// Every entry of `other` is added, replacing the ones already there.
void m_update(JNIEnv* env, jclass, jlong dst, jlong other) {
  Metadata* d = M(env, dst);
  Metadata* o = d ? M(env, other) : nullptr;
  if (!o || o == d) return;
  auto entries = EntriesOf(o);
  std::lock_guard<std::mutex> g(d->lock);
  for (auto& [tag, bytes] : entries) d->entries[tag] = std::move(bytes);
}

void m_close(JNIEnv*, jclass, jlong ptr) { delete reinterpret_cast<Metadata*>(ptr); }

void m_swap(JNIEnv* env, jclass, jlong a, jlong b) {
  Metadata* x = M(env, a);
  Metadata* y = x ? M(env, b) : nullptr;
  if (!y || x == y) return;
  std::scoped_lock g(x->lock, y->lock);
  x->entries.swap(y->entries);
}

jboolean m_isEmpty(JNIEnv* env, jclass, jlong ptr) {
  Metadata* m = M(env, ptr);
  return !m || EntriesOf(m).empty();
}

jint m_getEntryCount(JNIEnv* env, jclass, jlong ptr) {
  Metadata* m = M(env, ptr);
  return m ? static_cast<jint>(EntriesOf(m).size()) : 0;
}

jlong m_getBufferSize(JNIEnv* env, jclass, jlong ptr) {
  Metadata* m = M(env, ptr);
  if (!m) return 0;
  size_t n = 0;
  for (auto& [tag, bytes] : EntriesOf(m)) n += 16 + bytes.size();
  return static_cast<jlong>(n);
}

jint m_getTagFromKeyLocal(JNIEnv* env, jclass, jlong, jstring jkey) {
  if (!jkey) {
    jniThrowNullPointerException(env, "keyName");
    return 0;
  }
  const char* key = env->GetStringUTFChars(jkey, nullptr);
  const TagInfo* t = FindByName(key);
  if (!t) {
    jniThrowExceptionFmt(env, "java/lang/IllegalArgumentException", "Could not find tag for key '%s'", key);
  }
  env->ReleaseStringUTFChars(jkey, key);
  return t ? static_cast<jint>(t->tag) : 0;
}
jint m_getTagFromKey(JNIEnv* env, jclass c, jstring key, jlong /*vendor*/) {
  return m_getTagFromKeyLocal(env, c, 0, key);
}

jint m_getTypeFromTagLocal(JNIEnv* env, jclass, jlong, jint tag) {
  int type = TypeOf(static_cast<uint32_t>(tag));
  if (type < 0) jniThrowExceptionFmt(env, "java/lang/IllegalArgumentException", "Tag (%d) did not have a type", tag);
  return type;
}
jint m_getTypeFromTag(JNIEnv* env, jclass c, jint tag, jlong /*vendor*/) {
  return m_getTypeFromTagLocal(env, c, 0, tag);
}

jbyteArray m_readValues(JNIEnv* env, jclass c, jint tag, jlong ptr) {
  Metadata* m = M(env, ptr);
  if (!m || m_getTypeFromTagLocal(env, c, 0, tag) < 0) return nullptr;
  std::vector<uint8_t> bytes;
  {
    std::lock_guard<std::mutex> g(m->lock);
    auto it = m->entries.find(static_cast<uint32_t>(tag));
    if (it == m->entries.end()) return nullptr;
    bytes = it->second;
  }
  jbyteArray out = env->NewByteArray(static_cast<jsize>(bytes.size()));
  if (out) env->SetByteArrayRegion(out, 0, static_cast<jsize>(bytes.size()), reinterpret_cast<const jbyte*>(bytes.data()));
  return out;
}

void m_writeValues(JNIEnv* env, jclass c, jint tag, jbyteArray src, jlong ptr) {
  Metadata* m = M(env, ptr);
  if (!m) return;
  int type = m_getTypeFromTagLocal(env, c, 0, tag);
  if (type < 0) return;
  if (src == nullptr) {  // null erases the entry
    std::lock_guard<std::mutex> g(m->lock);
    m->entries.erase(static_cast<uint32_t>(tag));
    return;
  }
  std::vector<uint8_t> bytes(env->GetArrayLength(src));
  if (bytes.size() % kTypeSize[type] != 0) {
    jniThrowExceptionFmt(env, "java/lang/IllegalArgumentException",
                         "Expected byte array size to be a multiple of %d, got %zu", kTypeSize[type], bytes.size());
    return;
  }
  env->GetByteArrayRegion(src, 0, static_cast<jsize>(bytes.size()), reinterpret_cast<jbyte*>(bytes.data()));
  std::lock_guard<std::mutex> g(m->lock);
  m->entries[static_cast<uint32_t>(tag)] = std::move(bytes);
}

void m_dump(JNIEnv* env, jclass, jlong ptr) {
  Metadata* m = M(env, ptr);
  if (!m) return;
  for (auto& [tag, bytes] : EntriesOf(m)) ALOGI("camera metadata 0x%x: %zu bytes", tag, bytes.size());
}

void m_setVendorId(JNIEnv*, jclass, jlong, jlong) {}
jint m_setupGlobalVendorTagDescriptor(JNIEnv*, jclass) { return 0; }  // no vendor tags
jobject m_getAllVendorKeys(JNIEnv*, jclass, jlong, jclass) { return nullptr; }

// Parcels: the entries as one byte array (CaptureRequest and characteristics are Parcelable).
// [count] then per entry [tag, size, bytes].
void m_writeToParcel(JNIEnv* env, jclass, jobject parcel, jlong ptr) {
  Metadata* m = M(env, ptr);
  if (!m) return;
  auto entries = EntriesOf(m);
  std::vector<uint8_t> flat;
  auto put = [&](uint32_t v) { flat.insert(flat.end(), reinterpret_cast<uint8_t*>(&v), reinterpret_cast<uint8_t*>(&v) + 4); };
  put(static_cast<uint32_t>(entries.size()));
  for (auto& [tag, bytes] : entries) {
    put(tag);
    put(static_cast<uint32_t>(bytes.size()));
    flat.insert(flat.end(), bytes.begin(), bytes.end());
  }
  jbyteArray a = env->NewByteArray(static_cast<jsize>(flat.size()));
  if (!a) return;
  env->SetByteArrayRegion(a, 0, static_cast<jsize>(flat.size()), reinterpret_cast<const jbyte*>(flat.data()));
  jclass c = env->GetObjectClass(parcel);
  env->CallVoidMethod(parcel, env->GetMethodID(c, "writeByteArray", "([B)V"), a);
  env->DeleteLocalRef(c);
  env->DeleteLocalRef(a);
}

void m_readFromParcel(JNIEnv* env, jclass, jobject parcel, jlong ptr) {
  Metadata* m = M(env, ptr);
  if (!m) return;
  jclass c = env->GetObjectClass(parcel);
  auto a = static_cast<jbyteArray>(env->CallObjectMethod(parcel, env->GetMethodID(c, "createByteArray", "()[B")));
  env->DeleteLocalRef(c);
  if (env->ExceptionCheck()) return;
  std::map<uint32_t, std::vector<uint8_t>> entries;
  if (a) {
    std::vector<uint8_t> flat(env->GetArrayLength(a));
    env->GetByteArrayRegion(a, 0, static_cast<jsize>(flat.size()), reinterpret_cast<jbyte*>(flat.data()));
    env->DeleteLocalRef(a);
    size_t pos = 0;
    bool ok = true;
    auto get = [&]() -> uint32_t {
      uint32_t v = 0;
      if (flat.size() - pos < 4) return ok = false, 0;
      memcpy(&v, &flat[pos], 4);
      pos += 4;
      return v;
    };
    uint32_t n = get();
    for (uint32_t i = 0; ok && i < n; i++) {
      uint32_t tag = get(), size = get();
      if (!ok || size > flat.size() - pos) {
        ok = false;
        break;
      }
      entries[tag].assign(flat.begin() + pos, flat.begin() + pos + size);
      pos += size;
    }
    if (!ok) {
      jniThrowException(env, "android/os/BadParcelableException", "camera metadata");
      return;
    }
  }
  std::lock_guard<std::mutex> g(m->lock);
  m->entries.swap(entries);
}

// ---- android.hardware.camera2.utils.SurfaceUtils --------------------------------------------

bool InfoOf(JNIEnv* env, jobject surface, andropkg_surface_info* info, int64_t* id = nullptr) {
  int64_t s = andropkg_surface_of(env, surface);
  if (id) *id = s;
  if (s != 0 && andropkg_surface_get_info(s, info)) return true;
  jniThrowException(env, "java/lang/IllegalArgumentException", "Surface was abandoned");
  return false;
}

jint su_type(JNIEnv* env, jclass, jobject surface) {
  andropkg_surface_info i;
  return InfoOf(env, surface, &i) ? i.format : 0;
}
jint su_dataspace(JNIEnv* env, jclass, jobject surface) {
  andropkg_surface_info i;
  return InfoOf(env, surface, &i) ? i.dataspace : 0;
}
jint su_dimens(JNIEnv* env, jclass, jobject surface, jintArray out) {
  andropkg_surface_info i;
  if (!InfoOf(env, surface, &i)) return -EINVAL;
  if (!out || env->GetArrayLength(out) < 2) {
    jniThrowException(env, "java/lang/IllegalArgumentException", "dimens");
    return -EINVAL;
  }
  jint d[2] = {i.width, i.height};
  env->SetIntArrayRegion(out, 0, 2, d);
  return 0;
}
jlong su_usage(JNIEnv* env, jclass, jobject surface) {
  andropkg_surface_info i;
  return InfoOf(env, surface, &i) ? static_cast<jlong>(i.usage) : 0;
}
jlong su_id(JNIEnv* env, jclass, jobject surface) {
  andropkg_surface_info i;
  int64_t id = 0;
  return InfoOf(env, surface, &i, &id) ? id : 0;
}

// ---- android.media.PublicFormatUtils (libui's PublicFormat.cpp) -------------------------------

constexpr int kJpeg = 0x100, kYuv420 = 0x23, kPrivate = 0x22, kNv21 = 0x11, kYv12 = 0x32315659, kRawSensor = 0x20,
              kRaw10 = 0x25, kRaw12 = 0x26, kRawPrivate = 0x24, kDepth16 = 0x44363159, kDepthPoints = 0x101,
              kDepthJpeg = 0x69656963, kHeic = 0x48454946, kJpegR = 0x1005;
constexpr int kHalBlob = 0x21, kHalY16 = 0x20363159;
constexpr int kSpaceUnknown = 0, kSpaceArbitrary = 1, kSpaceJfif = 0x8C20000, kSpaceDepth = 0x1000,
              kSpaceDynamicDepth = 0x1002, kSpaceHeif = 0x1004, kSpaceJpegR = 0x1005;

jint pf_halFormat(JNIEnv*, jclass, jint f) {
  switch (f) {
    case kJpeg: case kDepthPoints: case kDepthJpeg: case kHeic: case kJpegR: return kHalBlob;
    case kDepth16: return kHalY16;
    default: return f;  // RAW_SENSOR, PRIVATE, YUV_420_888 and the RGB formats are the same
  }
}
jint pf_halDataspace(JNIEnv*, jclass, jint f) {
  switch (f) {
    case kJpeg: case kYuv420: case kNv21: case kYv12: return kSpaceJfif;
    case kDepthPoints: case kDepth16: return kSpaceDepth;
    case kRawSensor: case kRawPrivate: case kRaw10: case kRaw12: return kSpaceArbitrary;
    case kDepthJpeg: return kSpaceDynamicDepth;
    case kHeic: return kSpaceHeif;
    case kJpegR: return kSpaceJpegR;
    default: return kSpaceUnknown;
  }
}
jint pf_publicFormat(JNIEnv*, jclass, jint hal, jint dataspace) {
  if (hal != kHalBlob) return hal == kHalY16 && dataspace == kSpaceDepth ? kDepth16 : hal;
  switch (dataspace) {
    case kSpaceDepth: return kDepthPoints;
    case kSpaceDynamicDepth: return kDepthJpeg;
    case kSpaceHeif: return kHeic;
    case kSpaceJpegR: return kJpegR;
    default: return kJpeg;
  }
}

// ---- android.media.CamcorderProfile --------------------------------------------------------------
// H.264 and AAC in MP4 at 30 fps, for either camera.

struct Profile {
  int quality, width, height, bitrate;
};
constexpr Profile kProfiles[] = {
    {0 /* LOW */, 176, 144, 192000},     {1 /* HIGH */, 1920, 1080, 17000000}, {2 /* QCIF */, 176, 144, 192000},
    {3 /* CIF */, 352, 288, 720000},     {4 /* 480P */, 720, 480, 6000000},    {5 /* 720P */, 1280, 720, 12000000},
    {6 /* 1080P */, 1920, 1080, 17000000}, {7 /* QVGA */, 320, 240, 512000},   {9 /* VGA */, 640, 480, 4000000},
};
constexpr int kMpeg4 = 2, kH264 = 2, kAvcProfileHigh = 8, kAac = 3, kAacLc = 2, kDuration = 60;
constexpr int kAudioBitrate = 96000, kAudioRate = 48000, kAudioChannels = 1;

const Profile* FindProfile(jint camera, jint quality) {
  if (camera < 0) return nullptr;
  for (const Profile& p : kProfiles) {
    if (p.quality == quality) return &p;
  }
  return nullptr;
}

void cp_init(JNIEnv*, jclass) {}
jboolean cp_has(JNIEnv*, jclass, jint camera, jint quality) { return FindProfile(camera, quality) != nullptr; }

jobject cp_get(JNIEnv* env, jclass c, jint camera, jint quality) {
  const Profile* p = FindProfile(camera, quality);
  if (!p) {
    jniThrowException(env, "java/lang/RuntimeException", "Error retrieving camcorder profile params");
    return nullptr;
  }
  return env->NewObject(c, env->GetMethodID(c, "<init>", "(IIIIIIIIIIII)V"), kDuration, quality, kMpeg4, kH264, p->bitrate,
                        30, p->width, p->height, kAac, kAudioBitrate, kAudioRate, kAudioChannels);
}

jobject cp_getAll(JNIEnv* env, jclass, jint camera, jint quality, jboolean) {
  const Profile* p = FindProfile(camera, quality);
  if (!p) return nullptr;
  jclass video = env->FindClass("android/media/EncoderProfiles$VideoProfile");
  jclass audio = env->FindClass("android/media/EncoderProfiles$AudioProfile");
  jclass all = env->FindClass("android/media/EncoderProfiles");
  if (!video || !audio || !all) return nullptr;
  jobject v = env->NewObject(video, env->GetMethodID(video, "<init>", "(IIIIII)V"), kH264, p->width, p->height, 30,
                             p->bitrate, kAvcProfileHigh);
  jobject a = env->NewObject(audio, env->GetMethodID(audio, "<init>", "(IIIII)V"), kAac, kAudioChannels, kAudioRate,
                             kAudioBitrate, kAacLc);
  if (env->ExceptionCheck()) return nullptr;
  jobjectArray videos = env->NewObjectArray(1, video, v), audios = env->NewObjectArray(1, audio, a);
  return env->NewObject(all,
                        env->GetMethodID(all, "<init>",
                                         "(II[Landroid/media/EncoderProfiles$VideoProfile;"
                                         "[Landroid/media/EncoderProfiles$AudioProfile;)V"),
                        kDuration, kMpeg4, videos, audios);
}

#define M_(name, sig, fn) \
  { const_cast<char*>(name), const_cast<char*>(sig), reinterpret_cast<void*>(fn) }

// (Not RegisterIfDeclared: looking a method up initializes the class, and CameraMetadataNative's
// static initializer builds every camera key; few apps need them.)
void Register(JNIEnv* env, const char* name, const JNINativeMethod* methods, int count) {
  jclass c = env->FindClass(name);
  if (c == nullptr || env->RegisterNatives(c, methods, count) != JNI_OK) {
    env->ExceptionClear();
    ALOGW("andropkg: natives of %s not registered", name);
  }
  if (c) env->DeleteLocalRef(c);
}

}  // namespace

namespace android {

int register_andropkg_camera_metadata(JNIEnv* env) {
  static const JNINativeMethod kMetadata[] = {
      M_("nativeAllocate", "()J", m_allocate),
      M_("nativeAllocateCopy", "(J)J", m_allocateCopy),
      M_("nativeUpdate", "(JJ)V", m_update),
      M_("nativeClose", "(J)V", m_close),
      M_("nativeSwap", "(JJ)V", m_swap),
      M_("nativeIsEmpty", "(J)Z", m_isEmpty),
      M_("nativeGetEntryCount", "(J)I", m_getEntryCount),
      M_("nativeGetBufferSize", "(J)J", m_getBufferSize),
      M_("nativeGetTagFromKey", "(Ljava/lang/String;J)I", m_getTagFromKey),
      M_("nativeGetTagFromKeyLocal", "(JLjava/lang/String;)I", m_getTagFromKeyLocal),
      M_("nativeGetTypeFromTag", "(IJ)I", m_getTypeFromTag),
      M_("nativeGetTypeFromTagLocal", "(JI)I", m_getTypeFromTagLocal),
      M_("nativeReadValues", "(IJ)[B", m_readValues),
      M_("nativeWriteValues", "(I[BJ)V", m_writeValues),
      M_("nativeDump", "(J)V", m_dump),
      M_("nativeSetVendorId", "(JJ)V", m_setVendorId),
      M_("nativeSetupGlobalVendorTagDescriptor", "()I", m_setupGlobalVendorTagDescriptor),
      M_("nativeGetAllVendorKeys", "(JLjava/lang/Class;)Ljava/util/ArrayList;", m_getAllVendorKeys),
      M_("nativeWriteToParcel", "(Landroid/os/Parcel;J)V", m_writeToParcel),
      M_("nativeReadFromParcel", "(Landroid/os/Parcel;J)V", m_readFromParcel),
  };
  static const JNINativeMethod kSurfaceUtils[] = {
      M_("nativeDetectSurfaceType", "(Landroid/view/Surface;)I", su_type),
      M_("nativeDetectSurfaceDataspace", "(Landroid/view/Surface;)I", su_dataspace),
      M_("nativeDetectSurfaceDimens", "(Landroid/view/Surface;[I)I", su_dimens),
      M_("nativeDetectSurfaceUsageFlags", "(Landroid/view/Surface;)J", su_usage),
      M_("nativeGetSurfaceId", "(Landroid/view/Surface;)J", su_id),
  };
  static const JNINativeMethod kFormats[] = {
      M_("nativeGetHalFormat", "(I)I", pf_halFormat),
      M_("nativeGetHalDataspace", "(I)I", pf_halDataspace),
      M_("nativeGetPublicFormat", "(II)I", pf_publicFormat),
  };
  static const JNINativeMethod kProfileMethods[] = {
      M_("native_init", "()V", cp_init),
      M_("native_has_camcorder_profile", "(II)Z", cp_has),
      M_("native_get_camcorder_profile", "(II)Landroid/media/CamcorderProfile;", cp_get),
      M_("native_get_camcorder_profiles", "(IIZ)Landroid/media/EncoderProfiles;", cp_getAll),
  };
  Register(env, "android/hardware/camera2/impl/CameraMetadataNative", kMetadata, sizeof kMetadata / sizeof *kMetadata);
  Register(env, "android/hardware/camera2/utils/SurfaceUtils", kSurfaceUtils,
           sizeof kSurfaceUtils / sizeof *kSurfaceUtils);
  Register(env, "android/media/PublicFormatUtils", kFormats, sizeof kFormats / sizeof *kFormats);
  Register(env, "android/media/CamcorderProfile", kProfileMethods, sizeof kProfileMethods / sizeof *kProfileMethods);
  return 0;
}

}  // namespace android
