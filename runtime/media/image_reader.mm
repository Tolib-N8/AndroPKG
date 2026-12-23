// andropkg: android.media.ImageReader: frames of a camera, a video decoder or a canvas, handed
// to the app as memory.
//
// The reader's Surface is a consumer surface (graphics/surface_consumer.h); each frame posted
// to it is converted to the reader's format and queued until the app acquires it:
//   * YUV_420_888: full-range BT.601, laid out as most Android cameras do: rows without padding,
//     then interleaved V and U (NV21). Apps' converters often assume just that.
//   * JPEG (BLOB): the bytes as they come from the camera.
//   * RGBA_8888: for canvases and virtual displays.
//   * PRIVATE: counted, but opaque (getPlanes() is empty on Android too).
#import <CoreVideo/CoreVideo.h>
#import <Foundation/Foundation.h>
#import <VideoToolbox/VideoToolbox.h>

#include <arm_neon.h>
#include <dlfcn.h>
#include <jni.h>
#include <stdlib.h>
#include <string.h>

#include <deque>
#include <mutex>
#include <vector>

#include "../graphics/surface_consumer.h"
#include "jni_defaults.h"

namespace {

constexpr int kRgba = 1, kRgbx = 2, kBlob = 0x21, kPrivate = 0x22, kYuv = 0x23;  // HAL formats
constexpr int kAcquired = 0, kNoBuffers = 1, kMaxImages = 2;                     // ImageReader.ACQUIRE_*

JavaVM* gVm;
struct {
  jclass reader, plane;
  jfieldID context;                        // ImageReader.mNativeContext
  jfieldID buffer, timestamp;              // SurfaceImage.mNativeBuffer, mTimestamp
  jmethodID post, planeCtor;
} gIds;

// The surface functions live in libandroid_runtime (this is libmedia_jni).
template <typename F>
F Host(const char* name) {
  return reinterpret_cast<F>(dlsym(RTLD_DEFAULT, name));
}

struct Frame {
  std::vector<uint8_t> data;
  int width = 0, height = 0;
  int64_t timestamp = 0;
};

// Never freed, as its surface (a producer may be about to post a frame); Close() empties it.
struct Reader {
  std::mutex lock;
  bool closed = false;
  int width = 0, height = 0, format = 0, max = 1;
  int64_t surface = 0;
  jobject weak = nullptr;     // (global) WeakReference<ImageReader>
  std::deque<Frame*> queue;   // posted, not acquired yet
  std::vector<Frame*> pool;   // released, to be reused
  int acquired = 0;
  std::mutex producing;  // one frame at a time; taken before `lock`
  VTPixelTransferSessionRef transfer = nullptr;
  CVPixelBufferRef scratch = nullptr;

  void Close(JNIEnv* env) {
    std::scoped_lock g(producing, lock);
    closed = true;
    env->DeleteGlobalRef(weak);
    weak = nullptr;
    for (Frame* f : queue) delete f;
    for (Frame* f : pool) delete f;
    queue.clear();
    pool.clear();
    if (transfer) {
      VTPixelTransferSessionInvalidate(transfer);
      CFRelease(transfer);
      transfer = nullptr;
    }
    if (scratch) CVPixelBufferRelease(scratch);
    scratch = nullptr;
  }

  Frame* Take() {
    std::lock_guard<std::mutex> g(lock);
    if (pool.empty()) return new Frame;
    Frame* f = pool.back();
    pool.pop_back();
    return f;
  }
  void Recycle(Frame* f) {  // under `lock`
    if (pool.size() < 3 && !closed) pool.push_back(f);
    else delete f;
  }

  // The frame at the reader's size (its centre, if the aspect ratio differs) as `type`.
  CVPixelBufferRef Convert(CVPixelBufferRef in, OSType type) {
    if (!scratch || CVPixelBufferGetPixelFormatType(scratch) != type) {
      if (scratch) CVPixelBufferRelease(scratch);
      scratch = nullptr;
      NSDictionary* attrs = @{(id)kCVPixelBufferIOSurfacePropertiesKey : @{}};
      if (CVPixelBufferCreate(nullptr, width, height, type, (__bridge CFDictionaryRef)attrs, &scratch) != kCVReturnSuccess) {
        return nullptr;
      }
    }
    if (!transfer) {
      if (VTPixelTransferSessionCreate(nullptr, &transfer) != noErr) return nullptr;
      VTSessionSetProperty(transfer, kVTPixelTransferPropertyKey_ScalingMode, kVTScalingMode_Trim);
      VTSessionSetProperty(transfer, kVTPixelTransferPropertyKey_DestinationYCbCrMatrix, kCVImageBufferYCbCrMatrix_ITU_R_601_4);
    }
    OSStatus st = VTPixelTransferSessionTransferImage(transfer, in, scratch);
    if (st != noErr) {
      NSLog(@"andropkg: ImageReader: frame conversion failed (%d)", (int)st);
      return nullptr;
    }
    return scratch;
  }

  bool FillYuv(Frame* f, CVPixelBufferRef in) {
    CVPixelBufferRef pb = Convert(in, kCVPixelFormatType_420YpCbCr8BiPlanarFullRange);
    if (!pb || CVPixelBufferLockBaseAddress(pb, kCVPixelBufferLock_ReadOnly) != kCVReturnSuccess) return false;
    int cw = (width + 1) / 2, ch = (height + 1) / 2;
    f->data.resize(static_cast<size_t>(width) * height + static_cast<size_t>(cw) * 2 * ch);
    uint8_t* dst = f->data.data();
    const auto* y = static_cast<const uint8_t*>(CVPixelBufferGetBaseAddressOfPlane(pb, 0));
    size_t ys = CVPixelBufferGetBytesPerRowOfPlane(pb, 0);
    for (int r = 0; r < height; r++, dst += width) memcpy(dst, y + r * ys, width);
    const auto* uv = static_cast<const uint8_t*>(CVPixelBufferGetBaseAddressOfPlane(pb, 1));
    size_t uvs = CVPixelBufferGetBytesPerRowOfPlane(pb, 1);
    for (int r = 0; r < ch; r++, dst += cw * 2) {  // UV -> VU
      const uint8_t* src = uv + r * uvs;
      int x = 0;
      for (; x + 16 <= cw * 2; x += 16) vst1q_u8(dst + x, vrev16q_u8(vld1q_u8(src + x)));
      for (; x < cw * 2; x += 2) {
        dst[x] = src[x + 1];
        dst[x + 1] = src[x];
      }
    }
    CVPixelBufferUnlockBaseAddress(pb, kCVPixelBufferLock_ReadOnly);
    return true;
  }

  bool FillRgba(Frame* f, const andropkg_surface_frame& in) {
    f->data.resize(static_cast<size_t>(width) * height * 4);
    if (in.rgba) {
      if (in.width != width || in.height != height) return false;
      memcpy(f->data.data(), in.rgba, f->data.size());
      return true;
    }
    CVPixelBufferRef pb = Convert(static_cast<CVPixelBufferRef>(in.pixel_buffer), kCVPixelFormatType_32BGRA);
    if (!pb || CVPixelBufferLockBaseAddress(pb, kCVPixelBufferLock_ReadOnly) != kCVReturnSuccess) return false;
    const auto* base = static_cast<const uint8_t*>(CVPixelBufferGetBaseAddress(pb));
    size_t stride = CVPixelBufferGetBytesPerRow(pb);
    uint8_t* dst = f->data.data();
    for (int r = 0; r < height; r++) {
      const uint8_t* src = base + r * stride;
      for (int x = 0; x < width; x++, src += 4, dst += 4) {
        dst[0] = src[2];
        dst[1] = src[1];
        dst[2] = src[0];
        dst[3] = 0xff;
      }
    }
    CVPixelBufferUnlockBaseAddress(pb, kCVPixelBufferLock_ReadOnly);
    return true;
  }

  // A frame from the producer, on its thread. True if it was queued.
  bool Accept(const andropkg_surface_frame& in) {
    std::lock_guard<std::mutex> p(producing);
    {
      // As a camera does with a slow consumer: with every buffer in use, the new frame is lost
      // (not an old one: the app was already told of it). A photo never is.
      std::lock_guard<std::mutex> g(lock);
      if (closed) return false;
      if (format != kBlob && static_cast<int>(queue.size()) + acquired > max) return false;
    }
    Frame* f = Take();
    f->width = width;
    f->height = height;
    f->timestamp = in.timestamp_ns;
    bool ok = false;
    if (format == kBlob && in.blob) {
      const auto* b = static_cast<const uint8_t*>(in.blob);
      f->data.assign(b, b + in.blob_size);
      ok = true;
    } else if (format == kYuv && in.pixel_buffer) {
      ok = FillYuv(f, static_cast<CVPixelBufferRef>(in.pixel_buffer));
    } else if ((format == kRgba || format == kRgbx) && (in.rgba || in.pixel_buffer)) {
      ok = FillRgba(f, in);
    } else if (format == kPrivate) {
      f->data.clear();
      ok = true;
    }
    std::lock_guard<std::mutex> g(lock);
    if (ok) queue.push_back(f);
    else Recycle(f);
    return ok;
  }
};

void OnFrame(void* ctx, const andropkg_surface_frame* frame) {
  auto* r = static_cast<Reader*>(ctx);
  @autoreleasepool {
    if (!r->Accept(*frame)) return;
  }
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
  if (weak) {  // (no lock held: the reader's close() waits for `producing` with its own lock held)
    env->CallStaticVoidMethod(gIds.reader, gIds.post, weak);
    if (env->ExceptionCheck()) {
      env->ExceptionDescribe();
      env->ExceptionClear();
    }
    env->DeleteLocalRef(weak);
  }
  if (attached) gVm->DetachCurrentThread();
}

Reader* R(JNIEnv* env, jobject thiz) {
  auto* r = reinterpret_cast<Reader*>(env->GetLongField(thiz, gIds.context));
  if (!r) env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), "ImageReader is closed");
  return r;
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
  auto create = Host<decltype(&andropkg_surface_create_consumer)>("andropkg_surface_create_consumer");
  if (!create) return;
  if (format != kRgba && format != kRgbx && format != kBlob && format != kPrivate && format != kYuv) {
    NSLog(@"andropkg: ImageReader: no frames in format 0x%x", format);
  }
  auto* r = new Reader;
  r->width = w;
  r->height = h;
  r->format = format;
  r->max = max;
  r->weak = env->NewGlobalRef(weak);
  r->surface = create(w, h, format, dataspace, static_cast<uint64_t>(usage), OnFrame, r);
  env->SetLongField(thiz, gIds.context, reinterpret_cast<jlong>(r));
}

void ir_close(JNIEnv* env, jobject thiz) {
  auto* r = reinterpret_cast<Reader*>(env->GetLongField(thiz, gIds.context));
  if (!r) return;
  env->SetLongField(thiz, gIds.context, 0);
  Host<decltype(&andropkg_surface_detach_consumer)>("andropkg_surface_detach_consumer")(r->surface);
  r->Close(env);
}

jobject ir_getSurface(JNIEnv* env, jobject thiz) {
  Reader* r = R(env, thiz);
  return r ? Host<decltype(&andropkg_surface_to_java)>("andropkg_surface_to_java")(env, r->surface) : nullptr;
}

jint ir_imageSetup(JNIEnv* env, jobject thiz, jobject image) {
  Reader* r = R(env, thiz);
  if (!r) return kNoBuffers;
  std::lock_guard<std::mutex> g(r->lock);
  if (r->acquired >= r->max) return kMaxImages;
  if (r->queue.empty()) return kNoBuffers;
  Frame* f = r->queue.front();
  r->queue.pop_front();
  r->acquired++;
  env->SetLongField(image, gIds.buffer, reinterpret_cast<jlong>(f));
  env->SetLongField(image, gIds.timestamp, f->timestamp);
  return kAcquired;
}

void ir_releaseImage(JNIEnv* env, jobject thiz, jobject image) {
  auto* r = reinterpret_cast<Reader*>(env->GetLongField(thiz, gIds.context));
  Frame* f = F(env, image);
  if (!f) return;
  env->SetLongField(image, gIds.buffer, 0);
  if (!r) {
    delete f;
    return;
  }
  std::lock_guard<std::mutex> g(r->lock);
  r->acquired--;
  r->Recycle(f);
}

void ir_discardFreeBuffers(JNIEnv* env, jobject thiz) {
  Reader* r = R(env, thiz);
  if (!r) return;
  std::lock_guard<std::mutex> g(r->lock);
  for (Frame* f : r->pool) delete f;
  r->pool.clear();
}

jobjectArray si_createPlanes(JNIEnv* env, jobject image, jint count, jint format, jlong) {
  Frame* f = F(env, image);
  if (!f) {
    env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), "Image was released");
    return nullptr;
  }
  jobjectArray planes = env->NewObjectArray(count, gIds.plane, nullptr);
  if (!planes) return nullptr;
  size_t luma = static_cast<size_t>(f->width) * f->height, size = f->data.size();
  int chromaStride = (f->width + 1) / 2 * 2;
  for (int i = 0; i < count; i++) {
    size_t offset = 0, length = size;
    int row = 0, pixel = 0;  // (a JPEG has neither)
    if (format == kYuv) {
      row = i == 0 ? f->width : chromaStride;
      pixel = i == 0 ? 1 : 2;
      offset = i == 0 ? 0 : luma + (i == 1 ? 1 : 0);  // V first, then U
      length = i == 0 ? luma : size - luma - 1;
    } else if (format != kBlob) {
      row = f->width * 4;
      pixel = 4;
    }
    jobject buffer = env->NewDirectByteBuffer(f->data.data() + offset, static_cast<jlong>(length));
    jobject plane = buffer ? env->NewObject(gIds.plane, gIds.planeCtor, image, row, pixel, buffer) : nullptr;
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

#define M(name, sig, fn) \
  { const_cast<char*>(name), const_cast<char*>(sig), reinterpret_cast<void*>(fn) }
const JNINativeMethod kReader[] = {
    M("nativeClassInit", "()V", ir_classInit),
    M("nativeInit", "(Ljava/lang/Object;IIIJII)V", ir_init),
    M("nativeClose", "()V", ir_close),
    M("nativeGetSurface", "()Landroid/view/Surface;", ir_getSurface),
    M("nativeImageSetup", "(Landroid/media/Image;)I", ir_imageSetup),
    M("nativeReleaseImage", "(Landroid/media/Image;)V", ir_releaseImage),
    M("nativeDiscardFreeBuffers", "()V", ir_discardFreeBuffers),
};
const JNINativeMethod kImage[] = {
    M("nativeCreatePlanes", "(IIJ)[Landroid/media/ImageReader$SurfaceImage$SurfacePlane;", si_createPlanes),
    M("nativeGetWidth", "()I", si_getWidth),
    M("nativeGetHeight", "()I", si_getHeight),
    M("nativeGetFormat", "(I)I", si_getFormat),
    M("nativeGetFenceFd", "()I", si_getFence),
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
