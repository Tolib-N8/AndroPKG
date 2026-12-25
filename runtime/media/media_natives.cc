// andropkg: the classes of libmedia_jni whose component isn't here. RegisterNativeDefaults() gives them
// nothing to do; these answers say so in the way their callers check: no DRM scheme (constructors throw
// what they throw on a device without the plug-in), no audio presentations, parameters as they are
// before anyone sets them.
#include <jni.h>

#include <iterator>

#include "jni_defaults.h"

#define M(name, sig, fn) {name, sig, reinterpret_cast<void*>(fn)}

namespace andropkg_media {
namespace {

// ---- MediaDrm, MediaCrypto
void drm_setup(JNIEnv* env, jobject, jobject, jbyteArray, jstring) {
  env->ThrowNew(env->FindClass("android/media/UnsupportedSchemeException"), "Failed to instantiate drm object.");
}
jbyteArray drm_schemes(JNIEnv* env, jclass) { return env->NewByteArray(0); }
void crypto_setup(JNIEnv* env, jobject, jbyteArray, jbyteArray) {
  env->ThrowNew(env->FindClass("android/media/MediaCryptoException"), "Failed to instantiate crypto object.");
}
const JNINativeMethod kDrm[] = {
    M("native_setup", "(Ljava/lang/Object;[BLjava/lang/String;)V", drm_setup),
    M("getSupportedCryptoSchemesNative", "()[B", drm_schemes),
};
const JNINativeMethod kCrypto[] = {M("native_setup", "([B[B)V", crypto_setup)};

// ---- MediaExtractor
jobject ex_presentations(JNIEnv* env, jobject, jint) {
  jclass c = env->FindClass("java/util/ArrayList");
  return env->NewObject(c, env->GetMethodID(c, "<init>", "()V"));
}
const JNINativeMethod kExtractor[] = {M("native_getAudioPresentations", "(I)Ljava/util/List;", ex_presentations)};

// ---- MediaPlayer, MediaSync
jobject sync_params(JNIEnv* env, jobject) {
  jclass c = env->FindClass("android/media/SyncParams");
  jobject p = env->NewObject(c, env->GetMethodID(c, "<init>", "()V"));
  const char* const kInts[] = {"setSyncSource", "setAudioAdjustMode"};  // (0 is the default of both)
  for (const char* set : kInts) {
    env->DeleteLocalRef(env->CallObjectMethod(p, env->GetMethodID(c, set, "(I)Landroid/media/SyncParams;"), 0));
  }
  env->DeleteLocalRef(
      env->CallObjectMethod(p, env->GetMethodID(c, "setTolerance", "(F)Landroid/media/SyncParams;"), 0.f));
  return p;
}
jobject playback_params(JNIEnv* env, jobject) {
  jclass c = env->FindClass("android/media/PlaybackParams");
  jobject p = env->NewObject(c, env->GetMethodID(c, "<init>", "()V"));
  env->DeleteLocalRef(
      env->CallObjectMethod(p, env->GetMethodID(c, "allowDefaults", "()Landroid/media/PlaybackParams;")));
  return p;
}
const JNINativeMethod kSync[] = {
    M("getSyncParams", "()Landroid/media/SyncParams;", sync_params),
    M("getPlaybackParams", "()Landroid/media/PlaybackParams;", playback_params),
};

// ---- CameraProfile: the JPEG qualities low, medium and high (media_profiles.xml of the emulator).
jint profile_levels(JNIEnv*, jclass, jint) { return 3; }
jint profile_level(JNIEnv*, jclass, jint, jint index) { return index == 0 ? 90 : index == 1 ? 80 : 70; }
const JNINativeMethod kCameraProfile[] = {
    M("native_get_num_image_encoding_quality_levels", "(I)I", profile_levels),
    M("native_get_image_encoding_quality_level", "(II)I", profile_level),
};

}  // namespace

void RegisterMediaNatives(JNIEnv* env) {
  RegisterDeclared(env, "android/media/MediaDrm", kDrm, std::size(kDrm));
  RegisterDeclared(env, "android/media/MediaCrypto", kCrypto, std::size(kCrypto));
  RegisterDeclared(env, "android/media/MediaExtractor", kExtractor, std::size(kExtractor));
  RegisterDeclared(env, "android/media/MediaPlayer", kSync, 1);  // (it has its own playback parameters)
  RegisterDeclared(env, "android/media/MediaSync", kSync, std::size(kSync));
  RegisterNativeDefaults(env, "android/media/CameraProfile");
  RegisterDeclared(env, "android/media/CameraProfile", kCameraProfile, std::size(kCameraProfile));
  RegisterNativeDefaults(env, "android/media/MediaCodec$LinearBlock");
}

}  // namespace andropkg_media
