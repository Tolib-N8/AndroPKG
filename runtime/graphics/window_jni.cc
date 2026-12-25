// andropkg (M2d): the window system under ViewRootImpl, without SurfaceFlinger or libgui.
//
//  * DisplayEventReceiver (Choreographer's vsync): a 60 Hz tick on the receiver's Looper.
//  * SurfaceControl / BLASTBufferQueue / Surface: a window is one CPU pixel buffer.
//    Surface.lockCanvas() points the Java Canvas at it (software rendering, as on a device
//    with hardware acceleration off); unlockCanvasAndPost() hands the frame to the host
//    (iOS: a CALayer; macOS dev loop: an optional PNG, ANDROPKG_FRAME_PNG).
//  * SurfaceControl's layers (layers.h; surface_control.cc has its natives) are composed here
//    with the windows, as SurfaceFlinger does.
#define LOG_TAG "andropkg"
#include <android/graphics/canvas.h>
#include <android_runtime/AndroidRuntime.h>
#include <android/native_window.h>
#include <jni.h>
#include <log/log.h>
#include <nativehelper/JNIHelp.h>
#include <poll.h>
#include <time.h>
#include <utils/Looper.h>

#include <dispatch/dispatch.h>
#include <dlfcn.h>

#include <algorithm>
#include <atomic>
#include <condition_variable>
#include <deque>
#include <functional>
#include <map>
#include <set>
#include <thread>
#include <mutex>
#include <string>
#include <utility>
#include <vector>

#include "android_os_MessageQueue.h"
#include "andropkg_canvas_context.h"
#include "FrameInfo.h"
#include "PropertyValuesAnimatorSet.h"
#include "RootRenderNode.h"
#include "gpu_metal.h"
#include "ime.h"
#include "layers.h"
#include "GraphicsJNI.h"
#include "hardware_buffer.h"
#include <android/hardware_buffer_jni.h>
#include "surface_consumer.h"
#include "vsync.h"
#include "web_layers.h"
#include "../media/attached_env.h"
#include <CoreVideo/CoreVideo.h>
#include "include/core/SkSurface.h"
#include "include/core/SkBitmap.h"
#include "include/core/SkCanvas.h"
#include "include/core/SkColor.h"
#include "include/core/SkDrawable.h"
#include "include/core/SkImage.h"
#include "include/core/SkImageInfo.h"
#include "include/core/SkPixmap.h"
#include "include/core/SkRRect.h"
#include "include/core/SkStream.h"
#include "include/encode/SkPngEncoder.h"

// One function for every native of an "inert" class: returns 0 / 0.0 / null whatever the
// signature (x0 and d0 cleared; arguments are caller-saved and ignored).
extern "C" void andropkg_jni_zero();
extern "C" void andropkg_write_method_profile();
__asm__(
    ".text\n"
    ".p2align 2\n"
    ".globl _andropkg_jni_zero\n"
    "_andropkg_jni_zero:\n"
    "  mov x0, #0\n"
    "  fmov d0, xzr\n"
    "  ret\n");

// render_node_software.cc: binds the Java Canvas `canvas` to `sk` (nullptr: back to a bitmap).
namespace android {
void andropkg_bind_skcanvas(JNIEnv* env, jobject canvas, SkCanvas* sk);
}

void andropkg_notifications_refresh();  // notifications.mm
extern "C" void andropkg_audio_returned(void);  // audio_session.mm

// ---- host frame sink ------------------------------------------------------------------

using FrameSink = void (*)(const void* rgba, int width, int height, int stride_bytes, void* ctx);
static std::atomic<FrameSink> gSink{nullptr};
static void* gSinkCtx = nullptr;

/// Called by the host app: the display's frames (RGBA8888, premultiplied) go to `sink`. Those that a layer
/// shows only if they are kept; of the first one it is told in any case (`rgba` null).
extern "C" __attribute__((visibility("default"))) void andropkg_set_frame_sink(FrameSink sink, void* ctx) {
  gSinkCtx = ctx;
  gSink = sink;
}

namespace {
void InjectTouch(int action, float x, float y);
void InjectPointer(int action, int id, float x, float y, int64_t timeNs = 0);
void InjectText(const char* utf8);
void InjectDeleteBackward();
void InjectEnter();
void InjectKey(int action, int keycode, int device = -1, int source = 0x101 /* SOURCE_KEYBOARD */, int meta = 0,
               int scancode = 0);
void InjectMouse(int action, float x, float y, int buttons, int meta, float dx, float dy);
void InjectStylus(int action, float x, float y, float pressure, float tilt, float orientation);
void InjectJoystick(int device, const int* axes, const float* values, int count);
void InputDeviceChanged(const char* description);
void SetHostVisible(bool visible);
void LowMemory();
void SetDeviceRotation(int rotation);
void HostTurned();
void LinkOpened();
void PhoneChanged(const char* settings);
}  // namespace

// The display's rotation (Surface.ROTATION_*): the runtime decides, the host turns its screen.
static std::atomic<void (*)(int rotation, int width, int height)> gTurnListener{nullptr};

/// `listener(rotation, width, height)` when the display is to be shown another way up (its size
/// in pixels, turned): called on any thread. The next frame, drawn for that size, waits until
/// the host's screen has turned: andropkg_display_turned().
extern "C" __attribute__((visibility("default"))) void andropkg_set_turn_listener(void (*listener)(int, int, int)) {
  gTurnListener = listener;
}
extern "C" __attribute__((visibility("default"))) void andropkg_display_turned() { HostTurned(); }

/// The device is held another way: 0 upright, 1 its top to the left, 2 upside down, 3 to the right.
extern "C" __attribute__((visibility("default"))) void andropkg_device_turned(int rotation) {
  SetDeviceRotation(rotation);
}

/// The host app moved to the background (0) or foreground (1).
extern "C" __attribute__((visibility("default"))) void andropkg_app_visibility(int visible) {
  if (visible) andropkg_notifications_refresh();
  if (visible) andropkg_audio_returned();
  SetHostVisible(visible != 0);
}

/// iOS is short of memory, or this app near its limit (UIApplicationDidReceiveMemoryWarning).
extern "C" __attribute__((visibility("default"))) void andropkg_low_memory() { LowMemory(); }

/// Another iOS app opened a link of this one's: the URL is in the environment, ANDROPKG_LINK,
/// where an app that is only now starting finds it, too (dev.andropkg.system.HostApp).
extern "C" __attribute__((visibility("default"))) void andropkg_link_opened() { LinkOpened(); }

/// The user has changed one of these on the phone: "locales=ru-RU,en-US zone=Asia/Tashkent
/// hour24=1 night=0 font=1.15 bold=0" (dev.andropkg.system.HostSettings; at the start they are
/// given as -Dandropkg.phone).
extern "C" __attribute__((visibility("default"))) void andropkg_phone_changed(const char* settings) {
  PhoneChanged(settings);
}

/// A key event for the focused window: action 0 down / 1 up, Android keycode (4 = BACK).
extern "C" __attribute__((visibility("default"))) void andropkg_inject_key(int action, int keycode) {
  InjectKey(action, keycode);
}

/// A key of an input device (InputDevice id, SOURCE_*; KeyEvent.META_*). Held down, it repeats.
extern "C" __attribute__((visibility("default"))) void andropkg_inject_device_key(int action, int keycode, int device,
                                                                                 int source, int meta, int scancode) {
  InjectKey(action, keycode, device, source, meta, scancode);
}

/// A mouse or trackpad. action: 0 pressed, 2 dragged, 1 released, 7 moved, 8 wheel (dx, dy: notches), 10 gone.
extern "C" __attribute__((visibility("default"))) void andropkg_inject_mouse(int action, float x, float y, int buttons,
                                                                            int meta, float dx, float dy) {
  InjectMouse(action, x, y, buttons, meta, dx, dy);
}

/// A stylus: actions as andropkg_inject_touch's.
extern "C" __attribute__((visibility("default"))) void andropkg_inject_stylus(int action, float x, float y, float pressure,
                                                                             float tilt, float orientation) {
  InjectStylus(action, x, y, pressure, tilt, orientation);
}

/// A game controller's axes (MotionEvent.AXIS_*), all of them.
extern "C" __attribute__((visibility("default"))) void andropkg_inject_joystick(int device, const int* axes,
                                                                               const float* values, int count) {
  InjectJoystick(device, axes, values, count);
}

/// An input device is there ("id=10 kind=gamepad vendor=1118 product=736 name=...") or gone ("id=10").
extern "C" __attribute__((visibility("default"))) void andropkg_input_device(const char* description) {
  InputDeviceChanged(description);
}

/// Host keyboard -> the focused text editor of the focused window.
extern "C" __attribute__((visibility("default"))) void andropkg_ime_insert_text(const char* utf8) {
  InjectText(utf8);
}
extern "C" __attribute__((visibility("default"))) void andropkg_ime_delete_backward() { InjectDeleteBackward(); }
extern "C" __attribute__((visibility("default"))) void andropkg_ime_enter() { InjectEnter(); }

/// Called by the host: a touch at window pixel (x, y). action is MotionEvent's
/// (0 down, 1 up, 2 move, 3 cancel). Delivered on the focused window's Looper.
extern "C" __attribute__((visibility("default"))) void andropkg_inject_touch(int action, float x, float y) {
  InjectTouch(action, x, y);
}

/// Multi-touch: finger `id` (any small number, stable while it touches) went down (0), up (1),
/// moved (2) or was cancelled (3) at window pixel (x, y). The runtime turns these into
/// MotionEvents with every finger (ACTION_POINTER_DOWN/UP for the second and later ones).
extern "C" __attribute__((visibility("default"))) void andropkg_inject_pointer(int action, int id, float x, float y) {
  InjectPointer(action, id, x, y);
}
/// ... at a time of the screen's own clock (ns of mach_absolute_time), in order.
extern "C" __attribute__((visibility("default"))) void andropkg_inject_pointer_at(int action, int id, float x, float y,
                                                                                  int64_t time_ns) {
  InjectPointer(action, id, x, y, time_ns);
}

namespace {

bool WritePngTo(const char* path, const void* rgba, int w, int h, int stride) {
  SkPixmap pm(SkImageInfo::Make(w, h, kRGBA_8888_SkColorType, kPremul_SkAlphaType), rgba,
              static_cast<size_t>(stride));
  // Whole or not at all: the process may end meanwhile.
  const std::string part = std::string(path) + ".part";
  {
    SkPngEncoder::Options fast;  // (every frame of a test is written)
    fast.fFilterFlags = SkPngEncoder::FilterFlag::kNone;
    fast.fZLibLevel = 1;
    SkFILEWStream out(part.c_str());
    if (!out.isValid() || !SkPngEncoder::Encode(&out, pm, fast)) return false;
  }
  return rename(part.c_str(), path) == 0;
}

// The last frame shown (tests: "shot" in ANDROPKG_TEST_SCRIPT).
std::mutex gLastFrameLock;
std::vector<uint32_t> gLastFrame;
int gLastW = 0, gLastH = 0;
bool TestsEnabled() {
  static const bool on = getenv("ANDROPKG_TEST_SCRIPT") != nullptr;
  return on;
}
// Whether the script looks at what is shown.
bool TestsLook() {
  const char* script = getenv("ANDROPKG_TEST_SCRIPT");
  return script != nullptr && (strstr(script, "pixel ") != nullptr || strstr(script, "shot ") != nullptr);
}

void MaybeStartTests();

// A finished display image (RGBA8888, premultiplied) to the host.
void Present(const void* rgba, int w, int h, int stride) {
  if (TestsEnabled()) {
    std::lock_guard<std::mutex> g(gLastFrameLock);
    gLastFrame.resize(static_cast<size_t>(w) * h);
    for (int y = 0; y < h; y++) {
      memcpy(&gLastFrame[static_cast<size_t>(y) * w], static_cast<const uint8_t*>(rgba) + static_cast<size_t>(y) * stride,
             static_cast<size_t>(w) * 4);
    }
    gLastW = w;
    gLastH = h;
  }
  if (FrameSink sink = gSink.load()) {
    sink(rgba, w, h, stride, gSinkCtx);
  } else if (const char* path = getenv("ANDROPKG_FRAME_PNG")) {
    if (WritePngTo(path, rgba, w, h, stride)) ALOGI("andropkg: frame %dx%d -> %s", w, h, path);
  }
  MaybeStartTests();
}

// ---- windows ---------------------------------------------------------------------------

}  // namespace

namespace andropkg_graphics {

struct WindowSurface {
  std::mutex lock;
  int width = 0, height = 0;   // the size the next frame is drawn at
  std::vector<uint32_t> pixels;
  int drawnW = 0, drawnH = 0;  // the size of `pixels`' last frame
  uint64_t frames = 0;
  // GPU rendering: Surface.lockCanvas draws into `gpu`; `gpuFrame` is its last frame.
  // A surface drawn on the CPU (the NDK's ANativeWindow) has none and keeps `pixels`.
  std::unique_ptr<andropkg_gpu::Buffers> gpu;
  sk_sp<SkImage> gpuFrame;
  // A video or camera frame: `videoBuffer` (retained) while it is the last one, `videoImage` its
  // `gpuFrame`. A canvas in memory copies from it directly instead of reading the GPU back.
  sk_sp<SkImage> videoImage;
  CVPixelBufferRef videoBuffer = nullptr;
  bool videoAlpha = false;  // its alpha counts (drawn with OpenGL)
  std::atomic<float> frameRate{0};  // Surface.setFrameRate (Layer::frameRate)
  void SetVideoBuffer(CVPixelBufferRef pb, bool alpha = false) {
    videoAlpha = alpha;
    if (pb) CVPixelBufferRetain(pb);
    if (videoBuffer) CVPixelBufferRelease(videoBuffer);
    videoBuffer = pb;
  }
  ~WindowSurface() { SetVideoBuffer(nullptr); }
  // How the last frame is placed (camera frames; others as they are): the part of the image
  // shown, turned `rotation` degrees clockwise, then mirrored.
  struct Placement {
    SkRect src = SkRect::MakeEmpty();  // empty: all of it
    int rotation = 0;
    bool mirror = false;
    bool device = false;  // upright as the device is held: in a layer, the display's rotation is taken out
  } placement;
  void Drawn() {  // a frame drawn by the app, all of it shown (locked)
    placement = {};
    videoImage.reset();
    SetVideoBuffer(nullptr);
    timestampNs = -1;
    frames++;
  }
  int64_t timestampNs = -1;  // the last frame's (its producer's clock; -1: when it was posted)
  int64_t nextTimestampNs = -1;  // the one eglPresentationTimeANDROID set for the next
  // A SurfaceTexture's buffer: frames posted here notify it instead of a window.
  struct Texture* texture = nullptr;
  // ...and OpenGL reads them (updateTexImage): Skia needs no image of them.
  std::atomic<bool> toGl{false};
  // A window's or an opaque TextureView's: what is drawn with alpha hides what is under it all the same.
  std::atomic<bool> opaque{true};
  bool gpuLocked = false;  // lockCanvas gave out `gpu`'s back buffer
  // An ImageReader's surface (surface_consumer.h): frames go to `consumer`; no window shows them.
  bool isConsumer = false;
  int format = 1 /* RGBA_8888 */, dataspace = 0;
  uint64_t usage = 0;
  std::mutex consumerLock;
  andropkg_surface_consumer_fn consumer = nullptr;
  void* consumerCtx = nullptr;
  void Consume(andropkg_surface_frame f) {
    andropkg_surface_consumer_fn fn;
    void* ctx;
    {
      std::lock_guard<std::mutex> g(consumerLock);
      fn = consumer;
      ctx = consumerCtx;
    }
    if (f.timestamp_ns < 0) f.timestamp_ns = systemTime(SYSTEM_TIME_MONOTONIC);
    if (fn) fn(ctx, &f);
  }
};

// android.graphics.SurfaceTexture: a consumer with its own buffer (WindowSurface, the producer
// side a Surface(SurfaceTexture) draws into: lockCanvas, MediaCodec, the camera, the NDK). Each
// new frame is reported through onFrameAvailable. TextureView draws the latest one (tv_draw);
// updateTexImage makes it the image of a GL texture (runtime/opengl/external.mm). There is no
// queue: a frame not taken before the next one is lost.
struct Texture {
  WindowSurface* surface = nullptr;
  jobject weakSelf = nullptr;  // (global) WeakReference<SurfaceTexture>, for postEventFromNative
  std::atomic<int> refs{1};    // Java's, and each ASurfaceTexture's
  std::mutex lock;             // the rest; before WindowSurface::lock
  bool released = false;
  bool attached = false;  // to a GL context: to `context` once that is known
  uint32_t name = 0;      // its texture there
  void* context = nullptr;
  uint64_t frame = 0;     // the one the texture shows (WindowSurface::frames)
  int64_t timestampNs = 0;
  float matrix[16] = {1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1};
  // What the texture shows, and showed before (the GPU may still read it).
  CVPixelBufferRef buffer = nullptr, previous = nullptr;
  void SetBuffer(CVPixelBufferRef pb) {  // (takes the reference)
    if (previous) CVPixelBufferRelease(previous);
    previous = buffer;
    buffer = pb;
  }
};

}  // namespace andropkg_graphics

namespace {

using andropkg_graphics::Layer;
using andropkg_graphics::Texture;
using andropkg_graphics::Transaction;
using andropkg_graphics::WindowSurface;

// GPU images taken out of surfaces: let go of under the GPU's lock, as Skia's cache is not
// thread-safe. That lock goes before a surface's (and a Texture's): declare this before taking them.
struct Dropped {
  std::vector<sk_sp<SkImage>> images;
  void Take(sk_sp<SkImage>* image) {
    if (*image) images.push_back(std::move(*image));
    image->reset();
  }
  void Take(WindowSurface* s) {
    Take(&s->gpuFrame);
    Take(&s->videoImage);
  }
  ~Dropped() {
    if (images.empty()) return;
    std::lock_guard<andropkg_gpu::Lock> g(andropkg_gpu::Mutex());
    images.clear();
  }
};

// Draws a surface's frame over `dst`, placed as its producer asked.
void DrawPlaced(SkCanvas* canvas, const sk_sp<SkImage>& image, const WindowSurface::Placement& p, const SkRect& dst,
                const SkPaint* paint) {
  SkRect src = p.src.isEmpty() ? SkRect::MakeIWH(image->width(), image->height()) : p.src;
  SkSamplingOptions sampling(SkFilterMode::kLinear);
  if (p.rotation == 0 && !p.mirror) {
    canvas->drawImageRect(image, src, dst, sampling, paint, SkCanvas::kFast_SrcRectConstraint);
    return;
  }
  canvas->save();
  canvas->translate(dst.centerX(), dst.centerY());
  if (p.mirror) canvas->scale(-1, 1);
  canvas->rotate(static_cast<float>(p.rotation));
  float w = dst.width(), h = dst.height();
  if (p.rotation % 180 != 0) std::swap(w, h);
  canvas->drawImageRect(image, src, SkRect::MakeXYWH(-w / 2, -h / 2, w, h), sampling, paint,
                        SkCanvas::kFast_SrcRectConstraint);
  canvas->restore();
}

std::mutex gTextureLock;  // Texture lifetime vs producers notifying it

std::mutex gWmLock;             // the window manager's state (windows, layers); before any WindowSurface::lock
std::set<Layer*> gLayers;        // all there are

struct Bbq {  // BLASTBufferQueue
  std::string name;
  WindowSurface* surface = new WindowSurface;
  bool given = false;  // the app has a Surface of it
};

template <typename T>
T* Ptr(jlong p) {
  return reinterpret_cast<T*>(p);
}

void PostFrame(WindowSurface* s);

void NoopFinalizer(void*) {}
jlong NoopFinalizerPtr(JNIEnv*, jclass) { return reinterpret_cast<jlong>(&NoopFinalizer); }

struct {
  jclass surfaceClass;
  jmethodID surfaceCtor;
  jfieldID rectLeft, rectTop, rectRight, rectBottom;
} gJni;

// The calling thread draws a frame (lockCanvas) and holds that surface's lock, and the GPU's; the
// window manager's is taken before those. Transactions applied meanwhile show with that frame.
thread_local bool tDrawing = false;
thread_local std::vector<std::unique_ptr<Transaction>> tDeferred;
void Drew() {
  tDrawing = false;
  for (auto& t : std::exchange(tDeferred, {})) andropkg_graphics::Apply(t.get(), /*compose=*/false);
}

// The render thread. The thread that has the views brings the tree up to date (CanvasContext::sync);
// a window's frame is then drawn, composed and shown here, while the views go on with the next.
std::atomic<bool> gHostVisible{true};

class RenderThread {
 public:
  static RenderThread& Get() {
    static auto* t = new RenderThread;
    return *t;
  }
  static bool Here() { return tHere; }
  void Post(std::function<void(JNIEnv*)> job) {
    std::lock_guard<std::mutex> g(lock_);
    if (!started_) Start();
    jobs_.push_back(std::move(job));
    posted_++;
    changed_.notify_all();
  }
  // At a time of the monotonic clock's (ns). What is posted goes first; Finish() does not wait for it.
  void PostAt(int64_t when, std::function<void(JNIEnv*)> job) {
    std::lock_guard<std::mutex> g(lock_);
    if (!started_) Start();
    timed_.emplace(when, std::move(job));
    changed_.notify_all();
  }
  // A frame that is posted has transactions to be shown with it; and then they were applied. Others
  // (of the same layers, maybe) are to come after them, but not to wait for good.
  void HasTransactions(int more) {
    std::lock_guard<std::mutex> g(lock_);
    withTransactions_ += more;
    changed_.notify_all();
  }
  void AfterTransactions() {
    if (Here() || !started_) return;
    std::unique_lock<std::mutex> g(lock_);
    changed_.wait_for(g, std::chrono::milliseconds(200), [this] { return withTransactions_ == 0; });
  }
  // Until all that has been posted so far is done, callbacks too.
  void Finish() {
    if (Here()) return;
    std::unique_lock<std::mutex> g(lock_);
    changed_.wait(g, [this, all = posted_] { return done_ >= all; });
  }

 private:
  void Start() {
    started_ = true;
    pthread_attr_t attr;
    pthread_attr_init(&attr);
    pthread_attr_setstacksize(&attr, 8 << 20);  // (as deep as the tree of views is)
    pthread_attr_set_qos_class_np(&attr, QOS_CLASS_USER_INTERACTIVE, 0);
    pthread_t thread;
    auto run = [](void* t) -> void* {
      static_cast<RenderThread*>(t)->Run();
      return nullptr;
    };
    int error = pthread_create(&thread, &attr, run, this);
    LOG_ALWAYS_FATAL_IF(error != 0, "no render thread (%d)", error);
    pthread_detach(thread);
    pthread_attr_destroy(&attr);
  }
  void Run() {
    pthread_setname_np("RenderThread");
    tHere = true;
    JNIEnv* env = nullptr;
    JavaVMAttachArgs args = {JNI_VERSION_1_6, "RenderThread", nullptr};
    android::AndroidRuntime::getJavaVM()->AttachCurrentThreadAsDaemon(&env, &args);
    for (;;) {
      std::function<void(JNIEnv*)> job;
      bool posted = true;
      for (std::unique_lock<std::mutex> g(lock_); !job;) {
        int64_t left = timed_.empty() ? 0 : timed_.begin()->first - systemTime(SYSTEM_TIME_MONOTONIC);
        if (!jobs_.empty()) {
          job = std::move(jobs_.front());
          jobs_.pop_front();
        } else if (timed_.empty()) {
          changed_.wait(g);
        } else if (left > 0) {
          changed_.wait_for(g, std::chrono::nanoseconds(left));
        } else {
          job = std::move(timed_.begin()->second);
          timed_.erase(timed_.begin());
          posted = false;
        }
      }
      env->PushLocalFrame(16);
      job(env);
      if (env->ExceptionCheck()) {  // of a callback: there is nobody to catch it
        ALOGE("andropkg: a frame's callback threw");
        env->ExceptionDescribe();
        env->ExceptionClear();
      }
      env->PopLocalFrame(nullptr);
      job = nullptr;
      if (!posted) continue;
      std::lock_guard<std::mutex> g(lock_);
      done_++;
      changed_.notify_all();
    }
  }

  static thread_local bool tHere;
  std::mutex lock_;
  std::condition_variable changed_;
  std::deque<std::function<void(JNIEnv*)>> jobs_;
  std::multimap<int64_t, std::function<void(JNIEnv*)>> timed_;
  uint64_t posted_ = 0, done_ = 0;
  int withTransactions_ = 0;
  std::atomic<bool> started_{false};
};
thread_local bool RenderThread::tHere = false;

// BLASTBufferQueue
jlong bbq_create(JNIEnv* env, jclass, jstring name, jboolean) {
  auto* q = new Bbq;
  if (name) {
    const char* s = env->GetStringUTFChars(name, nullptr);
    q->name = s;
    env->ReleaseStringUTFChars(name, s);
  }
  return reinterpret_cast<jlong>(q);
}
jobject bbq_getSurface(JNIEnv* env, jclass, jlong ptr, jboolean) {
  auto* q = Ptr<Bbq>(ptr);
  q->given = true;
  return env->NewObject(gJni.surfaceClass, gJni.surfaceCtor, reinterpret_cast<jlong>(q->surface));
}
void bbq_update(JNIEnv*, jclass, jlong ptr, jlong sc, jlong w, jlong h, jint /*format*/) {
  auto* q = Ptr<Bbq>(ptr);
  if (sc != 0) {
    auto* l = Ptr<Layer>(sc);
    std::lock_guard<std::mutex> g(gWmLock);
    if (l->surface && l->surface != q->surface && !q->given) {  // (one is enough)
      delete q->surface;
      q->surface = l->surface;
    }
  }
  WindowSurface* s = q->surface;
  if (sc != 0) {
    auto* l = Ptr<Layer>(sc);
    std::lock_guard<std::mutex> g(gWmLock);
    l->surface = s;  // the window's frames come from this queue
    s->opaque = l->opaque || l->parent == nullptr;
  }
  std::lock_guard<std::mutex> g(s->lock);
  s->width = static_cast<int>(w);
  s->height = static_cast<int>(h);
}
jboolean bbq_isSameSurfaceControl(JNIEnv*, jclass, jlong, jlong) { return JNI_TRUE; }
void bbq_mergeWithNext(JNIEnv*, jclass, jlong, jlong t, jlong) { andropkg_graphics::Apply(Ptr<Transaction>(t), false); }

// Surface
jboolean s_isValid(JNIEnv*, jclass, jlong ptr) { return ptr != 0; }
jint s_getWidth(JNIEnv*, jclass, jlong ptr) { return Ptr<WindowSurface>(ptr)->width; }
jint s_getHeight(JNIEnv*, jclass, jlong ptr) { return Ptr<WindowSurface>(ptr)->height; }
jint s_setFrameRate(JNIEnv*, jclass, jlong ptr, jfloat hz, jint compatibility, jint) {
  Ptr<WindowSurface>(ptr)->frameRate = andropkg_graphics::FrameRateVote(hz, compatibility);  // (with its next frame)
  return 0;
}
jlong s_getNextFrameNumber(JNIEnv*, jclass, jlong ptr) { return static_cast<jlong>(Ptr<WindowSurface>(ptr)->frames + 1); }
jlong s_fromSurfaceControl(JNIEnv*, jclass, jlong /*surface*/, jlong sc) {
  return reinterpret_cast<jlong>(Ptr<Layer>(sc)->Surface());
}
jlong s_createFromSurfaceControl(JNIEnv*, jclass, jlong sc) {
  return reinterpret_cast<jlong>(Ptr<Layer>(sc)->Surface());
}
jlong s_fromBlastBufferQueue(JNIEnv*, jclass, jlong /*surface*/, jlong bbq) {
  return reinterpret_cast<jlong>(Ptr<Bbq>(bbq)->surface);
}

jlong s_lockCanvas(JNIEnv* env, jclass, jlong ptr, jobject canvasObj, jobject dirtyRect) {
  WindowSurface* s = Ptr<WindowSurface>(ptr);
  if (s == nullptr || s->width <= 0 || s->height <= 0) {
    jniThrowException(env, "java/lang/IllegalArgumentException", "surface has no size");
    return 0;
  }
  tDrawing = true;
  // (An ImageReader and OpenGL want the pixels in memory.)
  if (andropkg_gpu::Enabled() && !s->isConsumer && !s->toGl) {
    // Held until unlockCanvasAndPost (same thread).
    andropkg_gpu::Mutex().lock();
    s->lock.lock();
    if (!s->gpu) s->gpu = std::make_unique<andropkg_gpu::Buffers>();
    SkSurface* back = s->gpu->Back(s->width, s->height);
    if (back && s->gpuFrame && (s->gpuFrame->width() != s->width || s->gpuFrame->height() != s->height)) {
      s->gpuFrame.reset();  // (its texture went with the resize)
    }
    if (back) {
      s->gpuLocked = true;
      s->drawnW = s->width;
      s->drawnH = s->height;
      SkCanvas* c = back->getCanvas();
      c->restoreToCount(1);
      c->resetMatrix();
      android::andropkg_bind_skcanvas(env, canvasObj, c);
      if (dirtyRect) {  // a fresh frame every time: the view hierarchy redraws it all
        env->SetIntField(dirtyRect, gJni.rectLeft, 0);
        env->SetIntField(dirtyRect, gJni.rectTop, 0);
        env->SetIntField(dirtyRect, gJni.rectRight, s->width);
        env->SetIntField(dirtyRect, gJni.rectBottom, s->height);
      }
      return ptr;
    }
    s->lock.unlock();
    andropkg_gpu::Mutex().unlock();
  }
  s->lock.lock();
  size_t n = static_cast<size_t>(s->width) * s->height;
  // The buffer keeps the last frame, so (as Surface does with its back buffer's copy-back) only
  // the dirty rectangle the view hierarchy asks for could be redrawn. Off by default: apps that
  // build RenderNodes (Compose) re-record them without invalidating the view that draws them,
  // which only works with a render thread; here those changes would never reach the screen.
  static const bool dirtyRects = getenv("ANDROPKG_DIRTY_RECTS") != nullptr;
  bool keep = dirtyRects && s->pixels.size() == n && s->drawnW == s->width && s->drawnH == s->height &&
              s->frames > 0;
  if (s->pixels.size() != n) s->pixels.assign(n, 0);
  s->drawnW = s->width;
  s->drawnH = s->height;
  ARect dirty{0, 0, s->width, s->height};
  if (keep && dirtyRect) {
    ARect d{env->GetIntField(dirtyRect, gJni.rectLeft), env->GetIntField(dirtyRect, gJni.rectTop),
            env->GetIntField(dirtyRect, gJni.rectRight), env->GetIntField(dirtyRect, gJni.rectBottom)};
    d.left = std::max(d.left, 0);
    d.top = std::max(d.top, 0);
    d.right = std::min(d.right, s->width);
    d.bottom = std::min(d.bottom, s->height);
    if (d.left < d.right && d.top < d.bottom) dirty = d;
  }
  ANativeWindow_Buffer buffer = {};
  buffer.width = s->width;
  buffer.height = s->height;
  buffer.stride = s->width;
  buffer.format = AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM;
  buffer.bits = s->pixels.data();
  android::graphics::Canvas canvas(env, canvasObj);
  canvas.setBuffer(&buffer, ADATASPACE_SRGB);
  canvas.clipRect(dirty);
  if (dirtyRect) {
    env->SetIntField(dirtyRect, gJni.rectLeft, dirty.left);
    env->SetIntField(dirtyRect, gJni.rectTop, dirty.top);
    env->SetIntField(dirtyRect, gJni.rectRight, dirty.right);
    env->SetIntField(dirtyRect, gJni.rectBottom, dirty.bottom);
  }
  return ptr;
}

void s_unlockCanvasAndPost(JNIEnv* env, jclass, jlong ptr, jobject canvasObj) {
  WindowSurface* s = Ptr<WindowSurface>(ptr);
  if (s->gpuLocked) {
    s->gpuLocked = false;
    android::andropkg_bind_skcanvas(env, canvasObj, nullptr);
    s->gpuFrame = s->gpu->Swap();
    s->Drawn();
    s->lock.unlock();
    // Before composing: PostFrame takes the window manager's lock, then the GPU's.
    andropkg_gpu::Mutex().unlock();
    Drew();
    PostFrame(s);
    return;
  }
  android::graphics::Canvas canvas(env, canvasObj);
  canvas.setBuffer(nullptr, ADATASPACE_UNKNOWN);
  {
    Dropped dropped;
    dropped.Take(s);
    s->Drawn();
    s->lock.unlock();
  }
  Drew();
  PostFrame(s);
}

// ---- video frames (media_codec.mm: MediaCodec.releaseOutputBuffer(render)) -----------------
// A decoded frame (32BGRA CVPixelBufferRef) becomes the surface's frame: a GPU image of it, or
// its pixels converted to RGBA. The surface's buffer takes the frame's size; its layer scales it.
extern "C" __attribute__((visibility("default"))) void andropkg_surface_post_pixel_buffer(int64_t surface,
                                                                                        void* pixel_buffer,
                                                                                        int64_t timestamp_ns) {
  auto* s = reinterpret_cast<WindowSurface*>(surface);
  auto pb = static_cast<CVPixelBufferRef>(pixel_buffer);
  if (s == nullptr || pb == nullptr) return;
  int w = (int)CVPixelBufferGetWidth(pb), h = (int)CVPixelBufferGetHeight(pb);
  if (s->isConsumer) {
    s->Consume({pb, nullptr, nullptr, 0, w, h, timestamp_ns});
    return;
  }
  bool toGl = s->toGl;
  Dropped dropped;
  sk_sp<SkImage> image = andropkg_gpu::Enabled() && !toGl ? andropkg_gpu::ImageFromPixelBuffer(pb) : nullptr;
  bool inPlace = image || toGl;
  {
    std::lock_guard<std::mutex> g(s->lock);
    dropped.Take(s);
    s->videoImage = image;
    s->gpuFrame = std::move(image);
    s->SetVideoBuffer(pb);
    if (inPlace) {
      // (nothing to copy)
    } else if (CVPixelBufferLockBaseAddress(pb, kCVPixelBufferLock_ReadOnly) == kCVReturnSuccess) {
      const auto* base = static_cast<const uint8_t*>(CVPixelBufferGetBaseAddress(pb));
      size_t stride = CVPixelBufferGetBytesPerRow(pb);
      s->pixels.resize(static_cast<size_t>(w) * h);
      for (int y = 0; y < h; y++) {
        const uint8_t* src = base + y * stride;
        uint32_t* dst = &s->pixels[static_cast<size_t>(y) * w];
        for (int x = 0; x < w; x++) {  // BGRA -> RGBA (opaque)
          dst[x] = 0xFF000000u | uint32_t(src[x * 4 + 2]) | uint32_t(src[x * 4 + 1]) << 8 | uint32_t(src[x * 4]) << 16;
        }
      }
      CVPixelBufferUnlockBaseAddress(pb, kCVPixelBufferLock_ReadOnly);
    }
    s->placement = {};
    s->timestampNs = timestamp_ns;
    s->drawnW = w;
    s->drawnH = h;
    s->frames++;
  }
  PostFrame(s);
}

extern "C" __attribute__((visibility("default"))) bool andropkg_window_keeps_alpha(void* window) {
  auto* s = static_cast<WindowSurface*>(window);
  if (s->isConsumer) return s->format == 1 /* RGBA_8888 */;
  return s->toGl || !s->opaque;
}

extern "C" __attribute__((visibility("default"))) void andropkg_window_post_gl_frame(void* window, void* pixel_buffer) {
  auto* s = static_cast<WindowSurface*>(window);
  auto pb = static_cast<CVPixelBufferRef>(pixel_buffer);
  if (s == nullptr || pb == nullptr) return;
  bool alpha = andropkg_window_keeps_alpha(window);
  int w = (int)CVPixelBufferGetWidth(pb), h = (int)CVPixelBufferGetHeight(pb);
  if (s->isConsumer) {
    int64_t at;
    {
      std::lock_guard<std::mutex> g(s->lock);
      at = std::exchange(s->nextTimestampNs, -1);
    }
    s->Consume({pb, nullptr, nullptr, 0, w, h, at, alpha});
    return;
  }
  Dropped dropped;
  sk_sp<SkImage> image = andropkg_gpu::Enabled() && !s->toGl ? andropkg_gpu::ImageFromPixelBuffer(pb, alpha) : nullptr;
  if (!image && !s->toGl) return;
  {
    std::lock_guard<std::mutex> g(s->lock);
    dropped.Take(s);
    s->videoImage = image;
    s->gpuFrame = std::move(image);
    s->SetVideoBuffer(pb, alpha);
    s->placement = {};
    s->timestampNs = std::exchange(s->nextTimestampNs, -1);
    s->drawnW = s->width > 0 ? s->width : w;
    s->drawnH = s->height > 0 ? s->height : h;
    s->frames++;
  }
  PostFrame(s);
}
// Whether the function above can show frames (egl.m reads them back otherwise).
extern "C" __attribute__((visibility("default"))) bool andropkg_window_takes_gl_frames(void* window) {
  auto* s = static_cast<WindowSurface*>(window);
  return s->isConsumer || s->toGl || andropkg_gpu::Enabled();
}

extern "C" __attribute__((visibility("default"))) void andropkg_surface_post_rgba(int64_t surface, const void* pixels,
                                                                                size_t stride, int w, int h,
                                                                                int64_t timestamp_ns) {
  auto* s = reinterpret_cast<WindowSurface*>(surface);
  if (s == nullptr || pixels == nullptr || w <= 0 || h <= 0) return;
  auto copy = [&](std::vector<uint32_t>* to) {
    to->resize(static_cast<size_t>(w) * h);
    for (int y = 0; y < h; y++) {
      memcpy(to->data() + static_cast<size_t>(y) * w, static_cast<const uint8_t*>(pixels) + y * stride, static_cast<size_t>(w) * 4);
    }
  };
  if (s->isConsumer) {
    std::vector<uint32_t> tight;
    if (stride != static_cast<size_t>(w) * 4) copy(&tight);
    s->Consume({nullptr, tight.empty() ? static_cast<const uint32_t*>(pixels) : tight.data(), nullptr, 0, w, h, timestamp_ns});
    return;
  }
  {
    Dropped dropped;
    std::lock_guard<std::mutex> g(s->lock);
    dropped.Take(s);
    copy(&s->pixels);
    s->Drawn();
    s->timestampNs = timestamp_ns;
    s->drawnW = w;
    s->drawnH = h;
  }
  PostFrame(s);
}

// ---- camera frames and ImageReader (surface_consumer.h) -------------------------------------
sk_sp<SkImage> RasterCopyOf(CVPixelBufferRef pb, bool alpha = false);

extern "C" __attribute__((visibility("default"))) void andropkg_surface_post_camera_frame(
    int64_t surface, void* pixel_buffer, int stream_w, int stream_h, int rotation, bool mirror, int64_t timestamp_ns) {
  auto* s = reinterpret_cast<WindowSurface*>(surface);
  auto pb = static_cast<CVPixelBufferRef>(pixel_buffer);
  if (s == nullptr || pb == nullptr || stream_w <= 0 || stream_h <= 0) return;
  float w = CVPixelBufferGetWidth(pb), h = CVPixelBufferGetHeight(pb);
  if (s->isConsumer) {
    s->Consume({pb, nullptr, nullptr, 0, (int)w, (int)h, timestamp_ns});
    return;
  }
  float sw = std::min(w, h * stream_w / stream_h), sh = std::min(h, w * stream_h / stream_w);
  Dropped dropped;
  sk_sp<SkImage> image;
  if (!s->toGl) {
    if (andropkg_gpu::Enabled()) image = andropkg_gpu::ImageFromPixelBuffer(pb);
    if (!image) image = RasterCopyOf(pb);
    if (!image) return;
  }
  {
    std::lock_guard<std::mutex> g(s->lock);
    dropped.Take(s);
    if (image && image->isTextureBacked()) s->videoImage = image;
    s->gpuFrame = std::move(image);
    s->SetVideoBuffer(pb);
    s->timestampNs = timestamp_ns;
    s->placement = {SkRect::MakeXYWH((w - sw) / 2, (h - sh) / 2, sw, sh), rotation & 0xffff, mirror,
                    (rotation & ANDROPKG_FRAME_DEVICE_UPRIGHT) != 0};
    // The layer scales the surface's own size to its place on screen.
    s->drawnW = s->width > 0 ? s->width : stream_w;
    s->drawnH = s->height > 0 ? s->height : stream_h;
    s->frames++;
  }
  PostFrame(s);
}

extern "C" __attribute__((visibility("default"))) void andropkg_surface_post_blob(int64_t surface, const void* data,
                                                                                size_t size, int64_t timestamp_ns) {
  auto* s = reinterpret_cast<WindowSurface*>(surface);
  if (s && s->isConsumer) s->Consume({nullptr, nullptr, data, size, s->width, s->height, timestamp_ns});
}

extern "C" __attribute__((visibility("default"))) int64_t andropkg_surface_create_consumer(
    int width, int height, int format, int dataspace, uint64_t usage, andropkg_surface_consumer_fn fn, void* ctx) {
  auto* s = new WindowSurface;
  s->isConsumer = true;
  s->width = width;
  s->height = height;
  s->format = format;
  s->dataspace = dataspace;
  s->usage = usage;
  s->consumer = fn;
  s->consumerCtx = ctx;
  return reinterpret_cast<int64_t>(s);
}

extern "C" __attribute__((visibility("default"))) void andropkg_surface_detach_consumer(int64_t surface) {
  auto* s = reinterpret_cast<WindowSurface*>(surface);
  if (s == nullptr) return;
  std::lock_guard<std::mutex> g(s->consumerLock);
  s->consumer = nullptr;
  s->consumerCtx = nullptr;
}

extern "C" __attribute__((visibility("default"))) void andropkg_surface_attach_consumer(
    int64_t surface, int width, int height, andropkg_surface_consumer_fn fn, void* ctx) {
  auto* s = reinterpret_cast<WindowSurface*>(surface);
  if (s == nullptr || !s->isConsumer) return;
  std::scoped_lock g(s->lock, s->consumerLock);
  s->width = width;
  s->height = height;
  s->consumer = fn;
  s->consumerCtx = ctx;
}

extern "C" __attribute__((visibility("default"))) bool andropkg_surface_get_info(int64_t surface,
                                                                               andropkg_surface_info* info) {
  auto* s = reinterpret_cast<WindowSurface*>(surface);
  if (s == nullptr) return false;
  // What a window's or a SurfaceTexture's consumer asks for: the compositor, or the GPU.
  constexpr uint64_t kGpuSampled = 1 << 8, kComposer = 1 << 11;
  std::lock_guard<std::mutex> g(s->lock);
  *info = {s->width, s->height, s->format, s->dataspace,
           s->isConsumer ? s->usage : s->texture ? kGpuSampled : kGpuSampled | kComposer, s->isConsumer};
  return true;
}

// ---- NDK ANativeWindow (libandroid / libnativewindow) -------------------------------------
// An ANativeWindow is the WindowSurface behind a Surface: native code locks a buffer, draws, and
// posts it like Surface.lockCanvas does. A buffer geometry other than the window's (emulators:
// 256x240...) is scaled to the window on post; RGB_565 is converted.

struct NdkWindowState {
  int w = 0, h = 0, format = 0;  // setBuffersGeometry (0 = window's)
  std::vector<uint8_t> buf;      // the app's buffer when it differs from the window's pixels
  bool locked = false;
};
std::mutex gNdkWinLock;
std::map<WindowSurface*, NdkWindowState> gNdkWin;
jfieldID gSurfaceNativeObject;

#define NDK_EXPORT extern "C" __attribute__((visibility("default")))
constexpr int kFmtRGBA8888 = 1, kFmtRGBX8888 = 2, kFmtRGB565 = 4;

NDK_EXPORT ANativeWindow* ANativeWindow_fromSurface(JNIEnv* env, jobject surface) {
  if (surface == nullptr) return nullptr;
  if (!gSurfaceNativeObject) {
    jclass c = env->GetObjectClass(surface);
    gSurfaceNativeObject = env->GetFieldID(c, "mNativeObject", "J");
    env->DeleteLocalRef(c);
  }
  return reinterpret_cast<ANativeWindow*>(env->GetLongField(surface, gSurfaceNativeObject));
}
NDK_EXPORT jobject ANativeWindow_toSurface(JNIEnv* env, ANativeWindow* w) {
  return env->NewObject(gJni.surfaceClass, gJni.surfaceCtor, reinterpret_cast<jlong>(w));
}
NDK_EXPORT int64_t andropkg_surface_of(JNIEnv* env, jobject surface) {
  return reinterpret_cast<int64_t>(ANativeWindow_fromSurface(env, surface));
}
NDK_EXPORT jobject andropkg_surface_to_java(JNIEnv* env, int64_t surface) {
  return ANativeWindow_toSurface(env, reinterpret_cast<ANativeWindow*>(surface));
}
NDK_EXPORT void ANativeWindow_acquire(ANativeWindow*) {}  // lives as long as its window
NDK_EXPORT void ANativeWindow_release(ANativeWindow*) {}
NDK_EXPORT int32_t ANativeWindow_getWidth(ANativeWindow* w) {
  auto* s = reinterpret_cast<WindowSurface*>(w);
  std::lock_guard<std::mutex> g(gNdkWinLock);
  const NdkWindowState& st = gNdkWin[s];
  return st.w ? st.w : s->width;
}
NDK_EXPORT int32_t ANativeWindow_getHeight(ANativeWindow* w) {
  auto* s = reinterpret_cast<WindowSurface*>(w);
  std::lock_guard<std::mutex> g(gNdkWinLock);
  const NdkWindowState& st = gNdkWin[s];
  return st.h ? st.h : s->height;
}
NDK_EXPORT int32_t ANativeWindow_getFormat(ANativeWindow* w) {
  std::lock_guard<std::mutex> g(gNdkWinLock);
  int f = gNdkWin[reinterpret_cast<WindowSurface*>(w)].format;
  return f ? f : kFmtRGBA8888;
}
NDK_EXPORT int32_t ANativeWindow_setBuffersGeometry(ANativeWindow* w, int32_t width, int32_t height, int32_t format) {
  std::lock_guard<std::mutex> g(gNdkWinLock);
  NdkWindowState& st = gNdkWin[reinterpret_cast<WindowSurface*>(w)];
  st.w = width;
  st.h = height;
  if (format) st.format = format;
  return 0;
}
NDK_EXPORT int32_t ANativeWindow_setBuffersTransform(ANativeWindow*, int32_t) { return 0; }
NDK_EXPORT int32_t ANativeWindow_setBuffersDataSpace(ANativeWindow*, int32_t) { return 0; }
NDK_EXPORT int32_t ANativeWindow_getBuffersDataSpace(ANativeWindow*) { return 0; }
NDK_EXPORT int32_t ANativeWindow_setFrameRateWithChangeStrategy(ANativeWindow* w, float hz, int8_t compatibility, int8_t) {
  if (w == nullptr || !(hz >= 0)) return -22;  // BAD_VALUE
  reinterpret_cast<WindowSurface*>(w)->frameRate = andropkg_graphics::FrameRateVote(hz, compatibility);
  return 0;
}
NDK_EXPORT int32_t ANativeWindow_setFrameRate(ANativeWindow* w, float hz, int8_t compatibility) {
  return ANativeWindow_setFrameRateWithChangeStrategy(w, hz, compatibility, 0);
}
NDK_EXPORT void ANativeWindow_tryAllocateBuffers(ANativeWindow*) {}

NDK_EXPORT int32_t ANativeWindow_lock(ANativeWindow* w, ANativeWindow_Buffer* out, ARect* dirty) {
  auto* s = reinterpret_cast<WindowSurface*>(w);
  if (s == nullptr || s->width <= 0 || s->height <= 0) return -22;  // BAD_VALUE
  s->lock.lock();
  std::lock_guard<std::mutex> g(gNdkWinLock);
  NdkWindowState& st = gNdkWin[s];
  int bw = st.w ? st.w : s->width, bh = st.h ? st.h : s->height;
  int fmt = st.format ? st.format : kFmtRGBA8888;
  size_t n = static_cast<size_t>(s->width) * s->height;
  if (s->pixels.size() != n) s->pixels.assign(n, 0);
  s->drawnW = s->width;
  s->drawnH = s->height;
  if (bw == s->width && bh == s->height && fmt != kFmtRGB565) {
    st.buf.clear();
    out->bits = s->pixels.data();
  } else {
    st.buf.resize(static_cast<size_t>(bw) * bh * (fmt == kFmtRGB565 ? 2 : 4));
    out->bits = st.buf.data();
  }
  out->width = bw;
  out->height = bh;
  out->stride = bw;
  out->format = fmt;
  if (dirty) *dirty = ARect{0, 0, bw, bh};
  st.locked = true;
  return 0;
}

NDK_EXPORT int32_t ANativeWindow_unlockAndPost(ANativeWindow* w) {
  auto* s = reinterpret_cast<WindowSurface*>(w);
  {
    std::lock_guard<std::mutex> g(gNdkWinLock);
    NdkWindowState& st = gNdkWin[s];
    if (!st.locked) return -22;
    st.locked = false;
    if (!st.buf.empty()) {  // scale (nearest) and convert into the window's pixels
      int bw = st.w ? st.w : s->width, bh = st.h ? st.h : s->height;
      bool rgb565 = st.format == kFmtRGB565;
      for (int y = 0; y < s->height; y++) {
        int sy = y * bh / s->height;
        uint32_t* dst = &s->pixels[static_cast<size_t>(y) * s->width];
        for (int x = 0; x < s->width; x++) {
          int sx = x * bw / s->width;
          if (rgb565) {
            uint16_t p = reinterpret_cast<const uint16_t*>(st.buf.data())[static_cast<size_t>(sy) * bw + sx];
            uint32_t r = (p >> 11) & 0x1f, gg = (p >> 5) & 0x3f, b = p & 0x1f;
            dst[x] = 0xFF000000u | (b << 3 | b >> 2) << 16 | (gg << 2 | gg >> 4) << 8 | (r << 3 | r >> 2);
          } else {
            dst[x] = reinterpret_cast<const uint32_t*>(st.buf.data())[static_cast<size_t>(sy) * bw + sx];
          }
        }
      }
    }
    if (st.format == kFmtRGBX8888) {
      for (uint32_t& p : s->pixels) p |= 0xFF000000u;
    }
  }
  {
    Dropped dropped;  // drawn on the CPU this time
    dropped.Take(s);
    s->Drawn();
    s->timestampNs = std::exchange(s->nextTimestampNs, -1);
    s->lock.unlock();
  }
  PostFrame(s);
  return 0;
}

// For the next frame (egl.m).
extern "C" __attribute__((visibility("default"))) void andropkg_window_set_timestamp(void* window, int64_t ns) {
  auto* s = static_cast<WindowSurface*>(window);
  std::lock_guard<std::mutex> g(s->lock);
  s->nextTimestampNs = ns;
}

// Whether its frames go to an ImageReader or a video encoder (egl.m).
extern "C" __attribute__((visibility("default"))) bool andropkg_window_is_consumer(void* window) {
  return static_cast<WindowSurface*>(window)->isConsumer;
}

// ---- vsync (Choreographer) ---------------------------------------------------------------

struct {
  jmethodID dispatchVsync;
  jfieldID preferredFrameTimelineIndex, frameTimelinesLength, frameInterval, frameTimelines;
  jfieldID ftVsyncId, ftExpectedPresentationTime, ftDeadline;
  jmethodID referenceGet;
  jclass dataClass, timelineClass;
  jmethodID dataCtor;      // VsyncEventData(FrameTimeline[], int preferredIndex, int length, long interval)
  jmethodID timelineCtor;  // FrameTimeline(long vsyncId, long expectedPresentTime, long deadline)
} gVsync;

nsecs_t MonotonicNow() {  // System.nanoTime()'s clock
  timespec ts;
  clock_gettime(CLOCK_MONOTONIC, &ts);
  return static_cast<nsecs_t>(ts.tv_sec) * 1000000000LL + ts.tv_nsec;
}

class VsyncReceiver : public android::MessageHandler {
 public:
  VsyncReceiver(JNIEnv* env, jobject receiverWeak, jobject dataWeak, android::sp<android::MessageQueue> mq)
      : receiver_(env->NewGlobalRef(receiverWeak)), data_(env->NewGlobalRef(dataWeak)), queue_(mq) {}

  void Schedule() {
    if (pending_) return;
    pending_ = true;
    andropkg_vsync::AtNext([self = android::sp<VsyncReceiver>(this)](const andropkg_vsync::Tick& t) {
      self->tick_ = t;  // (seen by the message)
      self->queue_->getLooper()->sendMessage(self, android::Message(0));
    });
  }

  void handleMessage(const android::Message&) override {
    pending_ = false;
    const andropkg_vsync::Tick tick = tick_;
    static const bool debug = getenv("ANDROPKG_DEBUG_VSYNC") != nullptr;
    if (debug) {
      ALOGI("vsync: tick %lld, %.2f ms after the last, period %.2f, late %.2f", (long long)frame_, (tick.time - before_) / 1e6,
            tick.period / 1e6, (systemTime(SYSTEM_TIME_MONOTONIC) - tick.time) / 1e6);
      before_ = tick.time;
    }
    JNIEnv* env = android::AndroidRuntime::getJNIEnv();
    jobject receiver = env->CallObjectMethod(receiver_, gVsync.referenceGet);
    jobject data = env->CallObjectMethod(data_, gVsync.referenceGet);
    if (receiver && data) {
      const nsecs_t ts = MonotonicNow() - (systemTime(SYSTEM_TIME_MONOTONIC) - tick.time);
      frame_++;
      env->SetIntField(data, gVsync.preferredFrameTimelineIndex, 0);
      env->SetIntField(data, gVsync.frameTimelinesLength, 1);
      env->SetLongField(data, gVsync.frameInterval, tick.period);
      jobjectArray timelines = static_cast<jobjectArray>(env->GetObjectField(data, gVsync.frameTimelines));
      if (timelines && env->GetArrayLength(timelines) > 0) {
        jobject t = env->GetObjectArrayElement(timelines, 0);
        env->SetLongField(t, gVsync.ftVsyncId, frame_);
        env->SetLongField(t, gVsync.ftExpectedPresentationTime, ts + tick.period);
        env->SetLongField(t, gVsync.ftDeadline, ts + tick.period);
        env->DeleteLocalRef(t);
      }
      if (timelines) env->DeleteLocalRef(timelines);
      env->CallVoidMethod(receiver, gVsync.dispatchVsync, static_cast<jlong>(ts), jlong{0},
                          static_cast<jint>(frame_));
    }
    if (receiver) env->DeleteLocalRef(receiver);
    if (data) env->DeleteLocalRef(data);
    queue_->raiseAndClearException(env, "dispatchVsync");
  }

 private:
  jobject receiver_;
  jobject data_;
  android::sp<android::MessageQueue> queue_;
  bool pending_ = false;
  andropkg_vsync::Tick tick_ = {};
  int64_t frame_ = 0, before_ = 0;

 public:
  int64_t frame() const { return frame_; }
};

jlong der_init(JNIEnv* env, jclass, jobject receiverWeak, jobject dataWeak, jobject messageQueue, jint, jint,
               jlong) {
  android::sp<android::MessageQueue> mq = android::android_os_MessageQueue_getMessageQueue(env, messageQueue);
  if (mq == nullptr) {
    jniThrowRuntimeException(env, "MessageQueue is not initialized.");
    return 0;
  }
  auto* r = new VsyncReceiver(env, receiverWeak, dataWeak, mq);
  r->incStrong(nullptr);  // owned by the Java object (never finalized away from its Looper)
  return reinterpret_cast<jlong>(r);
}
void der_scheduleVsync(JNIEnv*, jclass, jlong ptr) { reinterpret_cast<VsyncReceiver*>(ptr)->Schedule(); }

// The vsync a frame would land on now (Choreographer.getVsyncEventData, back animations).
jobject der_getLatestVsyncEventData(JNIEnv* env, jclass, jlong ptr) {
  const nsecs_t period = andropkg_vsync::Period(), next = MonotonicNow() + period;
  jlong id = ptr ? reinterpret_cast<VsyncReceiver*>(ptr)->frame() + 1 : 1;
  jobject t = env->NewObject(gVsync.timelineClass, gVsync.timelineCtor, id, static_cast<jlong>(next),
                             static_cast<jlong>(next));
  jobjectArray arr = env->NewObjectArray(1, gVsync.timelineClass, t);
  jobject data = env->NewObject(gVsync.dataClass, gVsync.dataCtor, arr, 0, 1, static_cast<jlong>(period));
  env->DeleteLocalRef(t);
  env->DeleteLocalRef(arr);
  return data;
}

// ---- input (M3): host touches -> the focused window's InputEventReceiver ------------------

struct {
  jclass motionEventClass;
  jmethodID recycle;
  jmethodID dispatchInputEvent;  // InputEventReceiver.dispatchInputEvent(int seq, InputEvent)
  jclass keyEventClass;
  jmethodID keyEventCtor;  // KeyEvent(downTime, eventTime, action, code, repeat, meta, device, scancode, flags, source)
  jmethodID onFocusEvent;  // InputEventReceiver.onFocusEvent(boolean)
  jmethodID onBatchedInputEventPending;  // InputEventReceiver.onBatchedInputEventPending(int source)
  jmethodID offsetLocation, setActionButton;
  jmethodID obtain;   // MotionEvent.obtain(down, time, action, count, PointerProperties[], PointerCoords[], ...)
  jmethodID addBatch; // MotionEvent.addBatch(long eventTime, PointerCoords[], int meta)
  jclass propsClass, coordsClass;
  jmethodID propsCtor, coordsCtor, coordsSetAxis;
  jfieldID propsId, propsToolType, coordsX, coordsY, coordsPressure, coordsSize;
  jfieldID channelPtr;     // InputChannel.mPtr: the window id WindowManagerImpl assigned
} gInput;

// The input devices, as InputManagerImpl has them (game controllers from 10 on).
constexpr int kVirtualKeyboard = -1, kTouchscreen = 2, kKeyboard = 3, kMouse = 4;
// android.view.InputDevice.SOURCE_*
constexpr int kSourceKeyboard = 0x101, kSourceTouchscreen = 0x1002, kSourceMouse = 0x2002, kSourceStylus = 0x4002,
              kSourceJoystick = 0x1000010, kSourceClassPointer = 0x2;
// android.view.KeyEvent.FLAG_*
constexpr int kKeyFromSystem = 0x8, kKeyCanceled = 0x20, kKeyVirtual = 0x40, kKeyLongPress = 0x80, kKeyFallback = 0x400;

extern "C" void andropkg_fix_pointer_dispatch(JNIEnv* env);  // (runtime/art/framework_fixes.cc)

// Host input for the focused window, delivered on its Looper: a touch, or keyboard text.
struct TouchEvent {
  enum Kind { kTouch, kText, kDeleteBackward, kEnter, kKey, kFocus, kVisibility, kTurned, kLink, kPhone, kDevice, kEdit, kCovers, kLowMemory } kind = kTouch;
  int keycode = 0;
  int device = kTouchscreen, source = kSourceTouchscreen, meta = 0;
  int repeat = 0, scancode = 0, flags = 0;  // keys
  int64_t downMs = 0;
  // Of a mouse, a stylus, a controller's sticks (kTouch with that source):
  int tool = 1;  // MotionEvent.TOOL_TYPE_FINGER
  int buttons = 0, actionButton = 0;
  float pressure = 1;
  int axisCount = 0;
  struct {
    int axis;
    float value;
  } axes[12] = {};
  int action = 0;
  float x = 0, y = 0;    // display coordinates
  float ox = 0, oy = 0;  // the target window's origin on the display
  int64_t timeNs = 0;    // when the host saw it (SYSTEM_TIME_MONOTONIC: uptimeMillis' clock)
  std::string text;
  ImeEdit edit;
  // Multi-touch (pointers > 1): every finger down, by index; `action` carries the index for
  // POINTER_DOWN/POINTER_UP. With one finger, x/y as above.
  static constexpr int kMaxPointers = 10;
  int pointers = 1;
  int ids[kMaxPointers] = {};
  float px[kMaxPointers] = {}, py[kMaxPointers] = {};
  void* web = nullptr;  // the web page's view that iOS has given this touch, too (web_layers.h)
};

void* gTouchingWeb = nullptr;  // of the touches that are injected now (the host's main thread)
// On the UI thread, about the touch that is being dispatched: that view; whether a WebView got it.
void* gDispatchedWeb = nullptr;
bool gWebGotIt = false;

// dev.andropkg.system.HostIme (services; system class loader): the host keyboard as IME.
struct {
  jclass clazz;
  jmethodID commitText, deleteBackward, enter, edit, back;
} gIme;

// dev.andropkg.system.HostApp: the host app's foreground/background state.
struct {
  jclass clazz;
  jmethodID setVisible, deviceTurned, openLink, phoneChanged, inputDevice, fallbackKey, keyboardCovers, lowMemory;
} gHostApp;

jclass LoadServicesClass(JNIEnv* env, const char* name) {
  jclass loaderClass = env->FindClass("java/lang/ClassLoader");
  jmethodID getSystem = env->GetStaticMethodID(loaderClass, "getSystemClassLoader", "()Ljava/lang/ClassLoader;");
  jmethodID loadClass = env->GetMethodID(loaderClass, "loadClass", "(Ljava/lang/String;)Ljava/lang/Class;");
  jobject loader = env->CallStaticObjectMethod(loaderClass, getSystem);
  jstring jname = env->NewStringUTF(name);
  jclass c = static_cast<jclass>(env->CallObjectMethod(loader, loadClass, jname));
  if (env->ExceptionCheck()) {
    env->ExceptionClear();
    return nullptr;
  }
  return c;
}

bool InitHostApp(JNIEnv* env) {
  if (gHostApp.clazz) return true;
  jclass c = LoadServicesClass(env, "dev.andropkg.system.HostApp");
  if (c == nullptr) return false;
  gHostApp.setVisible = env->GetStaticMethodID(c, "setVisible", "(Z)V");
  gHostApp.deviceTurned = env->GetStaticMethodID(c, "deviceTurned", "()V");
  gHostApp.phoneChanged = env->GetStaticMethodID(c, "phoneChanged", "(Ljava/lang/String;)V");
  gHostApp.openLink = env->GetStaticMethodID(c, "openLink", "()V");
  gHostApp.lowMemory = env->GetStaticMethodID(c, "lowMemory", "()V");
  gHostApp.inputDevice = env->GetStaticMethodID(c, "inputDevice", "(Ljava/lang/String;)V");
  gHostApp.keyboardCovers = env->GetStaticMethodID(c, "keyboardCovers", "(I)V");
  gHostApp.fallbackKey = env->GetStaticMethodID(c, "fallbackKey", "(III)J");
  gHostApp.clazz = static_cast<jclass>(env->NewGlobalRef(c));
  return true;
}

bool InitIme(JNIEnv* env) {
  if (gIme.clazz) return true;
  jclass c = LoadServicesClass(env, "dev.andropkg.system.HostIme");
  if (c == nullptr) return false;  // not running under andropkg's services
  RegisterIme(env, c);
  gIme.commitText = env->GetStaticMethodID(c, "commitText", "(Ljava/lang/String;)V");
  gIme.deleteBackward = env->GetStaticMethodID(c, "deleteBackward", "()V");
  gIme.enter = env->GetStaticMethodID(c, "enter", "()V");
  gIme.edit = env->GetStaticMethodID(c, "edit", "(IIILjava/lang/String;IIIIII)V");
  gIme.back = env->GetStaticMethodID(c, "back", "(I)Z");
  gIme.clazz = static_cast<jclass>(env->NewGlobalRef(c));
  return true;
}

class InputReceiver : public android::MessageHandler {
 public:
  InputReceiver(JNIEnv* env, jobject receiverWeak, android::sp<android::MessageQueue> mq)
      : receiver_(env->NewGlobalRef(receiverWeak)), queue_(mq) {}

  void Post(const TouchEvent& e) {
    {
      std::lock_guard<std::mutex> g(lock_);
      pending_.push_back(e);
    }
    queue_->getLooper()->sendMessage(this, android::Message(0));
  }

  void handleMessage(const android::Message& message) override {
    JNIEnv* env = android::AndroidRuntime::getJNIEnv();
    if (message.what == kRepeat) {
      held_.repeat++;
      DispatchKey(env, held_);
      queue_->getLooper()->sendMessageDelayed(50 * 1000000LL, this, android::Message(kRepeat));
      return;
    }
    for (;;) {
      TouchEvent e;
      {
        std::lock_guard<std::mutex> g(lock_);
        if (pending_.empty()) break;
        e = pending_.front();
        pending_.pop_front();
      }
      if (e.kind == TouchEvent::kTouch && (e.action == 2 || e.action == 7 /* ACTION_HOVER_MOVE */)) {
        // Moves wait for the next frame.
        if (!moves_.empty() && !SameFingers(moves_.back(), e)) {
          Moved(env, -1);
          seen_[0].timeNs = made_.timeNs = 0;
        }
        if (e.timeNs == 0) e.timeNs = systemTime(SYSTEM_TIME_MONOTONIC);
        if (!moves_.empty() && moves_.back().timeNs == e.timeNs) moves_.pop_back();  // (fingers are told of one by one)
        Heard(e);
        moves_.push_back(std::move(e));
        continue;
      }
      Moved(env, -1);
      if (e.kind == TouchEvent::kVisibility) {
        if (InitHostApp(env)) {
          env->CallStaticVoidMethod(gHostApp.clazz, gHostApp.setVisible, static_cast<jboolean>(e.action != 0));
        }
        queue_->raiseAndClearException(env, "HostApp.setVisible");
        continue;
      }
      if (e.kind == TouchEvent::kCovers) {
        if (InitHostApp(env)) env->CallStaticVoidMethod(gHostApp.clazz, gHostApp.keyboardCovers, e.action);
        queue_->raiseAndClearException(env, "HostApp.keyboardCovers");
        continue;
      }
      if (e.kind == TouchEvent::kLink) {
        if (InitHostApp(env)) env->CallStaticVoidMethod(gHostApp.clazz, gHostApp.openLink);
        queue_->raiseAndClearException(env, "HostApp.openLink");
        continue;
      }
      if (e.kind == TouchEvent::kLowMemory) {
        if (InitHostApp(env)) env->CallStaticVoidMethod(gHostApp.clazz, gHostApp.lowMemory);
        queue_->raiseAndClearException(env, "HostApp.lowMemory");
        continue;
      }
      if (e.kind == TouchEvent::kPhone || e.kind == TouchEvent::kDevice) {
        jstring settings = env->NewStringUTF(e.text.c_str());
        if (InitHostApp(env)) {
          env->CallStaticVoidMethod(gHostApp.clazz, e.kind == TouchEvent::kPhone ? gHostApp.phoneChanged : gHostApp.inputDevice,
                                    settings);
        }
        queue_->raiseAndClearException(env, "HostApp.phoneChanged");
        env->DeleteLocalRef(settings);
        continue;
      }
      if (e.kind == TouchEvent::kTurned) {
        if (InitHostApp(env)) env->CallStaticVoidMethod(gHostApp.clazz, gHostApp.deviceTurned);
        queue_->raiseAndClearException(env, "HostApp.deviceTurned");
        continue;
      }
      if (e.kind == TouchEvent::kFocus) {  // what InputDispatcher sends a newly focused window
        if (e.action == 0) CancelKeys(env);
        jobject receiver = env->CallObjectMethod(receiver_, gVsync.referenceGet);
        if (receiver) {
          env->CallVoidMethod(receiver, gInput.onFocusEvent, static_cast<jboolean>(e.action != 0));
          env->DeleteLocalRef(receiver);
        }
        queue_->raiseAndClearException(env, "onFocusEvent");
        continue;
      }
      if (e.kind == TouchEvent::kKey) {  // of a keyboard or a controller; BACK from the host's gesture
        Key(env, e);
        continue;
      }
      if (e.kind != TouchEvent::kTouch) {
        if (InitIme(env)) {
          if (e.kind == TouchEvent::kEdit) {
            const ImeEdit& d = e.edit;
            jstring now = env->NewString(reinterpret_cast<const jchar*>(d.text.data()), static_cast<jsize>(d.text.size()));
            env->CallStaticVoidMethod(gIme.clazz, gIme.edit, d.version, d.start, d.end, now, d.was, d.wasTo, d.sel, d.selTo,
                                      d.mark, d.markTo);
            env->DeleteLocalRef(now);
          } else if (e.kind == TouchEvent::kText) {
            jstring s = env->NewStringUTF(e.text.c_str());
            env->CallStaticVoidMethod(gIme.clazz, gIme.commitText, s);
            env->DeleteLocalRef(s);
          } else {
            env->CallStaticVoidMethod(gIme.clazz, e.kind == TouchEvent::kEnter ? gIme.enter : gIme.deleteBackward);
          }
        }
        queue_->raiseAndClearException(env, "host keyboard");
        continue;
      }
      // Event times are the host's, not the dispatch time: while the UI thread is busy moves
      // queue up, and stamping them "now" made VelocityTracker see huge speeds (flings jumped).
      if (e.timeNs == 0) e.timeNs = systemTime(SYSTEM_TIME_MONOTONIC);
      if (e.action == 0 /* ACTION_DOWN */) down_time_ = e.timeNs / 1000000;
      // (Other fingers from now on.)
      seen_[0] = e.action == 0 || (e.action & 0xff) == 5 /* POINTER_DOWN */ ? Seen(e) : Seen();
      seen_[1].timeNs = made_.timeNs = 0;
      DispatchPointers(env, {std::move(e)});
    }
    AskForFrame(env);
  }

  // InputEventReceiver.consumeBatchedInputEvents: the moves for the frame of that time (System.nanoTime's;
  // -1: all there are) become one MotionEvent, with those before the last as its history. As InputConsumer
  // does it, the last is where the fingers were a moment before the frame, between two that the screen has
  // seen or a little further on: however touches and frames fall, a list moves evenly with the finger.
  bool Consume(JNIEnv* env, int64_t frame) {
    asked_ = false;
    if (frame >= 0) {
      frame -= MonotonicNow() - systemTime(SYSTEM_TIME_MONOTONIC);
      if (moves_.empty() && seen_[0].timeNs != 0) missed_ = std::max(missed_, frame - seen_[0].timeNs);
    }
    const bool some = Moved(env, frame);
    AskForFrame(env);
    return some;
  }

  void AskForFrame(JNIEnv* env) {
    if (moves_.empty() || asked_) return;
    asked_ = true;
    if (jobject receiver = env->CallObjectMethod(receiver_, gVsync.referenceGet)) {
      env->CallVoidMethod(receiver, gInput.onBatchedInputEventPending, moves_.back().source);
      env->DeleteLocalRef(receiver);
    }
    queue_->raiseAndClearException(env, "onBatchedInputEventPending");
  }

  bool Moved(JNIEnv* env, int64_t frame) {
    static const bool resample = getenv("ANDROPKG_NO_RESAMPLING") == nullptr;
    if (moves_.empty()) return false;
    const bool finger = moves_.front().tool == 1 && moves_.front().action == 2 && resample && frame >= 0;
    int64_t at = frame < 0 ? INT64_MAX : finger ? frame - std::clamp(behind_, kLeastBehind, kMostBehind) : frame;
    size_t n = 0;
    while (n < moves_.size() && moves_[n].timeNs <= at) n++;
    if (finger) {
      missed_ = std::max(missed_, frame - moves_.back().timeNs);
    } else if (n == 0) {
      return false;
    }
    const TouchEvent like = moves_.front();
    std::vector<TouchEvent> now(moves_.begin(), moves_.begin() + static_cast<ptrdiff_t>(n));
    moves_.erase(moves_.begin(), moves_.begin() + static_cast<ptrdiff_t>(n));
    for (TouchEvent& e : now) {
      seen_[1] = std::exchange(seen_[0], Seen(e));
      // Not back to where they were before the place that was made up for them.
      if (e.timeNs >= made_.timeNs && !seen_[0].Still(seen_[1])) made_.timeNs = 0;
      if (made_.timeNs != 0) made_.Put(&e);
    }
    if (finger) {
      const Seen &last = seen_[0], &before = seen_[1];
      Seen next;
      if (!moves_.empty()) next = Seen(moves_.front());
      const Seen* other = nullptr;
      if (last.timeNs == 0) {
      } else if (next.timeNs != 0) {
        if (next.timeNs - last.timeNs >= 2 * kMs) other = &next;
      } else if (before.timeNs != 0 && last.timeNs - before.timeNs >= 2 * kMs && last.timeNs - before.timeNs <= 20 * kMs) {
        other = &before;
        at = std::min(at, last.timeNs + std::min((last.timeNs - before.timeNs) / 2, kMostAhead));
      }
      if (other != nullptr && at > last.timeNs && at > made_.timeNs) {
        const float part = static_cast<float>(at - last.timeNs) / static_cast<float>(other->timeNs - last.timeNs);
        made_ = last;
        made_.timeNs = at;
        for (int i = 0; i < last.pointers; i++) {
          made_.x[i] += (other->x[i] - last.x[i]) * part;
          made_.y[i] += (other->y[i] - last.y[i]) * part;
        }
        now.push_back(like);
        now.back().timeNs = at;
        made_.Put(&now.back());
      }
    }
    if (now.empty()) return false;
    DispatchPointers(env, now);
    return true;
  }

  // A place of moving fingers has come: whether the frames before it lacked it. The more of them are to
  // come late, the longer before the frame is the time that is looked at (behind_); it gets shorter by and by.
  void Heard(const TouchEvent& e) {
    const int64_t before = moves_.empty() ? seen_[0].timeNs : moves_.back().timeNs, step = e.timeNs - before;
    if (missed_ > 0 && before != 0 && step > 0 && step <= 20 * kMs) {
      behind_ = std::clamp(std::max(behind_ - kMs / 50, missed_ - std::min(step / 2, kMostAhead)), kLeastBehind, kMostBehind);
    }
    missed_ = 0;
  }

  // Keys as InputDispatcher sends them: one held down repeats; a window that loses the focus
  // gets its keys up, cancelled; one that no view wanted becomes its fallback (Generic.kcm), so
  // that a controller's A presses the focused button and its B goes back.
  void Key(JNIEnv* env, TouchEvent e) {
    std::pair<int, int> key{e.device, e.keycode};
    if (e.action == 0) {
      e.downMs = systemTime(SYSTEM_TIME_MONOTONIC) / 1000000;
      down_[key] = e;
    } else {
      auto it = down_.find(key);
      if (it != down_.end()) {
        e.downMs = it->second.downMs;
        down_.erase(it);
      } else if (e.device != kVirtualKeyboard) {
        return;  // it went down in another window
      }
    }
    queue_->getLooper()->removeMessages(this, kRepeat);
    DispatchKey(env, e);
    bool modifier = (e.keycode >= 57 && e.keycode <= 60) || (e.keycode >= 113 && e.keycode <= 119);  // ALT_LEFT.., CTRL_LEFT..
    if (e.action == 0 && e.device != kVirtualKeyboard && !modifier && down_.count(key)) {
      held_ = e;
      queue_->getLooper()->sendMessageDelayed(500 * 1000000LL, this, android::Message(kRepeat));
    }
  }

  void CancelKeys(JNIEnv* env) {
    queue_->getLooper()->removeMessages(this, kRepeat);
    for (auto keys = std::move(down_); auto& [key, e] : keys) {
      e.action = 1;
      e.flags |= kKeyCanceled;
      DispatchKey(env, e);
    }
    down_.clear();
  }

  void DispatchKey(JNIEnv* env, const TouchEvent& e) {
    if (e.keycode == 4 /* BACK */ && InitIme(env)) {  // it puts the keyboard away first
      bool away = env->CallStaticBooleanMethod(gIme.clazz, gIme.back, e.action);
      queue_->raiseAndClearException(env, "HostIme.back");
      if (away) return;
    }
    jlong now = systemTime(SYSTEM_TIME_MONOTONIC) / 1000000;
    int flags = e.flags | kKeyFromSystem | (e.device == kVirtualKeyboard ? kKeyVirtual : 0) |
                (e.action == 0 && e.repeat == 1 ? kKeyLongPress : 0);
    jobject ev = env->NewObject(gInput.keyEventClass, gInput.keyEventCtor, static_cast<jlong>(e.downMs), now, e.action,
                                e.keycode, e.repeat, e.meta, e.device, e.scancode, flags, e.source);
    jobject receiver = env->CallObjectMethod(receiver_, gVsync.referenceGet);
    if (receiver) {
      int seq = ++seq_;
      if (!(e.flags & kKeyFallback)) unfinished_[seq] = e;
      env->CallVoidMethod(receiver, gInput.dispatchInputEvent, seq, ev);
      env->DeleteLocalRef(receiver);
    }
    env->DeleteLocalRef(ev);
    queue_->raiseAndClearException(env, "dispatchInputEvent(key)");
  }

  // InputEventReceiver.finishInputEvent (what PhoneWindowManager.dispatchUnhandledKey does then).
  void Finished(JNIEnv* env, int seq, bool handled) {
    auto it = unfinished_.find(seq);
    if (it == unfinished_.end()) return;
    TouchEvent e = it->second;
    unfinished_.erase(it);
    std::pair<int, int> key{e.device, e.keycode};
    if (e.action == 0 && e.repeat == 0) {
      fallback_.erase(key);
      if (handled || env->ExceptionCheck() || !InitHostApp(env)) return;
      jlong f = env->CallStaticLongMethod(gHostApp.clazz, gHostApp.fallbackKey, e.device, e.keycode, e.meta);
      queue_->raiseAndClearException(env, "HostApp.fallbackKey");
      if (f == 0) return;
      fallback_[key] = f;
    }
    auto f = fallback_.find(key);
    if (f == fallback_.end()) return;
    e.keycode = static_cast<int>(f->second);
    e.meta = static_cast<int>(f->second >> 32);
    e.flags |= kKeyFallback | (handled ? kKeyCanceled : 0);
    if (e.action == 1) fallback_.erase(f);
    DispatchKey(env, e);
  }

  // A MotionEvent with every finger (mostly one); queued moves of the same fingers become its history.
  jobjectArray Coords(JNIEnv* env, const TouchEvent& e) {
    jobjectArray a = env->NewObjectArray(e.pointers, gInput.coordsClass, nullptr);
    for (int i = 0; i < e.pointers; i++) {
      jobject c = env->NewObject(gInput.coordsClass, gInput.coordsCtor);
      env->SetFloatField(c, gInput.coordsX, e.px[i]);
      env->SetFloatField(c, gInput.coordsY, e.py[i]);
      env->SetFloatField(c, gInput.coordsPressure, e.pressure);
      env->SetFloatField(c, gInput.coordsSize, 1.0f);
      for (int k = 0; k < e.axisCount; k++) env->CallVoidMethod(c, gInput.coordsSetAxis, e.axes[k].axis, e.axes[k].value);
      env->SetObjectArrayElement(a, i, c);
      env->DeleteLocalRef(c);
    }
    return a;
  }
  static bool SameFingers(const TouchEvent& a, const TouchEvent& b) {
    if (a.pointers != b.pointers || a.action != b.action || a.device != b.device || a.source != b.source ||
        a.buttons != b.buttons) {
      return false;
    }
    for (int i = 0; i < a.pointers; i++) if (a.ids[i] != b.ids[i]) return false;
    return true;
  }
  // (Moves: all but the last are its history.)
  void DispatchPointers(JNIEnv* env, const std::vector<TouchEvent>& events) {
    const TouchEvent& e = events.front();
    const jlong when = e.timeNs / 1000000;  // uptimeMillis
    jobjectArray props = env->NewObjectArray(e.pointers, gInput.propsClass, nullptr);
    for (int i = 0; i < e.pointers; i++) {
      jobject p = env->NewObject(gInput.propsClass, gInput.propsCtor);
      env->SetIntField(p, gInput.propsId, e.ids[i]);
      env->SetIntField(p, gInput.propsToolType, e.tool);
      env->SetObjectArrayElement(props, i, p);
      env->DeleteLocalRef(p);
    }
    jobjectArray coords = Coords(env, e);
    bool down = (e.source & kSourceClassPointer) && e.action != 7 && e.action != 8 && e.action != 9 && e.action != 10;
    jobject ev = env->CallStaticObjectMethod(gInput.motionEventClass, gInput.obtain, down ? down_time_ : when, when,
                                             e.action, e.pointers, props, coords, e.meta, e.buttons, 1.0f, 1.0f, e.device, 0,
                                             e.source, 0);
    env->DeleteLocalRef(props);
    env->DeleteLocalRef(coords);
    if (!ev) {
      queue_->raiseAndClearException(env, "MotionEvent.obtain");
      return;
    }
    if (e.actionButton) env->CallVoidMethod(ev, gInput.setActionButton, e.actionButton);
    if (e.source == kSourceMouse) {
      static const bool corrected = (andropkg_fix_pointer_dispatch(env), true);
      (void)corrected;
    }
    for (size_t i = 1; i < events.size(); i++) {
      jobjectArray bc = Coords(env, events[i]);
      env->CallVoidMethod(ev, gInput.addBatch, std::max<jlong>(when, events[i].timeNs / 1000000), bc, 0);
      env->DeleteLocalRef(bc);
    }
    if (e.ox != 0 || e.oy != 0) env->CallVoidMethod(ev, gInput.offsetLocation, -e.ox, -e.oy);
    jobject receiver = env->CallObjectMethod(receiver_, gVsync.referenceGet);
    if (receiver) {
      if (e.action == 0) web_kept_ = false;
      void* const web = gDispatchedWeb = events.back().web;
      gWebGotIt = false;
      env->CallVoidMethod(receiver, gInput.dispatchInputEvent, ++seq_, ev);
      env->DeleteLocalRef(receiver);
      gDispatchedWeb = nullptr;
      // A touch on a page that its WebView never got is not for the page.
      if (web && !gWebGotIt && !web_kept_ && e.action != 1 && e.action != 3) {
        web_kept_ = true;
        andropkg_web_untouch(web);
      }
    }
    env->DeleteLocalRef(ev);
    queue_->raiseAndClearException(env, "dispatchInputEvent");
  }

 private:
  jobject receiver_;
  android::sp<android::MessageQueue> queue_;
  std::mutex lock_;
  std::deque<TouchEvent> pending_;
  static constexpr int kRepeat = 1;  // (a Message's `what`)
  jlong down_time_ = 0;
  // On the UI thread: the moves of the same fingers that wait for a frame, which Java was asked for; the
  // last two places the screen has seen them in, and the last that was made up (its time is 0: none).
  std::deque<TouchEvent> moves_;
  bool asked_ = false;
  struct Seen {
    int64_t timeNs = 0;
    int pointers = 0;
    float x[TouchEvent::kMaxPointers], y[TouchEvent::kMaxPointers];
    Seen() = default;
    explicit Seen(const TouchEvent& e) : timeNs(e.timeNs), pointers(e.pointers) {
      std::copy_n(e.px, pointers, x);
      std::copy_n(e.py, pointers, y);
    }
    bool Still(const Seen& o) const {
      return o.timeNs != 0 && o.pointers == pointers && std::equal(x, x + pointers, o.x) && std::equal(y, y + pointers, o.y);
    }
    void Put(TouchEvent* e) const {
      std::copy_n(x, pointers, e->px);
      std::copy_n(y, pointers, e->py);
    }
  } seen_[2], made_;
  static constexpr int64_t kMs = 1000000;
  static constexpr int64_t kLeastBehind = 5 * kMs, kMostBehind = 16 * kMs, kMostAhead = 8 * kMs;  // (InputConsumer: 5, 8)
  int64_t behind_ = kLeastBehind;
  int64_t missed_ = 0;  // how old the newest place was at a frame since then
  jint seq_ = 0;
  bool web_kept_ = false;  // the page under the current touches was told that they aren't its
  // Keys, by (device, key code): down; the one that repeats; dispatched and not finished, by
  // sequence number; those that act as another key (its code, and its meta state << 32).
  std::map<std::pair<int, int>, TouchEvent> down_;
  TouchEvent held_;
  std::map<int, TouchEvent> unfinished_;
  std::map<std::pair<int, int>, jlong> fallback_;
};

// ---- windows: frames, z-order, focus, touch routing, composition --------------------------
//
// WindowManagerImpl (services) computes each window's frame and z-order as WMS does and reports
// them here (nativeSetWindow). The visible windows' frames are composed in z-order, with
// FLAG_DIM_BEHIND dimming, into one display-size image for the host. Touches go to the window
// under the finger (or to a touch-modal window), keys and text to the focused window.

constexpr int kFlagDimBehind = 0x2, kFlagNotFocusable = 0x8, kFlagNotTouchable = 0x10,
              kFlagNotTouchModal = 0x20, kFlagWatchOutsideTouch = 0x40000;

struct HostWindow {
  int id = 0;
  Layer* layer = nullptr;
  andropkg_graphics::LayerRef held;    // (it)
  InputReceiver* receiver = nullptr;
  int fx = 0, fy = 0, fw = 0, fh = 0;  // frame (input, window coordinates' origin)
  int sx = 0, sy = 0;                  // surface origin (frame minus surface insets)
  int z = 0, flags = 0;
  float dim = 0;
  bool visible = false;
  bool placed = false;  // nativeSetWindow called at least once
  int turn = 0;         // gTurn when it was last placed
};

std::map<int, HostWindow> gWindows;            // by window id (InputChannel.mPtr)
std::vector<InputReceiver*> gOrphanReceivers;  // windows not added through WindowManagerImpl
InputReceiver* gFocused = nullptr;
int gTouchTarget = -1;  // the window that owns the current gesture
std::vector<uint32_t> gScreen;

// The display: as the windows are laid out for it, and as it is shown. When it is turned, the
// last picture stays until every window shown has been drawn for the new size (gTurning), and
// then until the host's screen has turned (gHostTurning).
struct DisplaySize {
  int w = 0, h = 0, rotation = 0;
} gDisplay, gShown;
int gTurn = 0;
bool gTurning = false, gHostTurning = false;
std::atomic<int> gDeviceRotation{0};
std::vector<TouchEvent> gHostEvents;  // about the host, for the next window there is (none now)

std::vector<HostWindow*> VisibleTopDownLocked() {
  std::vector<HostWindow*> v;
  for (auto& [id, w] : gWindows) {
    if (w.placed && w.visible) v.push_back(&w);
  }
  std::sort(v.begin(), v.end(), [](HostWindow* a, HostWindow* b) { return a->z > b->z; });
  return v;
}

// Web pages below the display's picture (web_layers.h).
struct WebLayer {
  Layer* window;
  andropkg_graphics::WebRect at;
  std::vector<andropkg_graphics::WebRect> covers;
};
std::map<void*, WebLayer> gWebs;  // by the page's view

// Where the window (its surface's picture has holes there) shows web pages: nothing is behind.
void ClearWebsLocked(SkCanvas* canvas, const HostWindow* w) {
  for (auto& [view, l] : gWebs) {
    if (l.window != w->layer) continue;
    canvas->save();
    canvas->clipIRect(SkIRect::MakeLTRB(l.at.left, l.at.top, l.at.right, l.at.bottom));
    canvas->clear(SK_ColorTRANSPARENT);
    canvas->restore();
  }
}

void* WebAt(float x, float y) {
  std::lock_guard<std::mutex> g(gWmLock);
  auto in = [&](const andropkg_graphics::WebRect& r) { return x >= r.left && x < r.right && y >= r.top && y < r.bottom; };
  for (HostWindow* w : VisibleTopDownLocked()) {  // the window that InjectTouch finds
    if (!w->receiver || (w->flags & kFlagNotTouchable)) continue;
    bool inside = x >= w->fx && x < w->fx + w->fw && y >= w->fy && y < w->fy + w->fh;
    if (!inside && (w->flags & (kFlagNotTouchModal | kFlagNotFocusable))) continue;
    for (auto& [view, l] : gWebs) {
      if (l.window != w->layer || !in(l.at) || std::any_of(l.covers.begin(), l.covers.end(), in)) continue;
      return view;
    }
    return nullptr;
  }
  return nullptr;
}

// The top visible focusable window gets focus, as InputDispatcher would give it.
void UpdateFocusLocked() {
  InputReceiver* f = nullptr;
  for (HostWindow* w : VisibleTopDownLocked()) {
    if (w->receiver && !(w->flags & kFlagNotFocusable)) {
      f = w->receiver;
      break;
    }
  }
  if (f == nullptr && !gOrphanReceivers.empty()) f = gOrphanReceivers.back();
  if (f == gFocused) return;
  TouchEvent e;
  e.kind = TouchEvent::kFocus;
  if (gFocused) {
    e.action = 0;
    gFocused->Post(e);
  }
  gFocused = f;
  if (f) {
    e.action = 1;
    f->Post(e);
  }
}

// The layers with a picture or a color in a window, bottom first: a SurfaceView's, and those that
// apps make with SurfaceControl.
struct ChildLayer {
  std::vector<Layer*> path;  // from the one in the window's layer down to it
  float alpha;
  bool below;  // the window's own picture
};
class LayerTree {
 public:
  explicit LayerTree(Layer* window) : window_(window) {
    for (Layer* l : gLayers) {
      Layer* on = l->relativeTo ? l->relativeTo : l->parent;
      if (on != nullptr && l != window) over_[on].push_back(l);
    }
    Visit(window, 0);
  }
  std::vector<ChildLayer> Take() { return std::move(out_); }

 private:
  void Visit(Layer* l, int depth) {
    auto it = over_.find(l);
    if (it == over_.end() || depth > 32) return Add(l);
    std::vector<Layer*> kids = std::move(it->second);
    std::sort(kids.begin(), kids.end(), [](Layer* a, Layer* b) { return a->z != b->z ? a->z < b->z : a->id < b->id; });
    size_t i = 0;
    for (; i < kids.size() && kids[i]->z < 0; i++) Visit(kids[i], depth + 1);
    Add(l);
    for (; i < kids.size(); i++) Visit(kids[i], depth + 1);
  }
  void Add(Layer* l) {
    if (l == window_) {
      below_ = false;
      return;
    }
    if ((l->surface == nullptr || l->surface->frames == 0) && l->color.fA <= 0) return;
    ChildLayer c{{}, 1, below_};
    for (Layer* p = l; p != window_; p = p->parent) {
      if (p == nullptr || p->hidden || c.path.size() > 32) return;
      c.alpha *= p->alpha;
      c.path.push_back(p);
    }
    if (c.alpha <= 0) return;
    std::reverse(c.path.begin(), c.path.end());
    out_.push_back(std::move(c));
  }

  Layer* window_;
  std::map<Layer*, std::vector<Layer*>> over_;
  std::vector<ChildLayer> out_;
  bool below_ = true;
};

// `window`: its picture's place on the display.
void DrawChildLocked(SkCanvas* canvas, const ChildLayer& c, const SkRect& window) {
  canvas->save();
  canvas->translate(window.fLeft, window.fTop);
  canvas->clipRect(SkRect::MakeWH(window.width(), window.height()));
  for (Layer* p : c.path) {
    canvas->translate(p->x, p->y);
    if (p->matrix[0] != 1 || p->matrix[1] != 0 || p->matrix[2] != 0 || p->matrix[3] != 1) {
      canvas->concat(SkMatrix::MakeAll(p->matrix[0], p->matrix[1], 0, p->matrix[2], p->matrix[3], 0, 0, 0, 1));
    }
    if (p->cropped || (p->cornerRadius > 0 && p->placed)) {
      SkRect bounds = SkRect::Make(p->cropped ? p->crop : p->destination);
      if (p->cornerRadius > 0) canvas->clipRRect(SkRRect::MakeRectXY(bounds, p->cornerRadius, p->cornerRadius), true);
      else canvas->clipRect(bounds);
    }
    if (p->placed && p != c.path.back()) canvas->translate(p->destination.fLeft, p->destination.fTop);
  }
  Layer* l = c.path.back();
  if (l->color.fA > 0) {
    SkColor4f color = l->color;
    color.fA *= c.alpha;
    canvas->drawColor(color);
  }
  WindowSurface* s = l->surface;
  if (s != nullptr && s->frames > 0) {
    std::lock_guard<std::mutex> g(s->lock);
    sk_sp<SkImage> image = s->gpuFrame;  // drawn through the GPU (Surface.lockCanvas)
    if (!image && s->drawnW > 0 && s->pixels.size() >= static_cast<size_t>(s->drawnW) * s->drawnH) {
      SkBitmap bm;
      bm.installPixels(SkImageInfo::Make(s->drawnW, s->drawnH, kRGBA_8888_SkColorType, kPremul_SkAlphaType),
                       s->pixels.data(), static_cast<size_t>(s->drawnW) * 4);
      bm.setImmutable();
      image = bm.asImage();
    }
    if (image) {
      SkPaint paint;
      paint.setAlphaf(c.alpha);
      WindowSurface::Placement p = s->placement;
      if (p.device) p.rotation = (p.rotation + (p.mirror ? 90 : 270) * gShown.rotation) % 360;
      SkISize size = p.src.isEmpty() ? SkISize::Make(s->drawnW, s->drawnH) : p.src.roundOut().size();
      if (l->buffer && p.rotation % 180 != 0) size = {size.fHeight, size.fWidth};
      DrawPlaced(canvas, image, p, l->placed ? SkRect::Make(l->destination) : SkRect::Make(size), &paint);
    }
  }
  canvas->restore();
}

void ComposeLocked();

void ShowTurnedLocked() {
  gTurning = false;
  gShown = gDisplay;
  auto listener = gTurnListener.load();
  if (listener == nullptr) return ComposeLocked();
  gHostTurning = true;
  listener(gShown.rotation, gShown.w, gShown.h);
  std::thread([turn = gTurn] {  // a host that does not turn must not stop the picture
    usleep(700 * 1000);
    std::lock_guard<std::mutex> g(gWmLock);
    if (!gHostTurning || turn != gTurn) return;
    gHostTurning = false;
    ComposeLocked();
  }).detach();
}

bool DrawnForTurnLocked() {
  bool any = false;
  for (HostWindow* w : VisibleTopDownLocked()) {
    WindowSurface* s = w->layer ? w->layer->surface : nullptr;
    if (s == nullptr || w->turn != gTurn) return false;
    std::lock_guard<std::mutex> g(s->lock);
    if (s->frames == 0 || s->drawnW != s->width || s->drawnH != s->height) return false;
    any = true;
  }
  return any;
}

void HostTurned() {
  std::lock_guard<std::mutex> g(gWmLock);
  if (!gHostTurning) return;
  gHostTurning = false;
  ComposeLocked();
}

uint64_t gComposed = 0;

void ComposeLocked() {
  gComposed++;
  if (gTurning) {
    if (DrawnForTurnLocked()) ShowTurnedLocked();
    return;
  }
  if (gHostTurning) return;
  const int gDisplayW = gShown.w, gDisplayH = gShown.h;
  std::vector<HostWindow*> drawn;
  for (HostWindow* w : VisibleTopDownLocked()) {
    if (w->layer && w->layer->surface && w->layer->surface->frames > 0) drawn.push_back(w);
  }
  if (drawn.empty() || gDisplayW <= 0 || gDisplayH <= 0) return;
  std::reverse(drawn.begin(), drawn.end());  // bottom first
  std::map<HostWindow*, std::vector<ChildLayer>> children;
  bool anyChildren = false;
  float hz = 0;
  auto votes = [&hz](Layer* l) {
    hz = std::max({hz, l->frameRate, l->surface ? l->surface->frameRate.load() : 0.f});
  };
  for (HostWindow* w : drawn) {
    children[w] = LayerTree(w->layer).Take();
    anyChildren |= !children[w].empty();
    votes(w->layer);
    for (const ChildLayer& c : children[w]) votes(c.path.back());
  }
  andropkg_vsync::SetSurfaceRate(hz);
  if (!gHostVisible) return;  // (nobody looks, and iOS lets no app use the GPU)
  if (andropkg_gpu::Enabled()) {
    std::lock_guard<andropkg_gpu::Lock> gpuLock(andropkg_gpu::Mutex());
    // A copy in memory only when someone looks at it: no layer (the Mac), tests, test taps, and
    // the first frame when the runner wants to check it.
    static uint64_t shown = 0;
    static const bool keepFrames = TestsLook() || getenv("ANDROPKG_TEST_TAP") || getenv("ANDROPKG_FRAME_PNG");
    static const bool keepFirst = getenv("ANDROPKG_KEEP_FRAME") != nullptr;
    const bool first = shown++ == 0;
    bool readback = !andropkg_gpu::PresentsToLayer() || keepFrames || (first && keepFirst);
    SkCanvas* canvas = andropkg_gpu::BeginFrame(gDisplayW, gDisplayH, readback);
    if (canvas != nullptr) {
      canvas->clear(SK_ColorBLACK);
      for (HostWindow* w : drawn) {
        if (w->dim > 0) canvas->drawColor(SkColorSetARGB(static_cast<U8CPU>(w->dim * 255), 0, 0, 0));
        ClearWebsLocked(canvas, w);
        const std::vector<ChildLayer>& kids = children[w];
    const SkRect at = SkRect::MakeXYWH(w->sx, w->sy, w->layer->surface->drawnW, w->layer->surface->drawnH);
        for (const ChildLayer& c : kids) {
          if (c.below) DrawChildLocked(canvas, c, at);
        }
        WindowSurface* s = w->layer->surface;
        {
          std::lock_guard<std::mutex> g(s->lock);
          if (s->gpuFrame && (s->gpuFrame->width() != s->drawnW || s->gpuFrame->height() != s->drawnH)) {
            canvas->drawImageRect(s->gpuFrame, SkRect::MakeXYWH(w->sx, w->sy, s->drawnW, s->drawnH),  // (drawn by OpenGL at another size)
                                  SkSamplingOptions(SkFilterMode::kLinear));
          } else if (s->gpuFrame) {
            canvas->drawImage(s->gpuFrame, w->sx, w->sy);
          } else if (s->drawnW > 0 && s->pixels.size() >= static_cast<size_t>(s->drawnW) * s->drawnH) {
            SkBitmap bm;
            bm.installPixels(SkImageInfo::Make(s->drawnW, s->drawnH, kRGBA_8888_SkColorType, kPremul_SkAlphaType),
                             s->pixels.data(), static_cast<size_t>(s->drawnW) * 4);
            canvas->drawImage(bm.asImage(), w->sx, w->sy);
          }
        }
        for (const ChildLayer& c : kids) {
          if (!c.below) DrawChildLocked(canvas, c, at);
        }
      }
      if (readback) gScreen.assign(static_cast<size_t>(gDisplayW) * gDisplayH, 0);
      andropkg_gpu::EndFrame(readback ? gScreen.data() : nullptr);
      if (readback) {
        Present(gScreen.data(), gDisplayW, gDisplayH, gDisplayW * 4);
        if (andropkg_gpu::PresentsToLayer() && !keepFrames) std::vector<uint32_t>().swap(gScreen);
      } else {
        if (FrameSink sink = first ? gSink.load() : nullptr) sink(nullptr, gDisplayW, gDisplayH, 0, gSinkCtx);
        if (TestsEnabled()) MaybeStartTests();
      }
      return;
    }
  }
  if (drawn.size() == 1 && !anyChildren && drawn[0]->dim == 0 && drawn[0]->sx == 0 && drawn[0]->sy == 0) {
    WindowSurface* s = drawn[0]->layer->surface;
    std::lock_guard<std::mutex> g(s->lock);
    if (s->drawnW == gDisplayW && s->drawnH == gDisplayH) {  // one full-screen window: as is
      Present(s->pixels.data(), s->drawnW, s->drawnH, s->drawnW * 4);
      return;
    }
  }
  gScreen.assign(static_cast<size_t>(gDisplayW) * gDisplayH, 0xff000000u);  // opaque black
  SkImageInfo info = SkImageInfo::Make(gDisplayW, gDisplayH, kRGBA_8888_SkColorType, kPremul_SkAlphaType);
  std::unique_ptr<SkCanvas> canvas = SkCanvas::MakeRasterDirect(info, gScreen.data(), gDisplayW * 4);
  for (HostWindow* w : drawn) {
    if (w->dim > 0) canvas->drawColor(SkColorSetARGB(static_cast<U8CPU>(w->dim * 255), 0, 0, 0));
    ClearWebsLocked(canvas.get(), w);
    const std::vector<ChildLayer>& kids = children[w];
    const SkRect at = SkRect::MakeXYWH(w->sx, w->sy, w->layer->surface->drawnW, w->layer->surface->drawnH);
    for (const ChildLayer& c : kids) {  // below the window: seen through the hole it punches
      if (c.below) DrawChildLocked(canvas.get(), c, at);
    }
    {
      WindowSurface* s = w->layer->surface;
      std::lock_guard<std::mutex> g(s->lock);
      if (s->drawnW > 0 && s->pixels.size() >= static_cast<size_t>(s->drawnW) * s->drawnH) {
        SkBitmap bm;
        bm.installPixels(SkImageInfo::Make(s->drawnW, s->drawnH, kRGBA_8888_SkColorType, kPremul_SkAlphaType),
                         s->pixels.data(), static_cast<size_t>(s->drawnW) * 4);
        bm.setImmutable();
        canvas->drawImage(bm.asImage(), w->sx, w->sy);
      }
    }
    for (const ChildLayer& c : kids) {
      if (!c.below) DrawChildLocked(canvas.get(), c, at);
    }
  }
  Present(gScreen.data(), gDisplayW, gDisplayH, gDisplayW * 4);
}

// ---- layers and transactions (layers.h) ----------------------------------------------------

// What was drawn into a surface that no layer shows any more: a window's buffers are large. (The
// surface itself stays: whoever draws into it may outlive the layer.)
void Empty(WindowSurface* s) {
  std::lock_guard<andropkg_gpu::Lock> gpu(andropkg_gpu::Mutex());
  std::lock_guard<std::mutex> g(s->lock);
  s->gpuFrame.reset();
  s->videoImage.reset();
  s->gpu.reset();
  s->SetVideoBuffer(nullptr);
  std::vector<uint32_t>().swap(s->pixels);
  s->drawnW = s->drawnH = 0;
  s->frames = 0;
}

// Takes `l`, which nobody holds and nothing shows, out, with those that were only in it.
void RemoveLocked(Layer* l, std::vector<Layer*>* dead) {
  gLayers.erase(l);
  dead->push_back(l);
  for (Layer* c : std::vector<Layer*>(gLayers.begin(), gLayers.end())) {
    if (gLayers.count(c) == 0) continue;
    if (l->surface != nullptr && c->surface == l->surface) l->surface = nullptr;  // (still in use)
    if (c->relativeTo == l) c->relativeTo = nullptr;
    if (c->parent != l) continue;
    c->parent = nullptr;
    if (c->refs == 0) RemoveLocked(c, dead);
  }
}

// The buffer that a transaction gave the layer becomes its surface's frame. (gWmLock)
void ShowBufferLocked(Layer* l, Dropped* dropped) {
  l->bufferChanged = false;
  WindowSurface* s = l->Surface();
  AHardwareBuffer_Desc d = {};
  sk_sp<SkImage> image;
  std::vector<uint32_t> pixels;
  if (l->buffer) {
    AHardwareBuffer_describe(l->buffer, &d);
    bool alpha = !l->opaque && d.format != AHARDWAREBUFFER_FORMAT_R8G8B8X8_UNORM &&
                 d.format != AHARDWAREBUFFER_FORMAT_R5G6B5_UNORM;
    image = andropkg_gpu::ImageFromSurface(andropkg_hardware_buffer_surface(l->buffer), alpha);
    if (!image) {
      pixels.resize(static_cast<size_t>(d.width) * d.height);
      if (!andropkg_hardware_buffer_read_rgba(l->buffer, pixels.data(), d.width * size_t{4})) d.width = d.height = 0;
      if (!alpha) {
        for (uint32_t& p : pixels) p |= 0xFF000000u;
      }
    }
  }
  std::lock_guard<std::mutex> g(s->lock);
  dropped->Take(s);
  s->Drawn();
  s->gpuFrame = std::move(image);
  s->pixels = std::move(pixels);
  s->drawnW = static_cast<int>(d.width);
  s->drawnH = static_cast<int>(d.height);
  if (d.width == 0) s->frames = 0;
  if (!l->source.isEmpty()) s->placement.src = SkRect::Make(l->source);
  // Flips, then a quarter turn, as Android has them; here a turn, then a horizontal flip.
  constexpr int kFlipH = 1, kFlipV = 2, kTurn90 = 4;
  bool h = l->transform & kFlipH, v = l->transform & kFlipV;
  int turn = l->transform & kTurn90 ? 90 : 0;
  s->placement.mirror = h != v;
  s->placement.rotation = ((h != v ? -turn : turn) + (v ? 180 : 0) + 360) % 360;
}

// Shows what has changed with the window's frame that is on its way, or without it.
void ComposeSoonLocked() {
  uint64_t at = gComposed;
  dispatch_after(dispatch_time(DISPATCH_TIME_NOW, 25 * NSEC_PER_MSEC),
                 dispatch_get_global_queue(QOS_CLASS_USER_INTERACTIVE, 0), ^{
                   std::lock_guard<std::mutex> g(gWmLock);
                   if (gComposed == at) ComposeLocked();
                 });
}

}  // namespace

namespace andropkg_graphics {

WindowSurface* Layer::Surface() {
  if (!surface) {
    surface = new WindowSurface;
    surface->width = width;
    surface->height = height;
    surface->opaque = opaque || parent == nullptr;
  }
  return surface;
}

LayerRef::LayerRef(Layer* l) : l_(l) {
  if (l) Acquire(l);
}
LayerRef::~LayerRef() {
  if (l_) Release(l_);
}

Layer* NewLayer(const char* name, Layer* parent, int width, int height) {
  auto* l = new Layer;
  l->name = name;
  l->width = width;
  l->height = height;
  l->parent = parent;
  std::lock_guard<std::mutex> g(gWmLock);
  static uint64_t next = 0;
  l->id = ++next;
  gLayers.insert(l);
  return l;
}

Layer* NewLayerOn(void* window, const char* name) {
  LayerRef parent;
  {
    std::lock_guard<std::mutex> g(gWmLock);
    for (Layer* l : gLayers) {
      if (l->surface == window) parent = LayerRef(l);
    }
  }
  return parent.get() ? NewLayer(name, parent.get(), 0, 0) : nullptr;
}

void Resize(Layer* l, int width, int height) {
  std::lock_guard<std::mutex> g(gWmLock);
  l->width = width;
  l->height = height;
  WindowSurface* s = l->Surface();
  std::lock_guard<std::mutex> sg(s->lock);
  s->width = width;
  s->height = height;
}

void Acquire(Layer* l) { l->refs++; }

static dispatch_queue_t Listeners() {
  static dispatch_queue_t queue = dispatch_queue_create("andropkg.transactions", DISPATCH_QUEUE_SERIAL);
  return queue;
}

void Release(Layer* l) {
  if (tDrawing) {  // (this thread has the GPU: whoever has the window manager may wait for it)
    dispatch_async(Listeners(), ^{ Release(l); });
    return;
  }
  if (--l->refs > 0) return;
  std::vector<Layer*> dead;
  {
    std::lock_guard<std::mutex> g(gWmLock);
    if (gLayers.count(l) != 0 && l->refs == 0 && l->parent == nullptr) RemoveLocked(l, &dead);
  }
  for (Layer* d : dead) {
    if (d->surface) Empty(d->surface);
    if (d->buffer) AHardwareBuffer_release(d->buffer);
    if (d->onRelease) d->released.push_back(std::move(d->onRelease));
    for (auto& f : d->released) {
      andropkg_gpu::WhenDone([f = std::move(f)] { dispatch_async(Listeners(), ^{ f(); }); });
    }
    delete d;
  }
}

void Transaction::Merge(Transaction* other) {
  auto move = [](auto* to, auto* from) {
    to->insert(to->end(), std::make_move_iterator(from->begin()), std::make_move_iterator(from->end()));
    from->clear();
  };
  move(&changes, &other->changes);
  move(&fences, &other->fences);
  move(&committed, &other->committed);
  move(&completed, &other->completed);
  presentTime = std::max(presentTime, std::exchange(other->presentTime, 0));
}

void Transaction::Clear() {
  for (int fd : std::exchange(fences, {})) close(fd);
  changes.clear();
  committed.clear();
  completed.clear();
  presentTime = 0;
}

void Apply(Transaction* t, bool compose) {
  auto now = std::make_shared<Transaction>();
  now->Merge(t);
  if (now->changes.empty() && now->committed.empty() && now->completed.empty()) return;
  if (tDrawing) {
    tDeferred.push_back(std::make_unique<Transaction>());
    tDeferred.back()->Merge(now.get());
    return;
  }
  RenderThread::Get().AfterTransactions();
  for (int fd : now->fences) {
    pollfd p = {fd, POLLIN, 0};
    if (poll(&p, 1, 3000) == 0) ALOGW("a surface transaction's fence did not signal");
  }
  auto stats = std::make_shared<TransactionStats>();
  std::vector<std::function<void()>> released;
  {
    Dropped dropped;
    std::lock_guard<std::mutex> g(gWmLock);
    bool changed = false;
    for (auto& c : now->changes) {
      Layer* l = c.layer.get();
      changed |= c.make(l);
      if (std::find(stats->layers.begin(), stats->layers.end(), l) == stats->layers.end()) stats->layers.push_back(l);
    }
    for (Layer* l : stats->layers) {
      if (l->surface) l->surface->opaque = l->opaque || l->parent == nullptr;
      if (l->bufferChanged) ShowBufferLocked(l, &dropped);
      for (auto& f : std::exchange(l->released, {})) released.push_back(std::move(f));
    }
    if (changed && compose) ComposeLocked();
    else if (changed) ComposeSoonLocked();
    stats->latchTime = systemTime(SYSTEM_TIME_MONOTONIC);
  }
  // (`now` keeps the layers for them.)
  if (!now->committed.empty()) {
    dispatch_async(Listeners(), ^{
      for (auto& f : now->committed) f(*stats);
    });
  }
  if (now->completed.empty() && released.empty()) return;
  andropkg_gpu::WhenDone([now, stats, released = std::move(released)] {
    dispatch_async(Listeners(), ^{
      for (auto& f : now->completed) f(*stats);
      for (auto& f : released) f();
    });
  });
}

}  // namespace andropkg_graphics

namespace {

void NotifyTexture(WindowSurface* s);

void PostFrame(WindowSurface* s) {
  if (s->isConsumer) {  // an ImageReader's or an encoder's, drawn on the CPU (lockCanvas, ANativeWindow)
    std::vector<uint32_t> pixels;
    int w, h;
    int64_t t;
    {
      std::lock_guard<std::mutex> g(s->lock);
      pixels = s->pixels;
      w = s->drawnW;
      h = s->drawnH;
      t = s->timestampNs;
    }
    if (w > 0 && h > 0 && pixels.size() >= static_cast<size_t>(w) * h) {
      s->Consume({nullptr, pixels.data(), nullptr, 0, w, h, t});
    }
    return;
  }
  if (s->texture) {  // a SurfaceTexture's buffer: no window shows it
    NotifyTexture(s);
    return;
  }
  std::lock_guard<std::mutex> g(gWmLock);
  bool anyPlaced = false;
  for (auto& [id, w] : gWindows) {
    if (!w.placed) continue;
    anyPlaced = true;
    if (w.layer && w.layer->surface == s) {
      if (w.visible) ComposeLocked();
      return;
    }
  }
  if (anyPlaced) {  // a child layer's frame (SurfaceView)
    for (Layer* l : gLayers) {
      if (l->surface == s) {
        ComposeLocked();
        return;
      }
    }
  }
  if (!anyPlaced) {  // no window manager: show the surface as it is
    std::lock_guard<std::mutex> sg(s->lock);
    Present(s->pixels.data(), s->drawnW, s->drawnH, s->drawnW * 4);
  }
}

// WindowManagerImpl.nativeSetWindow(...): a window's frame, surface, z-order and flags.
void wm_setWindow(JNIEnv*, jclass, jint id, jlong sc, jint fx, jint fy, jint fw, jint fh, jint sx, jint sy,
                  jint sw, jint sh, jint z, jint flags, jfloat dim, jboolean visible) {
  andropkg_graphics::LayerRef before;  // (let go of without the lock)
  std::lock_guard<std::mutex> g(gWmLock);
  HostWindow& w = gWindows[id];
  w.id = id;
  bool wasShown = w.placed && w.visible;
  if (sc != 0) {
    if (w.layer != Ptr<Layer>(sc)) {
      w.layer = Ptr<Layer>(sc);
      before = std::exchange(w.held, andropkg_graphics::LayerRef(w.layer));
    }
    w.layer->width = sw;
    w.layer->height = sh;
    WindowSurface* s = w.layer->Surface();
    std::lock_guard<std::mutex> sg(s->lock);
    s->width = sw;  // the window's next frame is drawn at its new size
    s->height = sh;
  }
  w.fx = fx, w.fy = fy, w.fw = fw, w.fh = fh, w.sx = sx, w.sy = sy;
  w.z = z;
  w.flags = flags;
  w.dim = (flags & kFlagDimBehind) ? dim : 0;
  w.visible = visible;
  w.placed = true;
  w.turn = gTurn;
  UpdateFocusLocked();
  if (wasShown || visible) ComposeLocked();
}

// WindowManagerImpl.nativeSetOrder: all windows, the topmost last.
void wm_setOrder(JNIEnv* env, jclass, jintArray jids) {
  std::vector<jint> ids(static_cast<size_t>(env->GetArrayLength(jids)));
  env->GetIntArrayRegion(jids, 0, static_cast<jsize>(ids.size()), ids.data());
  std::lock_guard<std::mutex> g(gWmLock);
  auto shown = [] {
    std::vector<int> v;
    for (HostWindow* w : VisibleTopDownLocked()) v.push_back(w->id);
    return v;
  };
  const std::vector<int> before = shown();
  for (size_t i = 0; i < ids.size(); i++) {
    auto it = gWindows.find(ids[i]);
    if (it != gWindows.end()) it->second.z = static_cast<int>(i);
  }
  if (shown() == before) return;
  UpdateFocusLocked();
  ComposeLocked();
}

// WindowManagerImpl.nativeSetDisplay: the display has this size and rotation now.
void wm_setDisplay(JNIEnv*, jclass, jint w, jint h, jint rotation) {
  std::lock_guard<std::mutex> g(gWmLock);
  bool first = gShown.w == 0, flipped = gShown.w == w && gShown.h == h;
  gDisplay = {w, h, rotation};
  gTurn++;
  if (first && rotation == 0) {
    gShown = gDisplay;
  } else if (first || (flipped && !gTurning)) {  // nothing has another size
    ShowTurnedLocked();
  } else {
    gTurning = true;
  }
}

// nativeDisplayDrawn: long enough waited for the windows.
void wm_displayDrawn(JNIEnv*, jclass) {
  std::lock_guard<std::mutex> g(gWmLock);
  if (!gTurning) return;
  ALOGW("andropkg: a window was not drawn for the turned display");
  ShowTurnedLocked();
}

jint wm_deviceRotation(JNIEnv*, jclass) { return gDeviceRotation.load(); }

void wm_setFrameRate(JNIEnv*, jclass, jfloat hz) { andropkg_vsync::SetRate(hz); }

void wm_removeWindow(JNIEnv*, jclass, jint id) {
  andropkg_graphics::LayerRef before;
  std::lock_guard<std::mutex> g(gWmLock);
  auto it = gWindows.find(id);
  if (it == gWindows.end()) return;
  bool wasShown = it->second.placed && it->second.visible;
  if (it->second.receiver) gOrphanReceivers.erase(
      std::remove(gOrphanReceivers.begin(), gOrphanReceivers.end(), it->second.receiver), gOrphanReceivers.end());
  before = std::move(it->second.held);
  gWindows.erase(it);
  if (gTouchTarget == id) gTouchTarget = -1;
  UpdateFocusLocked();
  if (wasShown) ComposeLocked();
}

extern "C" void andropkg_media_bind_services(JNIEnv* env);  // runtime/media/audio_track.mm
extern "C" void andropkg_register_webview(JNIEnv* env, jclass cls);  // runtime/webview/wkwebview.mm

}  // namespace

void andropkg_graphics::RegisterWindowManager(void* jniEnv) {
  static std::atomic<bool> done{false};
  if (done.load()) return;
  auto* env = static_cast<JNIEnv*>(jniEnv);
  andropkg_media_bind_services(env);  // MediaSession -> host Now Playing
  InitIme(env);
  jclass c = LoadServicesClass(env, "dev.andropkg.system.WindowManagerImpl");
  if (c == nullptr) return;  // not running under andropkg's services
  static const JNINativeMethod kMethods[] = {
      {"nativeSetWindow", "(IJIIIIIIIIIIFZ)V", reinterpret_cast<void*>(wm_setWindow)},
      {"nativeRemoveWindow", "(I)V", reinterpret_cast<void*>(wm_removeWindow)},
      {"nativeSetOrder", "([I)V", reinterpret_cast<void*>(wm_setOrder)},
      {"nativeSetDisplay", "(III)V", reinterpret_cast<void*>(wm_setDisplay)},
      {"nativeDisplayDrawn", "()V", reinterpret_cast<void*>(wm_displayDrawn)},
      {"nativeDeviceRotation", "()I", reinterpret_cast<void*>(wm_deviceRotation)},
      {"nativeSetFrameRate", "(F)V", reinterpret_cast<void*>(wm_setFrameRate)},
  };
  if (env->RegisterNatives(c, kMethods, sizeof kMethods / sizeof *kMethods) == JNI_OK) {
    done = true;
  } else {
    env->ExceptionClear();
  }
  env->DeleteLocalRef(c);
  // android.webkit.WebView on WKWebView (runtime/webview, iOS).
  if (jclass wk = LoadServicesClass(env, "dev.andropkg.system.webview.WkWebView")) {
    andropkg_register_webview(env, wk);
    env->DeleteLocalRef(wk);
  }
}

namespace {

jlong ier_init(JNIEnv* env, jclass, jobject receiverWeak, jobject inputChannel, jobject messageQueue) {
  android::sp<android::MessageQueue> mq = android::android_os_MessageQueue_getMessageQueue(env, messageQueue);
  if (mq == nullptr) {
    jniThrowRuntimeException(env, "MessageQueue is not initialized.");
    return 0;
  }
  auto* r = new InputReceiver(env, receiverWeak, mq);
  r->incStrong(nullptr);
  int id = inputChannel ? static_cast<int>(env->GetLongField(inputChannel, gInput.channelPtr)) : 0;
  std::lock_guard<std::mutex> g(gWmLock);
  if (id > 0) {
    gWindows[id].id = id;
    gWindows[id].receiver = r;
  } else {
    gOrphanReceivers.push_back(r);
  }
  for (const TouchEvent& e : gHostEvents) r->Post(e);
  gHostEvents.clear();
  UpdateFocusLocked();
  return reinterpret_cast<jlong>(r);
}

void ier_dispose(JNIEnv*, jclass, jlong ptr) {
  auto* r = reinterpret_cast<InputReceiver*>(ptr);
  std::lock_guard<std::mutex> g(gWmLock);
  for (auto& [id, w] : gWindows) {
    if (w.receiver == r) w.receiver = nullptr;
  }
  gOrphanReceivers.erase(std::remove(gOrphanReceivers.begin(), gOrphanReceivers.end(), r), gOrphanReceivers.end());
  if (gFocused == r) gFocused = nullptr;
  UpdateFocusLocked();
}

void ier_finishInputEvent(JNIEnv* env, jclass, jlong ptr, jint seq, jboolean handled) {
  reinterpret_cast<InputReceiver*>(ptr)->Finished(env, seq, handled);
}

jboolean ier_consumeBatched(JNIEnv* env, jclass, jlong ptr, jlong frame) {
  return reinterpret_cast<InputReceiver*>(ptr)->Consume(env, frame);
}

// A touch by one finger, a mouse or a stylus.
void InjectTouch(TouchEvent e) {
  int action = e.action;
  e.web = gTouchingWeb;
  float x = e.px[0] = e.x, y = e.py[0] = e.y;
  if (e.timeNs == 0) e.timeNs = systemTime(SYSTEM_TIME_MONOTONIC);
  std::lock_guard<std::mutex> g(gWmLock);
  if (action == 0 /* DOWN */) {
    gTouchTarget = -1;
    for (HostWindow* w : VisibleTopDownLocked()) {
      if (!w->receiver || (w->flags & kFlagNotTouchable)) continue;
      bool inside = x >= w->fx && x < w->fx + w->fw && y >= w->fy && y < w->fy + w->fh;
      // A focusable window without FLAG_NOT_TOUCH_MODAL takes touches outside it too.
      bool modal = !(w->flags & (kFlagNotTouchModal | kFlagNotFocusable));
      if (inside || modal) {
        gTouchTarget = w->id;
        break;
      }
      if (w->flags & kFlagWatchOutsideTouch) {  // e.g. a PopupWindow: dismiss on outside taps
        TouchEvent o = e;
        o.action = 4;  // ACTION_OUTSIDE
        o.ox = static_cast<float>(w->fx);
        o.oy = static_cast<float>(w->fy);
        w->receiver->Post(o);
      }
    }
  }
  InputReceiver* r = nullptr;
  auto it = gWindows.find(gTouchTarget);
  if (it != gWindows.end() && it->second.receiver) {
    r = it->second.receiver;
    e.ox = static_cast<float>(it->second.fx);
    e.oy = static_cast<float>(it->second.fy);
  } else if (gWindows.empty() && !gOrphanReceivers.empty()) {
    r = gOrphanReceivers.back();
  }
  static const bool debug = getenv("ANDROPKG_DEBUG_INPUT") != nullptr;
  if (debug) ALOGI("input: touch %d at %.0f,%.0f -> window %d%s", action, x, y, gTouchTarget, r ? "" : " (dropped)");
  if (r) r->Post(e);
  if (action == 1 || action == 3) gTouchTarget = -1;
}

void InjectTouch(int action, float x, float y) {
  TouchEvent e;
  e.action = action;
  e.x = x;
  e.y = y;
  InjectTouch(e);
}

// ---- mouse or trackpad ----

int gHoverTarget = -1;   // the window under the pointer (while no button is down)
int gMouseButtons = 0;   // MotionEvent.BUTTON_*, as last sent

// The pointer moves over the windows (7), its wheel turns (8), it is gone (10).
void HoverLocked(TouchEvent e) {
  int target = -1;
  if (e.action != 10) {
    for (HostWindow* w : VisibleTopDownLocked()) {
      if (!w->receiver || (w->flags & kFlagNotTouchable)) continue;
      bool inside = e.x >= w->fx && e.x < w->fx + w->fw && e.y >= w->fy && e.y < w->fy + w->fh;
      if (inside || !(w->flags & (kFlagNotTouchModal | kFlagNotFocusable))) {
        target = w->id;
        break;
      }
    }
  }
  auto send = [&](int id, int action) {
    auto it = gWindows.find(id);
    if (it == gWindows.end() || !it->second.receiver) return;
    TouchEvent h = e;
    h.action = action;
    if (action != 8) h.axisCount = 0;
    h.ox = static_cast<float>(it->second.fx);
    h.oy = static_cast<float>(it->second.fy);
    it->second.receiver->Post(h);
  };
  if (target != gHoverTarget) {
    send(gHoverTarget, 10 /* ACTION_HOVER_EXIT */);
    send(target, 9 /* ACTION_HOVER_ENTER */);
    gHoverTarget = target;
  }
  if (e.action != 10) send(target, e.action);
}

// action: 0 pressed, 2 dragged (or another button), 1 released, 7 moved, 8 wheel (dx, dy: notches), 10 gone.
void InjectMouse(int action, float x, float y, int buttons, int meta, float dx, float dy) {
  TouchEvent e;
  e.device = kMouse;
  e.source = kSourceMouse;
  e.tool = 3;  // MotionEvent.TOOL_TYPE_MOUSE
  e.meta = meta;
  e.x = e.px[0] = x;
  e.y = e.py[0] = y;
  if (action >= 7) {
    e.action = action;
    e.pressure = 0;
    e.timeNs = systemTime(SYSTEM_TIME_MONOTONIC);
    if (action == 8) {
      e.axisCount = 2;
      e.axes[0] = {10 /* AXIS_HSCROLL */, dx};
      e.axes[1] = {9 /* AXIS_VSCROLL */, dy};
    }
    std::lock_guard<std::mutex> g(gWmLock);
    HoverLocked(e);
    return;
  }
  auto send = [&](int a, int state, int button = 0) {
    TouchEvent s = e;
    s.action = a;
    s.buttons = state;
    s.actionButton = button;
    InjectTouch(s);
  };
  int before = gMouseButtons;
  gMouseButtons = action == 1 || action == 3 ? 0 : std::max(buttons, 1);
  if (action == 0) {
    {
      std::lock_guard<std::mutex> g(gWmLock);
      TouchEvent h = e;
      h.action = 10;
      HoverLocked(h);
    }
    before = 0;
    send(0, gMouseButtons);
  }
  int state = before;
  for (int b = 1; b <= 0x10; b <<= 1) {
    if ((before ^ gMouseButtons) & b) {
      state ^= b;
      send(state & b ? 11 /* ACTION_BUTTON_PRESS */ : 12 /* ACTION_BUTTON_RELEASE */, state, b);
    }
  }
  if (action != 0) send(action, gMouseButtons);
}

// An Apple Pencil: pressure 0..1, tilt from upright, direction (radians, 0 is up).
void InjectStylus(int action, float x, float y, float pressure, float tilt, float orientation) {
  TouchEvent e;
  e.action = action;
  e.source = kSourceStylus | kSourceTouchscreen;
  e.tool = 2;  // MotionEvent.TOOL_TYPE_STYLUS
  e.x = x;
  e.y = y;
  e.pressure = pressure;
  e.axisCount = 2;
  e.axes[0] = {25 /* AXIS_TILT */, tilt};
  e.axes[1] = {8 /* AXIS_ORIENTATION */, orientation};
  InjectTouch(e);
}

// Fingers down now (multi-touch), by id, in the order they went down. Under gWmLock.
std::vector<std::pair<int, std::pair<float, float>>> gFingers;

void InjectPointer(int action, int id, float x, float y, int64_t timeNs) {
  auto find = [&]() {
    for (size_t i = 0; i < gFingers.size(); i++) if (gFingers[i].first == id) return (int)i;
    return -1;
  };
  {
    std::lock_guard<std::mutex> g(gWmLock);
    int index = find();
    bool first = action == 0 && gFingers.empty();
    bool last = (action == 1 && gFingers.size() <= 1) || action == 3;
    if (action == 0 && index < 0 && gFingers.size() < (size_t)TouchEvent::kMaxPointers) {
      gFingers.push_back({id, {x, y}});
      index = (int)gFingers.size() - 1;
    } else if (index >= 0) {
      gFingers[index].second = {x, y};
    }
    if (index < 0 || first || last || gFingers.size() == 1) {
      // One finger: the single-pointer path (targeting, outside touches, batching).
    } else {
      TouchEvent e;
      e.web = gTouchingWeb;
      e.timeNs = timeNs ? timeNs : systemTime(SYSTEM_TIME_MONOTONIC);
      e.pointers = (int)gFingers.size();
      for (int i = 0; i < e.pointers; i++) {
        e.ids[i] = gFingers[i].first;
        e.px[i] = gFingers[i].second.first;
        e.py[i] = gFingers[i].second.second;
      }
      e.action = action == 0 ? (5 /* POINTER_DOWN */ | index << 8)
               : action == 1 ? (6 /* POINTER_UP */ | index << 8)
                             : 2;
      e.x = x;
      e.y = y;
      auto it = gWindows.find(gTouchTarget);
      if (it != gWindows.end() && it->second.receiver) {
        e.ox = static_cast<float>(it->second.fx);
        e.oy = static_cast<float>(it->second.fy);
        it->second.receiver->Post(e);
      }
      if (action == 1) gFingers.erase(gFingers.begin() + index);
      return;
    }
    if (action == 1 || action == 3) gFingers.clear();
  }
  // The remaining finger after others lifted keeps its own coordinates and id: single-pointer events.
  TouchEvent e;
  e.action = action;
  e.x = x;
  e.y = y;
  e.timeNs = timeNs;
  e.ids[0] = id;
  InjectTouch(e);
}

void PostToFocused(const TouchEvent& e) {
  std::lock_guard<std::mutex> g(gWmLock);
  if (gFocused) gFocused->Post(e);
}

void InjectKeyboard(TouchEvent::Kind kind, const char* text) {
  TouchEvent e;
  e.kind = kind;
  if (text) e.text = text;
  PostToFocused(e);
}

void InjectKey(int action, int keycode, int device, int source, int meta, int scancode) {
  TouchEvent e;
  e.kind = TouchEvent::kKey;
  e.action = action;
  e.keycode = keycode;
  e.device = device;
  e.source = source;
  e.meta = meta;
  e.scancode = scancode;
  PostToFocused(e);
}

// A controller's sticks, triggers and D-pad, all at once (MotionEvent.AXIS_*).
void InjectJoystick(int device, const int* axes, const float* values, int count) {
  TouchEvent e;
  e.device = device;
  e.source = kSourceJoystick;
  e.action = 2;
  e.tool = 0;
  e.pressure = 0;
  e.timeNs = systemTime(SYSTEM_TIME_MONOTONIC);
  for (int i = 0; i < count && e.axisCount < 12; i++) {
    if (axes[i] == 0) e.px[0] = values[i];
    else if (axes[i] == 1) e.py[0] = values[i];
    else e.axes[e.axisCount++] = {axes[i], values[i]};
  }
  PostToFocused(e);
}

// Something about the host, for the app's main thread.
void PostHostEvent(const TouchEvent& e) {
  std::lock_guard<std::mutex> g(gWmLock);
  InputReceiver* r = gFocused;  // any window: all share the main Looper
  for (auto& [id, w] : gWindows) {
    if (!r && w.receiver) r = w.receiver;
  }
  if (r) {
    r->Post(e);
  } else {
    gHostEvents.push_back(e);  // (between two activities, or before the first)
  }
}

void SetHostVisible(bool visible) {
  if (visible) andropkg_gpu::SetVisible(true);
  if (gHostVisible.exchange(visible) != visible && !visible) andropkg_gpu::SetVisible(false);
  andropkg_vsync::SetVisible(visible);
  TouchEvent e;
  e.kind = TouchEvent::kVisibility;
  e.action = visible ? 1 : 0;
  PostHostEvent(e);
}

void LinkOpened() {
  TouchEvent e;
  e.kind = TouchEvent::kLink;
  PostHostEvent(e);
}

void LowMemory() {
  TouchEvent e;
  e.kind = TouchEvent::kLowMemory;
  PostHostEvent(e);
}

void PhoneChanged(const char* settings) {
  TouchEvent e;
  e.kind = TouchEvent::kPhone;
  e.text = settings;
  PostHostEvent(e);
}

// "id=10 kind=gamepad ... name=Xbox Wireless Controller"; "id=10": it is gone.
void InputDeviceChanged(const char* description) {
  TouchEvent e;
  e.kind = TouchEvent::kDevice;
  e.text = description;
  PostHostEvent(e);
}

void SetDeviceRotation(int rotation) {
  if (gDeviceRotation.exchange(rotation) == rotation) return;
  TouchEvent e;
  e.kind = TouchEvent::kTurned;
  PostHostEvent(e);
}

void InjectText(const char* utf8) { InjectKeyboard(TouchEvent::kText, utf8); }
void InjectDeleteBackward() { InjectKeyboard(TouchEvent::kDeleteBackward, nullptr); }
void InjectEnter() { InjectKeyboard(TouchEvent::kEnter, nullptr); }

}  // namespace

namespace andropkg_graphics {
void SetWeb(void* view, long long window, WebRect at, std::vector<WebRect> covers) {
  std::lock_guard<std::mutex> g(gWmLock);
  if (at.right <= at.left || at.bottom <= at.top) {
    gWebs.erase(view);
  } else {
    gWebs[view] = {reinterpret_cast<Layer*>(window), at, std::move(covers)};
  }
}
bool WebTouched(void* view) {
  if (view == nullptr || view != gDispatchedWeb) return false;
  return gWebGotIt = true;
}
}  // namespace andropkg_graphics
extern "C" __attribute__((visibility("default"))) void* andropkg_web_at(float x, float y) { return WebAt(x, y); }
extern "C" __attribute__((visibility("default"))) void andropkg_touching_web(void* view) { gTouchingWeb = view; }

void PostImeEdit(const ImeEdit& edit) {
  TouchEvent e;
  e.kind = TouchEvent::kEdit;
  e.edit = edit;
  PostToFocused(e);
}

void PostImeCovers(int height) {
  TouchEvent e;
  e.kind = TouchEvent::kCovers;
  e.action = height;
  PostHostEvent(e);
}

namespace {

// ---- tests ------------------------------------------------------------------------------
//
// Started by the first frame shown:
//   ANDROPKG_TEST_TAP=x,y [+ ANDROPKG_TEST_TYPE=text], ANDROPKG_TEST_SWIPE=x1,y1,x2,y2,
//   ANDROPKG_TEST_BACK=1, ANDROPKG_TEST_BACKGROUND=1 — one action each;
//   ANDROPKG_TEST_SCRIPT="cmd; cmd; ..." — a scenario, with commands
//     wait MS | tap X,Y | press TEXT (what shows it) | until TEXT (is there: a minute at most) | views (logs them) | swipe X1,Y1,X2,Y2 | type TEXT | del | enter | key CODE | back |
//     ime type TEXT|enter|back N|correct N,TEXT|mark TEXT|unmark|select A,B|away (what the user does with
//     iOS's keyboard; the display is covered by it with ANDROPKG_TEST_KEYBOARD=<height>) |
//     accel X,Y,Z | shake (accelerometer samples) | mediacmd play|pause|toggle|next|previous|seek MS |
//     pinch CX,CY,D0,D1 (two fingers from D0 to D1 pixels apart) |
//     hwkey CODE[,META[,MS]] (a keyboard's key, held for MS) | mouse ACTION,X,Y[,BUTTONS[,DX,DY]] |
//     click X,Y[,BUTTON] | stylus ACTION,X,Y,PRESSURE | device DESCRIPTION (andropkg_input_device) |
//     pad CODE[,MS] | stick AXIS=VALUE ... (the controller with id 10) |
//     notify KEY|last open|dismiss|N [answer] (what the user does with a notification) |
//     link URL (another iOS app opens it) | phone NAME=VALUE ... (andropkg_phone_changed) |
//     audio EVENT (andropkg_test_audio) | bg | fg | lowmem (iOS warns of it) | turn 0|90|180|270 (the device is turned: 90 has its top to the left) |
//     shot PATH (the screen as shown now, as PNG) | log TEXT

void Tap(float x, float y) {
  InjectTouch(0, x, y);
  usleep(80 * 1000);
  InjectTouch(1, x, y);
}

// Two fingers, centered on (cx, cy), from d0 to d1 pixels apart (horizontally).
void Pinch(float cx, float cy, float d0, float d1) {
  InjectPointer(0, 0, cx - d0 / 2, cy);
  usleep(15 * 1000);
  InjectPointer(0, 1, cx + d0 / 2, cy);
  constexpr int kSteps = 20;
  float d = d0;
  for (int i = 1; i <= kSteps; i++) {
    usleep(15 * 1000);
    d = d0 + (d1 - d0) * i / kSteps;
    InjectPointer(2, 0, cx - d / 2, cy);
    InjectPointer(2, 1, cx + d / 2, cy);
  }
  InjectPointer(1, 1, cx + d / 2, cy);
  usleep(15 * 1000);
  InjectPointer(1, 0, cx - d / 2, cy);
}

void Swipe(float x, float y, float x2, float y2) {
  InjectTouch(0, x, y);
  constexpr int kSteps = 20;
  for (int i = 1; i <= kSteps; i++) {
    usleep(15 * 1000);
    InjectTouch(2, x + (x2 - x) * i / kSteps, y + (y2 - y) * i / kSteps);
  }
  InjectTouch(1, x2, y2);
}

// A finger as a screen tells of it: seen every 1/120 s, which the app hears of a few ms later, now more, now less.
void Glide(float x, float y, float x2, float y2, int ms) {
  const int64_t begun = systemTime(SYSTEM_TIME_MONOTONIC), length = ms * int64_t{1000000}, step = 1000000000 / 120;
  InjectPointer(0, 0, x, y, begun);
  int i = 0;
  for (int64_t t = step; t < length; t += step) {
    const int64_t heard = begun + t + (2 + (++i * 7) % 11) * 1000000LL - systemTime(SYSTEM_TIME_MONOTONIC);
    if (heard > 0) usleep(static_cast<useconds_t>(heard / 1000));
    const float part = static_cast<float>(t) / static_cast<float>(length);
    InjectPointer(2, 0, x + (x2 - x) * part, y + (y2 - y) * part, begun + t);
  }
  usleep(20 * 1000);
  InjectPointer(1, 0, x2, y2);
}

extern "C" void andropkg_sensor_push(int type, const float* values, int count);
extern "C" void andropkg_sensor_push_accuracy(int type, const float* values, int count, int accuracy);
extern "C" void andropkg_media_command(const char* cmd, long long arg);
extern "C" void andropkg_test_notify(const char* arg);
extern "C" void andropkg_test_audio(const char* command);

// Accelerometer samples at 50 Hz for `ms`; with `shake`, the x axis swings +-2.5 g.
void PushAccel(float x, float y, float z, int ms, bool shake) {
  for (int t = 0, i = 0; t < ms; t += 20, i++) {
    float v[3] = {shake ? (i % 2 ? 25.f : -25.f) : x, y, z};
    andropkg_sensor_push(1 /* TYPE_ACCELEROMETER */, v, 3);
    usleep(20 * 1000);
  }
}

// dev.andropkg.system.TestViews: touches what shows `text`, once it is there; "": logs all that is on the screen.
void TestPress(const std::string& text, int tries = 25, bool touch = true) {
  AttachedEnv env(android::AndroidRuntime::getJavaVM());
  if (!env) return;
  jclass c = LoadServicesClass(env.get(), "dev.andropkg.system.TestViews");
  if (c == nullptr) return;
  if (text.empty()) {
    env->CallStaticVoidMethod(c, env->GetStaticMethodID(c, "dump", "()V"));
    return;
  }
  jmethodID find = env->GetStaticMethodID(c, "find", "(Ljava/lang/String;)J");
  jstring what = env->NewStringUTF(text.c_str());
  for (int i = 0; i < tries; i++, usleep(200 * 1000)) {
    jlong at = env->CallStaticLongMethod(c, find, what);
    if (env->ExceptionCheck()) return;
    if (at == -1) continue;
    const int x = static_cast<int>(at >> 32), y = static_cast<int>(at);
    ALOGI("test: \"%s\" is at %d,%d", text.c_str(), x, y);
    if (touch) Tap(static_cast<float>(x), static_cast<float>(y));
    return;
  }
  ALOGW("test: \"%s\" is not on the screen", text.c_str());
}

void RunTestScript(std::string script) {
  usleep(300 * 1000);
  size_t pos = 0;
  while (pos <= script.size()) {
    size_t end = script.find(';', pos);
    if (end == std::string::npos) end = script.size();
    std::string cmd = script.substr(pos, end - pos);
    pos = end + 1;
    size_t b = cmd.find_first_not_of(" \t\n");
    if (b == std::string::npos) continue;
    cmd = cmd.substr(b);
    size_t sp = cmd.find(' ');
    std::string op = cmd.substr(0, sp), arg = sp == std::string::npos ? "" : cmd.substr(sp + 1);
    float x = 0, y = 0, x2 = 0, y2 = 0;
    int duration = 0;
    ALOGI("test: %s", cmd.c_str());
    if (op == "wait") {
      usleep(static_cast<useconds_t>(atoi(arg.c_str())) * 1000);
    } else if (op == "tap" && sscanf(arg.c_str(), "%f,%f", &x, &y) == 2) {
      Tap(x, y);
    } else if (op == "web") {  // the touches that follow are as the host's at this point are ("web off")
      gTouchingWeb = sscanf(arg.c_str(), "%f,%f", &x, &y) == 2 ? WebAt(x, y) : nullptr;
      if (arg != "off") {
        ALOGI("test: %.0f,%.0f is %s", x, y, gTouchingWeb ? "the page's" : "the app's");
        static const auto hit = reinterpret_cast<void (*)(float, float)>(dlsym(RTLD_DEFAULT, "andropkg_host_test_hit"));
        if (hit) hit(x, y);  // (logs the view that iOS finds there)
      }
    } else if (op == "press") {
      TestPress(arg);
    } else if (op == "until") {
      TestPress(arg, 300, /*touch=*/false);
    } else if (op == "views") {
      TestPress("");
    } else if (op == "hold" && sscanf(arg.c_str(), "%f,%f", &x, &y) == 2) {
      InjectTouch(0, x, y);
      usleep(900 * 1000);
      InjectTouch(1, x, y);
    } else if (op == "swipe" && sscanf(arg.c_str(), "%f,%f,%f,%f", &x, &y, &x2, &y2) == 4) {
      Swipe(x, y, x2, y2);
    } else if (op == "glide" && sscanf(arg.c_str(), "%f,%f,%f,%f,%d", &x, &y, &x2, &y2, &duration) == 5) {
      Glide(x, y, x2, y2, duration);
    } else if (op == "pinch" && sscanf(arg.c_str(), "%f,%f,%f,%f", &x, &y, &x2, &y2) == 4) {
      Pinch(x, y, x2, y2);
    } else if (op == "type") {
      InjectKeyboard(TouchEvent::kText, arg.c_str());
    } else if (op == "ime") {
      TestIme(arg);
    } else if (op == "del") {
      InjectKeyboard(TouchEvent::kDeleteBackward, nullptr);
    } else if (op == "enter") {
      InjectKeyboard(TouchEvent::kEnter, nullptr);
    } else if (op == "key" || op == "back") {
      int code = op == "back" ? 4 : atoi(arg.c_str());
      InjectKey(0, code);
      usleep(50 * 1000);
      InjectKey(1, code);
    } else if (op == "hwkey" || op == "pad") {
      int code = 0, meta = 0, ms = 50;
      if (op == "hwkey") sscanf(arg.c_str(), "%d,%i,%d", &code, &meta, &ms);
      else sscanf(arg.c_str(), "%d,%d", &code, &ms);
      int device = op == "pad" ? 10 : kKeyboard, source = op == "pad" ? 0x501 /* GAMEPAD | KEYBOARD */ : kSourceKeyboard;
      InjectKey(0, code, device, source, meta);
      usleep(static_cast<useconds_t>(ms) * 1000);
      InjectKey(1, code, device, source, meta);
    } else if (op == "stick") {
      int axes[12];
      float values[12];
      int n = 0, used = 0;
      for (const char* s = arg.c_str(); n < 12 && sscanf(s, "%d=%f%n", &axes[n], &values[n], &used) == 2; n++) s += used;
      InjectJoystick(10, axes, values, n);
    } else if (op == "mouse") {
      int action = 0, buttons = 0;
      sscanf(arg.c_str(), "%d,%f,%f,%d,%f,%f", &action, &x, &y, &buttons, &x2, &y2);
      InjectMouse(action, x, y, buttons, 0, x2, y2);
    } else if (op == "click") {
      int button = 1;
      sscanf(arg.c_str(), "%f,%f,%d", &x, &y, &button);
      InjectMouse(0, x, y, button, 0, 0, 0);
      usleep(80 * 1000);
      InjectMouse(1, x, y, 0, 0, 0, 0);
    } else if (op == "stylus") {
      int action = 0;
      sscanf(arg.c_str(), "%d,%f,%f,%f", &action, &x, &y, &x2);
      InjectStylus(action, x, y, x2, 0.5f, 0.25f);
    } else if (op == "device") {
      InputDeviceChanged(arg.c_str());
    } else if (op == "accel" && sscanf(arg.c_str(), "%f,%f,%f", &x, &y, &x2) == 3) {
      PushAccel(x, y, x2, 400, false);
    } else if (op == "sensor") {  // type v,v,... [accuracy]
      int type = 0, n = 0, used = 0, accuracy = 3;
      float v[16] = {};
      const char* p = arg.c_str();
      if (sscanf(p, "%d%n", &type, &used) == 1) p += used;
      while (n < 16 && sscanf(p, n == 0 ? " %f%n" : ",%f%n", &v[n], &used) == 1) p += used, n++;
      sscanf(p, " %d", &accuracy);
      andropkg_sensor_push_accuracy(type, v, n, accuracy);
    } else if (op == "mediacmd") {
      size_t sp2 = arg.find(' ');
      std::string c = arg.substr(0, sp2);
      andropkg_media_command(c.c_str(), sp2 == std::string::npos ? 0 : atoll(arg.c_str() + sp2 + 1));
    } else if (op == "audio") {
      andropkg_test_audio(arg.c_str());
    } else if (op == "notify") {
      andropkg_test_notify(arg.c_str());
    } else if (op == "link") {
      setenv("ANDROPKG_LINK", arg.c_str(), 1);
      LinkOpened();
    } else if (op == "phone") {
      PhoneChanged(arg.c_str());
    } else if (op == "shake") {
      PushAccel(0, 0, 9.81f, 800, true);
    } else if (op == "turn") {  // the device is held another way: 0, 90, 180 or 270 degrees
      SetDeviceRotation(atoi(arg.c_str()) / 90);
    } else if (op == "bg" || op == "fg") {
      SetHostVisible(op == "fg");
    } else if (op == "lowmem") {
      LowMemory();
    } else if (op == "shot") {
      // A relative path is under $TMPDIR (on iOS: the app container's tmp/).
      std::string path = arg;
      const char* tmp = getenv("TMPDIR");
      if (!path.empty() && path[0] != '/' && tmp) path = std::string(tmp) + "/" + path;
      std::lock_guard<std::mutex> g(gLastFrameLock);
      if (gLastW > 0 && WritePngTo(path.c_str(), gLastFrame.data(), gLastW, gLastH, gLastW * 4)) {
        ALOGI("test: shot %dx%d -> %s", gLastW, gLastH, path.c_str());
      }
    } else if (op == "pixel" && sscanf(arg.c_str(), "%f,%f", &x, &y) == 2) {
      // The displayed pixel (RGB) at x,y: "test: pixel X,Y = rrggbb".
      std::lock_guard<std::mutex> g(gLastFrameLock);
      int px = static_cast<int>(x), py = static_cast<int>(y);
      if (px >= 0 && py >= 0 && px < gLastW && py < gLastH) {
        uint32_t c = gLastFrame[static_cast<size_t>(py) * gLastW + px];  // RGBA in memory
        ALOGI("test: pixel %d,%d = %02x%02x%02x%s", px, py, c & 0xff, (c >> 8) & 0xff, (c >> 16) & 0xff,
              c >> 24 == 0 ? " clear" : c >> 24 != 0xff ? " translucent" : "");  // (a web page is below)
      }
    } else if (op == "log") {
      // logged above
    } else if (op == "exit") {  // apps that never finish themselves: end the run here
      ALOGI("test: script done");
      fflush(stdout);
      fflush(stderr);
      andropkg_write_method_profile();
      _exit(0);
    } else {
      ALOGW("test: unknown command '%s'", cmd.c_str());
    }
  }
  ALOGI("test: script done");
}

void MaybeStartTests() {
  static std::atomic<bool> started{false};
  if (started.exchange(true)) return;
  float x = 0, y = 0, x2 = 0, y2 = 0;
  if (const char* script = getenv("ANDROPKG_TEST_SCRIPT")) {
    std::thread(RunTestScript, std::string(script)).detach();
  }
  if (const char* tap = getenv("ANDROPKG_TEST_TAP"); tap && sscanf(tap, "%f,%f", &x, &y) == 2) {
    std::thread([x, y] {
      usleep(300 * 1000);
      Tap(x, y);
      if (const char* type = getenv("ANDROPKG_TEST_TYPE")) {  // then type into what got focus
        usleep(300 * 1000);
        InjectKeyboard(TouchEvent::kText, type);
      }
    }).detach();
  }
  if (getenv("ANDROPKG_TEST_BACKGROUND")) {  // background, then foreground again
    std::thread([] {
      usleep(400 * 1000);
      SetHostVisible(false);
      usleep(400 * 1000);
      SetHostVisible(true);
    }).detach();
  }
  if (getenv("ANDROPKG_TEST_BACK")) {  // press BACK once
    std::thread([] {
      usleep(500 * 1000);
      InjectKey(0, 4);
      usleep(50 * 1000);
      InjectKey(1, 4);
    }).detach();
  }
  if (const char* sw = getenv("ANDROPKG_TEST_SWIPE"); sw && sscanf(sw, "%f,%f,%f,%f", &x, &y, &x2, &y2) == 4) {
    std::thread([x, y, x2, y2] {
      usleep(300 * 1000);
      Swipe(x, y, x2, y2);
    }).detach();
  }
}

// ---- registration -----------------------------------------------------------------------

/// Registers andropkg_jni_zero for every native method `className` declares.
void ZeroFillNatives(JNIEnv* env, const char* className) {
  jclass c = env->FindClass(className);
  if (c == nullptr) {
    env->ExceptionClear();
    return;
  }
  jclass classClass = env->FindClass("java/lang/Class");
  jclass methodClass = env->FindClass("java/lang/reflect/Method");
  jmethodID getDeclaredMethods = env->GetMethodID(classClass, "getDeclaredMethods", "()[Ljava/lang/reflect/Method;");
  jmethodID getModifiers = env->GetMethodID(methodClass, "getModifiers", "()I");
  jmethodID getName = env->GetMethodID(methodClass, "getName", "()Ljava/lang/String;");
  jmethodID getParameterTypes = env->GetMethodID(methodClass, "getParameterTypes", "()[Ljava/lang/Class;");
  jmethodID getReturnType = env->GetMethodID(methodClass, "getReturnType", "()Ljava/lang/Class;");
  jmethodID className_ = env->GetMethodID(classClass, "getName", "()Ljava/lang/String;");

  auto descriptor = [&](jobject type) {
    jstring n = static_cast<jstring>(env->CallObjectMethod(type, className_));
    const char* s = env->GetStringUTFChars(n, nullptr);
    std::string name = s, out;
    env->ReleaseStringUTFChars(n, s);
    env->DeleteLocalRef(n);
    static const std::pair<const char*, const char*> kPrim[] = {
        {"int", "I"}, {"long", "J"}, {"boolean", "Z"}, {"float", "F"}, {"double", "D"},
        {"byte", "B"}, {"char", "C"}, {"short", "S"}, {"void", "V"}};
    for (auto& [k, v] : kPrim) {
      if (name == k) return std::string(v);
    }
    for (char& ch : name) {
      if (ch == '.') ch = '/';
    }
    return name[0] == '[' ? name : "L" + name + ";";
  };

  jobjectArray methods = static_cast<jobjectArray>(env->CallObjectMethod(c, getDeclaredMethods));
  jsize count = methods ? env->GetArrayLength(methods) : 0;
  for (jsize i = 0; i < count; i++) {
    jobject m = env->GetObjectArrayElement(methods, i);
    if ((env->CallIntMethod(m, getModifiers) & 0x100 /* NATIVE */) != 0) {
      std::string sig = "(";
      jobjectArray params = static_cast<jobjectArray>(env->CallObjectMethod(m, getParameterTypes));
      for (jsize k = 0, np = env->GetArrayLength(params); k < np; k++) {
        jobject p = env->GetObjectArrayElement(params, k);
        sig += descriptor(p);
        env->DeleteLocalRef(p);
      }
      env->DeleteLocalRef(params);
      jobject ret = env->CallObjectMethod(m, getReturnType);
      sig += ")" + descriptor(ret);
      env->DeleteLocalRef(ret);
      jstring n = static_cast<jstring>(env->CallObjectMethod(m, getName));
      const char* name = env->GetStringUTFChars(n, nullptr);
      // NativeAllocationRegistry calls whatever a *Finalizer() native returns: never 0.
      bool finalizer = strstr(name, "Finalizer") != nullptr && sig == "()J";
      JNINativeMethod nm = {name, sig.c_str(),
                            finalizer ? reinterpret_cast<void*>(&NoopFinalizerPtr)
                                      : reinterpret_cast<void*>(&andropkg_jni_zero)};
      if (env->RegisterNatives(c, &nm, 1) != JNI_OK) env->ExceptionClear();
      env->ReleaseStringUTFChars(n, name);
      env->DeleteLocalRef(n);
    }
    env->DeleteLocalRef(m);
  }
  if (methods) env->DeleteLocalRef(methods);
  env->DeleteLocalRef(classClass);
  env->DeleteLocalRef(methodClass);
  env->DeleteLocalRef(c);
}

void Register(JNIEnv* env, const char* className, const JNINativeMethod* methods, size_t n) {
  jclass c = env->FindClass(className);
  if (c == nullptr) {
    env->ExceptionClear();
    return;
  }
  for (size_t i = 0; i < n; i++) {
    if (env->RegisterNatives(c, &methods[i], 1) != JNI_OK) {
      env->ExceptionClear();
      ALOGW("andropkg: %s.%s%s not registered", className, methods[i].name, methods[i].signature);
    }
  }
  env->DeleteLocalRef(c);
}

#define M(name, sig, fn) {name, sig, reinterpret_cast<void*>(fn)}
#define REGISTER(cls, arr) Register(env, cls, arr, sizeof arr / sizeof arr[0])

}  // namespace

namespace android {
SkCanvas* andropkg_skcanvas_of(JNIEnv* env, jobject canvas);  // render_node_software.cc
void andropkg_draw_render_node(SkCanvas* canvas, jlong node);
jobject andropkg_render_node_bitmap(JNIEnv* env, jlong node, int width, int height);
}

extern "C" void* objc_autoreleasePoolPush(void);
extern "C" void objc_autoreleasePoolPop(void* pool);

namespace {
// HardwareRenderer: windows, whose views record what they draw into RenderNodes (ThreadedRenderer),
// and those who have a renderer of their own: Surface.lockHardwareCanvas (games, video overlays,
// screen recorders), blurs rendered into an ImageReader, the text Magnifier. A window's frames are
// drawn by the render thread; others, and those without a GPU, on the calling one (canvas_context.cc).
using android::uirenderer::FrameInfoIndex;
using android::uirenderer::RenderNode;
using android::uirenderer::RootRenderNode;
using android::uirenderer::TreeInfo;
using android::uirenderer::renderthread::CanvasContext;

class LogErrors : public android::uirenderer::ErrorHandler {
  void onError(const std::string& message) override { ALOGE("RenderNode: %s", message.c_str()); }
};

jlong hr_createRootRenderNode(JNIEnv*, jclass) {
  auto* node = new RootRenderNode(std::make_unique<LogErrors>());
  node->incStrong(nullptr);  // (its Java object's, RenderNode.adopt)
  node->setName("RootRenderNode");
  return reinterpret_cast<jlong>(node);
}

struct Frame;

struct RendererProxy {
  explicit RendererProxy(RootRenderNode* root) : context(root) {}
  CanvasContext context;
  jobject surface = nullptr;  // a global reference, or a weak one
  bool weak = false;
  jobject frame = nullptr, committed = nullptr, completed = nullptr;  // (global) the next frame's callbacks
  bool force = false;  // the next frame is drawn even if nothing changed
  // Of the frames that the views ask for: one of the render thread's own is off when such a one comes.
  std::atomic<uint32_t> generation{0};
  void Off() { generation++; }      // (with the GPU: such a frame may be being drawn)
  // The surface as the last frame left it: what others drew since is drawn over.
  WindowSurface* last = nullptr;
  uint64_t lastFrames = 0;
  int width = 0, height = 0;
  bool onGpu = false;
  // What changed with each of the last frames (Buffers::Last): the back buffer lacks some of it.
  std::deque<std::pair<uint64_t, SkIRect>> damage;
  std::shared_ptr<Frame> drawing;  // the last one, which may be the render thread's still
  void Drawn();                    // until it isn't: what a frame reads is free to be changed
};
using RendererRef = std::shared_ptr<RendererProxy>;  // (what Java holds is a pointer to one)
RendererProxy* Renderer(jlong proxy) { return Ptr<RendererRef>(proxy)->get(); }
// For what a frame being drawn has in use.
RendererProxy* Resting(jlong proxy) {
  RendererProxy* p = Renderer(proxy);
  p->Drawn();
  return p;
}
struct {
  jfieldID surfaceNative;  // Surface.mNativeObject
  jmethodID onFrame, onCommit, onComplete, accept;
} gRenderer;
jobject NewTransaction(JNIEnv* env) {
  // (Not before its natives are registered, which it asks for its finalizer.)
  static jclass type = static_cast<jclass>(env->NewGlobalRef(env->FindClass("android/view/SurfaceControl$Transaction")));
  static jmethodID ctor = env->GetMethodID(type, "<init>", "()V");
  return env->NewObject(type, ctor);
}

// BLASTBufferQueue.syncNextTransaction: who wants the next frame of a surface (global references).
std::mutex gSyncNextLock;
std::map<WindowSurface*, jobject> gSyncNext;
jobject TakeSyncNext(WindowSurface* s) {
  std::lock_guard<std::mutex> g(gSyncNextLock);
  auto at = gSyncNext.find(s);
  if (at == gSyncNext.end()) return nullptr;
  jobject consumer = at->second;
  gSyncNext.erase(at);
  return consumer;
}
jboolean bbq_syncNext(JNIEnv* env, jclass, jlong bbq, jobject consumer, jboolean) {
  jobject before = TakeSyncNext(Ptr<Bbq>(bbq)->surface);
  if (before) env->DeleteGlobalRef(before);
  std::lock_guard<std::mutex> g(gSyncNextLock);
  if (consumer) gSyncNext[Ptr<Bbq>(bbq)->surface] = env->NewGlobalRef(consumer);
  return JNI_TRUE;
}
void bbq_clearSync(JNIEnv* env, jclass, jlong bbq) {
  if (jobject consumer = TakeSyncNext(Ptr<Bbq>(bbq)->surface)) env->DeleteGlobalRef(consumer);
}
// (Nothing waits for a frame: transactions show with the one after them, whichever it is.)
jobject bbq_gatherPending(JNIEnv* env, jclass, jlong, jlong) { return NewTransaction(env); }

void SetRef(JNIEnv* env, jobject* ref, jobject to) {
  if (*ref) env->DeleteGlobalRef(*ref);
  *ref = to ? env->NewGlobalRef(to) : nullptr;
}
void DropSurface(JNIEnv* env, RendererProxy* p) {
  if (p->surface) p->weak ? env->DeleteWeakGlobalRef(p->surface) : env->DeleteGlobalRef(p->surface);
  p->surface = nullptr;
  p->last = nullptr;
}

// The GPU's lock, where there is one, and that this thread draws: transactions made meanwhile
// (a SurfaceView that moves with the tree) are applied with the frame.
struct Drawing {
  std::unique_lock<andropkg_gpu::Lock> gpu{andropkg_gpu::Mutex(), std::defer_lock};
  void* pool = objc_autoreleasePoolPush();
  bool outer = !std::exchange(tDrawing, true);
  Drawing() { Lock(); }
  void Lock() {
    if (andropkg_gpu::Enabled()) gpu.lock();
  }
  void Unlock() {
    if (gpu.owns_lock()) gpu.unlock();
  }
  ~Drawing() {
    objc_autoreleasePoolPop(pool);
    Unlock();
    if (outer) Drew();
  }
};

void hr_trimMemory(JNIEnv*, jclass, jint level) { andropkg_gpu::Trim(level); }

jlong hr_createProxy(JNIEnv*, jclass, jboolean, jlong root) {
  Drawing d;
  return reinterpret_cast<jlong>(new RendererRef(std::make_shared<RendererProxy>(Ptr<RootRenderNode>(root))));
}
void hr_setSurface(JNIEnv* env, jclass, jlong proxy, jobject surface, jboolean discard) {
  auto* p = Resting(proxy);
  Drawing d;
  p->Off();
  DropSurface(env, p);
  if (!surface) return;
  p->weak = discard;  // (a Surface's own renderer, of lockHardwareCanvas: it would keep itself alive)
  p->surface = p->weak ? env->NewWeakGlobalRef(surface) : env->NewGlobalRef(surface);
}
void hr_destroy(JNIEnv* env, jclass, jlong proxy, jlong root) {
  RendererProxy* p = Resting(proxy);
  Drawing d;
  p->Off();
  DropSurface(env, p);
  p->context.destroy();
  if (root) Ptr<RootRenderNode>(root)->destroy();
}
void hr_deleteProxy(JNIEnv* env, jclass, jlong proxy) {
  auto* ref = Ptr<RendererRef>(proxy);
  RendererProxy* p = Resting(proxy);
  Drawing d;
  p->Off();
  DropSurface(env, p);
  for (jobject* r : {&p->frame, &p->committed, &p->completed}) SetRef(env, r, nullptr);
  delete ref;
}
void hr_setFrameCallback(JNIEnv* env, jclass, jlong proxy, jobject callback) { SetRef(env, &Renderer(proxy)->frame, callback); }
void hr_setCommitCallback(JNIEnv* env, jclass, jlong proxy, jobject callback) {
  SetRef(env, &Renderer(proxy)->committed, callback);
}
void hr_setCompleteCallback(JNIEnv* env, jclass, jlong proxy, jobject callback) {
  SetRef(env, &Renderer(proxy)->completed, callback);
}

// Draws what changed into the surface (locked here); whether there is a new frame.
bool DrawInto(RendererProxy* p, WindowSurface* s, bool onGpu) {
  Dropped dropped;
  std::lock_guard<std::mutex> g(s->lock);
  const int w = s->width, h = s->height;
  const SkIRect whole = SkIRect::MakeWH(w, h);
  SkRect changed = p->context.takeDamage();
  SkIRect damage;
  changed.roundOut(&damage);
  if (!damage.intersect(whole)) damage.setEmpty();
  bool same = p->last == s && p->lastFrames == s->frames && p->width == w && p->height == h && p->onGpu == onGpu &&
              (!onGpu || s->gpuFrame);
  static const bool all = getenv("ANDROPKG_REDRAW_ALL") != nullptr;
  if (!same || p->force || all || s->isConsumer) damage = whole;
  if (!same) p->damage.clear();
  p->force = false;
  if (damage.isEmpty()) return false;

  if (onGpu) {
    if (!s->gpu) s->gpu = std::make_unique<andropkg_gpu::Buffers>();
    SkSurface* back = s->gpu->Back(w, h);
    if (!back) return false;
    if (s->gpuFrame && (s->gpuFrame->width() != w || s->gpuFrame->height() != h)) dropped.Take(&s->gpuFrame);
    // What the back buffer lacks: all that changed since it was drawn.
    SkIRect clip = damage;
    uint64_t has = s->gpu->BackDrawn();
    bool known = has != 0;
    for (auto& [frame, area] : p->damage) {
      if (frame > has) clip.join(area);
    }
    if (known && has != s->gpu->Last()) known = !p->damage.empty() && p->damage.front().first <= has;
    if (!known) clip = whole;
    SkCanvas* canvas = back->getCanvas();
    canvas->restoreToCount(1);
    canvas->resetMatrix();
    p->context.draw(canvas, clip);
    s->Drawn();
    s->gpuFrame = s->gpu->Swap();
    p->damage.emplace_back(s->gpu->Last(), damage);
    while (p->damage.size() > 4) p->damage.pop_front();
  } else {
    size_t n = static_cast<size_t>(w) * h;
    if (s->pixels.size() != n) {
      s->pixels.assign(n, 0);
      damage = whole;
    }
    dropped.Take(s);
    SkBitmap pixels;
    pixels.installPixels(SkImageInfo::Make(w, h, kRGBA_8888_SkColorType, kPremul_SkAlphaType, SkColorSpace::MakeSRGB()),
                         s->pixels.data(), static_cast<size_t>(w) * 4);
    SkCanvas canvas(pixels);
    p->context.draw(&canvas, damage);
    s->Drawn();
  }
  s->drawnW = w;
  s->drawnH = h;
  p->last = s;
  p->lastFrames = s->frames;
  p->width = w;
  p->height = h;
  p->onGpu = onGpu;
  return true;
}

// Calls and lets go of a frame's callback.
template <typename... Args>
void CallBack(JNIEnv* env, jobject* callback, jmethodID method, Args... args) {
  jobject to = std::exchange(*callback, nullptr);
  if (!to) return;
  if (!env->ExceptionCheck()) env->CallVoidMethod(to, method, args...);
  env->DeleteGlobalRef(to);
}

jint DrawFrame(JNIEnv* env, const RendererRef& ref, const int64_t* info);

// A frame that no view asked for: an animated image's next picture.
class NextFrame : public android::MessageHandler {
 public:
  explicit NextFrame(const RendererRef& p) : p_(p), generation_(p->generation) {}
  void handleMessage(const android::Message&) override {
    RendererRef p = p_.lock();
    JNIEnv* env = android::AndroidRuntime::getJNIEnv();
    if (p && env && p->generation == generation_) DrawFrame(env, p, nullptr);
  }

 private:
  std::weak_ptr<RendererProxy> p_;
  const uint32_t generation_;
};

// A frame that is synced: drawn, shown and told of, by the render thread or by who asked for it.
struct Frame {
  RendererRef renderer;  // (until it is drawn)
  WindowSurface* surface = nullptr;
  bool onGpu = false, dropped = false, later = false, drawn = false;
  int64_t times[static_cast<int>(FrameInfoIndex::NumIndexes)] = {};
  std::vector<std::unique_ptr<Transaction>> transactions;  // made meanwhile: they show with it
  jobject consumer = nullptr, committed = nullptr, completed = nullptr;  // who hears of it (global references)
  std::vector<android::sp<android::uirenderer::FrameMetricsObserver>> observers;

  void Stamp(FrameInfoIndex i) { times[static_cast<int>(i)] = systemTime(SYSTEM_TIME_MONOTONIC); }

  // Whoever comes first, with the GPU: one who has it and waits for a frame draws that itself.
  void Draw() {
    Drawing d;
    {
      std::lock_guard<std::mutex> g(lock_);
      if (begun_) return;
      begun_ = true;
    }
    Stamp(FrameInfoIndex::IssueDrawCommandsStart);
    if (surface && !dropped) drawn = DrawInto(renderer.get(), surface, onGpu);
    Stamp(FrameInfoIndex::SwapBuffers);
    renderer.reset();
    std::lock_guard<std::mutex> g(lock_);
    done_ = true;
    changed_.notify_all();
  }
  void Wait() {
    if (tDrawing || RenderThread::Here()) return Draw();
    std::unique_lock<std::mutex> g(lock_);
    changed_.wait(g, [this] { return done_; });
  }
  void Show(JNIEnv* env) {
    if (!transactions.empty()) {
      for (auto& t : std::exchange(transactions, {})) andropkg_graphics::Apply(t.get(), /*compose=*/false);
      if (later) RenderThread::Get().HasTransactions(-1);
    }
    if (drawn) PostFrame(surface);
    for (auto i : {FrameInfoIndex::SwapBuffersCompleted, FrameInfoIndex::FrameCompleted, FrameInfoIndex::GpuCompleted,
                   FrameInfoIndex::CommandSubmissionCompleted, FrameInfoIndex::DisplayPresentTime}) {
      Stamp(i);
    }
    if (consumer) {
      jobject transaction = NewTransaction(env);
      CallBack(env, &consumer, gRenderer.accept, transaction);
      env->DeleteLocalRef(transaction);
    }
    CallBack(env, &committed, gRenderer.onCommit, jboolean(drawn));
    CallBack(env, &completed, gRenderer.onComplete);
    if (drawn) {
      for (auto& o : observers) o->notify(times);
    }
  }

 private:
  std::mutex lock_;
  std::condition_variable changed_;
  bool begun_ = false, done_ = false;
};
void RendererProxy::Drawn() {
  if (auto frame = std::exchange(drawing, nullptr)) frame->Wait();
}

// The render thread's own next frame: what moves without the views (ripples, spinners) is a step
// further, at the next vsync but after the views', if they draw then; or an animated image has its
// next picture, `delay` ns from now. It is off when the views have asked for one meanwhile.
void DrawOwnFrame(JNIEnv* env, const std::weak_ptr<RendererProxy>& renderer, WindowSurface* s, uint32_t generation);
void PostOwnFrame(const RendererRef& p, WindowSurface* s, uint32_t generation, nsecs_t delay) {
  auto draw = [p = std::weak_ptr(p), s, generation](JNIEnv* env) { DrawOwnFrame(env, p, s, generation); };
  if (delay > andropkg_vsync::Period()) {
    RenderThread::Get().PostAt(systemTime(SYSTEM_TIME_MONOTONIC) + delay, std::move(draw));
    return;
  }
  andropkg_vsync::AtNext([draw = std::move(draw)](const andropkg_vsync::Tick& t) {
    RenderThread::Get().PostAt(t.time + t.period / 4, draw);
  });
}
void DrawOwnFrame(JNIEnv* env, const std::weak_ptr<RendererProxy>& renderer, WindowSurface* s, uint32_t generation) {
  Frame frame;
  {
    Drawing d;
    RendererRef p = renderer.lock();  // (its last reference may be this one: let go of with the GPU)
    if (!p || p->generation != generation) return;
    // In the background there is no GPU to draw with, and nobody who looks.
    if (!gHostVisible) return PostOwnFrame(p, s, generation, 250 * 1000000LL);
    CanvasContext::Target target;
    target.gpu = andropkg_gpu::Context();
    {
      std::lock_guard<std::mutex> g(s->lock);
      target.width = s->width;
      target.height = s->height;
      target.frameNumber = static_cast<int64_t>(s->frames) + 1;
    }
    if (target.width != p->width || target.height != p->height) return;  // the views draw for its new size
    frame.renderer = p;
    frame.surface = s;
    frame.onGpu = true;
    if (p->context.sync(TreeInfo::MODE_RT_ONLY, nullptr, target) & CanvasContext::kDropped) return;  // (stopped)
    frame.Draw();
    const nsecs_t delay = p->context.nextFrameDelay();
    if (p->context.animates() || delay >= 0) PostOwnFrame(p, s, generation, std::max<nsecs_t>(delay, 0));
    frame.transactions = std::exchange(tDeferred, {});
  }
  frame.Show(env);
}

// `info`: the frame's times (FrameInfo.java); null: nothing was recorded, only animations go on.
jint DrawFrame(JNIEnv* env, const RendererRef& ref, const int64_t* info) {
  RendererProxy* p = ref.get();
  const uint32_t generation = ++p->generation;
  auto frame = std::make_shared<Frame>();
  if (info) std::copy_n(info, android::uirenderer::UI_THREAD_FRAME_INFO_SIZE, frame->times);
  frame->Stamp(FrameInfoIndex::SyncQueued);
  p->Drawn();
  frame->renderer = ref;
  jobject surface = p->surface ? env->NewLocalRef(p->surface) : nullptr;
  WindowSurface* s = surface ? Ptr<WindowSurface>(env->GetLongField(surface, gRenderer.surfaceNative)) : nullptr;
  env->DeleteLocalRef(surface);
  frame->surface = s;
  // (An ImageReader and OpenGL want the pixels in memory.)
  frame->onGpu = andropkg_gpu::Enabled() && (!s || (!s->isConsumer && !s->toGl));
  // Not for those who draw on a thread of their own, or look at the picture next.
  static const bool threaded = getenv("ANDROPKG_NO_RENDER_THREAD") == nullptr;
  bool later = threaded && s && frame->onGpu && !p->weak && !tDrawing && !RenderThread::Here();
  CanvasContext::Target target;
  target.gpu = frame->onGpu ? andropkg_gpu::Context() : nullptr;
  if (s) {
    std::lock_guard<std::mutex> g(s->lock);
    target.width = s->width;
    target.height = s->height;
    target.frameNumber = static_cast<int64_t>(s->frames) + 1;
  }
  jint result;
  nsecs_t ownFrame = -1;
  {
    Drawing d;
    frame->Stamp(FrameInfoIndex::SyncStart);
    result = p->context.sync(info ? TreeInfo::MODE_FULL : TreeInfo::MODE_RT_ONLY, info, target);
    if (p->frame && info) {
      d.Unlock();
      jobject callback = std::exchange(p->frame, nullptr);
      if (!env->ExceptionCheck()) {
        jobject commit = env->CallObjectMethod(callback, gRenderer.onFrame, result, jlong(target.frameNumber));
        if (!env->ExceptionCheck() && commit) SetRef(env, &p->committed, commit);
        env->DeleteLocalRef(commit);
      }
      env->DeleteGlobalRef(callback);
      d.Lock();
    }
    frame->dropped = result & CanvasContext::kDropped;
    if (!p->context.pinned()) later = false;  // (a bitmap that may be changed next)
    // Who draws the next one, if the views don't: the render thread, or this one.
    const nsecs_t delay = p->context.nextFrameDelay();
    if (later && !(result & (CanvasContext::kUiRedraw | CanvasContext::kDropped))) {
      ownFrame = p->context.animates() ? 0 : delay;
    } else if (p->context.animates()) {
      result |= CanvasContext::kUiRedraw;
    } else if (delay >= 0 && !frame->dropped) {
      if (auto looper = android::Looper::getForThread()) {
        constexpr nsecs_t kSoonest = 8 * 1000000LL;  // (one that is still being decoded is asked for again)
        looper->sendMessageDelayed(std::max(delay, kSoonest), android::sp<NextFrame>::make(ref), android::Message(0));
      }
    }
    if (frame->dropped) later = false;
    frame->transactions = std::exchange(tDeferred, {});
  }
  if (info) {
    if (s && !frame->dropped) frame->consumer = TakeSyncNext(s);
    frame->committed = std::exchange(p->committed, nullptr);
    frame->completed = std::exchange(p->completed, nullptr);
    frame->observers = p->context.observers;
  }
  if (later) {
    p->drawing = frame;
    frame->later = true;
    if (!frame->transactions.empty()) RenderThread::Get().HasTransactions(1);
    RenderThread::Get().Post([frame](JNIEnv* env) {
      frame->Draw();
      frame->Show(env);
    });
  } else {
    frame->Draw();
    frame->Show(env);
  }
  if (ownFrame >= 0) PostOwnFrame(ref, s, generation, ownFrame);
  return result;
}

jint hr_syncAndDraw(JNIEnv* env, jclass, jlong proxy, jlongArray jinfo, jint size) {
  int64_t info[android::uirenderer::UI_THREAD_FRAME_INFO_SIZE] = {};
  static_assert(sizeof(jlong) == sizeof(int64_t));
  env->GetLongArrayRegion(jinfo, 0, std::min<jint>(size, std::size(info)), reinterpret_cast<jlong*>(info));
  RendererRef ref = *Ptr<RendererRef>(proxy);
  return DrawFrame(env, ref, info);
}

// What a frame reads, changed: with the GPU, since the render thread may be drawing one of its own.
template <typename Change>
void Set(jlong proxy, Change change) {
  RendererProxy* p = Resting(proxy);
  Drawing d;
  change(*p);
}
void hr_setLightGeometry(JNIEnv*, jclass, jlong proxy, jfloat x, jfloat y, jfloat z, jfloat radius) {
  Set(proxy, [&](RendererProxy& p) { p.context.setLightGeometry({x, y, z}, radius); });
}
void hr_setLightAlpha(JNIEnv*, jclass, jlong proxy, jfloat ambient, jfloat spot) {
  Set(proxy, [&](RendererProxy& p) {
    p.context.setLightAlpha(static_cast<uint8_t>(255 * ambient), static_cast<uint8_t>(255 * spot));
  });
}
void hr_setForceDark(JNIEnv*, jclass, jlong proxy, jboolean on) {
  Set(proxy, [&](RendererProxy& p) { p.context.setForceDark(on); });
}
void hr_setStopped(JNIEnv*, jclass, jlong proxy, jboolean on) {
  Set(proxy, [&](RendererProxy& p) { p.context.setStopped(on); });
}
void hr_forceNext(JNIEnv*, jclass, jlong proxy) {
  Set(proxy, [](RendererProxy& p) { p.force = true; });
}
jfloat hr_setColorMode(JNIEnv*, jclass, jlong, jint) { return 1; }  // (the picture is sRGB)
void hr_stopDrawing(JNIEnv*, jclass, jlong proxy) {
  Set(proxy, [](RendererProxy& p) { p.context.stopDrawing(); });
}
void hr_destroyResources(JNIEnv*, jclass, jlong proxy) {
  Set(proxy, [](RendererProxy& p) { p.context.destroyHardwareResources(); });
}
void hr_registerNode(JNIEnv*, jclass, jlong root, jlong node) {
  Ptr<RootRenderNode>(root)->attachAnimatingNode(Ptr<RenderNode>(node));
}
void hr_registerVector(JNIEnv*, jclass, jlong root, jlong animator) {
  Ptr<RootRenderNode>(root)->addVectorDrawableAnimator(Ptr<android::uirenderer::PropertyValuesAnimatorSet>(animator));
}
void hr_addNode(JNIEnv*, jclass, jlong proxy, jlong node, jboolean front) {
  Set(proxy, [&](RendererProxy& p) { p.context.addRenderNode(Ptr<RenderNode>(node), front); });
}
void hr_removeNode(JNIEnv*, jclass, jlong proxy, jlong node) {
  Set(proxy, [&](RendererProxy& p) { p.context.removeRenderNode(Ptr<RenderNode>(node)); });
}
void hr_addObserver(JNIEnv*, jclass, jlong proxy, jlong observer) {
  Renderer(proxy)->context.observers.emplace_back(Ptr<android::uirenderer::FrameMetricsObserver>(observer));
}
void hr_removeObserver(JNIEnv*, jclass, jlong proxy, jlong observer) {
  auto& all = Renderer(proxy)->context.observers;
  all.erase(std::remove(all.begin(), all.end(), Ptr<android::uirenderer::FrameMetricsObserver>(observer)), all.end());
}
jobject hr_createHardwareBitmap(JNIEnv* env, jclass, jlong node, jint width, jint height) {
  return android::andropkg_render_node_bitmap(env, node, width, height);
}

// HardwareBufferRenderer: a RenderNode drawn into a HardwareBuffer, at once and in memory.
struct BufferRenderer {
  AHardwareBuffer* buffer;
  jlong root;
};
jlong hbr_create(JNIEnv* env, jclass, jobject jbuffer, jlong root) {
  AHardwareBuffer* b = AHardwareBuffer_fromHardwareBuffer(env, jbuffer);
  if (!b) return 0;
  AHardwareBuffer_acquire(b);
  return reinterpret_cast<jlong>(new BufferRenderer{b, root});
}
void hbr_free(BufferRenderer* r) {
  AHardwareBuffer_release(r->buffer);
  delete r;
}
jlong hbr_finalizer(JNIEnv*, jclass) { return reinterpret_cast<jlong>(&hbr_free); }
void hbr_light4(JNIEnv*, jclass, jlong, jfloat, jfloat, jfloat, jfloat) {}
void hbr_light2(JNIEnv*, jclass, jlong, jfloat, jfloat) {}
void hbr_destroyRoot(JNIEnv*, jclass, jlong) {}  // (the RenderNode is its Java object's)
jint hbr_render(JNIEnv* env, jclass c, jlong renderer, jint transform, jint width, jint height, jlong colorSpace,
                jobject callback) {
  constexpr jint kSuccess = 0, kErrorUnknown = 1;  // HardwareBufferRenderer.RenderResult
  auto* r = Ptr<BufferRenderer>(renderer);
  AHardwareBuffer_Desc d;
  AHardwareBuffer_describe(r->buffer, &d);
  SkColorType type = d.format == AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM       ? kRGBA_8888_SkColorType
                     : d.format == AHARDWAREBUFFER_FORMAT_R16G16B16A16_FLOAT ? kRGBA_F16_SkColorType
                     : d.format == AHARDWAREBUFFER_FORMAT_R10G10B10A2_UNORM  ? kRGBA_1010102_SkColorType
                                                                             : kUnknown_SkColorType;
  IOSurfaceRef memory = andropkg_hardware_buffer_surface(r->buffer);
  jint status = kErrorUnknown;
  if (type != kUnknown_SkColorType && memory && IOSurfaceLock(memory, 0, nullptr) == 0) {
    SkBitmap pixels;
    pixels.installPixels(SkImageInfo::Make(static_cast<int>(d.width), static_cast<int>(d.height), type, kPremul_SkAlphaType,
                                           GraphicsJNI::getNativeColorSpace(colorSpace)),
                         IOSurfaceGetBaseAddress(memory), IOSurfaceGetBytesPerRow(memory));
    pixels.eraseColor(SK_ColorTRANSPARENT);
    SkCanvas canvas(pixels);
    if (transform == ANATIVEWINDOW_TRANSFORM_ROTATE_90) canvas.translate(static_cast<float>(d.width), 0), canvas.rotate(90);
    if (transform == ANATIVEWINDOW_TRANSFORM_ROTATE_180) canvas.translate(static_cast<float>(d.width), static_cast<float>(d.height)), canvas.rotate(180);
    if (transform == ANATIVEWINDOW_TRANSFORM_ROTATE_270) canvas.translate(0, static_cast<float>(d.height)), canvas.rotate(270);
    canvas.clipRect(SkRect::MakeIWH(width, height));
    android::andropkg_draw_render_node(&canvas, r->root);
    IOSurfaceUnlock(memory, 0, nullptr);
    status = kSuccess;
  }
  env->CallStaticVoidMethod(c, env->GetStaticMethodID(c, "invokeRenderCallback", "(Ljava/util/function/Consumer;II)V"), callback,
                            jint(-1), status);  // (no fence: it is done)
  return status;
}
}  // namespace

namespace {
struct {
  jclass clazz;
  jfieldID texture, producer;  // SurfaceTexture.mSurfaceTexture, mProducer
  jmethodID postEvent;         // static postEventFromNative(WeakReference)
  jmethodID ctor;              // SurfaceTexture(boolean singleBufferMode)
  jmethodID setListener;       // setOnFrameAvailableListener(OnFrameAvailableListener)
  jmethodID setDefaultSize;    // setDefaultBufferSize(int, int)
  jfieldID tvSurface, tvListener, tvUpdateListener, tvMatrix;  // TextureView.mSurface, ...
  jfieldID tvUpdateLayer, tvUpdateSurface, tvOpaque;  // booleans
  jfieldID tvNativeWindow;     // TextureView.mNativeWindow (lockCanvas' window: the texture's buffer)
  jmethodID onAvailable, onUpdated;  // SurfaceTextureListener.onSurfaceTextureAvailable, ...Updated
  jmethodID getWidth, getHeight, isHardware;
  jfieldID matrixNative;       // Matrix.native_instance
} gTex;

void Unref(Texture* t) {
  if (--t->refs > 0) return;
  t->SetBuffer(nullptr);
  t->SetBuffer(nullptr);
  delete t;
}

// A SurfaceTexture's Texture (none: released), kept while in use: another thread may release it.
class TextureRef {
 public:
  TextureRef(JNIEnv* env, jobject st) {
    std::lock_guard<std::mutex> g(gTextureLock);
    t_ = st ? reinterpret_cast<Texture*>(env->GetLongField(st, gTex.texture)) : nullptr;
    if (t_) t_->refs++;
  }
  ~TextureRef() {
    if (t_) Unref(t_);
  }
  TextureRef(const TextureRef&) = delete;
  TextureRef& operator=(const TextureRef&) = delete;
  explicit operator bool() const { return t_ != nullptr; }
  Texture* operator->() const { return t_; }
  Texture* get() const { return t_; }

 private:
  Texture* t_;
};

void NotifyTexture(WindowSurface* s) {
  JavaVM* vm = android::AndroidRuntime::getJavaVM();
  JNIEnv* env = nullptr;
  bool attached = false;
  if (vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK) {
    if (vm->AttachCurrentThread(&env, nullptr) != JNI_OK) return;
    attached = true;
  }
  jobject weak = nullptr;
  {
    std::lock_guard<std::mutex> g(s->lock);
    if (s->timestampNs < 0) s->timestampNs = systemTime(SYSTEM_TIME_MONOTONIC);
  }
  {
    std::lock_guard<std::mutex> g(gTextureLock);
    if (s->texture) weak = env->NewLocalRef(s->texture->weakSelf);
  }
  if (weak) {
    env->CallStaticVoidMethod(gTex.clazz, gTex.postEvent, weak);
    env->ExceptionClear();
    env->DeleteLocalRef(weak);
  }
  if (attached) vm->DetachCurrentThread();
}

// The transform from texture coordinates (t upwards) of the picture as its producer wants it
// seen to those of the buffer (whose first row, the top one, is at t = 0): GLConsumer's.
void PlacementMatrix(const WindowSurface::Placement& p, int w, int h, float m[16]) {
  SkRect src = p.src.isEmpty() ? SkRect::MakeIWH(w, h) : p.src;
  // A cropped picture must not bleed: linear filtering reads half a pixel around.
  if (src.width() < static_cast<float>(w) && src.width() > 1) src.inset(0.5f, 0);
  if (src.height() < static_cast<float>(h) && src.height() > 1) src.inset(0, 0.5f);
  auto map = [&](float s, float t, float* u, float* v) {
    float x = s - 0.5f, y = 0.5f - t;  // from the picture's centre, y down
    if (p.mirror) x = -x;
    float a = x, b = y;
    switch (((p.rotation % 360) + 360) % 360) {  // undone (DrawPlaced turns clockwise)
      case 90: a = y; b = -x; break;
      case 180: a = -x; b = -y; break;
      case 270: a = -y; b = x; break;
    }
    *u = (src.left() + (a + 0.5f) * src.width()) / static_cast<float>(w);
    *v = (src.top() + (b + 0.5f) * src.height()) / static_cast<float>(h);
  };
  float u0, v0, us, vs, ut, vt;
  map(0, 0, &u0, &v0);
  map(1, 0, &us, &vs);
  map(0, 1, &ut, &vt);
  const float result[16] = {us - u0, vs - v0, 0, 0, ut - u0, vt - v0, 0, 0, 0, 0, 1, 0, u0, v0, 0, 1};  // (by column)
  memcpy(m, result, sizeof result);
}

// libandropkg_gl (runtime/opengl/external.h), loaded after this library.
struct GlFunctions {
  bool (*externalImage)(uint32_t texture, void* pixelBuffer, const void* rgba, int w, int h);
  void* (*currentContext)();
  void (*deleteTexture)(uint32_t texture);
  GlFunctions() {
    externalImage = reinterpret_cast<decltype(externalImage)>(dlsym(RTLD_DEFAULT, "andropkg_gl_external_image"));
    currentContext = reinterpret_cast<decltype(currentContext)>(dlsym(RTLD_DEFAULT, "andropkg_gl_current_context"));
    deleteTexture = reinterpret_cast<decltype(deleteTexture)>(dlsym(RTLD_DEFAULT, "andropkg_gl_delete_texture"));
  }
  explicit operator bool() const { return externalImage && currentContext && deleteTexture; }
};
const GlFunctions& Gl() {
  static const GlFunctions f;
  return f;
}

constexpr int kInvalidOperation = -38;  // android::INVALID_OPERATION (-ENOSYS)

// The texture shows the surface's latest frame. Under t->lock, its context current. False: that
// frame was drawn on the GPU (before a GL context took the frames), whose lock must be held too.
bool LatchLocked(Texture* t, bool gpuHeld) {
  WindowSurface* s = t->surface;
  CVPixelBufferRef pb = nullptr;
  sk_sp<SkImage> image;
  std::vector<uint32_t> pixels;
  int w, h;
  {
    std::lock_guard<std::mutex> g(s->lock);
    if (s->frames == t->frame) {  // nothing new (or nothing yet)
      Gl().externalImage(t->name, nullptr, nullptr, 0, 0);
      return true;
    }
    if (!s->videoBuffer && s->gpuFrame && !gpuHeld) return false;
    w = s->drawnW;
    h = s->drawnH;
    if (s->videoBuffer) {
      pb = CVPixelBufferRetain(s->videoBuffer);
      w = static_cast<int>(CVPixelBufferGetWidth(pb));
      h = static_cast<int>(CVPixelBufferGetHeight(pb));
    } else if (s->gpuFrame) {
      image = s->gpuFrame;
    } else if (w > 0 && h > 0 && s->pixels.size() >= static_cast<size_t>(w) * h) {
      pixels = s->pixels;
    }
    t->frame = s->frames;
    if (s->timestampNs < 0) s->timestampNs = systemTime(SYSTEM_TIME_MONOTONIC);  // (not notified yet)
    t->timestampNs = s->timestampNs;
    PlacementMatrix(s->placement, w, h, t->matrix);
  }
  if (image) {
    if (image->isTextureBacked()) image = andropkg_gpu::RasterImageOf(image);
    if (image) {
      w = image->width();
      h = image->height();
      pixels.resize(static_cast<size_t>(w) * h);
      SkImageInfo info = SkImageInfo::Make(w, h, kRGBA_8888_SkColorType, kPremul_SkAlphaType);
      if (!image->readPixels(nullptr, info, pixels.data(), static_cast<size_t>(w) * 4, 0, 0)) pixels.clear();
    }
  }
  if (pb || !pixels.empty()) {
    Gl().externalImage(t->name, pb, pb ? nullptr : pixels.data(), w, h);
    t->SetBuffer(pb);
  }
  return true;
}

int UpdateTexImage(Texture* t, bool gpuHeld = false) {
  std::unique_lock<std::mutex> g(t->lock);
  void* context = Gl() ? Gl().currentContext() : nullptr;
  if (t->released || !t->attached || !context || (t->context && t->context != context)) {
    ALOGE("andropkg: updateTexImage: %s", t->released    ? "the SurfaceTexture is released"
                                          : !t->attached ? "the SurfaceTexture is not attached to an OpenGL ES context"
                                          : !context     ? "no OpenGL ES context is current"
                                                         : "another OpenGL ES context is current");
    return kInvalidOperation;
  }
  t->context = context;
  if (LatchLocked(t, gpuHeld)) return 0;
  g.unlock();
  std::lock_guard<andropkg_gpu::Lock> gpu(andropkg_gpu::Mutex());
  return UpdateTexImage(t, true);
}

int AttachToGl(Texture* t, uint32_t name) {
  std::lock_guard<std::mutex> g(t->lock);
  void* context = Gl() ? Gl().currentContext() : nullptr;
  if (t->released || t->attached || !context) {
    ALOGE("andropkg: attachToGLContext: %s", t->released   ? "the SurfaceTexture is released"
                                             : t->attached ? "the SurfaceTexture is attached already"
                                                           : "no OpenGL ES context is current");
    return kInvalidOperation;
  }
  t->attached = true;
  t->name = name;
  t->context = context;
  t->surface->toGl = true;
  // It goes on with the frame it had.
  Gl().externalImage(name, t->buffer, nullptr, 0, 0);
  if (!t->buffer) t->frame = 0;
  return 0;
}

int DetachFromGl(Texture* t) {
  std::lock_guard<std::mutex> g(t->lock);
  void* context = Gl() ? Gl().currentContext() : nullptr;
  if (t->released || !t->attached || !context || (t->context && t->context != context)) {
    ALOGE("andropkg: detachFromGLContext: %s", t->attached ? "its OpenGL ES context is not current" : "not attached");
    return kInvalidOperation;
  }
  Gl().deleteTexture(t->name);
  t->attached = false;
  t->name = 0;
  t->context = nullptr;
  t->surface->toGl = false;
  return 0;
}

void st_init(JNIEnv* env, jobject thiz, jboolean detached, jint name, jboolean, jobject weakSelf) {
  auto* t = new Texture;
  t->surface = new WindowSurface;
  t->surface->width = t->surface->height = 1;
  t->attached = !detached;
  t->name = static_cast<uint32_t>(name);
  t->surface->toGl = t->attached;
  t->weakSelf = env->NewGlobalRef(weakSelf);
  t->surface->texture = t;
  env->SetLongField(thiz, gTex.texture, reinterpret_cast<jlong>(t));
  env->SetLongField(thiz, gTex.producer, reinterpret_cast<jlong>(t->surface));
}
void st_release(JNIEnv* env, jobject thiz) {
  Texture* t;
  {
    std::lock_guard<std::mutex> g(gTextureLock);
    t = reinterpret_cast<Texture*>(env->GetLongField(thiz, gTex.texture));
    env->SetLongField(thiz, gTex.texture, 0);
    // The buffer stays (a producer may still hold its Surface), detached and emptied.
    if (t) t->surface->texture = nullptr;
  }
  if (!t) return;
  {
    Dropped dropped;
    std::lock_guard<std::mutex> tg(t->lock);
    t->released = true;
    std::lock_guard<std::mutex> sg(t->surface->lock);
    t->surface->pixels.clear();
    dropped.Take(t->surface);
    t->surface->SetVideoBuffer(nullptr);
  }
  env->DeleteGlobalRef(t->weakSelf);
  Unref(t);
}
void st_setDefaultBufferSize(JNIEnv* env, jobject thiz, jint w, jint h) {
  if (TextureRef t(env, thiz); t) {
    std::lock_guard<std::mutex> g(t->surface->lock);
    t->surface->width = std::max(1, (int)w);
    t->surface->height = std::max(1, (int)h);
  }
}
void st_updateTexImage(JNIEnv* env, jobject thiz) {
  TextureRef t(env, thiz);
  if (!t || UpdateTexImage(t.get()) != 0) {
    jniThrowException(env, "java/lang/IllegalStateException",
                      "Unable to update texture contents (see logcat for details)");
  }
}
void st_releaseTexImage(JNIEnv*, jobject) {}  // (single buffer mode: the producer never waits here)
jint st_zeroInt(JNIEnv*, jobject) { return 0; }
jint st_attach(JNIEnv* env, jobject thiz, jint name) {
  TextureRef t(env, thiz);
  return t ? AttachToGl(t.get(), static_cast<uint32_t>(name)) : kInvalidOperation;
}
jint st_detach(JNIEnv* env, jobject thiz) {
  TextureRef t(env, thiz);
  return t ? DetachFromGl(t.get()) : kInvalidOperation;
}
void st_getTransformMatrix(JNIEnv* env, jobject thiz, jfloatArray m) {
  TextureRef t(env, thiz);
  if (!t || !m || env->GetArrayLength(m) < 16) return;
  std::lock_guard<std::mutex> g(t->lock);
  env->SetFloatArrayRegion(m, 0, 16, t->matrix);
}
jlong st_getTimestamp(JNIEnv* env, jobject thiz) {
  TextureRef t(env, thiz);
  if (!t) return 0;
  std::lock_guard<std::mutex> g(t->lock);
  return t->timestampNs;
}
jboolean st_isReleased(JNIEnv* env, jobject thiz) { return !TextureRef(env, thiz); }
jlong s_createFromSurfaceTexture(JNIEnv* env, jclass, jobject st) {
  TextureRef t(env, st);
  if (!t) {
    jniThrowException(env, "android/view/Surface$OutOfResourcesException", "SurfaceTexture has been released");
    return 0;
  }
  return reinterpret_cast<jlong>(t->surface);
}

// TextureView.draw(Canvas) (ART makes it native, class_linker.cc kOverrides): what the hardware
// renderer's texture layer does. The SurfaceTexture is created when the view first draws with a
// size (TextureView.getTextureLayer) and announced to the listener; then the latest frame is
// drawn over the view's bounds, through setTransform's matrix.
// A copy of a 32BGRA pixel buffer's pixels as a raster image.
sk_sp<SkImage> RasterCopyOf(CVPixelBufferRef pb, bool alpha) {
  if (CVPixelBufferLockBaseAddress(pb, kCVPixelBufferLock_ReadOnly) != kCVReturnSuccess) return nullptr;
  SkImageInfo info = SkImageInfo::Make((int)CVPixelBufferGetWidth(pb), (int)CVPixelBufferGetHeight(pb),
                                       kBGRA_8888_SkColorType, alpha ? kPremul_SkAlphaType : kOpaque_SkAlphaType);
  sk_sp<SkImage> image = SkImage::MakeRasterCopy(
      SkPixmap(info, CVPixelBufferGetBaseAddress(pb), CVPixelBufferGetBytesPerRow(pb)));
  CVPixelBufferUnlockBaseAddress(pb, kCVPixelBufferLock_ReadOnly);
  return image;
}

// A surface's latest frame and how it is placed; null: none yet. `inMemory`: for a canvas in memory
// (a view snapshot, a software layer), so a frame on the GPU is read back.
sk_sp<SkImage> LatestFrame(WindowSurface* s, bool inMemory, WindowSurface::Placement* placement, Dropped* dropped) {
  sk_sp<SkImage> image;
  {
    std::lock_guard<std::mutex> g(s->lock);
    *placement = s->placement;
    if (s->gpuFrame && inMemory && s->gpuFrame == s->videoImage && s->videoBuffer) {
      image = RasterCopyOf(s->videoBuffer, s->videoAlpha);  // a video frame: its pixels are in memory already
    } else if (s->gpuFrame) {
      image = s->gpuFrame;
    } else if (s->drawnW > 0 && s->pixels.size() >= static_cast<size_t>(s->drawnW) * s->drawnH) {
      SkImageInfo info = SkImageInfo::Make(s->drawnW, s->drawnH, kRGBA_8888_SkColorType, kPremul_SkAlphaType);
      image = SkImage::MakeRasterCopy(SkPixmap(info, s->pixels.data(), static_cast<size_t>(s->drawnW) * 4));
    }
  }
  if (image && image->isTextureBacked() && inMemory) {
    sk_sp<SkImage> raster = andropkg_gpu::RasterImageOf(image);
    dropped->Take(&image);
    image = std::move(raster);
  }
  return image;
}

// A surface's latest frame scaled into a bitmap (over what it had). `src`: the part of it, in pixels.
bool CopyFrameInto(const sk_sp<SkImage>& image, const WindowSurface::Placement& placement, int w, int h,
                   const SkRect& src, const SkBitmap& to) {
  if (to.drawsNothing() || src.isEmpty()) return false;
  SkCanvas canvas(to);
  canvas.clear(SK_ColorTRANSPARENT);
  canvas.scale(to.width() / src.width(), to.height() / src.height());
  canvas.translate(-src.fLeft, -src.fTop);
  DrawPlaced(&canvas, image, placement, SkRect::MakeIWH(w, h), nullptr);
  return true;
}

// PixelCopy: what a surface shows, without what lies over or under it (HardwareRenderer's
// copySurfaceInto; results: PixelCopy.SUCCESS...). Of a size of its own: the request's bitmap,
// or one it makes when told the size.
void hr_copySurfaceInto(JNIEnv* env, jclass, jobject surface, jint left, jint top, jint right, jint bottom,
                        jobject request) {
  enum { kSuccess = 0, kSourceNoData = 3, kSourceInvalid = 4, kDestinationInvalid = 5 };
  jclass cls = env->GetObjectClass(request);
  static jmethodID destination = env->GetMethodID(cls, "getDestinationBitmap", "(II)J");
  static jmethodID finished = env->GetMethodID(cls, "onCopyFinished", "(I)V");
  int result = kSourceInvalid;
  if (!tDrawing) RenderThread::Get().Finish();  // (what was drawn before it is in the picture)
  if (ANativeWindow* window = ANativeWindow_fromSurface(env, surface)) {
    auto* s = reinterpret_cast<WindowSurface*>(window);
    Dropped dropped;
    WindowSurface::Placement placement;
    sk_sp<SkImage> image = LatestFrame(s, true, &placement, &dropped);
    result = kSourceNoData;
    if (image) {
      int w = image->width(), h = image->height();
      if (placement.rotation % 180 != 0) std::swap(w, h);
      SkRect src = SkRect::MakeLTRB(left, top, right, bottom);
      if (src.isEmpty()) src = SkRect::MakeIWH(w, h);
      SkBitmap to;
      jlong bitmap = env->CallLongMethod(request, destination, static_cast<jint>(src.width()), static_cast<jint>(src.height()));
      if (!env->ExceptionCheck() && bitmap != 0) android::bitmap::toBitmap(bitmap).getSkBitmap(&to);
      result = src.intersect(SkRect::MakeIWH(w, h)) && CopyFrameInto(image, placement, w, h, src, to) ? kSuccess
                                                                                                     : kDestinationInvalid;
    }
    ANativeWindow_release(window);
  }
  if (!env->ExceptionCheck()) env->CallVoidMethod(request, finished, result);
}

// TextureView.getBitmap(Bitmap) (made native like draw): the frame scaled to the bitmap, without
// setTransform's matrix, as on Android.
jobject tv_getBitmap(JNIEnv* env, jobject view, jobject bitmap) {
  jobject st = bitmap ? env->GetObjectField(view, gTex.tvSurface) : nullptr;
  if (!st) return bitmap;
  Dropped dropped;
  WindowSurface::Placement placement;
  sk_sp<SkImage> image;
  {
    TextureRef t(env, st);
    if (t) image = LatestFrame(t->surface, true, &placement, &dropped);
  }
  env->DeleteLocalRef(st);
  if (!image) return bitmap;
  SkBitmap to;
  GraphicsJNI::getNativeBitmap(env, bitmap)->getSkBitmap(&to);
  CopyFrameInto(image, placement, to.width(), to.height(), SkRect::MakeIWH(to.width(), to.height()), to);
  return bitmap;
}

// A TextureView in a display list: whatever its latest frame is when that is played, with the
// transform that the view has then.
class TextureFrame : public SkDrawable {
 public:
  TextureFrame(JNIEnv* env, jobject texture, jobject matrix, int w, int h)
      : texture_(env->NewWeakGlobalRef(texture)), matrix_(matrix ? env->NewWeakGlobalRef(matrix) : nullptr), w_(w), h_(h) {}
  ~TextureFrame() override {
    JNIEnv* env = android::AndroidRuntime::getJNIEnv();
    if (!env) return;
    env->DeleteWeakGlobalRef(texture_);
    if (matrix_) env->DeleteWeakGlobalRef(matrix_);
  }

 protected:
  SkRect onGetBounds() override { return SkRect::MakeIWH(w_, h_); }
  void onDraw(SkCanvas* canvas) override {
    JNIEnv* env = android::AndroidRuntime::getJNIEnv();
    if (!env) return;
    jobject texture = env->NewLocalRef(texture_), matrix = matrix_ ? env->NewLocalRef(matrix_) : nullptr;
    if (TextureRef t{env, texture}) {
      Dropped dropped;
      WindowSurface::Placement placement;
      if (sk_sp<SkImage> image = LatestFrame(t->surface, canvas->recordingContext() == nullptr, &placement, &dropped)) {
        SkAutoCanvasRestore restore(canvas, true);
        if (auto* m = matrix ? reinterpret_cast<SkMatrix*>(env->GetLongField(matrix, gTex.matrixNative)) : nullptr) {
          canvas->concat(*m);
        }
        DrawPlaced(canvas, image, placement, SkRect::MakeIWH(w_, h_), nullptr);
      }
    }
    env->DeleteLocalRef(texture);
    env->DeleteLocalRef(matrix);
  }

 private:
  jweak texture_, matrix_;
  int w_, h_;
};

void tv_draw(JNIEnv* env, jobject view, jobject canvas) {
  int w = env->CallIntMethod(view, gTex.getWidth), h = env->CallIntMethod(view, gTex.getHeight);
  if (w <= 0 || h <= 0) return;
  jobject st = env->GetObjectField(view, gTex.tvSurface);
  if (st == nullptr) {
    st = env->NewObject(gTex.clazz, gTex.ctor, JNI_FALSE);
    if (env->ExceptionCheck() || st == nullptr) return;
    env->SetObjectField(view, gTex.tvSurface, st);
    if (TextureRef made{env, st}) {
      env->SetLongField(view, gTex.tvNativeWindow, reinterpret_cast<jlong>(made->surface));  // (lockCanvas)
      made->surface->opaque = env->GetBooleanField(view, gTex.tvOpaque) != JNI_FALSE;
    }
    env->CallVoidMethod(st, gTex.setDefaultSize, w, h);
    jobject update = env->GetObjectField(view, gTex.tvUpdateListener);
    env->CallVoidMethod(st, gTex.setListener, update);  // -> updateLayer(): invalidate on new frames
    if (update) env->DeleteLocalRef(update);
    jobject listener = env->GetObjectField(view, gTex.tvListener);
    if (listener) {
      env->CallVoidMethod(listener, gTex.onAvailable, st, w, h);
      env->DeleteLocalRef(listener);
    }
    if (env->ExceptionCheck()) return;  // the app's exception, thrown from draw as on Android
  }
  if (env->GetBooleanField(view, gTex.tvUpdateSurface)) {  // setSurfaceTexture: the app's own
    env->SetBooleanField(view, gTex.tvUpdateSurface, JNI_FALSE);
    if (TextureRef(env, st)) {
      env->CallVoidMethod(st, gTex.setDefaultSize, w, h);
      jobject update = env->GetObjectField(view, gTex.tvUpdateListener);
      env->CallVoidMethod(st, gTex.setListener, update);
      if (update) env->DeleteLocalRef(update);
    }
    if (env->ExceptionCheck()) return;
  }
  TextureRef t(env, st);
  if (t) t->surface->opaque = env->GetBooleanField(view, gTex.tvOpaque) != JNI_FALSE;
  if (env->GetBooleanField(view, gTex.tvUpdateLayer)) {  // a new frame (or size): applyUpdate
    env->SetBooleanField(view, gTex.tvUpdateLayer, JNI_FALSE);
    if (t) {  // (what the hardware renderer's updateTexImage does)
      std::lock_guard<std::mutex> tg(t->lock);
      std::lock_guard<std::mutex> g(t->surface->lock);
      if (!t->attached && t->surface->frames > 0) {
        t->timestampNs = t->surface->timestampNs;
        CVPixelBufferRef pb = t->surface->videoBuffer;
        PlacementMatrix(t->surface->placement, pb ? (int)CVPixelBufferGetWidth(pb) : t->surface->drawnW,
                        pb ? (int)CVPixelBufferGetHeight(pb) : t->surface->drawnH, t->matrix);
      }
    }
    if (jobject listener = env->GetObjectField(view, gTex.tvListener)) {
      env->CallVoidMethod(listener, gTex.onUpdated, st);
      env->DeleteLocalRef(listener);
      if (env->ExceptionCheck()) return;
      if (!TextureRef(env, st)) return;  // released by it
    }
  }
  SkCanvas* sk = android::andropkg_skcanvas_of(env, canvas);
  if (!t || !sk) return;
  if (env->CallBooleanMethod(canvas, gTex.isHardware)) {  // it is recorded
    jobject matrix = env->GetObjectField(view, gTex.tvMatrix);
    sk_sp<SkDrawable> frame(new TextureFrame(env, st, matrix, w, h));
    sk->drawDrawable(frame.get());
    env->DeleteLocalRef(matrix);
    return;
  }
  env->DeleteLocalRef(st);
  Dropped dropped;
  WindowSurface::Placement placement;
  sk_sp<SkImage> image = LatestFrame(t->surface, sk->recordingContext() == nullptr, &placement, &dropped);
  if (!image) return;
  sk->save();
  jobject matrix = env->GetObjectField(view, gTex.tvMatrix);
  if (matrix) {
    if (auto* m = reinterpret_cast<SkMatrix*>(env->GetLongField(matrix, gTex.matrixNative))) sk->concat(*m);
    env->DeleteLocalRef(matrix);
  }
  DrawPlaced(sk, image, placement, SkRect::MakeWH(w, h), nullptr);
  sk->restore();
}

// TextureView.lockCanvas/unlockCanvasAndPost: draw into the SurfaceTexture's buffer.
void tv_createNativeWindow(JNIEnv* env, jobject view, jobject st) {
  TextureRef t(env, st);
  env->SetLongField(view, gTex.tvNativeWindow, t ? reinterpret_cast<jlong>(t->surface) : 0);
}
void tv_destroyNativeWindow(JNIEnv* env, jobject view) { env->SetLongField(view, gTex.tvNativeWindow, 0); }
jboolean tv_lockCanvas(JNIEnv* env, jclass, jlong window, jobject canvas, jobject dirty) {
  if (window == 0) return JNI_FALSE;
  return s_lockCanvas(env, nullptr, window, canvas, dirty) != 0 && !env->ExceptionCheck();
}
void tv_unlockCanvasAndPost(JNIEnv* env, jclass, jlong window, jobject canvas) {
  if (window != 0) s_unlockCanvasAndPost(env, nullptr, window, canvas);
}

// <android/surface_texture.h>, <android/surface_texture_jni.h>: an ASurfaceTexture is the Texture.
NDK_EXPORT Texture* ASurfaceTexture_fromSurfaceTexture(JNIEnv* env, jobject st) {
  TextureRef t(env, st && env->IsInstanceOf(st, gTex.clazz) ? st : nullptr);
  if (t) t->refs++;
  return t.get();
}
NDK_EXPORT void ASurfaceTexture_release(Texture* t) {
  if (t) Unref(t);
}
NDK_EXPORT ANativeWindow* ASurfaceTexture_acquireANativeWindow(Texture* t) {
  return reinterpret_cast<ANativeWindow*>(t->surface);
}
NDK_EXPORT int ASurfaceTexture_attachToGLContext(Texture* t, uint32_t name) { return AttachToGl(t, name); }
NDK_EXPORT int ASurfaceTexture_detachFromGLContext(Texture* t) { return DetachFromGl(t); }
NDK_EXPORT int ASurfaceTexture_updateTexImage(Texture* t) { return UpdateTexImage(t); }
NDK_EXPORT void ASurfaceTexture_getTransformMatrix(Texture* t, float m[16]) {
  std::lock_guard<std::mutex> g(t->lock);
  memcpy(m, t->matrix, sizeof t->matrix);
}
NDK_EXPORT int64_t ASurfaceTexture_getTimestamp(Texture* t) {
  std::lock_guard<std::mutex> g(t->lock);
  return t->timestampNs;
}

void RegisterSurfaceTexture(JNIEnv* env) {
  jclass st = env->FindClass("android/graphics/SurfaceTexture");
  gTex.clazz = static_cast<jclass>(env->NewGlobalRef(st));
  gTex.texture = env->GetFieldID(st, "mSurfaceTexture", "J");
  gTex.producer = env->GetFieldID(st, "mProducer", "J");
  gTex.postEvent = env->GetStaticMethodID(st, "postEventFromNative", "(Ljava/lang/ref/WeakReference;)V");
  gTex.ctor = env->GetMethodID(st, "<init>", "(Z)V");
  gTex.setListener = env->GetMethodID(st, "setOnFrameAvailableListener",
                                      "(Landroid/graphics/SurfaceTexture$OnFrameAvailableListener;)V");
  gTex.setDefaultSize = env->GetMethodID(st, "setDefaultBufferSize", "(II)V");
  static const JNINativeMethod kSurfaceTexture[] = {
      {"nativeInit", "(ZIZLjava/lang/ref/WeakReference;)V", reinterpret_cast<void*>(st_init)},
      {"nativeFinalize", "()V", reinterpret_cast<void*>(st_release)},
      {"nativeRelease", "()V", reinterpret_cast<void*>(st_release)},
      {"nativeSetDefaultBufferSize", "(II)V", reinterpret_cast<void*>(st_setDefaultBufferSize)},
      {"nativeUpdateTexImage", "()V", reinterpret_cast<void*>(st_updateTexImage)},
      {"nativeReleaseTexImage", "()V", reinterpret_cast<void*>(st_releaseTexImage)},
      {"nativeDetachFromGLContext", "()I", reinterpret_cast<void*>(st_detach)},
      {"nativeAttachToGLContext", "(I)I", reinterpret_cast<void*>(st_attach)},
      {"nativeGetTransformMatrix", "([F)V", reinterpret_cast<void*>(st_getTransformMatrix)},
      {"nativeGetTimestamp", "()J", reinterpret_cast<void*>(st_getTimestamp)},
      {"nativeGetDataSpace", "()I", reinterpret_cast<void*>(st_zeroInt)},
      {"nativeIsReleased", "()Z", reinterpret_cast<void*>(st_isReleased)},
  };
  if (env->RegisterNatives(st, kSurfaceTexture, sizeof kSurfaceTexture / sizeof *kSurfaceTexture) != JNI_OK) {
    env->ExceptionClear();
    ALOGW("andropkg: SurfaceTexture natives not registered");
  }
  env->DeleteLocalRef(st);

  jclass tv = env->FindClass("android/view/TextureView");
  gTex.tvSurface = env->GetFieldID(tv, "mSurface", "Landroid/graphics/SurfaceTexture;");
  gTex.tvListener = env->GetFieldID(tv, "mListener", "Landroid/view/TextureView$SurfaceTextureListener;");
  gTex.tvUpdateListener =
      env->GetFieldID(tv, "mUpdateListener", "Landroid/graphics/SurfaceTexture$OnFrameAvailableListener;");
  gTex.tvMatrix = env->GetFieldID(tv, "mMatrix", "Landroid/graphics/Matrix;");
  gTex.tvNativeWindow = env->GetFieldID(tv, "mNativeWindow", "J");
  gTex.tvUpdateLayer = env->GetFieldID(tv, "mUpdateLayer", "Z");
  gTex.tvOpaque = env->GetFieldID(tv, "mOpaque", "Z");
  gTex.tvUpdateSurface = env->GetFieldID(tv, "mUpdateSurface", "Z");
  jclass view = env->FindClass("android/view/View");
  gTex.getWidth = env->GetMethodID(view, "getWidth", "()I");
  gTex.getHeight = env->GetMethodID(view, "getHeight", "()I");
  gTex.isHardware = env->GetMethodID(env->FindClass("android/graphics/Canvas"), "isHardwareAccelerated", "()Z");
  jclass lst = env->FindClass("android/view/TextureView$SurfaceTextureListener");
  gTex.onAvailable = env->GetMethodID(lst, "onSurfaceTextureAvailable", "(Landroid/graphics/SurfaceTexture;II)V");
  gTex.onUpdated = env->GetMethodID(lst, "onSurfaceTextureUpdated", "(Landroid/graphics/SurfaceTexture;)V");
  jclass matrix = env->FindClass("android/graphics/Matrix");
  gTex.matrixNative = env->GetFieldID(matrix, "native_instance", "J");
  static const JNINativeMethod kTextureView[] = {
      {"draw", "(Landroid/graphics/Canvas;)V", reinterpret_cast<void*>(tv_draw)},
      {"getBitmap", "(Landroid/graphics/Bitmap;)Landroid/graphics/Bitmap;", reinterpret_cast<void*>(tv_getBitmap)},
      {"nCreateNativeWindow", "(Landroid/graphics/SurfaceTexture;)V", reinterpret_cast<void*>(tv_createNativeWindow)},
      {"nDestroyNativeWindow", "()V", reinterpret_cast<void*>(tv_destroyNativeWindow)},
      {"nLockCanvas", "(JLandroid/graphics/Canvas;Landroid/graphics/Rect;)Z", reinterpret_cast<void*>(tv_lockCanvas)},
      {"nUnlockCanvasAndPost", "(JLandroid/graphics/Canvas;)V", reinterpret_cast<void*>(tv_unlockCanvasAndPost)},
  };
  if (env->ExceptionCheck() ||
      env->RegisterNatives(tv, kTextureView, sizeof kTextureView / sizeof *kTextureView) != JNI_OK) {
    env->ExceptionClear();
    ALOGW("andropkg: TextureView.draw stays Java (no TextureView frames)");
  }
}
}  // namespace

void andropkg_register_hardware_buffer(JNIEnv* env);  // hardware_buffer.cc

namespace android {
int register_android_view_ThreadedRenderer(JNIEnv* env);
int register_andropkg_software_render_node(JNIEnv* env);

int register_andropkg_window(JNIEnv* env) {
  andropkg_register_hardware_buffer(env);
  register_andropkg_software_render_node(env);
  ZeroFillNatives(env, "android/graphics/HardwareRenderer");
  register_android_view_ThreadedRenderer(env);  // the process-wide config natives, as before
  static const JNINativeMethod kHardwareRenderer[] = {
      M("nTrimMemory", "(I)V", hr_trimMemory),
      M("nCreateRootRenderNode", "()J", hr_createRootRenderNode),
      M("nCreateProxy", "(ZJ)J", hr_createProxy),
      M("nDeleteProxy", "(J)V", hr_deleteProxy),
      M("nSetSurface", "(JLandroid/view/Surface;Z)V", hr_setSurface),
      M("nDestroy", "(JJ)V", hr_destroy),
      M("nSyncAndDrawFrame", "(J[JI)I", hr_syncAndDraw),
      M("nSetLightGeometry", "(JFFFF)V", hr_setLightGeometry),
      M("nSetLightAlpha", "(JFF)V", hr_setLightAlpha),
      M("nSetForceDark", "(JZ)V", hr_setForceDark),
      M("nSetStopped", "(JZ)V", hr_setStopped),
      M("nForceDrawNextFrame", "(J)V", hr_forceNext),
      M("nSetColorMode", "(JI)F", hr_setColorMode),
      M("nStopDrawing", "(J)V", hr_stopDrawing),
      M("nDestroyHardwareResources", "(J)V", hr_destroyResources),
      M("nRegisterAnimatingRenderNode", "(JJ)V", hr_registerNode),
      M("nRegisterVectorDrawableAnimator", "(JJ)V", hr_registerVector),
      M("nAddRenderNode", "(JJZ)V", hr_addNode),
      M("nRemoveRenderNode", "(JJ)V", hr_removeNode),
      M("nAddObserver", "(JJ)V", hr_addObserver),
      M("nRemoveObserver", "(JJ)V", hr_removeObserver),
      M("nSetFrameCallback", "(JLandroid/graphics/HardwareRenderer$FrameDrawingCallback;)V", hr_setFrameCallback),
      M("nSetFrameCommitCallback", "(JLandroid/graphics/HardwareRenderer$FrameCommitCallback;)V", hr_setCommitCallback),
      M("nSetFrameCompleteCallback", "(JLandroid/graphics/HardwareRenderer$FrameCompleteCallback;)V", hr_setCompleteCallback),
      M("nCreateHardwareBitmap", "(JII)Landroid/graphics/Bitmap;", hr_createHardwareBitmap),
      M("nCopySurfaceInto", "(Landroid/view/Surface;IIIILandroid/graphics/HardwareRenderer$CopyRequest;)V", hr_copySurfaceInto),
  };
  gRenderer.onFrame = env->GetMethodID(env->FindClass("android/graphics/HardwareRenderer$FrameDrawingCallback"),
                                       "onFrameDraw", "(IJ)Landroid/graphics/HardwareRenderer$FrameCommitCallback;");
  gRenderer.accept = env->GetMethodID(env->FindClass("java/util/function/Consumer"), "accept", "(Ljava/lang/Object;)V");
  gRenderer.surfaceNative = env->GetFieldID(env->FindClass("android/view/Surface"), "mNativeObject", "J");
  gRenderer.onCommit = env->GetMethodID(env->FindClass("android/graphics/HardwareRenderer$FrameCommitCallback"),
                                        "onFrameCommit", "(Z)V");
  gRenderer.onComplete = env->GetMethodID(env->FindClass("android/graphics/HardwareRenderer$FrameCompleteCallback"),
                                          "onFrameComplete", "()V");
  REGISTER("android/graphics/HardwareRenderer", kHardwareRenderer);
  static const JNINativeMethod kBufferRenderer[] = {
      M("nCreateRootRenderNode", "()J", hr_createRootRenderNode),
      M("nDestroyRootRenderNode", "(J)V", hbr_destroyRoot),
      M("nCreateHardwareBufferRenderer", "(Landroid/hardware/HardwareBuffer;J)J", hbr_create),
      M("nGetFinalizer", "()J", hbr_finalizer),
      M("nRender", "(JIIIJLjava/util/function/Consumer;)I", hbr_render),
      M("nSetLightAlpha", "(JFF)V", hbr_light2),
      M("nSetLightGeometry", "(JFFFF)V", hbr_light4),
  };
  REGISTER("android/graphics/HardwareBufferRenderer", kBufferRenderer);

  for (const char* inert : {"android/view/SurfaceControl", "android/view/SurfaceSession",
                            "android/graphics/BLASTBufferQueue", "android/view/Surface",
                            "android/view/InputChannel", "android/view/InputEventReceiver",
                            "android/view/InputEventSender", "android/view/DisplayEventReceiver"}) {
    ZeroFillNatives(env, inert);
  }

  jclass surface = env->FindClass("android/view/Surface");
  gJni.surfaceClass = static_cast<jclass>(env->NewGlobalRef(surface));
  gJni.surfaceCtor = env->GetMethodID(surface, "<init>", "(J)V");
  jclass rect = env->FindClass("android/graphics/Rect");
  gJni.rectLeft = env->GetFieldID(rect, "left", "I");
  gJni.rectTop = env->GetFieldID(rect, "top", "I");
  gJni.rectRight = env->GetFieldID(rect, "right", "I");
  gJni.rectBottom = env->GetFieldID(rect, "bottom", "I");

  jclass der = env->FindClass("android/view/DisplayEventReceiver");
  gVsync.dispatchVsync = env->GetMethodID(der, "dispatchVsync", "(JJI)V");
  jclass data = env->FindClass("android/view/DisplayEventReceiver$VsyncEventData");
  gVsync.preferredFrameTimelineIndex = env->GetFieldID(data, "preferredFrameTimelineIndex", "I");
  gVsync.frameTimelinesLength = env->GetFieldID(data, "frameTimelinesLength", "I");
  gVsync.frameInterval = env->GetFieldID(data, "frameInterval", "J");
  gVsync.frameTimelines =
      env->GetFieldID(data, "frameTimelines", "[Landroid/view/DisplayEventReceiver$VsyncEventData$FrameTimeline;");
  jclass ft = env->FindClass("android/view/DisplayEventReceiver$VsyncEventData$FrameTimeline");
  gVsync.ftVsyncId = env->GetFieldID(ft, "vsyncId", "J");
  gVsync.ftExpectedPresentationTime = env->GetFieldID(ft, "expectedPresentationTime", "J");
  gVsync.ftDeadline = env->GetFieldID(ft, "deadline", "J");
  gVsync.dataClass = static_cast<jclass>(env->NewGlobalRef(data));
  gVsync.timelineClass = static_cast<jclass>(env->NewGlobalRef(ft));
  gVsync.dataCtor = env->GetMethodID(
      data, "<init>", "([Landroid/view/DisplayEventReceiver$VsyncEventData$FrameTimeline;IIJ)V");
  gVsync.timelineCtor = env->GetMethodID(ft, "<init>", "(JJJ)V");
  jclass ref = env->FindClass("java/lang/ref/Reference");
  gVsync.referenceGet = env->GetMethodID(ref, "get", "()Ljava/lang/Object;");
  if (env->ExceptionCheck()) {
    env->ExceptionDescribe();
    return -1;
  }

  static const JNINativeMethod kBlast[] = {
      M("nativeCreate", "(Ljava/lang/String;Z)J", bbq_create),
      M("nativeGetSurface", "(JZ)Landroid/view/Surface;", bbq_getSurface),
      M("nativeUpdate", "(JJJJI)V", bbq_update),
      M("nativeIsSameSurfaceControl", "(JJ)Z", bbq_isSameSurfaceControl),
      M("nativeMergeWithNextTransaction", "(JJJ)V", bbq_mergeWithNext),
      M("nativeSyncNextTransaction", "(JLjava/util/function/Consumer;Z)Z", bbq_syncNext),
      M("nativeClearSyncTransaction", "(J)V", bbq_clearSync),
      M("nativeGatherPendingTransactions", "(JJ)Landroid/view/SurfaceControl$Transaction;", bbq_gatherPending),
  };
  static const JNINativeMethod kSurface[] = {
      M("nativeIsValid", "(J)Z", s_isValid),
      M("nativeGetWidth", "(J)I", s_getWidth),
      M("nativeGetHeight", "(J)I", s_getHeight),
      M("nativeSetFrameRate", "(JFII)I", s_setFrameRate),
      M("nativeGetNextFrameNumber", "(J)J", s_getNextFrameNumber),
      M("nativeGetFromSurfaceControl", "(JJ)J", s_fromSurfaceControl),
      M("nativeCreateFromSurfaceControl", "(J)J", s_createFromSurfaceControl),
      M("nativeGetFromBlastBufferQueue", "(JJ)J", s_fromBlastBufferQueue),
      M("nativeLockCanvas", "(JLandroid/graphics/Canvas;Landroid/graphics/Rect;)J", s_lockCanvas),
      M("nativeUnlockCanvasAndPost", "(JLandroid/graphics/Canvas;)V", s_unlockCanvasAndPost),
      M("nativeCreateFromSurfaceTexture", "(Landroid/graphics/SurfaceTexture;)J", s_createFromSurfaceTexture),
  };
  static const JNINativeMethod kDisplayEventReceiver[] = {
      M("nativeInit", "(Ljava/lang/ref/WeakReference;Ljava/lang/ref/WeakReference;Landroid/os/MessageQueue;IIJ)J",
        der_init),
      M("nativeGetDisplayEventReceiverFinalizer", "()J", NoopFinalizerPtr),
      M("nativeScheduleVsync", "(J)V", der_scheduleVsync),
      M("nativeGetLatestVsyncEventData", "(J)Landroid/view/DisplayEventReceiver$VsyncEventData;",
        der_getLatestVsyncEventData),
  };
  if (andropkg_graphics::RegisterSurfaceControl(env) != 0) return -1;
  REGISTER("android/graphics/BLASTBufferQueue", kBlast);
  REGISTER("android/view/Surface", kSurface);
  RegisterSurfaceTexture(env);
  REGISTER("android/view/DisplayEventReceiver", kDisplayEventReceiver);

  jclass me = env->FindClass("android/view/MotionEvent");
  gInput.motionEventClass = static_cast<jclass>(env->NewGlobalRef(me));
  gInput.setActionButton = env->GetMethodID(me, "setActionButton", "(I)V");
  jclass ke = env->FindClass("android/view/KeyEvent");
  gInput.keyEventClass = static_cast<jclass>(env->NewGlobalRef(ke));
  gInput.keyEventCtor = env->GetMethodID(ke, "<init>", "(JJIIIIIIII)V");
  jclass ier = env->FindClass("android/view/InputEventReceiver");
  gInput.dispatchInputEvent = env->GetMethodID(ier, "dispatchInputEvent", "(ILandroid/view/InputEvent;)V");
  gInput.onFocusEvent = env->GetMethodID(ier, "onFocusEvent", "(Z)V");
  gInput.onBatchedInputEventPending = env->GetMethodID(ier, "onBatchedInputEventPending", "(I)V");
  gInput.offsetLocation = env->GetMethodID(me, "offsetLocation", "(FF)V");
  gInput.obtain = env->GetStaticMethodID(me, "obtain",
      "(JJII[Landroid/view/MotionEvent$PointerProperties;[Landroid/view/MotionEvent$PointerCoords;IIFFIIII)Landroid/view/MotionEvent;");
  gInput.addBatch = env->GetMethodID(me, "addBatch", "(J[Landroid/view/MotionEvent$PointerCoords;I)V");
  jclass pp = env->FindClass("android/view/MotionEvent$PointerProperties");
  gInput.propsClass = static_cast<jclass>(env->NewGlobalRef(pp));
  gInput.propsCtor = env->GetMethodID(pp, "<init>", "()V");
  gInput.propsId = env->GetFieldID(pp, "id", "I");
  gInput.propsToolType = env->GetFieldID(pp, "toolType", "I");
  jclass pc = env->FindClass("android/view/MotionEvent$PointerCoords");
  gInput.coordsClass = static_cast<jclass>(env->NewGlobalRef(pc));
  gInput.coordsCtor = env->GetMethodID(pc, "<init>", "()V");
  gInput.coordsSetAxis = env->GetMethodID(pc, "setAxisValue", "(IF)V");
  gInput.coordsX = env->GetFieldID(pc, "x", "F");
  gInput.coordsY = env->GetFieldID(pc, "y", "F");
  gInput.coordsPressure = env->GetFieldID(pc, "pressure", "F");
  gInput.coordsSize = env->GetFieldID(pc, "size", "F");
  gInput.channelPtr = env->GetFieldID(env->FindClass("android/view/InputChannel"), "mPtr", "J");
  if (env->ExceptionCheck()) {
    env->ExceptionDescribe();
    return -1;
  }
  static const JNINativeMethod kInputEventReceiver[] = {
      M("nativeInit", "(Ljava/lang/ref/WeakReference;Landroid/view/InputChannel;Landroid/os/MessageQueue;)J",
        ier_init),
      M("nativeDispose", "(J)V", ier_dispose),
      M("nativeFinishInputEvent", "(JIZ)V", ier_finishInputEvent),
      M("nativeConsumeBatchedInputEvents", "(JJ)Z", ier_consumeBatched),
  };
  REGISTER("android/view/InputEventReceiver", kInputEventReceiver);
  return 0;
}
}  // namespace android
