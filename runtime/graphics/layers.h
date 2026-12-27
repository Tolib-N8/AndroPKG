// andropkg: layers (android.view.SurfaceControl, the NDK's ASurfaceControl) and the transactions that
// change them. window_jni.cc keeps the layers and composes them; surface_control.cc is what Java and
// native code call.
#pragma once

#include <android/hardware_buffer.h>
#include <stdint.h>

#include <atomic>
#include <functional>
#include <string>
#include <utility>
#include <vector>

#include "include/core/SkColor.h"
#include "include/core/SkRect.h"

namespace andropkg_graphics {

struct WindowSurface;

// Lives while someone holds it (a SurfaceControl, a transaction, its window) or it has a parent.
struct Layer {
  std::string name;
  std::atomic<int> refs{1};
  uint64_t id = 0;  // in the order they were made

  // The rest is the window manager's: transactions change it under its lock.
  int width = 0, height = 0;
  WindowSurface* surface = nullptr;
  WindowSurface* Surface();
  // A layer is drawn in its parent's coordinates; where among the others says its z: under the
  // parent (or the layer that it is set relative to) if it is negative.
  Layer *parent = nullptr, *relativeTo = nullptr;
  int z = 0;
  float x = 0, y = 0, matrix[4] = {1, 0, 0, 1};  // (x', y') = (m0 x + m1 y, m2 x + m3 y), then moved
  float alpha = 1, cornerRadius = 0;
  float frameRate = 0;  // that it asks the display for (setFrameRate; 0: whatever it has)
  bool hidden = false, opaque = false, cropped = false;
  SkIRect crop = SkIRect::MakeEmpty();  // in its own coordinates
  bool placed = false;                  // the picture (of any size) is drawn over `destination`
  SkIRect destination = SkIRect::MakeEmpty();
  SkColor4f color = {0, 0, 0, 0};  // behind the picture

  // A picture given with a transaction (setBuffer) instead of drawn into the surface.
  AHardwareBuffer* buffer = nullptr;
  SkIRect source = SkIRect::MakeEmpty();  // the part of it that is shown (empty: all)
  int transform = 0;                      // ANATIVEWINDOW_TRANSFORM_*
  bool bufferChanged = false;
  std::function<void()> onRelease;  // to call once nothing reads `buffer` any more
  std::vector<std::function<void()>> released;  // those of the buffers before
};

// A reference to a layer.
class LayerRef {
 public:
  LayerRef() = default;
  explicit LayerRef(Layer* l);  // one more
  LayerRef(const LayerRef& o) : LayerRef(o.l_) {}
  LayerRef(LayerRef&& o) noexcept : l_(std::exchange(o.l_, nullptr)) {}
  LayerRef& operator=(LayerRef o) {
    std::swap(l_, o.l_);
    return *this;
  }
  ~LayerRef();
  Layer* get() const { return l_; }

 private:
  Layer* l_ = nullptr;
};

// With one reference, the caller's. `window`: the ANativeWindow whose layer is the parent.
Layer* NewLayer(const char* name, Layer* parent, int width, int height);
Layer* NewLayerOn(void* window, const char* name);  // null: no layer shows the window
// The size of what is drawn into its surface next.
void Resize(Layer* l, int width, int height);
void Acquire(Layer* l);
void Release(Layer* l);

struct TransactionStats {
  int64_t latchTime;
  std::vector<Layer*> layers;  // that it changed
};

// Changes that show together, when they are applied. Used by one thread at a time.
struct Transaction {
  struct Change {
    LayerRef layer;
    std::function<bool(Layer*)> make;  // whether the picture is another one now
  };
  using Listener = std::function<void(const TransactionStats&)>;

  std::vector<Change> changes;
  std::vector<int> fences;                    // (owned) to wait for before that
  std::vector<Listener> committed, completed;  // called when it is applied; when that is on the screen
  int64_t presentTime = 0;                    // not before

  void Set(Layer* l, std::function<bool(Layer*)> make) {
    if (l) changes.push_back({LayerRef(l), std::move(make)});
  }
  // `field` of the layer.
  template <typename T>
  void Set(Layer* l, T Layer::*field, T value) {
    Set(l, [field, value](Layer* l) { return std::exchange(l->*field, value) != value; });
  }
  // Takes over what `other` would do; that is empty then.
  void Merge(Transaction* other);
  void Clear();
  ~Transaction() { Clear(); }
};

// ANATIVEWINDOW_FRAME_RATE_COMPATIBILITY_*: a film's rate (FIXED_SOURCE) is not the display's to
// have, its pictures come when they are due.
inline float FrameRateVote(float hz, int compatibility) { return compatibility == 1 || !(hz >= 1) ? 0 : hz; }

// Applies it, and it is empty. `compose`: shows it now, else with the frame that is to come next.
void Apply(Transaction* t, bool compose = true);

int RegisterSurfaceControl(void* jniEnv);  // surface_control.cc
// The natives of the services' window manager, whose class is there by the first layer.
void RegisterWindowManager(void* jniEnv);

}  // namespace andropkg_graphics
