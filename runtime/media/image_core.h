// andropkg: images that an app reads or writes itself: what android.media.ImageReader and
// ImageWriter (image_reader.mm, image_writer.mm) and the NDK's AImageReader (ndk_image.mm) have in
// common.
#pragma once

#include "../android_runtime/bionic_availability.h"

#import <CoreVideo/CoreVideo.h>
#include <android/hardware_buffer.h>
#include <android/hardware_buffer_jni.h>
#include <dlfcn.h>
#include <stdint.h>

#include <deque>
#include <functional>
#include <memory>
#include <mutex>
#include <vector>

#include "../graphics/surface_consumer.h"
#include "frame_convert.h"

namespace andropkg_image {

constexpr int kRgba = 1, kRgbx = 2, kBlob = 0x21, kPrivate = 0x22, kYuv = 0x23;  // HAL formats

// The surface and buffer functions live in libandroid_runtime (this is libmedia_jni).
template <typename F>
F Host(const char* name) {
  return reinterpret_cast<F>(dlsym(RTLD_DEFAULT, name));
}
#define ANDROPKG_HOST(fn) andropkg_image::Host<decltype(&fn)>(#fn)

// A picture. Its pixels are in `data`, laid out as most Android cameras do for YUV (rows without
// padding, then interleaved V and U: NV21; apps' converters often assume just that), or, for an
// opaque one (PRIVATE), in `buffer`.
struct Frame {
  std::vector<uint8_t> data;
  int width = 0, height = 0, format = 0;
  int64_t timestamp = 0;
  bool detached = false;      // from its reader
  AHardwareBuffer* buffer = nullptr;  // (a reference) also a CPU format's, once someone asked
  uint64_t usage = 0;                 // what its reader or writer was made for

  ~Frame() { DropBuffer(); }
  void DropBuffer();
  // The picture as a HardwareBuffer (the frame's reference). Null: none can be made.
  AHardwareBuffer* Buffer();
};

struct Plane {
  uint8_t* data;
  size_t length;
  int row, pixel;  // strides; 0 for a JPEG
};
// The CPU's view; 0: opaque.
int Planes(Frame* f, Plane out[3]);

// Puts a picture on a surface: a window's, a SurfaceTexture's, an ImageReader's, an encoder's.
class Poster {
 public:
  ~Poster();
  void Post(int64_t surface, Frame* f, int64_t timestamp);

 private:
  FrameConverter converter_;
  CVPixelBufferPoolRef pool_ = nullptr;
  int width_ = 0, height_ = 0;
};

// Frames of a camera, a video decoder or a canvas, posted to `surface`, converted to the reader's
// format and queued until the app acquires them. Never freed, as its surface (a producer may be
// about to post a frame); Close() empties it.
class Reader {
 public:
  static Reader* Create(int width, int height, int format, int dataspace, uint64_t usage, int max,
                        std::function<void(Reader*)> onFrame);
  void Close();

  enum Status { kOk, kNone, kTooMany };
  Status Acquire(Frame** out);
  void Release(Frame* f);
  void Detach(Frame* f);  // it is the caller's now
  void DiscardFree();

  int64_t surface = 0;
  int width = 0, height = 0, format = 0, max = 1;
  uint64_t usage = 0;
  std::mutex lock;  // for `onFrame`'s owner as well; no calls out while it is held

 private:
  static void OnFrame(void* ctx, const andropkg_surface_frame* frame);
  bool Accept(const andropkg_surface_frame& in);
  bool FillRgba(Frame* f, const andropkg_surface_frame& in);
  bool FillPrivate(Frame* f, const andropkg_surface_frame& in);
  Frame* Take();
  void Recycle(Frame* f);

  bool closed_ = false;
  std::deque<Frame*> queue_;  // posted, not acquired yet
  std::vector<Frame*> pool_;  // released, to be reused
  int acquired_ = 0;
  std::mutex producing_;  // one frame at a time; taken before `lock`
  std::unique_ptr<FrameConverter> converter_ = std::make_unique<FrameConverter>();
  std::function<void(Reader*)> onFrame_;
};

}  // namespace andropkg_image
