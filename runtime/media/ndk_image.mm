// andropkg: the NDK's AImageReader and AImage (libmediandk), on what android.media.ImageReader
// stands on too (image_core.mm).
#include "image_core.h"
#include "ndk_media.h"

#include <unistd.h>

#include <algorithm>

#define NDK_EXPORT extern "C" __attribute__((visibility("default")))

using andropkg_image::Frame;
using andropkg_image::Plane;
using andropkg_image::Reader;

namespace {
constexpr int kJpeg = 0x100, kHeic = 0x48454946, kDepthJpeg = 0x69656963;  // AIMAGE_FORMAT_*
constexpr int kJfif = 0x8c20000;                                           // the dataspace of JPEGs
constexpr uint64_t kCpuRead = 3;                                           // AHARDWAREBUFFER_USAGE_CPU_READ_OFTEN

// The buffers' format behind an image format (encoded pictures are plain bytes).
int BufferFormat(int format) {
  return format == kJpeg || format == kHeic || format == kDepthJpeg ? andropkg_image::kBlob : format;
}
}  // namespace

struct AImageReader {
  Reader* reader = nullptr;
  int format = 0, dataspace = 0;
  std::mutex lock;  // for what follows
  AImageReader_ImageListener listener{};
  dispatch_queue_t queue;  // the listener's calls, one at a time
};

struct AImage {
  Reader* reader;  // (never freed, so an image may outlive its AImageReader)
  Frame* frame;
  int format, dataspace;
};

NDK_EXPORT media_status_t AImageReader_newWithDataSpace(int32_t width, int32_t height, uint64_t usage, int32_t max,
                                                        uint32_t bufferFormat, int32_t dataspace, AImageReader** out);

namespace {

char gQueueKey;

media_status_t New(int width, int height, int format, int bufferFormat, int dataspace, uint64_t usage, int max,
                   AImageReader** out) {
  if (!out) return AMEDIA_ERROR_INVALID_PARAMETER;
  *out = nullptr;
  if (width <= 0 || height <= 0 || max <= 0) return AMEDIA_ERROR_INVALID_PARAMETER;
  auto* r = new AImageReader;
  r->format = format;
  r->dataspace = dataspace;
  r->queue = dispatch_queue_create("AImageReader", DISPATCH_QUEUE_SERIAL);
  dispatch_queue_set_specific(r->queue, &gQueueKey, r, nullptr);
  r->reader = Reader::Create(width, height, bufferFormat, dataspace, usage, max, [r](Reader*) {
    // (the producer has its own locks: the app hears of the frame on another thread)
    std::lock_guard<std::mutex> g(r->lock);
    if (!r->listener.onImageAvailable) return;
    dispatch_async(r->queue, ^{
      AImageReader_ImageListener l;
      {
        std::lock_guard<std::mutex> g2(r->lock);
        l = r->listener;
      }
      if (l.onImageAvailable) l.onImageAvailable(l.context, r);
    });
  });
  if (!r->reader) {
    delete r;
    return AMEDIA_ERROR_UNKNOWN;
  }
  *out = r;
  return AMEDIA_OK;
}

media_status_t Next(AImageReader* r, AImage** out) {
  if (!r || !out) return AMEDIA_ERROR_INVALID_PARAMETER;
  *out = nullptr;
  Frame* f = nullptr;
  Reader::Status status = r->reader->Acquire(&f);
  if (status == Reader::kTooMany) return AMEDIA_IMGREADER_MAX_IMAGES_ACQUIRED;
  if (status != Reader::kOk) return AMEDIA_IMGREADER_NO_BUFFER_AVAILABLE;
  *out = new AImage{r->reader, f, r->format, r->dataspace};
  return AMEDIA_OK;
}

}  // namespace

NDK_EXPORT media_status_t AImageReader_newWithUsage(int32_t width, int32_t height, int32_t format, uint64_t usage,
                                                    int32_t max, AImageReader** out) {
  int buffer = BufferFormat(format);
  return New(width, height, format, buffer, buffer == andropkg_image::kBlob ? kJfif : 0, usage, max, out);
}
NDK_EXPORT media_status_t AImageReader_new(int32_t width, int32_t height, int32_t format, int32_t max,
                                           AImageReader** out) {
  return AImageReader_newWithUsage(width, height, format, format == andropkg_image::kPrivate ? 0 : kCpuRead, max, out);
}
NDK_EXPORT media_status_t AImageReader_newWithDataSpace(int32_t width, int32_t height, uint64_t usage, int32_t max,
                                                        uint32_t bufferFormat, int32_t dataspace, AImageReader** out) {
  int buffer = static_cast<int>(bufferFormat);
  return New(width, height, buffer == andropkg_image::kBlob ? kJpeg : buffer, buffer, dataspace, usage, max, out);
}

NDK_EXPORT void AImageReader_delete(AImageReader* r) {
  if (!r) return;
  {
    std::lock_guard<std::mutex> g(r->lock);
    r->listener = {};
  }
  r->reader->Close();  // (no frame comes any more)
  if (dispatch_get_specific(&gQueueKey) == r) {  // from its own listener
    dispatch_async(r->queue, ^{ delete r; });
  } else {
    dispatch_sync(r->queue, ^{});
    delete r;
  }
}

NDK_EXPORT media_status_t AImageReader_getWindow(AImageReader* r, ANativeWindow** out) {
  if (!r || !out) return AMEDIA_ERROR_INVALID_PARAMETER;
  *out = reinterpret_cast<ANativeWindow*>(r->reader->surface);
  return AMEDIA_OK;
}
NDK_EXPORT media_status_t AImageReader_getWindowNativeHandle(AImageReader*, void**) {
  return AMEDIA_ERROR_UNSUPPORTED;  // (for passing windows between processes)
}
#define READER_GETTER(name, value)                                          \
  NDK_EXPORT media_status_t name(const AImageReader* r, int32_t* out) {     \
    if (!r || !out) return AMEDIA_ERROR_INVALID_PARAMETER;                  \
    *out = value;                                                           \
    return AMEDIA_OK;                                                       \
  }
READER_GETTER(AImageReader_getWidth, r->reader->width)
READER_GETTER(AImageReader_getHeight, r->reader->height)
READER_GETTER(AImageReader_getFormat, r->format)
READER_GETTER(AImageReader_getMaxImages, r->reader->max)

NDK_EXPORT media_status_t AImageReader_acquireNextImage(AImageReader* r, AImage** out) { return Next(r, out); }
NDK_EXPORT void AImage_delete(AImage* i);
NDK_EXPORT media_status_t AImageReader_acquireLatestImage(AImageReader* r, AImage** out) {
  media_status_t status = Next(r, out);
  if (status != AMEDIA_OK) return status;
  for (AImage* newer = nullptr; Next(r, &newer) == AMEDIA_OK;) {
    AImage_delete(*out);
    *out = newer;
  }
  return AMEDIA_OK;
}
// Frames are complete when they get here: there is no fence to wait for.
NDK_EXPORT media_status_t AImageReader_acquireNextImageAsync(AImageReader* r, AImage** out, int* fence) {
  if (fence) *fence = -1;
  return AImageReader_acquireNextImage(r, out);
}
NDK_EXPORT media_status_t AImageReader_acquireLatestImageAsync(AImageReader* r, AImage** out, int* fence) {
  if (fence) *fence = -1;
  return AImageReader_acquireLatestImage(r, out);
}

NDK_EXPORT media_status_t AImageReader_setImageListener(AImageReader* r, AImageReader_ImageListener* listener) {
  if (!r) return AMEDIA_ERROR_INVALID_PARAMETER;
  std::lock_guard<std::mutex> g(r->lock);
  r->listener = listener ? *listener : AImageReader_ImageListener{};
  return AMEDIA_OK;
}
// Every frame has a buffer of its own: none is taken away from the reader while it is in use.
NDK_EXPORT media_status_t AImageReader_setBufferRemovedListener(AImageReader* r, AImageReader_BufferRemovedListener*) {
  return r ? AMEDIA_OK : AMEDIA_ERROR_INVALID_PARAMETER;
}

NDK_EXPORT void AImage_deleteAsync(AImage* i, int releaseFence) {
  if (releaseFence >= 0) {  // (the app's work on it is on our GPU, done or ordered before what comes next)
    close(releaseFence);
  }
  AImage_delete(i);
}
NDK_EXPORT void AImage_delete(AImage* i) {
  if (!i) return;
  i->reader->Release(i->frame);
  delete i;
}
#define IMAGE_GETTER(name, type, value)                         \
  NDK_EXPORT media_status_t name(const AImage* i, type* out) {  \
    if (!i || !out) return AMEDIA_ERROR_INVALID_PARAMETER;      \
    *out = value;                                               \
    return AMEDIA_OK;                                           \
  }
IMAGE_GETTER(AImage_getWidth, int32_t, i->frame->width)
IMAGE_GETTER(AImage_getHeight, int32_t, i->frame->height)
IMAGE_GETTER(AImage_getFormat, int32_t, i->format)
IMAGE_GETTER(AImage_getTimestamp, int64_t, i->frame->timestamp)
IMAGE_GETTER(AImage_getDataSpace, int32_t, i->dataspace)
IMAGE_GETTER(AImage_getCropRect, AImageCropRect, (AImageCropRect{0, 0, i->frame->width, i->frame->height}))

NDK_EXPORT media_status_t AImage_getNumberOfPlanes(const AImage* i, int32_t* out) {
  if (!i || !out) return AMEDIA_ERROR_INVALID_PARAMETER;
  Plane p[3];
  *out = andropkg_image::Planes(i->frame, p);
  return AMEDIA_OK;
}

namespace {
media_status_t PlaneOf(const AImage* i, int index, Plane* out) {
  if (!i) return AMEDIA_ERROR_INVALID_PARAMETER;
  Plane p[3];
  int n = andropkg_image::Planes(i->frame, p);
  if (n == 0) return AMEDIA_ERROR_UNSUPPORTED;  // PRIVATE
  if (index < 0 || index >= n) return AMEDIA_ERROR_INVALID_PARAMETER;
  *out = p[index];
  return AMEDIA_OK;
}
}  // namespace

NDK_EXPORT media_status_t AImage_getPlanePixelStride(const AImage* i, int index, int32_t* out) {
  Plane p;
  if (!out) return AMEDIA_ERROR_INVALID_PARAMETER;
  media_status_t status = PlaneOf(i, index, &p);
  if (status != AMEDIA_OK) return status;
  if (p.pixel == 0) return AMEDIA_ERROR_UNSUPPORTED;  // a JPEG has none
  *out = p.pixel;
  return AMEDIA_OK;
}
NDK_EXPORT media_status_t AImage_getPlaneRowStride(const AImage* i, int index, int32_t* out) {
  Plane p;
  if (!out) return AMEDIA_ERROR_INVALID_PARAMETER;
  media_status_t status = PlaneOf(i, index, &p);
  if (status != AMEDIA_OK) return status;
  if (p.row == 0) return AMEDIA_ERROR_UNSUPPORTED;
  *out = p.row;
  return AMEDIA_OK;
}
NDK_EXPORT media_status_t AImage_getPlaneData(const AImage* i, int index, uint8_t** data, int* length) {
  Plane p;
  if (!data || !length) return AMEDIA_ERROR_INVALID_PARAMETER;
  media_status_t status = PlaneOf(i, index, &p);
  if (status != AMEDIA_OK) return status;
  *data = p.data;
  *length = static_cast<int>(p.length);
  return AMEDIA_OK;
}
NDK_EXPORT media_status_t AImage_getHardwareBuffer(const AImage* i, AHardwareBuffer** out) {
  if (!i || !out) return AMEDIA_ERROR_INVALID_PARAMETER;
  *out = i->frame->Buffer();  // (the image's own: an app that keeps it longer acquires it)
  return *out ? AMEDIA_OK : AMEDIA_ERROR_UNKNOWN;
}
