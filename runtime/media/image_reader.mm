// andropkg: android.media.ImageReader: frames of a camera, a video decoder or a canvas, handed
// to the app as memory (or as a HardwareBuffer). The work is in image_core.mm.
#include <jni.h>

#include "image_core.h"
#include "jni_defaults.h"

using andropkg_image::Frame;
using andropkg_image::Reader;

namespace {

constexpr int kAcquired = 0, kNoBuffers = 1, kMaxImages = 2;  // ImageReader.ACQUIRE_*

JavaVM* gVm;
struct {
  jclass reader, plane;
  jfieldID context;            // ImageReader.mNativeContext
  jfieldID buffer, timestamp;  // SurfaceImage.mNativeBuffer, mTimestamp
  jmethodID post, planeCtor;
} gIds;

struct JavaReader {
  Reader* reader = nullptr;
  std::mutex lock;
  jobject weak = nullptr;  // (global) WeakReference<ImageReader>; null once closed
};

void OnFrame(JavaReader* r) {
  JNIEnv* env = nullptr;
  bool attached = false;
  if (gVm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK) {
    if (gVm->AttachCurrentThread(&env, nullptr) != JNI_OK) return;
    attached = true;
  }
  jobject weak;
  {
    std::lock_guard<std::mutex> g(r->lock);
    weak = r->weak ? env->NewLocalRef(r->weak) : nullptr;
  }
  if (weak) {  // (no lock held: the reader's close() waits for the producer with its own lock held)
    env->CallStaticVoidMethod(gIds.reader, gIds.post, weak);
    if (env->ExceptionCheck()) {
      env->ExceptionDescribe();
      env->ExceptionClear();
    }
    env->DeleteLocalRef(weak);
  }
  if (attached) gVm->DetachCurrentThread();
}

void Throw(JNIEnv* env, const char* message) {
  env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), message);
}
JavaReader* Of(JNIEnv* env, jobject thiz) { return reinterpret_cast<JavaReader*>(env->GetLongField(thiz, gIds.context)); }
Reader* R(JNIEnv* env, jobject thiz) {
  JavaReader* r = Of(env, thiz);
  if (!r) Throw(env, "ImageReader is closed");
  return r ? r->reader : nullptr;
}
Frame* F(JNIEnv* env, jobject image) { return reinterpret_cast<Frame*>(env->GetLongField(image, gIds.buffer)); }

void ir_classInit(JNIEnv* env, jclass c) {
  gIds.reader = static_cast<jclass>(env->NewGlobalRef(c));
  gIds.context = env->GetFieldID(c, "mNativeContext", "J");
  gIds.post = env->GetStaticMethodID(c, "postEventFromNative", "(Ljava/lang/Object;)V");
  jclass image = env->FindClass("android/media/ImageReader$SurfaceImage");
  gIds.buffer = env->GetFieldID(image, "mNativeBuffer", "J");
  gIds.timestamp = env->GetFieldID(image, "mTimestamp", "J");
  jclass plane = env->FindClass("android/media/ImageReader$SurfaceImage$SurfacePlane");
  gIds.plane = static_cast<jclass>(env->NewGlobalRef(plane));
  gIds.planeCtor = env->GetMethodID(plane, "<init>", "(Landroid/media/ImageReader$SurfaceImage;IILjava/nio/ByteBuffer;)V");
}

void ir_init(JNIEnv* env, jobject thiz, jobject weak, jint w, jint h, jint max, jlong usage, jint format, jint dataspace) {
  auto* r = new JavaReader;  // (never freed, as its Reader)
  r->weak = env->NewGlobalRef(weak);
  r->reader = Reader::Create(w, h, format, dataspace, static_cast<uint64_t>(usage), max, [r](Reader*) { OnFrame(r); });
  if (!r->reader) return;
  env->SetLongField(thiz, gIds.context, reinterpret_cast<jlong>(r));
}

void ir_close(JNIEnv* env, jobject thiz) {
  JavaReader* r = Of(env, thiz);
  if (!r) return;
  env->SetLongField(thiz, gIds.context, 0);
  {
    std::lock_guard<std::mutex> g(r->lock);
    env->DeleteGlobalRef(r->weak);
    r->weak = nullptr;
  }
  r->reader->Close();
}

jobject ir_getSurface(JNIEnv* env, jobject thiz) {
  Reader* r = R(env, thiz);
  return r ? ANDROPKG_HOST(andropkg_surface_to_java)(env, r->surface) : nullptr;
}

jint ir_imageSetup(JNIEnv* env, jobject thiz, jobject image) {
  Reader* r = R(env, thiz);
  if (!r) return kNoBuffers;
  Frame* f = nullptr;
  Reader::Status status = r->Acquire(&f);
  if (status != Reader::kOk) return status == Reader::kTooMany ? kMaxImages : kNoBuffers;
  env->SetLongField(image, gIds.buffer, reinterpret_cast<jlong>(f));
  env->SetLongField(image, gIds.timestamp, f->timestamp);
  return kAcquired;
}

void ir_releaseImage(JNIEnv* env, jobject thiz, jobject image) {
  JavaReader* r = Of(env, thiz);
  Frame* f = F(env, image);
  if (!f) return;
  env->SetLongField(image, gIds.buffer, 0);
  if (r) r->reader->Release(f);
  else delete f;
}

// For an ImageWriter, which takes the frame over (image_writer.mm).
jint ir_detachImage(JNIEnv* env, jobject thiz, jobject image, jboolean) {
  Reader* r = R(env, thiz);
  if (Frame* f = r ? F(env, image) : nullptr) r->Detach(f);
  return 0;
}

void ir_discardFreeBuffers(JNIEnv* env, jobject thiz) {
  if (Reader* r = R(env, thiz)) r->DiscardFree();
}

jobjectArray si_createPlanes(JNIEnv* env, jobject image, jint count, jint, jlong) {
  Frame* f = F(env, image);
  if (!f) {
    Throw(env, "Image was released");
    return nullptr;
  }
  andropkg_image::Plane p[3];
  count = std::min(count, andropkg_image::Planes(f, p));
  jobjectArray planes = env->NewObjectArray(count, gIds.plane, nullptr);
  for (int i = 0; planes && i < count; i++) {
    jobject buffer = env->NewDirectByteBuffer(p[i].data, static_cast<jlong>(p[i].length));
    jobject plane = buffer ? env->NewObject(gIds.plane, gIds.planeCtor, image, p[i].row, p[i].pixel, buffer) : nullptr;
    if (!plane) return nullptr;
    env->SetObjectArrayElement(planes, i, plane);
    env->DeleteLocalRef(plane);
    env->DeleteLocalRef(buffer);
  }
  return planes;
}
jint si_getWidth(JNIEnv* env, jobject image) { return F(env, image) ? F(env, image)->width : 0; }
jint si_getHeight(JNIEnv* env, jobject image) { return F(env, image) ? F(env, image)->height : 0; }
jint si_getFormat(JNIEnv*, jobject, jint readerFormat) { return readerFormat; }
jint si_getFence(JNIEnv*, jobject) { return -1; }
jobject si_getHardwareBuffer(JNIEnv* env, jobject image) {
  Frame* f = F(env, image);
  if (!f) {
    Throw(env, "Image was released");
    return nullptr;
  }
  AHardwareBuffer* b = f->Buffer();
  return b ? ANDROPKG_HOST(AHardwareBuffer_toHardwareBuffer)(env, b) : nullptr;
}

#define M(name, sig, fn) \
  { const_cast<char*>(name), const_cast<char*>(sig), reinterpret_cast<void*>(fn) }
const JNINativeMethod kReader[] = {
    M("nativeClassInit", "()V", ir_classInit),
    M("nativeInit", "(Ljava/lang/Object;IIIJII)V", ir_init),
    M("nativeClose", "()V", ir_close),
    M("nativeGetSurface", "()Landroid/view/Surface;", ir_getSurface),
    M("nativeImageSetup", "(Landroid/media/Image;)I", ir_imageSetup),
    M("nativeReleaseImage", "(Landroid/media/Image;)V", ir_releaseImage),
    M("nativeDetachImage", "(Landroid/media/Image;Z)I", ir_detachImage),
    M("nativeDiscardFreeBuffers", "()V", ir_discardFreeBuffers),
};
const JNINativeMethod kImage[] = {
    M("nativeCreatePlanes", "(IIJ)[Landroid/media/ImageReader$SurfaceImage$SurfacePlane;", si_createPlanes),
    M("nativeGetWidth", "()I", si_getWidth),
    M("nativeGetHeight", "()I", si_getHeight),
    M("nativeGetFormat", "(I)I", si_getFormat),
    M("nativeGetFenceFd", "()I", si_getFence),
    M("nativeGetHardwareBuffer", "()Landroid/hardware/HardwareBuffer;", si_getHardwareBuffer),
};

}  // namespace

namespace andropkg_media {

void RegisterImageReader(JNIEnv* env) {
  env->GetJavaVM(&gVm);
  RegisterNativeDefaults(env, "android/media/ImageReader$SurfaceImage");
  RegisterDeclared(env, "android/media/ImageReader", kReader, sizeof kReader / sizeof *kReader);
  RegisterDeclared(env, "android/media/ImageReader$SurfaceImage", kImage, sizeof kImage / sizeof *kImage);
}

}  // namespace andropkg_media
