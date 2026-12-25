// andropkg: the pictures behind ImageReader, ImageWriter and AImageReader. See image_core.h.
//
//   * YUV_420_888: full-range BT.601, NV21.
//   * JPEG (BLOB): the bytes as they come from the camera.
//   * RGBA_8888: for canvases and virtual displays.
//   * PRIVATE: no pixels for the CPU, but a HardwareBuffer: the camera's or decoder's own frame.
#include "image_core.h"

#import <Foundation/Foundation.h>
#include <string.h>

#include <algorithm>

#include "../graphics/hardware_buffer.h"
#include "objc_log.h"

namespace andropkg_image {

// ---- frames ---------------------------------------------------------------------------------------

void Frame::DropBuffer() {
  if (buffer) ANDROPKG_HOST(AHardwareBuffer_release)(buffer);
  buffer = nullptr;
}

int Planes(Frame* f, Plane out[3]) {
  uint8_t* p = f->data.data();
  size_t size = f->data.size();
  if (size == 0) return 0;
  if (f->format == kYuv) {
    size_t luma = static_cast<size_t>(f->width) * f->height;
    int chroma = (f->width + 1) / 2 * 2;
    out[0] = {p, luma, f->width, 1};
    out[1] = {p + luma + 1, size - luma - 1, chroma, 2};  // V first, then U
    out[2] = {p + luma, size - luma - 1, chroma, 2};
    return 3;
  }
  out[0] = f->format == kBlob ? Plane{p, size, 0, 0} : Plane{p, size, f->width * 4, 4};
  return 1;
}

namespace {

// NV21 rows into the two planes (UV) of CoreVideo's and AHardwareBuffer's YUV pictures.
void CopyYuv(const Frame* f, uint8_t* y, size_t yRow, uint8_t* uv, size_t uvRow) {
  const uint8_t* src = f->data.data();
  size_t w = static_cast<size_t>(f->width), chroma = (w + 1) / 2;
  for (int r = 0; r < f->height; r++, src += w, y += yRow) memcpy(y, src, w);
  for (int r = 0; r < (f->height + 1) / 2; r++, src += chroma * 2, uv += uvRow) {
    for (size_t x = 0; x < chroma; x++) {
      uv[x * 2] = src[x * 2 + 1];
      uv[x * 2 + 1] = src[x * 2];
    }
  }
}

}  // namespace

AHardwareBuffer* Frame::Buffer() {
  if (buffer || data.empty()) return buffer;
  constexpr uint64_t kCpuWrite = AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN;
  bool blob = format == kBlob;
  // (Any picture can be a texture here.)
  uint64_t use = usage | AHARDWAREBUFFER_USAGE_CPU_READ_OFTEN | (blob ? 0 : AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE);
  AHardwareBuffer_Desc d = {static_cast<uint32_t>(blob ? data.size() : width), static_cast<uint32_t>(blob ? 1 : height), 1,
                            static_cast<uint32_t>(format), use, 0, 0, 0};
  AHardwareBuffer* b = nullptr;
  if (ANDROPKG_HOST(AHardwareBuffer_allocate)(&d, &b) != 0) return nullptr;
  AHardwareBuffer_Planes p;
  if (ANDROPKG_HOST(AHardwareBuffer_lockPlanes)(b, kCpuWrite, -1, nullptr, &p) != 0) {
    ANDROPKG_HOST(AHardwareBuffer_release)(b);
    return nullptr;
  }
  auto* dst = static_cast<uint8_t*>(p.planes[0].data);
  if (blob) {
    memcpy(dst, data.data(), data.size());
  } else if (format == kYuv) {
    CopyYuv(this, dst, p.planes[0].rowStride, static_cast<uint8_t*>(p.planes[1].data), p.planes[1].rowStride);
  } else {
    size_t row = static_cast<size_t>(width) * 4;
    for (int y = 0; y < height; y++) memcpy(dst + static_cast<size_t>(y) * p.planes[0].rowStride, &data[y * row], row);
  }
  ANDROPKG_HOST(AHardwareBuffer_unlock)(b, nullptr);
  return buffer = b;
}

// ---- onto surfaces --------------------------------------------------------------------------------

Poster::~Poster() {
  if (pool_) CVPixelBufferPoolRelease(pool_);
}

void Poster::Post(int64_t surface, Frame* f, int64_t timestamp) {
  @autoreleasepool {
    if (f->format == kBlob) {
      ANDROPKG_HOST(andropkg_surface_post_blob)(surface, f->data.data(), f->data.size(), timestamp);
      return;
    }
    if (f->format != kYuv && !f->data.empty()) {
      ANDROPKG_HOST(andropkg_surface_post_rgba)(surface, f->data.data(), static_cast<size_t>(f->width) * 4, f->width, f->height, timestamp);
      return;
    }
    OSType layout = f->buffer && f->format != kYuv ? ANDROPKG_HOST(andropkg_hardware_buffer_layout)(f->buffer) : 0;
    if (layout && layout != kCVPixelFormatType_32BGRA && layout != kCVPixelFormatType_420YpCbCr8BiPlanarFullRange) {
      std::vector<uint32_t> rgba(static_cast<size_t>(f->width) * f->height);  // (drawn by the app: no layout of CoreVideo's)
      size_t stride = static_cast<size_t>(f->width) * 4;
      if (ANDROPKG_HOST(andropkg_hardware_buffer_read_rgba)(f->buffer, rgba.data(), stride)) {
        ANDROPKG_HOST(andropkg_surface_post_rgba)(surface, rgba.data(), stride, f->width, f->height, timestamp);
      }
      return;
    }
    CVPixelBufferRef picture = nullptr;
    if (f->format == kYuv) {
      NSDictionary* attrs = @{(id)kCVPixelBufferIOSurfacePropertiesKey : @{}};
      if (CVPixelBufferCreate(nullptr, static_cast<size_t>(f->width), static_cast<size_t>(f->height),
                              kCVPixelFormatType_420YpCbCr8BiPlanarFullRange, (__bridge CFDictionaryRef)attrs, &picture) !=
          kCVReturnSuccess) {
        return;
      }
      CVBufferSetAttachment(picture, kCVImageBufferYCbCrMatrixKey, kCVImageBufferYCbCrMatrix_ITU_R_601_4, kCVAttachmentMode_ShouldPropagate);
      CVPixelBufferLockBaseAddress(picture, 0);
      CopyYuv(f, static_cast<uint8_t*>(CVPixelBufferGetBaseAddressOfPlane(picture, 0)), CVPixelBufferGetBytesPerRowOfPlane(picture, 0),
              static_cast<uint8_t*>(CVPixelBufferGetBaseAddressOfPlane(picture, 1)), CVPixelBufferGetBytesPerRowOfPlane(picture, 1));
      CVPixelBufferUnlockBaseAddress(picture, 0);
    } else if (f->buffer) {
      picture = ANDROPKG_HOST(andropkg_hardware_buffer_pixel_buffer)(f->buffer);
    }
    if (!picture) return;
    andropkg_surface_info info = {};
    ANDROPKG_HOST(andropkg_surface_get_info)(surface, &info);
    // Windows take BGRA only; who wants YUV gets it as it is.
    if (CVPixelBufferGetPixelFormatType(picture) != kCVPixelFormatType_32BGRA && !(info.consumer && info.format == kYuv)) {
      if (!pool_ || width_ != f->width || height_ != f->height) {
        if (pool_) CVPixelBufferPoolRelease(pool_);
        pool_ = nullptr;
        width_ = f->width;
        height_ = f->height;
        NSDictionary* attrs = @{
          (id)kCVPixelBufferPixelFormatTypeKey : @(kCVPixelFormatType_32BGRA),
          (id)kCVPixelBufferWidthKey : @(width_),
          (id)kCVPixelBufferHeightKey : @(height_),
          (id)kCVPixelBufferIOSurfacePropertiesKey : @{},
          (id)kCVPixelBufferMetalCompatibilityKey : @YES,
        };
        CVPixelBufferPoolCreate(nullptr, nullptr, (__bridge CFDictionaryRef)attrs, &pool_);
      }
      CVPixelBufferRef bgra = nullptr;
      if (pool_) CVPixelBufferPoolCreatePixelBuffer(nullptr, pool_, &bgra);
      bool ok = bgra && converter_.Into(picture, bgra);
      CVPixelBufferRelease(picture);
      picture = bgra;
      if (!ok) {
        if (bgra) CVPixelBufferRelease(bgra);
        return;
      }
    }
    ANDROPKG_HOST(andropkg_surface_post_pixel_buffer)(surface, picture, timestamp);
    CVPixelBufferRelease(picture);
  }
}

// ---- readers ----------------------------------------------------------------------------------------

Reader* Reader::Create(int width, int height, int format, int dataspace, uint64_t usage, int max,
                       std::function<void(Reader*)> onFrame) {
  auto create = ANDROPKG_HOST(andropkg_surface_create_consumer);
  if (!create) return nullptr;
  if (format != kRgba && format != kRgbx && format != kBlob && format != kPrivate && format != kYuv) {
    ALog(@"ImageReader: no frames in format 0x%x", format);
  }
  auto* r = new Reader;
  r->width = width;
  r->height = height;
  r->format = format;
  r->usage = usage;
  r->max = max;
  r->onFrame_ = std::move(onFrame);
  r->surface = create(width, height, format, dataspace, usage, OnFrame, r);
  return r;
}

void Reader::Close() {
  ANDROPKG_HOST(andropkg_surface_detach_consumer)(surface);
  std::scoped_lock g(producing_, lock);
  closed_ = true;
  for (Frame* f : queue_) delete f;
  for (Frame* f : pool_) delete f;
  queue_.clear();
  pool_.clear();
  converter_.reset();
}

Frame* Reader::Take() {
  std::lock_guard<std::mutex> g(lock);
  if (pool_.empty()) return new Frame;
  Frame* f = pool_.back();
  pool_.pop_back();
  return f;
}

void Reader::Recycle(Frame* f) {  // under `lock`
  f->DropBuffer();  // (someone may still be looking at it: never written again)
  if (pool_.size() < 3 && !closed_) pool_.push_back(f);
  else delete f;
}

bool Reader::FillRgba(Frame* f, const andropkg_surface_frame& in) {
  f->data.resize(static_cast<size_t>(width) * height * 4);
  if (in.rgba) {
    if (in.width != width || in.height != height) return false;
    memcpy(f->data.data(), in.rgba, f->data.size());
    return true;
  }
  auto pb = static_cast<CVPixelBufferRef>(in.pixel_buffer);
  if (in.width != width || in.height != height || CVPixelBufferGetPixelFormatType(pb) != kCVPixelFormatType_32BGRA) {
    pb = converter_->Convert(pb, width, height, kCVPixelFormatType_32BGRA);
  }
  if (!pb || CVPixelBufferLockBaseAddress(pb, kCVPixelBufferLock_ReadOnly) != kCVReturnSuccess) return false;
  const auto* base = static_cast<const uint8_t*>(CVPixelBufferGetBaseAddress(pb));
  size_t stride = CVPixelBufferGetBytesPerRow(pb);
  uint8_t* dst = f->data.data();
  uint8_t opaque = in.alpha && format == kRgba ? 0 : 0xff;
  for (int r = 0; r < height; r++) {
    const uint8_t* src = base + r * stride;
    for (int x = 0; x < width; x++, src += 4, dst += 4) {
      dst[0] = src[2];
      dst[1] = src[1];
      dst[2] = src[0];
      dst[3] = src[3] | opaque;
    }
  }
  CVPixelBufferUnlockBaseAddress(pb, kCVPixelBufferLock_ReadOnly);
  return true;
}

bool Reader::FillPrivate(Frame* f, const andropkg_surface_frame& in) {
  f->data.clear();
  if (in.pixel_buffer) {
    auto* pb = static_cast<CVPixelBufferRef>(in.pixel_buffer);
    f->width = static_cast<int>(CVPixelBufferGetWidth(pb));  // (as the producer made it)
    f->height = static_cast<int>(CVPixelBufferGetHeight(pb));
    f->buffer = ANDROPKG_HOST(andropkg_hardware_buffer_of_pixel_buffer)(pb, kPrivate, usage | AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE);
  } else if (in.rgba) {  // drawn by the app
    f->data.resize(static_cast<size_t>(in.width) * in.height * 4);
    memcpy(f->data.data(), in.rgba, f->data.size());
    f->width = in.width;
    f->height = in.height;
    f->format = kRgba;
    f->Buffer();
    f->data.clear();
  }
  f->format = kPrivate;
  return true;
}

// A frame from the producer, on its thread. True if it was queued.
bool Reader::Accept(const andropkg_surface_frame& in) {
  std::lock_guard<std::mutex> p(producing_);
  {
    // As a camera does with a slow consumer: with every buffer in use, the new frame is lost
    // (not an old one: the app was already told of it). A photo never is.
    std::lock_guard<std::mutex> g(lock);
    if (closed_) return false;
    if (format != kBlob && static_cast<int>(queue_.size()) + acquired_ > max) return false;
  }
  Frame* f = Take();
  f->width = width;
  f->height = height;
  f->format = format;
  f->usage = usage;
  f->timestamp = in.timestamp_ns;
  f->detached = false;
  bool ok = false;
  if (format == kBlob && in.blob) {
    const auto* b = static_cast<const uint8_t*>(in.blob);
    f->data.assign(b, b + in.blob_size);
    ok = true;
  } else if (format == kYuv && in.pixel_buffer) {
    f->data.resize(FrameConverter::Nv21Size(width, height));
    ok = converter_->Nv21(static_cast<CVPixelBufferRef>(in.pixel_buffer), width, height, f->data.data());
  } else if ((format == kRgba || format == kRgbx) && (in.rgba || in.pixel_buffer)) {
    ok = FillRgba(f, in);
  } else if (format == kPrivate) {
    ok = FillPrivate(f, in);
  }
  std::lock_guard<std::mutex> g(lock);
  if (ok) queue_.push_back(f);
  else Recycle(f);
  return ok;
}

void Reader::OnFrame(void* ctx, const andropkg_surface_frame* frame) {
  auto* r = static_cast<Reader*>(ctx);
  @autoreleasepool {
    if (!r->Accept(*frame)) return;
  }
  r->onFrame_(r);
}

Reader::Status Reader::Acquire(Frame** out) {
  std::lock_guard<std::mutex> g(lock);
  if (acquired_ >= max) return kTooMany;
  if (queue_.empty()) return kNone;
  *out = queue_.front();
  queue_.pop_front();
  acquired_++;
  return kOk;
}

void Reader::Release(Frame* f) {
  std::lock_guard<std::mutex> g(lock);
  if (f->detached) {
    delete f;
    return;
  }
  acquired_--;
  Recycle(f);
}

void Reader::Detach(Frame* f) {
  std::lock_guard<std::mutex> g(lock);
  if (!f->detached) acquired_--;
  f->detached = true;
}

void Reader::DiscardFree() {
  std::lock_guard<std::mutex> g(lock);
  for (Frame* f : pool_) delete f;
  pool_.clear();
}

}  // namespace andropkg_image
