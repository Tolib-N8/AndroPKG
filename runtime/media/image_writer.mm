// andropkg: android.media.ImageWriter: pictures that the app fills in itself, or took from an
// ImageReader, put on a Surface (a window, an encoder, a camera's reprocessing input).
//
// A picture is posted when it is queued, so its memory is free again at once.
#include <jni.h>

#include <algorithm>
#include <condition_variable>

#include "image_core.h"
#include "jni_defaults.h"

using andropkg_image::Frame;

namespace {

constexpr int kJpeg = 0x100;  // ImageFormat.JPEG: a BLOB

struct {
  jclass writer, plane;
  jfieldID buffer, fence;  // WriterSurfaceImage.mNativeBuffer, mNativeFenceFd
  jmethodID post, planeCtor;
} gIds;

struct Writer {
  int64_t surface;
  int width, height, format, max;
  uint64_t usage;
  jobject weak;
  std::mutex lock;
  std::condition_variable freed;
  std::vector<Frame*> pool;
  int dequeued = 0;
  bool closed = false;
  andropkg_image::Poster poster;
};

void Throw(JNIEnv* env, const char* message) {
  env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), message);
}
Writer* W(jlong p) { return reinterpret_cast<Writer*>(p); }
Frame* F(JNIEnv* env, jobject image) { return reinterpret_cast<Frame*>(env->GetLongField(image, gIds.buffer)); }

void iw_classInit(JNIEnv* env, jclass c) {
  gIds.writer = static_cast<jclass>(env->NewGlobalRef(c));
  gIds.post = env->GetStaticMethodID(c, "postEventFromNative", "(Ljava/lang/Object;)V");
  jclass image = env->FindClass("android/media/ImageWriter$WriterSurfaceImage");
  gIds.buffer = env->GetFieldID(image, "mNativeBuffer", "J");
  gIds.fence = env->GetFieldID(image, "mNativeFenceFd", "I");
  jclass plane = env->FindClass("android/media/ImageWriter$WriterSurfaceImage$SurfacePlane");
  gIds.plane = static_cast<jclass>(env->NewGlobalRef(plane));
  gIds.planeCtor = env->GetMethodID(plane, "<init>", "(Landroid/media/ImageWriter$WriterSurfaceImage;IILjava/nio/ByteBuffer;)V");
}

jlong iw_init(JNIEnv* env, jobject, jobject weak, jobject jsurface, jint max, jint width, jint height, jboolean asSurface,
              jint format, jint, jlong usage) {
  int64_t surface = ANDROPKG_HOST(andropkg_surface_of)(env, jsurface);
  andropkg_surface_info info = {};
  if (!surface || !ANDROPKG_HOST(andropkg_surface_get_info)(surface, &info)) {
    env->ThrowNew(env->FindClass("java/lang/IllegalArgumentException"), "Surface was abandoned");
    return 0;
  }
  auto* w = new Writer;
  w->surface = surface;
  w->width = width > 0 ? width : info.width;
  w->height = height > 0 ? height : info.height;
  w->format = asSurface || format == 0 ? info.format : format;
  w->max = max;
  w->usage = static_cast<uint64_t>(usage);
  w->weak = env->NewGlobalRef(weak);
  return reinterpret_cast<jlong>(w);
}

void iw_close(JNIEnv* env, jobject, jlong p) {
  Writer* w = W(p);
  if (!w) return;
  env->DeleteGlobalRef(w->weak);
  for (Frame* f : w->pool) delete f;
  delete w;  // (Java's object holds its lock: nobody else is in here, and it cancelled its images)
}

void iw_dequeue(JNIEnv* env, jobject, jlong p, jobject image) {
  Writer* w = W(p);
  if (w->format == andropkg_image::kPrivate) {
    Throw(env, "dequeueInputImage is not supported for a private format");
    return;
  }
  Frame* f = nullptr;
  {
    std::lock_guard<std::mutex> g(w->lock);
    if (w->dequeued >= w->max) {
      Throw(env, "Unable to dequeue an input buffer: too many images are in use");
      return;
    }
    w->dequeued++;
    if (!w->pool.empty()) {
      f = w->pool.back();
      w->pool.pop_back();
    }
  }
  if (!f) f = new Frame;
  f->width = w->width;
  f->height = w->height;
  f->format = w->format;
  f->usage = w->usage;
  size_t pixels = static_cast<size_t>(w->width) * w->height;
  f->data.resize(f->format == andropkg_image::kYuv    ? FrameConverter::Nv21Size(w->width, w->height)
                 : f->format == andropkg_image::kBlob ? (w->height > 1 ? pixels * 3 / 2 : pixels)
                                                      : pixels * 4);
  env->SetLongField(image, gIds.buffer, reinterpret_cast<jlong>(f));
  env->SetIntField(image, gIds.fence, -1);
}

void Released(JNIEnv* env, Writer* w) {
  if (jobject weak = env->NewLocalRef(w->weak)) {
    env->CallStaticVoidMethod(gIds.writer, gIds.post, weak);
    env->DeleteLocalRef(weak);
  }
}

void GiveBack(JNIEnv* env, Writer* w, jobject image, Frame* f) {
  env->SetLongField(image, gIds.buffer, 0);
  f->DropBuffer();
  std::lock_guard<std::mutex> g(w->lock);
  w->dequeued--;
  w->pool.push_back(f);
}

// A picture drawn into its HardwareBuffer (by the GPU) instead of its planes.
void TakeBuffer(Frame* f) {
  if (!f->buffer || f->format != andropkg_image::kRgba) return;
  AHardwareBuffer_Planes p;
  if (ANDROPKG_HOST(AHardwareBuffer_lockPlanes)(f->buffer, AHARDWAREBUFFER_USAGE_CPU_READ_OFTEN, -1, nullptr, &p) != 0) return;
  size_t row = static_cast<size_t>(f->width) * 4;
  for (int y = 0; y < f->height; y++) {
    memcpy(&f->data[y * row], static_cast<const uint8_t*>(p.planes[0].data) + static_cast<size_t>(y) * p.planes[0].rowStride, row);
  }
  ANDROPKG_HOST(AHardwareBuffer_unlock)(f->buffer, nullptr);
}

// The part of a JPEG buffer that is the JPEG: up to its end marker.
void TrimJpeg(Frame* f) {
  static const uint8_t kEnd[] = {0xff, 0xd9};
  auto it = std::find_end(f->data.begin(), f->data.end(), kEnd, kEnd + 2);
  if (it != f->data.end()) f->data.resize(static_cast<size_t>(it - f->data.begin()) + 2);
}

int64_t Time(jlong timestamp) { return timestamp == INT64_MIN ? -1 : timestamp; }  // (never set: now)

void iw_queue(JNIEnv* env, jobject, jlong p, jobject image, jlong timestamp, jint, jint, jint, jint, jint, jint, jint) {
  Writer* w = W(p);
  Frame* f = F(env, image);
  if (!f) {
    Throw(env, "Image is not initialized yet");
    return;
  }
  TakeBuffer(f);
  if (f->format == andropkg_image::kBlob) TrimJpeg(f);
  w->poster.Post(w->surface, f, Time(timestamp));
  GiveBack(env, w, image, f);
  Released(env, w);
}

void iw_cancel(JNIEnv* env, jobject, jlong p, jobject image) {
  if (Frame* f = F(env, image)) GiveBack(env, W(p), image, f);
}

jint iw_attachAndQueue(JNIEnv* env, jobject, jlong p, jlong picture, jint, jlong timestamp, jint, jint, jint, jint, jint, jint,
                       jint) {
  Writer* w = W(p);
  auto* f = reinterpret_cast<Frame*>(picture);
  if (!f || !f->detached) {
    Throw(env, "Image is not attachable");
    return -22;
  }
  w->poster.Post(w->surface, f, Time(timestamp));
  // (Java closes the image now, and its reader lets go of the frame.)
  Released(env, w);
  return 0;
}

jobjectArray wi_createPlanes(JNIEnv* env, jobject image, jint count, jint) {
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
jint wi_getWidth(JNIEnv* env, jobject image) { return F(env, image) ? F(env, image)->width : -1; }
jint wi_getHeight(JNIEnv* env, jobject image) { return F(env, image) ? F(env, image)->height : -1; }
jint wi_getFormat(JNIEnv* env, jobject image, jint) {
  int format = F(env, image) ? F(env, image)->format : 0;
  return format == andropkg_image::kBlob ? kJpeg : format;
}
void wi_setFence(JNIEnv* env, jobject image, jint fd) { env->SetIntField(image, gIds.fence, fd); }
jobject wi_getHardwareBuffer(JNIEnv* env, jobject image) {
  Frame* f = F(env, image);
  AHardwareBuffer* b = f ? f->Buffer() : nullptr;
  return b ? ANDROPKG_HOST(AHardwareBuffer_toHardwareBuffer)(env, b) : nullptr;
}

#define M(name, sig, fn) \
  { const_cast<char*>(name), const_cast<char*>(sig), reinterpret_cast<void*>(fn) }
const JNINativeMethod kWriter[] = {
    M("nativeClassInit", "()V", iw_classInit),
    M("nativeInit", "(Ljava/lang/Object;Landroid/view/Surface;IIIZIIJ)J", iw_init),
    M("nativeClose", "(J)V", iw_close),
    M("nativeDequeueInputImage", "(JLandroid/media/Image;)V", iw_dequeue),
    M("nativeQueueInputImage", "(JLandroid/media/Image;JIIIIIII)V", iw_queue),
    M("nativeAttachAndQueueImage", "(JJIJIIIIIII)I", iw_attachAndQueue),
    M("cancelImage", "(JLandroid/media/Image;)V", iw_cancel),
};
const JNINativeMethod kImage[] = {
    M("nativeCreatePlanes", "(II)[Landroid/media/ImageWriter$WriterSurfaceImage$SurfacePlane;", wi_createPlanes),
    M("nativeGetWidth", "()I", wi_getWidth),
    M("nativeGetHeight", "()I", wi_getHeight),
    M("nativeGetFormat", "(I)I", wi_getFormat),
    M("nativeSetFenceFd", "(I)V", wi_setFence),
    M("nativeGetHardwareBuffer", "()Landroid/hardware/HardwareBuffer;", wi_getHardwareBuffer),
};

}  // namespace

namespace andropkg_media {

void RegisterImageWriter(JNIEnv* env) {
  RegisterNativeDefaults(env, "android/media/ImageWriter$WriterSurfaceImage");
  RegisterDeclared(env, "android/media/ImageWriter", kWriter, sizeof kWriter / sizeof *kWriter);
  RegisterDeclared(env, "android/media/ImageWriter$WriterSurfaceImage", kImage, sizeof kImage / sizeof *kImage);
}

}  // namespace andropkg_media
