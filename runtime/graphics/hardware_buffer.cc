// andropkg: AHardwareBuffer on IOSurface: the NDK's functions (libandroid, libnativewindow), the
// natives of android.hardware.HardwareBuffer and SyncFence, and bitmaps around buffers.
//
// An IOSurface is what Metal, OpenGL ES, the camera and the video decoders share memory with, so a
// buffer reaches each of them without a copy. There is one process, so "sending" a buffer to
// another one passes a reference.
#include "../android_runtime/bionic_availability.h"
#include "hardware_buffer.h"

#include <CoreFoundation/CoreFoundation.h>
#include <SkBitmap.h>
#include <SkColorSpace.h>
#include <SkPixelRef.h>
#include <android/hardware_buffer_jni.h>
#include <errno.h>
#include <hwui/Bitmap.h>
#include <jni.h>
#include <nativehelper/JNIHelp.h>
#include <poll.h>
#include <string.h>
#include <sys/socket.h>
#include <unistd.h>
#include <utils/Log.h>
#include <utils/Timers.h>

#include <algorithm>
#include <atomic>
#include <deque>
#include <map>
#include <mutex>
#include <vector>

#define EXPORT extern "C" __attribute__((visibility("default")))

struct AHardwareBuffer {
  std::atomic<int> refs{1};
  uint64_t id = 0;
  AHardwareBuffer_Desc desc = {};  // `stride` as the app gets it: in pixels
  OSType layout = 0;
  int bytesPerPixel = 0;       // of the first plane
  IOSurfaceRef surface = nullptr;
  CVPixelBufferRef owner = nullptr;  // what `surface` belongs to: a frame of someone's pool
  std::vector<uint8_t> memory;       // instead of a surface
  std::mutex lock;
  std::vector<uint32_t> locks;  // options of the IOSurfaceLock calls to undo
};

namespace {

constexpr int kBad = -22, kNoMemory = -12;  // (Android's status codes: Linux errno values, negative)
constexpr uint32_t kBgra = 5, kPrivate = 0x22;  // HAL formats the NDK has no names for
constexpr uint64_t kCpu = AHARDWAREBUFFER_USAGE_CPU_READ_MASK | AHARDWAREBUFFER_USAGE_CPU_WRITE_MASK;
constexpr OSType kYuv = kCVPixelFormatType_420YpCbCr8BiPlanarFullRange;

struct Format {
  uint32_t android;
  OSType layout;
  int bytes;
};
constexpr Format kFormats[] = {
    {AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM, kCVPixelFormatType_32RGBA, 4},
    {AHARDWAREBUFFER_FORMAT_R8G8B8X8_UNORM, kCVPixelFormatType_32RGBA, 4},
    {AHARDWAREBUFFER_FORMAT_R8G8B8_UNORM, kCVPixelFormatType_24RGB, 3},
    {AHARDWAREBUFFER_FORMAT_R5G6B5_UNORM, kCVPixelFormatType_16LE565, 2},
    {kBgra, kCVPixelFormatType_32BGRA, 4},
    {AHARDWAREBUFFER_FORMAT_R16G16B16A16_FLOAT, kCVPixelFormatType_64RGBAHalf, 8},
    {AHARDWAREBUFFER_FORMAT_R10G10B10A2_UNORM, 'AB30', 4},  // (CoreVideo has no RGBA1010102)
    {AHARDWAREBUFFER_FORMAT_R8_UNORM, kCVPixelFormatType_OneComponent8, 1},
    {AHARDWAREBUFFER_FORMAT_BLOB, 0, 1},
    {AHARDWAREBUFFER_FORMAT_Y8Cb8Cr8_420, kYuv, 1},
};
const Format* Find(uint32_t android) {
  for (const Format& f : kFormats) {
    if (f.android == android) return &f;
  }
  return nullptr;
}

std::mutex gLock;
std::map<uint64_t, AHardwareBuffer*> gAll;     // the living ones
std::deque<AHardwareBuffer*> gParcelled;       // (references) the last ones written to a Parcel
uint64_t gNextId = 1;

AHardwareBuffer* Add(AHardwareBuffer* b) {
  std::lock_guard<std::mutex> g(gLock);
  b->id = (static_cast<uint64_t>(getpid()) << 32) | gNextId++;
  gAll[b->id] = b;
  return b;
}

const Format* Check(const AHardwareBuffer_Desc* d) {
  if (!d || d->width == 0 || d->height == 0 || d->layers != 1 || d->rfu0 != 0 || d->rfu1 != 0) return nullptr;
  if (d->usage & (AHARDWAREBUFFER_USAGE_PROTECTED_CONTENT | AHARDWAREBUFFER_USAGE_GPU_CUBE_MAP)) return nullptr;
  const Format* f = Find(d->format);
  if (!f) return nullptr;
  if (d->format == AHARDWAREBUFFER_FORMAT_BLOB) return d->height == 1 ? f : nullptr;
  return d->width <= 16384 && d->height <= 16384 ? f : nullptr;
}

void Put(CFMutableDictionaryRef d, CFStringRef key, int64_t value) {
  CFNumberRef n = CFNumberCreate(nullptr, kCFNumberSInt64Type, &value);
  CFDictionarySetValue(d, key, n);
  CFRelease(n);
}

IOSurfaceRef MakeSurface(uint32_t w, uint32_t h, const Format& f) {
  if (f.layout == kYuv) {
    // CoreVideo knows how the two planes of such a surface are to be laid out.
    const void *keys[] = {kCVPixelBufferIOSurfacePropertiesKey}, *empty = CFDictionaryCreate(
        nullptr, nullptr, nullptr, 0, &kCFTypeDictionaryKeyCallBacks, &kCFTypeDictionaryValueCallBacks);
    CFDictionaryRef attrs = CFDictionaryCreate(nullptr, keys, &empty, 1, &kCFTypeDictionaryKeyCallBacks,
                                               &kCFTypeDictionaryValueCallBacks);
    CVPixelBufferRef pb = nullptr;
    CVPixelBufferCreate(nullptr, w, h, f.layout, attrs, &pb);
    CFRelease(attrs);
    CFRelease(empty);
    if (!pb) return nullptr;
    IOSurfaceRef s = CVPixelBufferGetIOSurface(pb);
    if (s) CFRetain(s);
    CVPixelBufferRelease(pb);
    return s;
  }
  // Rows of whole pixels, as the stride is told in pixels, and as aligned as the GPU wants them.
  size_t unit = 64 * (f.bytes == 3 ? 3 : 1), row = (w * static_cast<size_t>(f.bytes) + unit - 1) / unit * unit;
  CFMutableDictionaryRef d = CFDictionaryCreateMutable(nullptr, 0, &kCFTypeDictionaryKeyCallBacks,
                                                       &kCFTypeDictionaryValueCallBacks);
  Put(d, kIOSurfaceWidth, w);
  Put(d, kIOSurfaceHeight, h);
  Put(d, kIOSurfaceBytesPerElement, f.bytes);
  Put(d, kIOSurfaceBytesPerRow, static_cast<int64_t>(row));
  Put(d, kIOSurfaceAllocSize, static_cast<int64_t>(row * h));
  Put(d, kIOSurfacePixelFormat, f.layout);
  IOSurfaceRef s = IOSurfaceCreate(d);
  CFRelease(d);
  return s;
}

// The picture's bytes while the CPU reads them.
class Reading {
 public:
  explicit Reading(const AHardwareBuffer* b) : b_(b) {
    if (b->surface) IOSurfaceLock(b->surface, kIOSurfaceLockReadOnly, nullptr);
  }
  ~Reading() {
    if (b_->surface) IOSurfaceUnlock(b_->surface, kIOSurfaceLockReadOnly, nullptr);
  }
  const uint8_t* Row(size_t plane, uint32_t y) const {
    if (!b_->surface) return b_->memory.data() + static_cast<size_t>(y) * b_->desc.stride * b_->bytesPerPixel;
    if (IOSurfaceGetPlaneCount(b_->surface) == 0) {
      return static_cast<const uint8_t*>(IOSurfaceGetBaseAddress(b_->surface)) + y * IOSurfaceGetBytesPerRow(b_->surface);
    }
    return static_cast<const uint8_t*>(IOSurfaceGetBaseAddressOfPlane(b_->surface, plane)) +
           y * IOSurfaceGetBytesPerRowOfPlane(b_->surface, plane);
  }

 private:
  const AHardwareBuffer* b_;
};

uint8_t Clamp(int v) { return static_cast<uint8_t>(std::clamp(v, 0, 255)); }

}  // namespace

// ---- the NDK's functions --------------------------------------------------------------------------

EXPORT int AHardwareBuffer_isSupported(const AHardwareBuffer_Desc* d) { return Check(d) != nullptr; }

EXPORT int AHardwareBuffer_allocate(const AHardwareBuffer_Desc* d, AHardwareBuffer** out) {
  if (!out) return kBad;
  *out = nullptr;
  const Format* f = Check(d);
  if (!f) {
    if (d) ALOGW("AHardwareBuffer: no buffers of %ux%u, format 0x%x, %u layers, usage 0x%llx", d->width, d->height,
                 d->format, d->layers, static_cast<unsigned long long>(d->usage));
    return kBad;
  }
  auto* b = new AHardwareBuffer;
  b->desc = *d;
  b->layout = f->layout;
  b->bytesPerPixel = f->bytes;
  if (f->layout == 0) {
    b->memory.resize(static_cast<size_t>(d->width) * d->height);
    b->desc.stride = d->width;
  } else {
    b->surface = MakeSurface(d->width, d->height, *f);
    if (!b->surface) {
      delete b;
      return kNoMemory;
    }
    size_t row = f->layout == kYuv ? IOSurfaceGetBytesPerRowOfPlane(b->surface, 0) : IOSurfaceGetBytesPerRow(b->surface);
    b->desc.stride = static_cast<uint32_t>(row / static_cast<size_t>(f->bytes));
  }
  *out = Add(b);
  return 0;
}

EXPORT void AHardwareBuffer_acquire(AHardwareBuffer* b) { b->refs++; }
EXPORT void AHardwareBuffer_release(AHardwareBuffer* b) {
  {
    // (A Parcel's reader looks for it by its id, and must not find it dying.)
    std::lock_guard<std::mutex> g(gLock);
    if (--b->refs > 0) return;
    gAll.erase(b->id);
  }
  if (b->owner) CVPixelBufferRelease(b->owner);
  if (b->surface) CFRelease(b->surface);
  delete b;
}

EXPORT void AHardwareBuffer_describe(const AHardwareBuffer* b, AHardwareBuffer_Desc* d) { *d = b->desc; }
EXPORT int AHardwareBuffer_getId(const AHardwareBuffer* b, uint64_t* id) {
  if (!b || !id) return kBad;
  *id = b->id;
  return 0;
}
EXPORT const void* AHardwareBuffer_getNativeHandle(const AHardwareBuffer*) { return nullptr; }

EXPORT int AHardwareBuffer_unlock(AHardwareBuffer* b, int32_t* fence) {
  if (fence) *fence = -1;
  if (!b) return kBad;
  std::lock_guard<std::mutex> g(b->lock);
  if (b->locks.empty()) return kBad;
  if (b->surface) IOSurfaceUnlock(b->surface, b->locks.back(), nullptr);
  b->locks.pop_back();
  return 0;
}

EXPORT int AHardwareBuffer_lockPlanes(AHardwareBuffer* b, uint64_t usage, int32_t fence, const ARect*,
                                      AHardwareBuffer_Planes* out) {
  if (fence >= 0) {
    pollfd p = {fence, POLLIN, 0};
    poll(&p, 1, 3000);
    close(fence);
  }
  if (!b || !out || (usage & ~kCpu) != 0 || (usage & kCpu) == 0) return kBad;
  uint32_t options = usage & AHARDWAREBUFFER_USAGE_CPU_WRITE_MASK ? 0 : kIOSurfaceLockReadOnly;
  {
    std::lock_guard<std::mutex> g(b->lock);
    if (b->surface && IOSurfaceLock(b->surface, options, nullptr) != 0) return kBad;
    b->locks.push_back(options);
  }
  *out = {};
  if (b->layout == kYuv) {
    auto* y = static_cast<uint8_t*>(IOSurfaceGetBaseAddressOfPlane(b->surface, 0));
    auto* uv = static_cast<uint8_t*>(IOSurfaceGetBaseAddressOfPlane(b->surface, 1));
    auto row = static_cast<uint32_t>(IOSurfaceGetBytesPerRowOfPlane(b->surface, 1));
    out->planeCount = 3;
    out->planes[0] = {y, 1, static_cast<uint32_t>(IOSurfaceGetBytesPerRowOfPlane(b->surface, 0))};
    out->planes[1] = {uv, 2, row};
    out->planes[2] = {uv + 1, 2, row};
  } else {
    out->planeCount = 1;
    out->planes[0] = {b->surface ? IOSurfaceGetBaseAddress(b->surface) : b->memory.data(),
                      static_cast<uint32_t>(b->bytesPerPixel), b->desc.stride * static_cast<uint32_t>(b->bytesPerPixel)};
  }
  return 0;
}

EXPORT int AHardwareBuffer_lockAndGetInfo(AHardwareBuffer* b, uint64_t usage, int32_t fence, const ARect* rect,
                                          void** address, int32_t* bytesPerPixel, int32_t* bytesPerStride) {
  if (!address) return kBad;
  AHardwareBuffer_Planes planes;
  if (int r = AHardwareBuffer_lockPlanes(b, usage, fence, rect, &planes)) return r;
  *address = planes.planes[0].data;
  if (bytesPerPixel) *bytesPerPixel = static_cast<int32_t>(planes.planes[0].pixelStride);
  if (bytesPerStride) *bytesPerStride = static_cast<int32_t>(planes.planes[0].rowStride);
  return 0;
}
EXPORT int AHardwareBuffer_lock(AHardwareBuffer* b, uint64_t usage, int32_t fence, const ARect* rect, void** address) {
  return AHardwareBuffer_lockAndGetInfo(b, usage, fence, rect, address, nullptr, nullptr);
}

struct Message {
  uint32_t magic;
  uint32_t pid;
  AHardwareBuffer* buffer;  // (a reference)
};
constexpr uint32_t kMagic = 'AHBr';
EXPORT int AHardwareBuffer_sendHandleToUnixSocket(const AHardwareBuffer* b, int fd) {
  if (!b) return kBad;
  auto* mine = const_cast<AHardwareBuffer*>(b);
  AHardwareBuffer_acquire(mine);
  Message m = {kMagic, static_cast<uint32_t>(getpid()), mine};
  ssize_t n;
  while ((n = send(fd, &m, sizeof m, 0)) < 0 && errno == EINTR) {}
  if (n == sizeof m) return 0;
  AHardwareBuffer_release(mine);
  return n < 0 ? -errno : kBad;
}
EXPORT int AHardwareBuffer_recvHandleFromUnixSocket(int fd, AHardwareBuffer** out) {
  if (!out) return kBad;
  *out = nullptr;
  Message m = {};
  ssize_t n;
  while ((n = recv(fd, &m, sizeof m, MSG_WAITALL)) < 0 && errno == EINTR) {}
  if (n != sizeof m || m.magic != kMagic || m.pid != static_cast<uint32_t>(getpid())) return n < 0 ? -errno : kBad;
  *out = m.buffer;
  return 0;
}

// ---- for the rest of the runtime --------------------------------------------------------------------

EXPORT IOSurfaceRef andropkg_hardware_buffer_surface(const AHardwareBuffer* b) { return b->surface; }
EXPORT OSType andropkg_hardware_buffer_layout(const AHardwareBuffer* b) { return b->layout; }

EXPORT AHardwareBuffer* andropkg_hardware_buffer_of_pixel_buffer(CVPixelBufferRef pb, uint32_t format, uint64_t usage) {
  IOSurfaceRef surface = pb ? CVPixelBufferGetIOSurface(pb) : nullptr;
  OSType layout = pb ? CVPixelBufferGetPixelFormatType(pb) : 0;
  if (!surface || (layout != kCVPixelFormatType_32BGRA && layout != kCVPixelFormatType_32RGBA && layout != kYuv)) return nullptr;
  auto* b = new AHardwareBuffer;
  b->surface = surface;
  CFRetain(surface);
  b->owner = CVPixelBufferRetain(pb);  // (its pool must not hand it out again)
  b->layout = layout;
  b->bytesPerPixel = layout == kYuv ? 1 : 4;
  size_t row = layout == kYuv ? IOSurfaceGetBytesPerRowOfPlane(surface, 0) : IOSurfaceGetBytesPerRow(surface);
  b->desc = {static_cast<uint32_t>(CVPixelBufferGetWidth(pb)), static_cast<uint32_t>(CVPixelBufferGetHeight(pb)), 1,
             format, usage, static_cast<uint32_t>(row / static_cast<size_t>(b->bytesPerPixel)), 0, 0};
  return Add(b);
}

EXPORT CVPixelBufferRef andropkg_hardware_buffer_pixel_buffer(const AHardwareBuffer* b) {
  if (b->owner) return CVPixelBufferRetain(b->owner);
  CVPixelBufferRef pb = nullptr;
  if (b->surface) CVPixelBufferCreateWithIOSurface(nullptr, b->surface, nullptr, &pb);
  return pb;
}

EXPORT bool andropkg_hardware_buffer_read_rgba(const AHardwareBuffer* b, void* dst, size_t stride) {
  uint32_t w = b->desc.width, h = b->desc.height;
  bool opaque = b->desc.format != AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM && b->desc.format != kBgra;
  Reading in(b);
  for (uint32_t y = 0; y < h; y++) {
    auto* out = reinterpret_cast<uint32_t*>(static_cast<uint8_t*>(dst) + y * stride);
    const uint8_t* src = in.Row(0, y);
    switch (b->layout) {
      case kCVPixelFormatType_32RGBA:
        memcpy(out, src, static_cast<size_t>(w) * 4);
        if (opaque) for (uint32_t x = 0; x < w; x++) out[x] |= 0xff000000u;
        break;
      case kCVPixelFormatType_32BGRA: {
        const auto* p = reinterpret_cast<const uint32_t*>(src);
        uint32_t alpha = opaque ? 0xff000000u : 0;
        for (uint32_t x = 0; x < w; x++) {
          out[x] = (p[x] & 0xff00ff00u) | (p[x] >> 16 & 0xff) | (p[x] & 0xff) << 16 | alpha;
        }
        break;
      }
      case kYuv: {  // full-range BT.601
        const uint8_t* uv = in.Row(1, y / 2);
        for (uint32_t x = 0; x < w; x++) {
          int l = src[x] << 16, u = uv[x / 2 * 2] - 128, v = uv[x / 2 * 2 + 1] - 128;
          out[x] = 0xff000000u | static_cast<uint32_t>(Clamp((l + 91881 * v + 32768) >> 16)) |
                   static_cast<uint32_t>(Clamp((l - 22554 * u - 46802 * v + 32768) >> 16)) << 8 |
                   static_cast<uint32_t>(Clamp((l + 116130 * u + 32768) >> 16)) << 16;
        }
        break;
      }
      case kCVPixelFormatType_24RGB:
        for (uint32_t x = 0; x < w; x++, src += 3) out[x] = 0xff000000u | src[0] | src[1] << 8 | static_cast<uint32_t>(src[2]) << 16;
        break;
      default:
        return false;
    }
  }
  return true;
}

// ---- bitmaps (hwui's jni/Bitmap.cpp) -----------------------------------------------------------------

namespace {

struct {
  jclass clazz;
  jfieldID native;
  jmethodID ctor;
} gJava;

SkColorType ColorType(uint32_t format) {
  switch (format) {
    case AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM: return kRGBA_8888_SkColorType;
    case AHARDWAREBUFFER_FORMAT_R5G6B5_UNORM: return kRGB_565_SkColorType;
    case AHARDWAREBUFFER_FORMAT_R16G16B16A16_FLOAT: return kRGBA_F16_SkColorType;
    case AHARDWAREBUFFER_FORMAT_R10G10B10A2_UNORM: return kRGBA_1010102_SkColorType;
    case AHARDWAREBUFFER_FORMAT_R8_UNORM: return kAlpha_8_SkColorType;
    default: return kUnknown_SkColorType;
  }
}

class BufferPixels : public SkPixelRef {  // a buffer's memory as a bitmap's
 public:
  explicit BufferPixels(AHardwareBuffer* b)
      : SkPixelRef(static_cast<int>(b->desc.width), static_cast<int>(b->desc.height), IOSurfaceGetBaseAddress(b->surface),
                   IOSurfaceGetBytesPerRow(b->surface)),
        buffer_(b) {
    AHardwareBuffer_acquire(b);
    Reading r(b);  // (what the GPU has drawn arrives)
  }
  ~BufferPixels() override { AHardwareBuffer_release(buffer_); }

 private:
  AHardwareBuffer* buffer_;
};

}  // namespace

EXPORT AHardwareBuffer* AHardwareBuffer_fromHardwareBuffer(JNIEnv* env, jobject o) {
  if (!o || !env->IsInstanceOf(o, gJava.clazz)) return nullptr;
  return reinterpret_cast<AHardwareBuffer*>(env->GetLongField(o, gJava.native));
}
EXPORT jobject AHardwareBuffer_toHardwareBuffer(JNIEnv* env, AHardwareBuffer* b) {
  if (!b) return nullptr;
  AHardwareBuffer_acquire(b);
  jobject o = env->NewObject(gJava.clazz, gJava.ctor, reinterpret_cast<jlong>(b));
  if (!o) AHardwareBuffer_release(b);
  return o;
}

namespace android {

// Bitmap.wrapHardwareBuffer: the buffer's own memory where Skia can draw from it, else a copy.
sk_sp<Bitmap> andropkg_bitmap_of_hardware_buffer(JNIEnv* env, jobject jbuffer, sk_sp<SkColorSpace> colors) {
  AHardwareBuffer* b = AHardwareBuffer_fromHardwareBuffer(env, jbuffer);
  if (!b || !b->surface) return nullptr;
  int w = static_cast<int>(b->desc.width), h = static_cast<int>(b->desc.height);
  SkColorType type = ColorType(b->desc.format);
  sk_sp<Bitmap> bitmap;
  if (type != kUnknown_SkColorType) {
    BufferPixels* pixels = new BufferPixels(b);
    bool opaque = type == kRGB_565_SkColorType;
    bitmap = Bitmap::createFrom(SkImageInfo::Make(w, h, type, opaque ? kOpaque_SkAlphaType : kPremul_SkAlphaType, colors), *pixels);
    pixels->unref();
  } else {
    SkAlphaType alpha = b->desc.format == kBgra ? kPremul_SkAlphaType : kOpaque_SkAlphaType;
    bitmap = Bitmap::allocateHeapBitmap(SkImageInfo::Make(w, h, kRGBA_8888_SkColorType, alpha, colors));
    if (bitmap && !andropkg_hardware_buffer_read_rgba(b, bitmap->pixels(), bitmap->rowBytes())) return nullptr;
  }
  if (bitmap) bitmap->setImmutable();
  return bitmap;
}

// Bitmap.getHardwareBuffer: the buffer it was made of, or a new one with its picture. ("Hardware"
// bitmaps have their pixels in memory here.) A new reference.
AHardwareBuffer* andropkg_hardware_buffer_of_bitmap(Bitmap& bitmap) {
  {
    std::lock_guard<std::mutex> g(gLock);
    for (const auto& [id, b] : gAll) {
      if (!b->surface || IOSurfaceGetPlaneCount(b->surface) || IOSurfaceGetBaseAddress(b->surface) != bitmap.pixels()) continue;
      b->refs++;
      return b;
    }
  }
  const Format* f = nullptr;
  for (const Format& each : kFormats) {
    if (ColorType(each.android) == bitmap.colorType()) f = &each;
  }
  if (!f) return nullptr;
  AHardwareBuffer_Desc d = {static_cast<uint32_t>(bitmap.width()), static_cast<uint32_t>(bitmap.height()), 1, f->android,
                            AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE, 0, 0, 0};
  AHardwareBuffer* b;
  if (AHardwareBuffer_allocate(&d, &b) != 0) return nullptr;
  SkBitmap source;
  bitmap.getSkBitmap(&source);
  IOSurfaceLock(b->surface, 0, nullptr);
  bool ok = source.readPixels(source.info(), IOSurfaceGetBaseAddress(b->surface), IOSurfaceGetBytesPerRow(b->surface), 0, 0);
  IOSurfaceUnlock(b->surface, 0, nullptr);
  if (ok) return b;
  AHardwareBuffer_release(b);
  return nullptr;
}

jobject andropkg_bitmap_get_hardware_buffer(JNIEnv* env, Bitmap& bitmap) {
  if (!bitmap.isImmutable()) {
    jniThrowException(env, "java/lang/IllegalStateException", "Hardware config is only supported config in Bitmap_getHardwareBuffer");
    return nullptr;
  }
  AHardwareBuffer* b = andropkg_hardware_buffer_of_bitmap(bitmap);
  if (!b) return nullptr;
  jobject o = AHardwareBuffer_toHardwareBuffer(env, b);
  AHardwareBuffer_release(b);
  return o;
}

}  // namespace android

// ---- android.hardware.HardwareBuffer ------------------------------------------------------------------

namespace {

AHardwareBuffer* B(jlong p) { return reinterpret_cast<AHardwareBuffer*>(p); }

jlong hb_create(JNIEnv*, jclass, jint w, jint h, jint format, jint layers, jlong usage) {
  AHardwareBuffer_Desc d = {static_cast<uint32_t>(w), static_cast<uint32_t>(h), static_cast<uint32_t>(layers),
                            static_cast<uint32_t>(format), static_cast<uint64_t>(usage), 0, 0, 0};
  AHardwareBuffer* b;
  return AHardwareBuffer_allocate(&d, &b) == 0 ? reinterpret_cast<jlong>(b) : 0;
}
jboolean hb_isSupported(JNIEnv*, jclass, jint w, jint h, jint format, jint layers, jlong usage) {
  AHardwareBuffer_Desc d = {static_cast<uint32_t>(w), static_cast<uint32_t>(h), static_cast<uint32_t>(layers),
                            static_cast<uint32_t>(format), static_cast<uint64_t>(usage), 0, 0, 0};
  return Check(&d) != nullptr;
}
jlong hb_getFinalizer(JNIEnv*, jclass) { return reinterpret_cast<jlong>(&AHardwareBuffer_release); }
jint hb_getWidth(JNIEnv*, jclass, jlong p) { return static_cast<jint>(B(p)->desc.width); }
jint hb_getHeight(JNIEnv*, jclass, jlong p) { return static_cast<jint>(B(p)->desc.height); }
jint hb_getFormat(JNIEnv*, jclass, jlong p) { return static_cast<jint>(B(p)->desc.format); }
jint hb_getLayers(JNIEnv*, jclass, jlong p) { return static_cast<jint>(B(p)->desc.layers); }
jlong hb_getUsage(JNIEnv*, jclass, jlong p) { return static_cast<jlong>(B(p)->desc.usage); }
jlong hb_estimateSize(jlong p) {  // (@CriticalNative, as the next)
  const AHardwareBuffer* b = B(p);
  return static_cast<jlong>(b->surface ? IOSurfaceGetAllocSize(b->surface) : b->memory.size());
}
jlong hb_getId(jlong p) { return static_cast<jlong>(B(p)->id); }

// In a Parcel: its id. The buffer lives on while its Parcel may, which nobody tells: the last few.
void hb_write(JNIEnv* env, jclass, jlong p, jobject parcel) {
  AHardwareBuffer* b = B(p);
  AHardwareBuffer* old = nullptr;
  {
    std::lock_guard<std::mutex> g(gLock);
    if (std::find(gParcelled.begin(), gParcelled.end(), b) == gParcelled.end()) {
      b->refs++;
      gParcelled.push_back(b);
      if (gParcelled.size() > 8) {
        old = gParcelled.front();
        gParcelled.pop_front();
      }
    }
  }
  if (old) AHardwareBuffer_release(old);
  jclass c = env->GetObjectClass(parcel);
  env->CallVoidMethod(parcel, env->GetMethodID(c, "writeLong", "(J)V"), static_cast<jlong>(b->id));
}
jlong hb_read(JNIEnv* env, jclass, jobject parcel) {
  jclass c = env->GetObjectClass(parcel);
  auto id = static_cast<uint64_t>(env->CallLongMethod(parcel, env->GetMethodID(c, "readLong", "()J")));
  std::lock_guard<std::mutex> g(gLock);
  auto it = gAll.find(id);
  if (it == gAll.end()) return 0;
  it->second->refs++;
  return reinterpret_cast<jlong>(it->second);
}

// ---- android.hardware.SyncFence: a file descriptor that becomes readable -----------------------------

void sf_free(void* p) {
  int fd = static_cast<int>(reinterpret_cast<intptr_t>(p)) - 2;
  if (fd >= 0) close(fd);
}
// (The native object is the descriptor + 2: never 0, as an empty fence, -1, is an object too.)
jlong sf_create(JNIEnv*, jclass, jint fd) { return static_cast<jlong>(fd) + 2; }
jlong sf_destructor(JNIEnv*, jclass) { return reinterpret_cast<jlong>(&sf_free); }
jint sf_fd(JNIEnv*, jclass, jlong p) { return static_cast<jint>(p) - 2; }
jboolean sf_isValid(JNIEnv*, jclass, jlong p) { return p > 1; }
jboolean sf_wait(JNIEnv*, jclass, jlong p, jlong timeoutNs) {
  if (p <= 1) return JNI_TRUE;
  pollfd f = {static_cast<int>(p) - 2, POLLIN, 0};
  int ms = timeoutNs < 0 ? -1 : static_cast<int>(std::min<jlong>(timeoutNs / 1000000, INT32_MAX));
  return poll(&f, 1, ms) > 0;
}
jlong sf_signalTime(JNIEnv*, jclass, jlong p) {
  if (p <= 1) return -1;  // SIGNAL_TIME_INVALID
  pollfd f = {static_cast<int>(p) - 2, POLLIN, 0};
  return poll(&f, 1, 0) > 0 ? systemTime(SYSTEM_TIME_MONOTONIC) : INT64_MAX;  // SIGNAL_TIME_PENDING
}

#define M(name, sig, fn) {name, sig, reinterpret_cast<void*>(fn)}
const JNINativeMethod kBuffer[] = {
    M("nCreateHardwareBuffer", "(IIIIJ)J", hb_create),
    M("nIsSupported", "(IIIIJ)Z", hb_isSupported),
    M("nGetNativeFinalizer", "()J", hb_getFinalizer),
    M("nWriteHardwareBufferToParcel", "(JLandroid/os/Parcel;)V", hb_write),
    M("nReadHardwareBufferFromParcel", "(Landroid/os/Parcel;)J", hb_read),
    M("nGetWidth", "(J)I", hb_getWidth),
    M("nGetHeight", "(J)I", hb_getHeight),
    M("nGetFormat", "(J)I", hb_getFormat),
    M("nGetLayers", "(J)I", hb_getLayers),
    M("nGetUsage", "(J)J", hb_getUsage),
    M("nEstimateSize", "(J)J", hb_estimateSize),
    M("nGetId", "(J)J", hb_getId),
};
const JNINativeMethod kFence[] = {
    M("nCreate", "(I)J", sf_create),
    M("nGetDestructor", "()J", sf_destructor),
    M("nGetFd", "(J)I", sf_fd),
    M("nIsValid", "(J)Z", sf_isValid),
    M("nWait", "(JJ)Z", sf_wait),
    M("nGetSignalTime", "(J)J", sf_signalTime),
};
#undef M

}  // namespace

// (window_jni.cc)
void andropkg_register_hardware_buffer(JNIEnv* env) {
  jclass c = env->FindClass("android/hardware/HardwareBuffer");
  if (c) {
    gJava.clazz = static_cast<jclass>(env->NewGlobalRef(c));
    gJava.native = env->GetFieldID(c, "mNativeObject", "J");
    gJava.ctor = env->GetMethodID(c, "<init>", "(J)V");
    env->RegisterNatives(c, kBuffer, std::size(kBuffer));
  }
  c = env->FindClass("android/hardware/SyncFence");
  if (c) env->RegisterNatives(c, kFence, std::size(kFence));
  if (env->ExceptionCheck()) {
    env->ExceptionDescribe();
    env->ExceptionClear();
  }
}
