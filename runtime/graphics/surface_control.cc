// andropkg: android.view.SurfaceControl with its Transaction, and the NDK's ASurfaceControl and
// ASurfaceTransaction: a native object of the one is a native object of the other. What they do to
// the layers is applied and composed in window_jni.cc.
#define LOG_TAG "andropkg"
#include <android/hardware_buffer_jni.h>
#include <android/rect.h>
#include <dispatch/dispatch.h>
#include <jni.h>
#include <log/log.h>
#include <nativehelper/JNIHelp.h>
#include <unistd.h>
#include <utils/Timers.h>

#include <algorithm>
#include <array>
#include <deque>
#include <memory>
#include <mutex>

#include "../media/ndk_env.h"
#include "layers.h"
#include "vsync.h"

using andropkg_graphics::Layer;
using andropkg_graphics::LayerRef;
using andropkg_graphics::Transaction;
using andropkg_graphics::TransactionStats;

namespace {

// ---- what both do --------------------------------------------------------------------------------

void SetCrop(Transaction* t, Layer* l, const SkIRect& crop) {
  t->Set(l, [crop](Layer* l) {
    bool was = std::exchange(l->cropped, crop.fRight > crop.fLeft && crop.fBottom > crop.fTop);
    return std::exchange(l->crop, crop) != crop || was != l->cropped;
  });
}

void SetPosition(Transaction* t, Layer* l, float x, float y) {
  t->Set(l, [x, y](Layer* l) {
    bool same = l->x == x && l->y == y;
    l->x = x;
    l->y = y;
    return !same;
  });
}

void SetMatrix(Transaction* t, Layer* l, float a, float b, float c, float d) {
  t->Set(l, [m = std::array<float, 4>{a, b, c, d}](Layer* l) {
    bool same = std::equal(m.begin(), m.end(), l->matrix);
    std::copy(m.begin(), m.end(), l->matrix);
    return !same;
  });
}

// Empty: the picture has its own size.
void SetDestination(Transaction* t, Layer* l, const SkIRect& r) {
  t->Set(l, [r](Layer* l) {
    bool was = std::exchange(l->placed, !r.isEmpty());
    return std::exchange(l->destination, r) != r || was != l->placed;
  });
}

void SetZ(Transaction* t, Layer* l, Layer* on, int z) {
  t->Set(l, [on = LayerRef(on), z](Layer* l) {
    bool moved = std::exchange(l->relativeTo, on.get()) != on.get();
    return std::exchange(l->z, z) != z || moved;
  });
}

void SetParent(Transaction* t, Layer* l, Layer* parent) {
  t->Set(l, [parent = LayerRef(parent)](Layer* l) {
    for (Layer* p = parent.get(); p; p = p->parent) {
      if (p == l) return false;  // (it would be in itself)
    }
    return std::exchange(l->parent, parent.get()) != parent.get();
  });
}

void SetOpaque(Transaction* t, Layer* l, bool opaque) {
  t->Set(l, [opaque](Layer* l) {
    if (std::exchange(l->opaque, opaque) == opaque) return false;
    l->bufferChanged |= l->buffer != nullptr;
    return true;
  });
}

void SetColor(Transaction* t, Layer* l, const SkColor4f& color) { t->Set(l, &Layer::color, color); }

void SetTransform(Transaction* t, Layer* l, int transform) {
  t->Set(l, [transform](Layer* l) {
    if (std::exchange(l->transform, transform) == transform) return false;
    l->bufferChanged |= l->buffer != nullptr;
    return true;
  });
}

void SetSource(Transaction* t, Layer* l, const SkIRect& source) {
  t->Set(l, [source](Layer* l) {
    if (std::exchange(l->source, source) == source) return false;
    l->bufferChanged |= l->buffer != nullptr;
    return true;
  });
}

// Owns `fence` (-1: none). `onRelease`: when the buffer is not shown or read any more.
void SetBuffer(Transaction* t, Layer* l, AHardwareBuffer* b, int fence, std::function<void()> onRelease = nullptr) {
  if (fence >= 0) t->fences.push_back(fence);
  if (b) AHardwareBuffer_acquire(b);
  std::shared_ptr<AHardwareBuffer> buffer(b, [](AHardwareBuffer* b) {
    if (b) AHardwareBuffer_release(b);
  });
  t->Set(l, [buffer = std::move(buffer), onRelease = std::move(onRelease)](Layer* l) mutable {
    if (l->buffer) AHardwareBuffer_release(l->buffer);
    if (l->onRelease) l->released.push_back(std::move(l->onRelease));
    l->buffer = buffer.get();
    if (l->buffer) AHardwareBuffer_acquire(l->buffer);
    l->onRelease = std::move(onRelease);
    l->bufferChanged = true;
    return true;
  });
}

// ---- android.view.SurfaceControl -----------------------------------------------------------------

struct {
  jfieldID left, top, right, bottom;  // Rect
  jfieldID control, transaction;      // mNativeObject
  jmethodID committed, accept, emptyFence;
  jclass fence;
} gIds;

Layer* L(jlong p) { return reinterpret_cast<Layer*>(p); }
Transaction* T(jlong p) { return reinterpret_cast<Transaction*>(p); }

SkIRect RectOf(JNIEnv* env, jobject r) {
  if (!r) return SkIRect::MakeEmpty();
  return SkIRect::MakeLTRB(env->GetIntField(r, gIds.left), env->GetIntField(r, gIds.top),
                           env->GetIntField(r, gIds.right), env->GetIntField(r, gIds.bottom));
}

jlong sc_create(JNIEnv* env, jclass, jobject /*session*/, jstring name, jint w, jint h, jint /*format*/, jint flags,
                jlong parent, jobject /*metadata*/) {
  constexpr int kHidden = 0x4, kOpaque = 0x400;
  andropkg_graphics::RegisterWindowManager(env);
  Layer* l = andropkg_graphics::NewLayer(ndk_env::Text(env, name).c_str(), L(parent), w, h);
  l->hidden = flags & kHidden;
  l->opaque = flags & kOpaque;
  return reinterpret_cast<jlong>(l);
}
void sc_free(void* p) {
  if (p) andropkg_graphics::Release(static_cast<Layer*>(p));
}
jlong sc_finalizer(JNIEnv*, jclass) { return reinterpret_cast<jlong>(&sc_free); }
jlong sc_copy(JNIEnv*, jclass, jlong p) {
  if (p) andropkg_graphics::Acquire(L(p));
  return p;
}
jlong sc_handle(JNIEnv*, jclass, jlong p) { return p; }
jint sc_id(JNIEnv*, jclass, jlong p) { return p ? static_cast<jint>(L(p)->id) : -1; }
// The size of what is drawn into its Surface next.
void sc_bufferSize(JNIEnv*, jclass, jlong p, jint w, jint h) {
  if (p) andropkg_graphics::Resize(L(p), w, h);
}

jlong tx_create(JNIEnv*, jclass) { return reinterpret_cast<jlong>(new Transaction); }
void tx_free(void* p) { delete static_cast<Transaction*>(p); }
jlong tx_finalizer(JNIEnv*, jclass) { return reinterpret_cast<jlong>(&tx_free); }
void tx_apply(JNIEnv*, jclass, jlong t, jboolean) { andropkg_graphics::Apply(T(t)); }
void tx_merge(JNIEnv*, jclass, jlong t, jlong other) { T(t)->Merge(T(other)); }
void tx_clear(JNIEnv*, jclass, jlong t) { T(t)->Clear(); }

void tx_position(JNIEnv*, jclass, jlong t, jlong l, jfloat x, jfloat y) { SetPosition(T(t), L(l), x, y); }
void tx_layer(JNIEnv*, jclass, jlong t, jlong l, jint z) { SetZ(T(t), L(l), nullptr, z); }
void tx_relativeLayer(JNIEnv*, jclass, jlong t, jlong l, jlong on, jint z) { SetZ(T(t), L(l), L(on), z); }
void tx_reparent(JNIEnv*, jclass, jlong t, jlong l, jlong parent) { SetParent(T(t), L(l), L(parent)); }
void tx_flags(JNIEnv*, jclass, jlong t, jlong l, jint flags, jint mask) {
  constexpr int kHidden = 0x1, kOpaque = 0x2;
  if (mask & kHidden) T(t)->Set(L(l), &Layer::hidden, (flags & kHidden) != 0);
  if (mask & kOpaque) SetOpaque(T(t), L(l), flags & kOpaque);
}
void tx_alpha(JNIEnv*, jclass, jlong t, jlong l, jfloat a) { T(t)->Set(L(l), &Layer::alpha, a); }
void tx_cornerRadius(JNIEnv*, jclass, jlong t, jlong l, jfloat r) { T(t)->Set(L(l), &Layer::cornerRadius, r); }
void tx_frameRate(JNIEnv*, jclass, jlong t, jlong l, jfloat hz, jint compatibility, jint) {
  T(t)->Set(L(l), &Layer::frameRate, andropkg_graphics::FrameRateVote(hz, compatibility));
}
void tx_crop(JNIEnv*, jclass, jlong t, jlong l, jint left, jint top, jint right, jint bottom) {
  SetCrop(T(t), L(l), SkIRect::MakeLTRB(left, top, right, bottom));
}
void tx_matrix(JNIEnv*, jclass, jlong t, jlong l, jfloat dsdx, jfloat dtdx, jfloat dtdy, jfloat dsdy) {
  SetMatrix(T(t), L(l), dsdx, dtdy, dtdx, dsdy);
}
void tx_scale(JNIEnv*, jclass, jlong t, jlong l, jfloat x, jfloat y) { SetMatrix(T(t), L(l), x, 0, 0, y); }
void tx_destination(JNIEnv*, jclass, jlong t, jlong l, jint left, jint top, jint right, jint bottom) {
  SetDestination(T(t), L(l), SkIRect::MakeLTRB(left, top, right, bottom));
}
void tx_geometry(JNIEnv* env, jclass, jlong t, jlong l, jobject source, jobject destination, jlong rotation) {
  constexpr int kTransforms[] = {0, 4, 3, 7};  // Surface.ROTATION_*, as ANATIVEWINDOW_TRANSFORM_*
  SetSource(T(t), L(l), RectOf(env, source));
  if (destination) SetDestination(T(t), L(l), RectOf(env, destination));
  SetTransform(T(t), L(l), kTransforms[rotation & 3]);
}
void tx_transform(JNIEnv*, jclass, jlong t, jlong l, jint transform) { SetTransform(T(t), L(l), transform & 7); }
void tx_color(JNIEnv* env, jclass, jlong t, jlong l, jfloatArray rgb) {
  float c[3];
  env->GetFloatArrayRegion(rgb, 0, 3, c);
  if (env->ExceptionCheck()) return;
  // (setColor(-1, -1, -1), what unsetColor calls, takes it away)
  SetColor(T(t), L(l), c[0] < 0 ? SkColor4f{0, 0, 0, 0} : SkColor4f{c[0], c[1], c[2], 1});
}

// A Java object for a callback on a thread of ours.
std::shared_ptr<_jobject> Global(JNIEnv* env, jobject o) {
  return std::shared_ptr<_jobject>(env->NewGlobalRef(o), [](jobject o) {
    if (JNIEnv* env = ndk_env::ThreadEnv()) env->DeleteGlobalRef(o);
  });
}
void tx_buffer(JNIEnv* env, jclass, jlong t, jlong l, jobject buffer, jlong fence, jobject consumer) {
  std::function<void()> release;
  if (consumer) {
    release = [consumer = Global(env, consumer)] {  // Consumer<SyncFence>
      ndk_env::JavaCall c;
      c->CallVoidMethod(consumer.get(), gIds.accept, c->CallStaticObjectMethod(gIds.fence, gIds.emptyFence));
      if (c.Thrown()) ALOGE("a buffer's release callback: %s", c.Message().c_str());
    };
  }
  int fd = fence > 1 ? dup(static_cast<int>(fence) - 2) : -1;  // (hardware_buffer.cc's SyncFence)
  SetBuffer(T(t), L(l), buffer ? AHardwareBuffer_fromHardwareBuffer(env, buffer) : nullptr, fd, std::move(release));
}
void tx_noBuffer(JNIEnv*, jclass, jlong t, jlong l) { SetBuffer(T(t), L(l), nullptr, -1); }
void tx_onCommitted(JNIEnv* env, jclass, jlong t, jobject listener) {
  T(t)->committed.push_back([listener = Global(env, listener)](const TransactionStats&) {
    ndk_env::JavaCall c;
    c->CallVoidMethod(listener.get(), gIds.committed);
    if (c.Thrown()) ALOGE("a transaction's listener: %s", c.Message().c_str());
  });
}

jlong session_create(JNIEnv*, jclass) { return 1; }

}  // namespace

int andropkg_graphics::RegisterSurfaceControl(void* jniEnv) {
  auto* env = static_cast<JNIEnv*>(jniEnv);
#define M(name, sig, fn) {name, sig, reinterpret_cast<void*>(fn)}
  static const JNINativeMethod kControl[] = {
      M("nativeCreate", "(Landroid/view/SurfaceSession;Ljava/lang/String;IIIIJLandroid/os/Parcel;)J", sc_create),
      M("nativeGetNativeSurfaceControlFinalizer", "()J", sc_finalizer),
      M("nativeCopyFromSurfaceControl", "(J)J", sc_copy),
      M("nativeGetHandle", "(J)J", sc_handle),
      M("nativeGetLayerId", "(J)I", sc_id),
      M("nativeUpdateDefaultBufferSize", "(JII)V", sc_bufferSize),
      M("nativeCreateTransaction", "()J", tx_create),
      M("nativeGetNativeTransactionFinalizer", "()J", tx_finalizer),
      M("nativeApplyTransaction", "(JZ)V", tx_apply),
      M("nativeMergeTransaction", "(JJ)V", tx_merge),
      M("nativeClearTransaction", "(J)V", tx_clear),
      M("nativeSetPosition", "(JJFF)V", tx_position),
      M("nativeSetLayer", "(JJI)V", tx_layer),
      M("nativeSetRelativeLayer", "(JJJI)V", tx_relativeLayer),
      M("nativeReparent", "(JJJ)V", tx_reparent),
      M("nativeSetFlags", "(JJII)V", tx_flags),
      M("nativeSetAlpha", "(JJF)V", tx_alpha),
      M("nativeSetCornerRadius", "(JJF)V", tx_cornerRadius),
      M("nativeSetFrameRate", "(JJFII)V", tx_frameRate),
      M("nativeSetWindowCrop", "(JJIIII)V", tx_crop),
      M("nativeSetMatrix", "(JJFFFF)V", tx_matrix),
      M("nativeSetScale", "(JJFF)V", tx_scale),
      M("nativeSetDestinationFrame", "(JJIIII)V", tx_destination),
      M("nativeSetGeometry", "(JJLandroid/graphics/Rect;Landroid/graphics/Rect;J)V", tx_geometry),
      M("nativeSetBufferTransform", "(JJI)V", tx_transform),
      M("nativeSetColor", "(JJ[F)V", tx_color),
      M("nativeSetBuffer", "(JJLandroid/hardware/HardwareBuffer;JLjava/util/function/Consumer;)V", tx_buffer),
      M("nativeUnsetBuffer", "(JJ)V", tx_noBuffer),
      M("nativeAddTransactionCommittedListener", "(JLandroid/view/SurfaceControl$TransactionCommittedListener;)V",
        tx_onCommitted),
  };
  static const JNINativeMethod kSession[] = {M("nativeCreate", "()J", session_create)};
#undef M
  jclass control = env->FindClass("android/view/SurfaceControl");
  jclass session = env->FindClass("android/view/SurfaceSession");
  bool ok = control != nullptr && session != nullptr;
  for (const JNINativeMethod& m : kControl) ok &= env->RegisterNatives(control, &m, 1) == JNI_OK;
  ok &= env->RegisterNatives(session, kSession, 1) == JNI_OK;
  // Only now: asking for a class's fields initializes it, and it keeps the finalizer it gets then.
  jclass rect = env->FindClass("android/graphics/Rect");
  gIds.left = env->GetFieldID(rect, "left", "I");
  gIds.top = env->GetFieldID(rect, "top", "I");
  gIds.right = env->GetFieldID(rect, "right", "I");
  gIds.bottom = env->GetFieldID(rect, "bottom", "I");
  gIds.control = env->GetFieldID(control, "mNativeObject", "J");
  gIds.transaction = env->GetFieldID(env->FindClass("android/view/SurfaceControl$Transaction"), "mNativeObject", "J");
  gIds.committed = env->GetMethodID(env->FindClass("android/view/SurfaceControl$TransactionCommittedListener"),
                                    "onTransactionCommitted", "()V");
  gIds.accept = env->GetMethodID(env->FindClass("java/util/function/Consumer"), "accept", "(Ljava/lang/Object;)V");
  gIds.fence = static_cast<jclass>(env->NewGlobalRef(env->FindClass("android/hardware/SyncFence")));
  gIds.emptyFence = env->GetStaticMethodID(gIds.fence, "createEmpty", "()Landroid/hardware/SyncFence;");
  if (env->ExceptionCheck()) {
    env->ExceptionDescribe();
    return -1;
  }
  return ok ? 0 : -1;
}

// ---- the NDK -------------------------------------------------------------------------------------

#define EXPORT extern "C" __attribute__((visibility("default")))

struct ANativeWindow;
struct AHdrMetadata_smpte2086;
struct AHdrMetadata_cta861_3;
using ASurfaceControl = Layer;
using ASurfaceTransaction = Transaction;
using ASurfaceTransactionStats = TransactionStats;
using OnTransaction = void (*)(void* context, ASurfaceTransactionStats* stats);

EXPORT ASurfaceControl* ASurfaceControl_createFromWindow(ANativeWindow* parent, const char* name) {
  return parent ? andropkg_graphics::NewLayerOn(parent, name ? name : "") : nullptr;
}
EXPORT ASurfaceControl* ASurfaceControl_create(ASurfaceControl* parent, const char* name) {
  return parent ? andropkg_graphics::NewLayer(name ? name : "", parent, 0, 0) : nullptr;
}
EXPORT void ASurfaceControl_acquire(ASurfaceControl* c) { andropkg_graphics::Acquire(c); }
EXPORT void ASurfaceControl_release(ASurfaceControl* c) {
  if (c) andropkg_graphics::Release(c);
}
EXPORT ASurfaceControl* ASurfaceControl_fromJava(JNIEnv* env, jobject o) {
  Layer* l = L(env->GetLongField(o, gIds.control));
  if (l) andropkg_graphics::Acquire(l);
  return l;
}

EXPORT ASurfaceTransaction* ASurfaceTransaction_create() { return new Transaction; }
EXPORT void ASurfaceTransaction_delete(ASurfaceTransaction* t) { delete t; }
EXPORT ASurfaceTransaction* ASurfaceTransaction_fromJava(JNIEnv* env, jobject o) {
  return T(env->GetLongField(o, gIds.transaction));  // (the Java object's)
}

namespace {
// Transactions for a time to come, and those applied after them, in turn.
std::mutex gLaterLock;
std::deque<std::shared_ptr<Transaction>> gLater;

void ApplyDue() {
  std::unique_lock<std::mutex> g(gLaterLock);
  while (!gLater.empty()) {
    int64_t left = gLater.front()->presentTime - systemTime(SYSTEM_TIME_MONOTONIC);
    if (left > 0) {
      dispatch_after(dispatch_time(DISPATCH_TIME_NOW, left), dispatch_get_global_queue(QOS_CLASS_USER_INTERACTIVE, 0),
                     ^{ ApplyDue(); });
      return;
    }
    andropkg_graphics::Apply(gLater.front().get());
    gLater.pop_front();
  }
}
}  // namespace

EXPORT void ASurfaceTransaction_apply(ASurfaceTransaction* t) {
  constexpr int64_t kMost = 1000000000;
  const int64_t frame = andropkg_vsync::Period();
  int64_t left = t->presentTime - systemTime(SYSTEM_TIME_MONOTONIC);
  std::unique_lock<std::mutex> g(gLaterLock);
  if (gLater.empty() && (left < frame || left > kMost)) {
    g.unlock();
    andropkg_graphics::Apply(t);
    return;
  }
  bool first = gLater.empty();
  gLater.push_back(std::make_shared<Transaction>());
  gLater.back()->Merge(t);
  gLater.back()->presentTime -= frame / 2;  // (composing takes its time)
  g.unlock();
  if (first) ApplyDue();
}

EXPORT void ASurfaceTransaction_setOnComplete(ASurfaceTransaction* t, void* context, OnTransaction fn) {
  if (fn) t->completed.push_back([=](const TransactionStats& s) { fn(context, const_cast<TransactionStats*>(&s)); });
}
EXPORT void ASurfaceTransaction_setOnCommit(ASurfaceTransaction* t, void* context, OnTransaction fn) {
  if (fn) t->committed.push_back([=](const TransactionStats& s) { fn(context, const_cast<TransactionStats*>(&s)); });
}
EXPORT int64_t ASurfaceTransactionStats_getLatchTime(ASurfaceTransactionStats* s) { return s->latchTime; }
EXPORT int ASurfaceTransactionStats_getPresentFenceFd(ASurfaceTransactionStats*) { return -1; }  // it is shown
EXPORT void ASurfaceTransactionStats_getASurfaceControls(ASurfaceTransactionStats* s, ASurfaceControl*** out, size_t* n) {
  *n = s->layers.size();
  *out = new ASurfaceControl*[s->layers.size()];
  std::copy(s->layers.begin(), s->layers.end(), *out);
}
EXPORT void ASurfaceTransactionStats_releaseASurfaceControls(ASurfaceControl** c) { delete[] c; }
EXPORT int64_t ASurfaceTransactionStats_getAcquireTime(ASurfaceTransactionStats* s, ASurfaceControl*) {
  return s->latchTime;
}
EXPORT int ASurfaceTransactionStats_getPreviousReleaseFenceFd(ASurfaceTransactionStats*, ASurfaceControl*) {
  return -1;  // (nobody reads it any more: OnComplete comes after the GPU)
}

static SkIRect R(const ARect& r) { return SkIRect::MakeLTRB(r.left, r.top, r.right, r.bottom); }

EXPORT void ASurfaceTransaction_reparent(ASurfaceTransaction* t, ASurfaceControl* c, ASurfaceControl* parent) {
  SetParent(t, c, parent);
}
EXPORT void ASurfaceTransaction_setVisibility(ASurfaceTransaction* t, ASurfaceControl* c, int8_t show) {
  t->Set(c, &Layer::hidden, show == 0);
}
EXPORT void ASurfaceTransaction_setZOrder(ASurfaceTransaction* t, ASurfaceControl* c, int32_t z) { SetZ(t, c, nullptr, z); }
EXPORT void ASurfaceTransaction_setBuffer(ASurfaceTransaction* t, ASurfaceControl* c, AHardwareBuffer* b, int fence) {
  SetBuffer(t, c, b, fence);
}
EXPORT void ASurfaceTransaction_setColor(ASurfaceTransaction* t, ASurfaceControl* c, float r, float g, float b,
                                         float alpha, int /*dataspace*/) {
  SetColor(t, c, {r, g, b, alpha});
}
EXPORT void ASurfaceTransaction_setGeometry(ASurfaceTransaction* t, ASurfaceControl* c, const ARect& source,
                                            const ARect& destination, int32_t transform) {
  SkIRect from = R(source);
  from.fLeft = std::max(from.fLeft, 0);
  from.fTop = std::max(from.fTop, 0);
  SetSource(t, c, from);
  SetDestination(t, c, R(destination));
  SetTransform(t, c, transform & 7);
}
EXPORT void ASurfaceTransaction_setCrop(ASurfaceTransaction* t, ASurfaceControl* c, const ARect& crop) {
  SetCrop(t, c, R(crop));
}
EXPORT void ASurfaceTransaction_setPosition(ASurfaceTransaction* t, ASurfaceControl* c, int32_t x, int32_t y) {
  SetPosition(t, c, static_cast<float>(x), static_cast<float>(y));
}
EXPORT void ASurfaceTransaction_setBufferTransform(ASurfaceTransaction* t, ASurfaceControl* c, int32_t transform) {
  SetTransform(t, c, transform & 7);
}
EXPORT void ASurfaceTransaction_setScale(ASurfaceTransaction* t, ASurfaceControl* c, float x, float y) {
  SetMatrix(t, c, x, 0, 0, y);
}
EXPORT void ASurfaceTransaction_setBufferTransparency(ASurfaceTransaction* t, ASurfaceControl* c, int8_t transparency) {
  SetOpaque(t, c, transparency == 2 /* OPAQUE */);
}
EXPORT void ASurfaceTransaction_setBufferAlpha(ASurfaceTransaction* t, ASurfaceControl* c, float alpha) {
  t->Set(c, &Layer::alpha, std::clamp(alpha, 0.f, 1.f));
}
EXPORT void ASurfaceTransaction_setDesiredPresentTime(ASurfaceTransaction* t, int64_t time) { t->presentTime = time; }

EXPORT void ASurfaceTransaction_setFrameRateWithChangeStrategy(ASurfaceTransaction* t, ASurfaceControl* c, float hz,
                                                               int8_t compatibility, int8_t) {
  t->Set(c, &Layer::frameRate, andropkg_graphics::FrameRateVote(hz, compatibility));
}
EXPORT void ASurfaceTransaction_setFrameRate(ASurfaceTransaction* t, ASurfaceControl* c, float hz, int8_t compatibility) {
  ASurfaceTransaction_setFrameRateWithChangeStrategy(t, c, hz, compatibility, 0);
}
EXPORT void ASurfaceTransaction_clearFrameRate(ASurfaceTransaction* t, ASurfaceControl* c) {
  t->Set(c, &Layer::frameRate, 0.f);
}

// The whole picture is composed each time, in sRGB.
EXPORT void ASurfaceTransaction_setDamageRegion(ASurfaceTransaction*, ASurfaceControl*, const ARect*, uint32_t) {}
EXPORT void ASurfaceTransaction_setBufferDataSpace(ASurfaceTransaction*, ASurfaceControl*, int) {}
EXPORT void ASurfaceTransaction_setHdrMetadata_smpte2086(ASurfaceTransaction*, ASurfaceControl*, AHdrMetadata_smpte2086*) {}
EXPORT void ASurfaceTransaction_setHdrMetadata_cta861_3(ASurfaceTransaction*, ASurfaceControl*, AHdrMetadata_cta861_3*) {}
EXPORT void ASurfaceTransaction_setExtendedRangeBrightness(ASurfaceTransaction*, ASurfaceControl*, float, float) {}
EXPORT void ASurfaceTransaction_setEnableBackPressure(ASurfaceTransaction*, ASurfaceControl*, bool) {}
EXPORT void ASurfaceTransaction_setFrameTimeline(ASurfaceTransaction*, int64_t) {}
