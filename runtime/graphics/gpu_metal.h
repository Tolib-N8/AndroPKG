// andropkg: GPU rendering through Skia's Ganesh on Metal (iOS and macOS).
//
// Windows draw through Surface.lockCanvas as before, but (unless ANDROPKG_NO_GPU) the Java Canvas is
// bound to a GPU SkSurface per window, so every Canvas call (text, bitmaps, paths, RenderNode
// layers, blurs) rasterizes on the GPU. Windows are then composed on the GPU into the host's
// CAMetalLayer, or into memory when there is none (tests, the Mac runner) or a frame must be
// kept (screenshots).
//
// One GrDirectContext serves the process; it is not thread-safe, so every use holds Mutex().
#pragma once

#include <pthread.h>
#include <stdint.h>

#include <functional>
#include <mutex>

#include "include/core/SkRefCnt.h"

class GrDirectContext;
class SkCanvas;
class SkImage;
class SkSurface;

namespace andropkg_gpu {

/// A Metal device exists and ANDROPKG_NO_GPU is not set.
bool Enabled();

/// Held for every use of the context and of GPU surfaces (recursive: lockCanvas holds it until
/// unlockCanvasAndPost, which composes).
/// Recursive, and first come, first served: a thread that draws one frame of an animation after the
/// other would take it again before another that waits for it is awake.
class Lock {
 public:
  Lock() {
    pthread_mutexattr_t how;
    pthread_mutexattr_init(&how);
    pthread_mutexattr_settype(&how, PTHREAD_MUTEX_RECURSIVE);
    pthread_mutexattr_setpolicy_np(&how, PTHREAD_MUTEX_POLICY_FAIRSHARE_NP);
    pthread_mutex_init(&mutex_, &how);
    pthread_mutexattr_destroy(&how);
  }
  Lock(const Lock&) = delete;
  Lock& operator=(const Lock&) = delete;
  void lock() { pthread_mutex_lock(&mutex_); }
  bool try_lock() { return pthread_mutex_trylock(&mutex_) == 0; }
  void unlock() { pthread_mutex_unlock(&mutex_); }

 private:
  pthread_mutex_t mutex_;
};
Lock& Mutex();

GrDirectContext* Context();

/// An RGBA8888 premultiplied render target, top-left origin.
sk_sp<SkSurface> MakeSurface(int width, int height);

/// Starts composing a display frame of width x height: the canvas draws into the host's
/// CAMetalLayer drawable, or an offscreen target (no layer, or `readback`: EndFrame will be
/// given a buffer).
SkCanvas* BeginFrame(int width, int height, bool readback);

/// Submits the frame and presents it. With `readback` (width * height RGBA8888 pixels) the
/// frame is also copied there.
void EndFrame(uint32_t* readback);

/// Whether frames reach the screen without a readback (the host gave us a layer).
bool PresentsToLayer();

/// A GPU image of a decoded video frame (a 32BGRA, Metal-compatible CVPixelBufferRef), without
/// copying it; nullptr if it can't be wrapped.
sk_sp<SkImage> ImageFromPixelBuffer(void* pixel_buffer, bool alpha = false);
/// Likewise of an IOSurfaceRef (an AHardwareBuffer's), in RGBA8888, BGRA8888, RGB10A2 or RGBA16F.
sk_sp<SkImage> ImageFromSurface(void* io_surface, bool alpha);

/// Calls `fn`, on any thread, when the GPU has finished all that was given to it before.
void WhenDone(std::function<void()> fn);

// A raster copy of a GPU image (for a canvas in memory), under the GPU lock and an autorelease
// pool: the readback's Metal objects are autoreleased, and ART threads have no pool of their own.
sk_sp<SkImage> RasterImageOf(const sk_sp<SkImage>& image);

/// Gives memory back, as HWUI does at a level of ComponentCallbacks2.TRIM_MEMORY_*; all of what can be
/// made anew while the app is in the background.
void Trim(int level);

/// iOS lets no app use the GPU in the background, and pictures given to it there come out damaged. Gone:
/// what it was given is finished, and what it holds is let go of. Back: likewise with what came since.
void SetVisible(bool visible);

/// The Metal device's allocated memory (diagnostics).
int64_t AllocatedKB();

/// A window's GPU target, double-buffered: the app draws into the back texture while the front
/// one is composed. Textures we own, wrapped as a surface and as an image each (no snapshots,
/// so no copy-on-write per frame). Use under Mutex().
struct Buffers {
  Buffers();
  ~Buffers();
  /// The back buffer's surface, (re)created at width x height. A resize drops `front`.
  SkSurface* Back(int width, int height);
  /// The back buffer's image becomes the front; the buffers swap.
  sk_sp<SkImage> Swap();
  /// Every Swap() of the process has a number, 1 and up: the last one here, and the one with
  /// which the back buffer got what it has now (0: it has nothing).
  uint64_t Last() const;
  uint64_t BackDrawn() const;
  struct Impl;
  Impl* impl;
};

}  // namespace andropkg_gpu

/// Host: the CAMetalLayer (CAMetalLayer*) frames are presented to.
extern "C" void andropkg_set_metal_layer(void* layer);
