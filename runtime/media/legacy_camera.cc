// andropkg: the natives of the old android.hardware.Camera, each passed on to the static method
// of dev.andropkg.system.LegacyCamera that implements it (Java, over CameraHal).
#include <jni.h>
#include <stdio.h>

#include <initializer_list>

namespace {

jclass gLegacy;

struct Forward {
  const char *name, *signature;  // Camera's native
  void* fn;
  const char *to, *toSignature;  // LegacyCamera's method
  jmethodID* id;
};

// A native instance method `name(params)`, called as LegacyCamera.to(camera, args).
#define VOID(fn, params, args)                                \
  jmethodID id_##fn;                                          \
  void fn params {                                            \
    env->CallStaticVoidMethod(gLegacy, id_##fn, camera args); \
  }
#define _ ,
VOID(release, (JNIEnv * env, jobject camera), )
VOID(setPreviewSurface, (JNIEnv * env, jobject camera, jobject surface), _ surface)
VOID(setPreviewTexture, (JNIEnv * env, jobject camera, jobject texture), _ texture)
VOID(setPreviewCallbackSurface, (JNIEnv * env, jobject camera, jobject surface), _ surface)
VOID(startPreview, (JNIEnv * env, jobject camera), )
VOID(stopPreview, (JNIEnv * env, jobject camera), )
VOID(setHasPreviewCallback, (JNIEnv * env, jobject camera, jboolean installed, jboolean manual), _ installed _ manual)
VOID(addCallbackBuffer, (JNIEnv * env, jobject camera, jbyteArray buffer, jint message), _ buffer _ message)
VOID(autoFocus, (JNIEnv * env, jobject camera), )
VOID(cancelAutoFocus, (JNIEnv * env, jobject camera), )
VOID(takePicture, (JNIEnv * env, jobject camera, jint messages), _ messages)
VOID(setParameters, (JNIEnv * env, jobject camera, jstring flat), _ flat)
VOID(setDisplayOrientation, (JNIEnv * env, jobject camera, jint degrees), _ degrees)
VOID(enableFocusMoveCallback, (JNIEnv * env, jobject camera, jint enable), _ enable)
#undef _
#undef VOID

jmethodID id_getNumberOfCameras, id_getCameraInfo, id_setup, id_previewEnabled, id_getParameters;
jint getNumberOfCameras(JNIEnv* env, jclass) { return env->CallStaticIntMethod(gLegacy, id_getNumberOfCameras); }
void getCameraInfo(JNIEnv* env, jclass, jint id, jboolean portrait, jobject info) {
  env->CallStaticVoidMethod(gLegacy, id_getCameraInfo, id, portrait, info);
}
jint setup(JNIEnv* env, jobject camera, jobject weak, jint id, jstring package, jboolean portrait, jboolean slow) {
  return env->CallStaticIntMethod(gLegacy, id_setup, camera, weak, id, package, portrait, slow);
}
jboolean previewEnabled(JNIEnv* env, jobject camera) {
  return env->CallStaticBooleanMethod(gLegacy, id_previewEnabled, camera);
}
jstring getParameters(JNIEnv* env, jobject camera) {
  return static_cast<jstring>(env->CallStaticObjectMethod(gLegacy, id_getParameters, camera));
}

// One app has the camera to itself: nothing to lock. No smooth zoom and no face detection are
// offered; the shutter sound is iOS's.
void nothing(JNIEnv*, jobject) {}
void nothingInt(JNIEnv*, jobject, jint) {}
jint zero(JNIEnv*, jobject) { return 0; }
jboolean yes(JNIEnv*, jobject, jboolean) { return JNI_TRUE; }

#define CAMERA "Landroid/hardware/Camera;"
#define F(name, signature, fn, toSignature) \
  { name, signature, reinterpret_cast<void*>(fn), #fn, toSignature, &id_##fn }
const Forward kForwards[] = {
    F("getNumberOfCameras", "()I", getNumberOfCameras, "()I"),
    F("_getCameraInfo", "(IZLandroid/hardware/Camera$CameraInfo;)V", getCameraInfo,
      "(IZLandroid/hardware/Camera$CameraInfo;)V"),
    F("native_setup", "(Ljava/lang/Object;ILjava/lang/String;ZZ)I", setup,
      "(" CAMERA "Ljava/lang/Object;ILjava/lang/String;ZZ)I"),
    F("native_release", "()V", release, "(" CAMERA ")V"),
    F("setPreviewSurface", "(Landroid/view/Surface;)V", setPreviewSurface, "(" CAMERA "Landroid/view/Surface;)V"),
    F("setPreviewTexture", "(Landroid/graphics/SurfaceTexture;)V", setPreviewTexture,
      "(" CAMERA "Landroid/graphics/SurfaceTexture;)V"),
    F("setPreviewCallbackSurface", "(Landroid/view/Surface;)V", setPreviewCallbackSurface,
      "(" CAMERA "Landroid/view/Surface;)V"),
    F("startPreview", "()V", startPreview, "(" CAMERA ")V"),
    F("_stopPreview", "()V", stopPreview, "(" CAMERA ")V"),
    F("previewEnabled", "()Z", previewEnabled, "(" CAMERA ")Z"),
    F("setHasPreviewCallback", "(ZZ)V", setHasPreviewCallback, "(" CAMERA "ZZ)V"),
    F("_addCallbackBuffer", "([BI)V", addCallbackBuffer, "(" CAMERA "[BI)V"),
    F("native_autoFocus", "()V", autoFocus, "(" CAMERA ")V"),
    F("native_cancelAutoFocus", "()V", cancelAutoFocus, "(" CAMERA ")V"),
    F("native_takePicture", "(I)V", takePicture, "(" CAMERA "I)V"),
    F("native_setParameters", "(Ljava/lang/String;)V", setParameters, "(" CAMERA "Ljava/lang/String;)V"),
    F("native_getParameters", "()Ljava/lang/String;", getParameters, "(" CAMERA ")Ljava/lang/String;"),
    F("setDisplayOrientation", "(I)V", setDisplayOrientation, "(" CAMERA "I)V"),
    F("enableFocusMoveCallback", "(I)V", enableFocusMoveCallback, "(" CAMERA "I)V"),
};
#undef F

}  // namespace

// Called once the services' classes are loadable (andropkg_media_bind_services).
void andropkg_bind_legacy_camera(JNIEnv* env, jclass legacy) {
  gLegacy = static_cast<jclass>(env->NewGlobalRef(legacy));
  jclass camera = env->FindClass("android/hardware/Camera");
  auto bind = [&](const char* name, const char* signature, void* fn) {
    JNINativeMethod m = {const_cast<char*>(name), const_cast<char*>(signature), fn};
    if (env->ExceptionCheck() || env->RegisterNatives(camera, &m, 1) != JNI_OK) {
      env->ExceptionClear();
      fprintf(stderr, "andropkg: Camera.%s%s is not bound\n", name, signature);
    }
  };
  for (const Forward& f : kForwards) {
    *f.id = env->GetStaticMethodID(legacy, f.to, f.toSignature);
    bind(f.name, f.signature, f.fn);
  }
  for (const char* name : {"reconnect", "lock", "unlock", "stopSmoothZoom", "_stopFaceDetection"}) {
    bind(name, "()V", reinterpret_cast<void*>(nothing));
  }
  for (const char* name : {"startSmoothZoom", "_startFaceDetection", "setAudioRestriction"}) {
    bind(name, "(I)V", reinterpret_cast<void*>(nothingInt));
  }
  bind("getAudioRestriction", "()I", reinterpret_cast<void*>(zero));
  bind("_enableShutterSound", "(Z)Z", reinterpret_cast<void*>(yes));
  env->DeleteLocalRef(camera);
}
