// andropkg: the NDK's cameras (libcamera2ndk) on the service that Java's Camera2 uses, in the same
// process: services' NdkCamera opens a camera, takes the requests and brings what it answers;
// here are the NDK's objects, and the account of which frames belong to which capture sequence.
#include <android/native_window_jni.h>
#include <log/log.h>

#include <algorithm>
#include <functional>
#include <memory>
#include <set>

#include "../media/ndk_env.h"
#include "camera_metadata.h"
#include "ndk_camera.h"

#define EXPORT extern "C" __attribute__((visibility("default")))

using andropkg_camera::Entries;
using andropkg_camera::kTypeSize;
using andropkg_camera::Metadata;
using andropkg_camera::TypeOf;
using ndk_env::JavaCall;

// ---- ACameraMetadata -----------------------------------------------------------------------------

struct ACameraMetadata {
  Entries entries;
  mutable std::vector<uint32_t> tags;  // getAllTags'
};

namespace {

camera_status_t Entry(const ACameraMetadata* m, uint32_t tag, ACameraMetadata_const_entry* out) {
  if (!m || !out) return ACAMERA_ERROR_INVALID_PARAMETER;
  auto it = m->entries.find(tag);
  int type = TypeOf(tag);
  if (it == m->entries.end() || type < 0) return ACAMERA_ERROR_METADATA_NOT_FOUND;
  out->tag = tag;
  out->type = static_cast<uint8_t>(type);
  out->count = static_cast<uint32_t>(it->second.size() / kTypeSize[type]);
  out->data.u8 = it->second.data();
  return ACAMERA_OK;
}

camera_status_t Tags(const ACameraMetadata* m, int32_t* n, const uint32_t** tags) {
  if (!m || !n || !tags) return ACAMERA_ERROR_INVALID_PARAMETER;
  m->tags.clear();
  for (auto& [tag, bytes] : m->entries) m->tags.push_back(tag);
  *n = static_cast<int32_t>(m->tags.size());
  *tags = m->tags.data();
  return ACAMERA_OK;
}

// Java turns the camera's own buffer formats into ImageFormat's as it reads them; the NDK has
// AIMAGE_FORMAT_* in the entries: a photo is JPEG, not a BLOB.
void PublicFormats(ACameraMetadata* m) {
  constexpr int kBlob = 0x21, kJpeg = 0x100;
  auto each = [&](const char* key, auto number) {
    uint32_t tag;
    if (!andropkg_camera::TagOf(key, &tag)) return;
    auto it = m->entries.find(tag);
    if (it == m->entries.end()) return;
    auto* v = reinterpret_cast<decltype(number)*>(it->second.data());
    for (size_t i = 0; i + 4 <= it->second.size() / sizeof number; i += 4) {  // format, width, height, ...
      if (v[i] == kBlob) v[i] = kJpeg;
    }
  };
  each("android.scaler.availableStreamConfigurations", int32_t{});
  each("android.scaler.availableMinFrameDurations", int64_t{});
  each("android.scaler.availableStallDurations", int64_t{});
}

}  // namespace

EXPORT camera_status_t ACameraMetadata_getConstEntry(const ACameraMetadata* m, uint32_t tag,
                                                     ACameraMetadata_const_entry* out) {
  return Entry(m, tag, out);
}
EXPORT camera_status_t ACameraMetadata_getAllTags(const ACameraMetadata* m, int32_t* n, const uint32_t** tags) {
  return Tags(m, n, tags);
}
EXPORT ACameraMetadata* ACameraMetadata_copy(const ACameraMetadata* m) {
  return m ? new ACameraMetadata{m->entries, {}} : nullptr;
}
EXPORT void ACameraMetadata_free(ACameraMetadata* m) { delete m; }
EXPORT bool ACameraMetadata_isLogicalMultiCamera(const ACameraMetadata*, size_t* n, const char* const** ids) {
  if (n) *n = 0;
  if (ids) *ids = nullptr;
  return false;
}
// From a CameraCharacteristics or CaptureResult.
EXPORT ACameraMetadata* ACameraMetadata_fromCameraMetadata(JNIEnv* env, jobject o) {
  if (!env || !o) return nullptr;
  jclass c = env->FindClass("android/hardware/camera2/CameraMetadata");
  auto* m = !c || !env->IsInstanceOf(o, c)
                ? nullptr
                : reinterpret_cast<Metadata*>(env->CallLongMethod(o, env->GetMethodID(c, "getNativeMetadataPtr", "()J")));
  if (c) env->DeleteLocalRef(c);
  if (env->ExceptionCheck()) {
    env->ExceptionClear();
    return nullptr;
  }
  if (!m) return nullptr;
  auto* copy = new ACameraMetadata{EntriesOf(m), {}};
  PublicFormats(copy);
  return copy;
}

// ---- Requests, outputs ---------------------------------------------------------------------------

struct ACameraOutputTarget {
  ANativeWindow* window;
};
struct ACaptureRequest {
  ACameraMetadata settings;
  std::set<ANativeWindow*> targets;
  void* context = nullptr;
};
struct ACaptureSessionOutput {
  std::vector<ANativeWindow*> windows;  // more than one: they share a stream
  bool shared = false;
};
struct ACaptureSessionOutputContainer {
  std::vector<ACaptureSessionOutput> outputs;
};

EXPORT camera_status_t ACameraOutputTarget_create(ANativeWindow* window, ACameraOutputTarget** out) {
  if (!window || !out) return ACAMERA_ERROR_INVALID_PARAMETER;
  *out = new ACameraOutputTarget{window};
  return ACAMERA_OK;
}
EXPORT void ACameraOutputTarget_free(ACameraOutputTarget* t) { delete t; }

EXPORT camera_status_t ACaptureRequest_addTarget(ACaptureRequest* r, const ACameraOutputTarget* t) {
  if (!r || !t) return ACAMERA_ERROR_INVALID_PARAMETER;
  r->targets.insert(t->window);
  return ACAMERA_OK;
}
EXPORT camera_status_t ACaptureRequest_removeTarget(ACaptureRequest* r, const ACameraOutputTarget* t) {
  if (!r || !t) return ACAMERA_ERROR_INVALID_PARAMETER;
  r->targets.erase(t->window);
  return ACAMERA_OK;
}
EXPORT camera_status_t ACaptureRequest_getConstEntry(const ACaptureRequest* r, uint32_t tag,
                                                     ACameraMetadata_const_entry* out) {
  return r ? Entry(&r->settings, tag, out) : ACAMERA_ERROR_INVALID_PARAMETER;
}
EXPORT camera_status_t ACaptureRequest_getAllTags(const ACaptureRequest* r, int32_t* n, const uint32_t** tags) {
  return r ? Tags(&r->settings, n, tags) : ACAMERA_ERROR_INVALID_PARAMETER;
}
EXPORT void ACaptureRequest_free(ACaptureRequest* r) { delete r; }
EXPORT ACaptureRequest* ACaptureRequest_copy(const ACaptureRequest* r) { return r ? new ACaptureRequest(*r) : nullptr; }
EXPORT camera_status_t ACaptureRequest_setUserContext(ACaptureRequest* r, void* context) {
  if (!r) return ACAMERA_ERROR_INVALID_PARAMETER;
  r->context = context;
  return ACAMERA_OK;
}
EXPORT camera_status_t ACaptureRequest_getUserContext(const ACaptureRequest* r, void** context) {
  if (!r || !context) return ACAMERA_ERROR_INVALID_PARAMETER;
  *context = r->context;
  return ACAMERA_OK;
}
// (No camera here is made of others.)
EXPORT camera_status_t ACaptureRequest_getConstEntry_physicalCamera(const ACaptureRequest*, const char*, uint32_t,
                                                                    ACameraMetadata_const_entry*) {
  return ACAMERA_ERROR_INVALID_PARAMETER;
}

#define SET_ENTRY(suffix, ctype, kind)                                                                              \
  EXPORT camera_status_t ACaptureRequest_setEntry_##suffix(ACaptureRequest* r, uint32_t tag, uint32_t count,        \
                                                           const ctype* data) {                                     \
    if (!r || (count > 0 && !data) || TypeOf(tag) != kind) return ACAMERA_ERROR_INVALID_PARAMETER;                  \
    if (count == 0) {                                                                                               \
      r->settings.entries.erase(tag);                                                                               \
      return ACAMERA_OK;                                                                                            \
    }                                                                                                               \
    auto* p = reinterpret_cast<const uint8_t*>(data);                                                               \
    r->settings.entries[tag].assign(p, p + count * sizeof(ctype));                                                  \
    return ACAMERA_OK;                                                                                              \
  }                                                                                                                 \
  EXPORT camera_status_t ACaptureRequest_setEntry_physicalCamera_##suffix(ACaptureRequest*, const char*, uint32_t,  \
                                                                          uint32_t, const ctype*) {                 \
    return ACAMERA_ERROR_INVALID_PARAMETER;                                                                         \
  }
SET_ENTRY(u8, uint8_t, 0)
SET_ENTRY(i32, int32_t, 1)
SET_ENTRY(float, float, 2)
SET_ENTRY(i64, int64_t, 3)
SET_ENTRY(double, double, 4)
SET_ENTRY(rational, ACameraMetadata_rational, 5)

EXPORT camera_status_t ACaptureSessionOutput_create(ANativeWindow* window, ACaptureSessionOutput** out) {
  if (!window || !out) return ACAMERA_ERROR_INVALID_PARAMETER;
  *out = new ACaptureSessionOutput{{window}, false};
  return ACAMERA_OK;
}
EXPORT camera_status_t ACaptureSessionSharedOutput_create(ANativeWindow* window, ACaptureSessionOutput** out) {
  camera_status_t status = ACaptureSessionOutput_create(window, out);
  if (status == ACAMERA_OK) (*out)->shared = true;
  return status;
}
EXPORT camera_status_t ACaptureSessionPhysicalOutput_create(ANativeWindow* window, const char*,
                                                            ACaptureSessionOutput** out) {
  return ACaptureSessionOutput_create(window, out);
}
EXPORT camera_status_t ACaptureSessionSharedOutput_add(ACaptureSessionOutput* o, ANativeWindow* window) {
  if (!o || !window) return ACAMERA_ERROR_INVALID_PARAMETER;
  if (!o->shared) return ACAMERA_ERROR_INVALID_OPERATION;
  for (ANativeWindow* w : o->windows) {
    if (w == window) return ACAMERA_ERROR_INVALID_PARAMETER;
  }
  o->windows.push_back(window);
  return ACAMERA_OK;
}
EXPORT camera_status_t ACaptureSessionSharedOutput_remove(ACaptureSessionOutput* o, ANativeWindow* window) {
  if (!o || !window) return ACAMERA_ERROR_INVALID_PARAMETER;
  if (!o->shared) return ACAMERA_ERROR_INVALID_OPERATION;
  for (size_t i = 1; i < o->windows.size(); i++) {  // (not the first, which made it)
    if (o->windows[i] != window) continue;
    o->windows.erase(o->windows.begin() + static_cast<ptrdiff_t>(i));
    return ACAMERA_OK;
  }
  return ACAMERA_ERROR_INVALID_PARAMETER;
}
EXPORT void ACaptureSessionOutput_free(ACaptureSessionOutput* o) { delete o; }

EXPORT camera_status_t ACaptureSessionOutputContainer_create(ACaptureSessionOutputContainer** out) {
  if (!out) return ACAMERA_ERROR_INVALID_PARAMETER;
  *out = new ACaptureSessionOutputContainer;
  return ACAMERA_OK;
}
EXPORT void ACaptureSessionOutputContainer_free(ACaptureSessionOutputContainer* c) { delete c; }
EXPORT camera_status_t ACaptureSessionOutputContainer_add(ACaptureSessionOutputContainer* c,
                                                          const ACaptureSessionOutput* o) {
  if (!c || !o) return ACAMERA_ERROR_INVALID_PARAMETER;
  for (auto& have : c->outputs) {
    if (have.windows == o->windows) return ACAMERA_OK;
  }
  c->outputs.push_back(*o);
  return ACAMERA_OK;
}
EXPORT camera_status_t ACaptureSessionOutputContainer_remove(ACaptureSessionOutputContainer* c,
                                                             const ACaptureSessionOutput* o) {
  if (!c || !o) return ACAMERA_ERROR_INVALID_PARAMETER;
  for (size_t i = 0; i < c->outputs.size(); i++) {
    if (c->outputs[i].windows == o->windows) c->outputs.erase(c->outputs.begin() + static_cast<ptrdiff_t>(i--));
  }
  return ACAMERA_OK;
}

// ---- Devices and sessions ------------------------------------------------------------------------

namespace {

// Every kind of capture callbacks in one.
struct Callbacks {
  void* context = nullptr;
  ACameraCaptureSession_captureCallback_start start = nullptr;
  ACameraCaptureSession_captureCallback_startV2 start2 = nullptr;
  ACameraCaptureSession_captureCallback_result completed = nullptr;
  ACameraCaptureSession_logicalCamera_captureCallback_result logicalCompleted = nullptr;
  ACameraCaptureSession_captureCallback_failed failed = nullptr;
  ACameraCaptureSession_logicalCamera_captureCallback_failed logicalFailed = nullptr;
  ACameraCaptureSession_captureCallback_sequenceEnd ended = nullptr;
  ACameraCaptureSession_captureCallback_sequenceAbort aborted = nullptr;
  ACameraCaptureSession_captureCallback_bufferLost lost = nullptr;
};

// The captures of one call: a burst, or requests repeated until something replaces them.
constexpr int64_t kGoingOn = -2, kNoFrames = -1;
struct Sequence {
  std::shared_ptr<ACameraCaptureSession> session;
  Callbacks call;
  std::vector<std::unique_ptr<ACaptureRequest>> requests;  // copies: what the callbacks get
  int64_t last = kGoingOn;                                 // the number of its last frame
};

}  // namespace

struct ACameraCaptureSession {
  std::weak_ptr<ACameraDevice> device;
  ACameraCaptureSession_stateCallbacks state{};
  struct Stream {
    int id;
    std::vector<ANativeWindow*> windows;
  };
  std::vector<Stream> streams;
  std::shared_ptr<ACameraCaptureSession> own;  // until the app closes it
  // Guarded by the device's lock.
  bool closed = false;
  void* preparedContext = nullptr;
  ACameraCaptureSession_prepareCallback prepared = nullptr;
};

// The app's callbacks run on the camera service's callback thread without `lock`; what they are
// given is kept alive by the shared pointers, whatever the app closes meanwhile.
struct ACameraDevice : std::enable_shared_from_this<ACameraDevice> {
  std::string id;
  jobject it = nullptr;  // (global) NdkCamera
  ACameraDevice_StateCallbacks state{};
  std::shared_ptr<ACameraDevice> own;  // until the app closes it

  std::mutex lock;
  std::shared_ptr<ACameraCaptureSession> session;
  std::vector<std::shared_ptr<ACameraCaptureSession>> closing;  // still at work
  std::map<int, std::shared_ptr<Sequence>> sequences;
  int repeating = -1;
  int64_t done = kNoFrames;  // frames up to this number are finished
  bool busy = false, flushing = false;
  camera_status_t error = ACAMERA_OK;
};

namespace {

struct Ids {
  jclass camera, listener, surface;
  jmethodID count, characteristics, open, close, templates, configure, submit, stop, flush, post, reg, unreg;
  jfieldID metadata;
};
void RegisterNatives(JNIEnv* env, jclass c);

const Ids& J(JNIEnv* env) {
  static Ids ids = [env] {
    Ids i{};
    env->PushLocalFrame(32);
    i.camera = ndk_env::ServicesClass(env, "dev.andropkg.system.NdkCamera");
    i.listener = ndk_env::ServicesClass(env, "dev.andropkg.system.NdkCamera$Listener");
    i.surface = static_cast<jclass>(env->NewGlobalRef(env->FindClass("android/view/Surface")));
    auto s = [&](const char* name, const char* sig) { return env->GetStaticMethodID(i.camera, name, sig); };
    auto m = [&](const char* name, const char* sig) { return env->GetMethodID(i.camera, name, sig); };
    i.count = s("count", "()I");
    i.characteristics = s("characteristics", "(Ljava/lang/String;)Ljava/lang/Object;");
    i.open = s("open", "(JLjava/lang/String;)Ldev/andropkg/system/NdkCamera;");
    i.close = m("close", "()V");
    i.templates = m("template", "(I)Ljava/lang/Object;");
    i.configure = m("configure", "([[Landroid/view/Surface;[I)[I");
    i.submit = m("submit", "([J[[I[[IZ)[J");
    i.stop = m("stopRepeating", "(I)J");
    i.flush = m("flush", "()J");
    i.post = m("post", "(J)V");
    i.reg = env->GetStaticMethodID(i.listener, "register", "(J)Ldev/andropkg/system/NdkCamera$Listener;");
    i.unreg = env->GetMethodID(i.listener, "unregister", "()V");
    i.metadata = env->GetFieldID(env->FindClass("android/hardware/camera2/impl/CameraMetadataNative"), "mMetadataPtr", "J");
    RegisterNatives(env, i.camera);
    env->PopLocalFrame(nullptr);
    return i;
  }();
  return ids;
}

camera_status_t StatusOf(JavaCall& c) {
  jthrowable t = c.Thrown();
  if (!t) return ACAMERA_OK;
  ALOGW("libcamera2ndk: %s", c.Message().c_str());
  if (c.Is("java/lang/SecurityException")) return ACAMERA_ERROR_PERMISSION_DENIED;
  if (c.Is("java/lang/IllegalArgumentException")) return ACAMERA_ERROR_INVALID_PARAMETER;
  if (c.Is("java/lang/IllegalStateException")) return ACAMERA_ERROR_CAMERA_DISCONNECTED;
  if (c.Is("android/os/ServiceSpecificException")) {
    switch (c->GetIntField(t, c->GetFieldID(c->GetObjectClass(t), "errorCode", "I"))) {  // ICameraService.ERROR_*
      case 1: return ACAMERA_ERROR_PERMISSION_DENIED;
      case 3: return ACAMERA_ERROR_INVALID_PARAMETER;
      case 4: return ACAMERA_ERROR_CAMERA_DISCONNECTED;
      case 6: return ACAMERA_ERROR_CAMERA_DISABLED;
      case 7: return ACAMERA_ERROR_CAMERA_IN_USE;
      case 8: return ACAMERA_ERROR_MAX_CAMERA_IN_USE;
      default: break;
    }
  }
  return ACAMERA_ERROR_UNKNOWN;
}

ACameraMetadata* Copy(JavaCall& c, jobject metadata) {
  auto* m = metadata ? reinterpret_cast<Metadata*>(c->GetLongField(metadata, J(c.env).metadata)) : nullptr;
  return m ? new ACameraMetadata{EntriesOf(m), {}} : nullptr;
}

// `fn` in turn with the callbacks; not at all once the device is closed.
void Post(ACameraDevice* d, std::function<void()> fn) {
  JavaCall c;
  auto* f = new std::function<void()>(std::move(fn));
  c->CallVoidMethod(d->it, J(c.env).post, reinterpret_cast<jlong>(f));
  if (StatusOf(c) != ACAMERA_OK) delete f;
}
void n_run(JNIEnv*, jclass, jlong f, jboolean open) {
  auto* fn = reinterpret_cast<std::function<void()>*>(f);
  if (open) (*fn)();
  delete fn;
}

using StateCallback = ACameraCaptureSession_stateCallback ACameraCaptureSession_stateCallbacks::*;
void Tell(const std::shared_ptr<ACameraCaptureSession>& s, StateCallback which) {
  if (s->state.*which) (s->state.*which)(s->state.context, s.get());
}
void PostTell(ACameraDevice* d, const std::shared_ptr<ACameraCaptureSession>& s, StateCallback which) {
  Post(d, [s, which] { Tell(s, which); });
}

// Sequences whose last frame is finished: on the callback thread.
void Finish(const std::shared_ptr<ACameraDevice>& d) {
  std::vector<std::pair<int, std::shared_ptr<Sequence>>> ended;
  {
    std::lock_guard<std::mutex> g(d->lock);
    for (auto it = d->sequences.begin(); it != d->sequences.end();) {
      if (it->second->last != kGoingOn && it->second->last <= d->done) {
        ended.emplace_back(it->first, it->second);
        it = d->sequences.erase(it);
      } else {
        ++it;
      }
    }
  }
  for (auto& [id, s] : ended) {
    if (s->last == kNoFrames) {
      if (s->call.aborted) s->call.aborted(s->call.context, s->session.get(), id);
    } else if (s->call.ended) {
      s->call.ended(s->call.context, s->session.get(), id, s->last);
    }
  }
}

// The repeating request has stopped; its last frame was `last`. (locked)
void Stopped(ACameraDevice* d, int64_t last) {
  auto it = d->sequences.find(d->repeating);
  d->repeating = -1;
  if (it == d->sequences.end()) return;
  it->second->last = last;
  Post(d, [d = d->shared_from_this()] { Finish(d); });
}
camera_status_t StopRepeating(ACameraDevice* d) {  // (locked)
  if (d->repeating < 0) return ACAMERA_OK;
  JavaCall c;
  jlong last = c->CallLongMethod(d->it, J(c.env).stop, d->repeating);
  camera_status_t status = StatusOf(c);
  Stopped(d, status == ACAMERA_OK ? last : kNoFrames);
  return status;
}

void CloseSession(ACameraDevice* d, std::shared_ptr<ACameraCaptureSession> s) {  // (locked)
  if (s->closed) return;
  s->closed = true;
  if (d->session == s) {
    StopRepeating(d);
    d->session = nullptr;
  }
  if (d->busy) d->closing.push_back(s);  // told when its captures are finished
  else PostTell(d, s, &ACameraCaptureSession_stateCallbacks::onClosed);
}

// ---- What the camera answers (NdkCamera's natives), on the callback thread

std::shared_ptr<Sequence> SequenceOf(ACameraDevice* d, int request) {
  std::lock_guard<std::mutex> g(d->lock);
  auto it = d->sequences.find(request);
  return it == d->sequences.end() ? nullptr : it->second;
}
ACaptureRequest* RequestOf(const Sequence& s, int index) {
  return index >= 0 && index < static_cast<int>(s.requests.size()) ? s.requests[static_cast<size_t>(index)].get() : nullptr;
}
std::shared_ptr<ACameraDevice> D(jlong p) { return reinterpret_cast<ACameraDevice*>(p)->shared_from_this(); }

void n_started(JNIEnv*, jclass, jlong p, jint request, jint index, jlong frame, jlong timestamp) {
  auto d = D(p);
  auto s = SequenceOf(d.get(), request);
  ACaptureRequest* r = s ? RequestOf(*s, index) : nullptr;
  if (!r) return;
  if (s->call.start) s->call.start(s->call.context, s->session.get(), r, timestamp);
  if (s->call.start2) s->call.start2(s->call.context, s->session.get(), r, timestamp, frame);
}

void Done(const std::shared_ptr<ACameraDevice>& d, int64_t frame) {
  {
    std::lock_guard<std::mutex> g(d->lock);
    d->done = std::max(d->done, frame);
  }
  Finish(d);
}

void n_result(JNIEnv* env, jclass, jlong p, jint request, jint index, jlong frame, jobject metadata) {
  auto d = D(p);
  auto s = SequenceOf(d.get(), request);
  if (ACaptureRequest* r = s ? RequestOf(*s, index) : nullptr) {
    ACameraMetadata result{EntriesOf(reinterpret_cast<Metadata*>(env->GetLongField(metadata, J(env).metadata))), {}};
    if (s->call.completed) s->call.completed(s->call.context, s->session.get(), r, &result);
    if (s->call.logicalCompleted) {
      s->call.logicalCompleted(s->call.context, s->session.get(), r, &result, 0, nullptr, nullptr);
    }
  }
  Done(d, frame);
}

void n_error(JNIEnv*, jclass, jlong p, jint error, jint request, jint index, jlong frame, jint stream) {
  auto d = D(p);
  enum { kDisconnected = 0, kDevice = 1, kService = 2, kRequest = 3, kResult = 4, kBuffer = 5, kDisabled = 6 };
  if (error == kRequest || error == kResult || error == kBuffer) {
    auto s = SequenceOf(d.get(), request);
    ACaptureRequest* r = s ? RequestOf(*s, index) : nullptr;
    if (error == kBuffer) {
      ANativeWindow* window = nullptr;
      for (auto& st : s ? s->session->streams : std::vector<ACameraCaptureSession::Stream>()) {
        for (ANativeWindow* w : st.windows) {
          if (st.id == stream && r && r->targets.count(w)) window = w;
        }
      }
      if (r && window && s->call.lost) s->call.lost(s->call.context, s->session.get(), r, window, frame);
      return;
    }
    bool flushing;
    {
      std::lock_guard<std::mutex> g(d->lock);
      flushing = d->flushing;
    }
    ALogicalCameraCaptureFailure failure = {{frame, flushing ? 0 : 1 /* FLUSHED, ERROR */, request, error == kResult}, nullptr};
    if (r && s->call.failed) s->call.failed(s->call.context, s->session.get(), r, &failure.captureFailure);
    if (r && s->call.logicalFailed) s->call.logicalFailed(s->call.context, s->session.get(), r, &failure);
    Done(d, frame);
    return;
  }
  {
    std::lock_guard<std::mutex> g(d->lock);
    d->error = error == kDisconnected ? ACAMERA_ERROR_CAMERA_DISCONNECTED
               : error == kService    ? ACAMERA_ERROR_CAMERA_SERVICE
               : error == kDisabled   ? ACAMERA_ERROR_CAMERA_DISABLED
                                      : ACAMERA_ERROR_CAMERA_DEVICE;
  }
  if (error == kDisconnected) {
    if (d->state.onDisconnected) d->state.onDisconnected(d->state.context, d.get());
  } else if (d->state.onError) {
    d->state.onError(d->state.context, d.get(), error == kDisabled ? 3 : error == kService ? 5 : 4);  // ERROR_CAMERA_*
  }
}

void n_idle(JNIEnv*, jclass, jlong p) {
  auto d = D(p);
  Finish(d);  // (a repeating request that was stopped just now)
  std::shared_ptr<ACameraCaptureSession> ready;
  std::vector<std::shared_ptr<ACameraCaptureSession>> closed;
  {
    std::lock_guard<std::mutex> g(d->lock);
    if (d->repeating >= 0 || !d->sequences.empty()) return;  // (it has new work since)
    d->busy = d->flushing = false;
    ready = d->session;
    closed.swap(d->closing);
  }
  for (auto& s : closed) Tell(s, &ACameraCaptureSession_stateCallbacks::onClosed);
  if (ready) Tell(ready, &ACameraCaptureSession_stateCallbacks::onReady);
}

void n_settings(JNIEnv* env, jclass, jlong request, jobject metadata) {
  auto* m = reinterpret_cast<Metadata*>(env->GetLongField(metadata, J(env).metadata));
  std::lock_guard<std::mutex> g(m->lock);
  m->entries = reinterpret_cast<ACaptureRequest*>(request)->settings.entries;
}

void n_available(JNIEnv* env, jclass, jlong p, jstring id, jboolean available) {
  ACameraManager_AvailabilityCallbacks cb = *reinterpret_cast<ACameraManager_AvailabilityCallbacks*>(p);
  auto fn = available ? cb.onCameraAvailable : cb.onCameraUnavailable;
  if (fn) fn(cb.context, ndk_env::Text(env, id).c_str());
}

void RegisterNatives(JNIEnv* env, jclass c) {
#define N(name, sig, fn) {const_cast<char*>(name), const_cast<char*>(sig), reinterpret_cast<void*>(fn)}
  const JNINativeMethod natives[] = {
      N("nativeSettings", "(JLjava/lang/Object;)V", n_settings),
      N("nativeRun", "(JZ)V", n_run),
      N("nativeError", "(JIIIJI)V", n_error),
      N("nativeIdle", "(J)V", n_idle),
      N("nativeStarted", "(JIIJJ)V", n_started),
      N("nativeResult", "(JIIJLjava/lang/Object;)V", n_result),
      N("nativeAvailable", "(JLjava/lang/String;Z)V", n_available),
  };
#undef N
  env->RegisterNatives(c, natives, sizeof natives / sizeof *natives);
}

std::shared_ptr<ACameraDevice> DeviceOf(ACameraCaptureSession* s) { return s ? s->device.lock() : nullptr; }

camera_status_t Submit(ACameraCaptureSession* s, const Callbacks& call, int n, ACaptureRequest** requests,
                       int* sequence, bool repeating) {
  if (!s || n < 1 || !requests) return ACAMERA_ERROR_INVALID_PARAMETER;
  auto d = DeviceOf(s);
  if (!d) return ACAMERA_ERROR_SESSION_CLOSED;
  std::lock_guard<std::mutex> g(d->lock);
  if (s->closed) return ACAMERA_ERROR_SESSION_CLOSED;
  if (d->error != ACAMERA_OK) return d->error;
  auto made = std::make_shared<Sequence>();
  made->session = s->own;
  made->call = call;
  JavaCall c;
  const Ids& j = J(c.env);
  jclass ints = c->FindClass("[I");
  std::vector<jlong> pointers;
  jobjectArray streams = c->NewObjectArray(n, ints, nullptr), surfaces = c->NewObjectArray(n, ints, nullptr);
  for (int i = 0; i < n; i++) {
    if (!requests[i] || requests[i]->targets.empty()) return ACAMERA_ERROR_INVALID_PARAMETER;
    std::vector<jint> ids, numbers;
    for (ANativeWindow* w : requests[i]->targets) {
      for (auto& st : s->streams) {
        for (size_t k = 0; k < st.windows.size(); k++) {
          if (st.windows[k] != w) continue;
          ids.push_back(st.id);
          numbers.push_back(static_cast<jint>(k));
        }
      }
    }
    if (ids.size() != requests[i]->targets.size()) {
      ALOGE("libcamera2ndk: a capture request has a target that is not among the session's outputs");
      return ACAMERA_ERROR_INVALID_PARAMETER;
    }
    auto set = [&](jobjectArray to, const std::vector<jint>& v) {
      jintArray a = c->NewIntArray(static_cast<jsize>(v.size()));
      c->SetIntArrayRegion(a, 0, static_cast<jsize>(v.size()), v.data());
      c->SetObjectArrayElement(to, i, a);
      c->DeleteLocalRef(a);
    };
    set(streams, ids);
    set(surfaces, numbers);
    made->requests.push_back(std::make_unique<ACaptureRequest>(*requests[i]));
    pointers.push_back(reinterpret_cast<jlong>(made->requests.back().get()));
  }
  jlongArray list = c->NewLongArray(n);
  c->SetLongArrayRegion(list, 0, n, pointers.data());
  auto answer = static_cast<jlongArray>(c->CallObjectMethod(d->it, j.submit, list, streams, surfaces, static_cast<jint>(repeating)));
  if (camera_status_t status = StatusOf(c)) return status;
  jlong a[2];  // the id, a last frame
  c->GetLongArrayRegion(answer, 0, 2, a);
  int id = static_cast<int>(a[0]);
  if (repeating) {
    Stopped(d.get(), a[1]);  // the one before
    d->repeating = id;
  } else {
    made->last = a[1];
  }
  d->sequences[id] = made;
  if (sequence) *sequence = id;
  if (!d->busy) {
    d->busy = true;
    PostTell(d.get(), s->own, &ACameraCaptureSession_stateCallbacks::onActive);
  }
  return ACAMERA_OK;
}

Callbacks From(const ACameraCaptureSession_captureCallbacks* c) {
  if (!c) return {};
  return {c->context, c->onCaptureStarted, nullptr, c->onCaptureCompleted, nullptr, c->onCaptureFailed, nullptr,
          c->onCaptureSequenceCompleted, c->onCaptureSequenceAborted, c->onCaptureBufferLost};
}
Callbacks From(const ACameraCaptureSession_captureCallbacksV2* c) {
  if (!c) return {};
  return {c->context, nullptr, c->onCaptureStarted, c->onCaptureCompleted, nullptr, c->onCaptureFailed, nullptr,
          c->onCaptureSequenceCompleted, c->onCaptureSequenceAborted, c->onCaptureBufferLost};
}
Callbacks From(const ACameraCaptureSession_logicalCamera_captureCallbacks* c) {
  if (!c) return {};
  return {c->context, c->onCaptureStarted, nullptr, nullptr, c->onCaptureCompleted, nullptr,
          c->onCaptureFailed, c->onCaptureSequenceCompleted, c->onCaptureSequenceAborted,
          c->onCaptureBufferLost};
}
Callbacks From(const ACameraCaptureSession_logicalCamera_captureCallbacksV2* c) {
  if (!c) return {};
  return {c->context, nullptr, c->onCaptureStarted, nullptr, c->onCaptureCompleted, nullptr,
          c->onCaptureFailed, c->onCaptureSequenceCompleted, c->onCaptureSequenceAborted,
          c->onCaptureBufferLost};
}

jobjectArray Surfaces(JavaCall& c, const std::vector<ANativeWindow*>& windows) {
  jobjectArray a = c->NewObjectArray(static_cast<jsize>(windows.size()), J(c.env).surface, nullptr);
  for (size_t i = 0; i < windows.size(); i++) {
    jobject o = ANativeWindow_toSurface(c.env, windows[i]);
    c->SetObjectArrayElement(a, static_cast<jsize>(i), o);
    c->DeleteLocalRef(o);
  }
  return a;
}

}  // namespace

#define CAPTURE(name, type, repeating)                                                                      \
  EXPORT camera_status_t name(ACameraCaptureSession* s, type* callbacks, int n, ACaptureRequest** requests, \
                              int* sequence) {                                                              \
    return Submit(s, From(callbacks), n, requests, sequence, repeating);                                    \
  }
CAPTURE(ACameraCaptureSession_capture, ACameraCaptureSession_captureCallbacks, false)
CAPTURE(ACameraCaptureSession_setRepeatingRequest, ACameraCaptureSession_captureCallbacks, true)
CAPTURE(ACameraCaptureSession_captureV2, ACameraCaptureSession_captureCallbacksV2, false)
CAPTURE(ACameraCaptureSession_setRepeatingRequestV2, ACameraCaptureSession_captureCallbacksV2, true)
CAPTURE(ACameraCaptureSession_logicalCamera_capture, ACameraCaptureSession_logicalCamera_captureCallbacks, false)
CAPTURE(ACameraCaptureSession_logicalCamera_setRepeatingRequest, ACameraCaptureSession_logicalCamera_captureCallbacks, true)
CAPTURE(ACameraCaptureSession_logicalCamera_captureV2, ACameraCaptureSession_logicalCamera_captureCallbacksV2, false)
CAPTURE(ACameraCaptureSession_logicalCamera_setRepeatingRequestV2, ACameraCaptureSession_logicalCamera_captureCallbacksV2, true)

EXPORT camera_status_t ACameraCaptureSession_stopRepeating(ACameraCaptureSession* s) {
  if (!s) return ACAMERA_ERROR_INVALID_PARAMETER;
  auto d = DeviceOf(s);
  if (!d) return ACAMERA_ERROR_SESSION_CLOSED;
  std::lock_guard<std::mutex> g(d->lock);
  return s->closed ? ACAMERA_ERROR_SESSION_CLOSED : StopRepeating(d.get());
}
EXPORT camera_status_t ACameraCaptureSession_abortCaptures(ACameraCaptureSession* s) {
  if (!s) return ACAMERA_ERROR_INVALID_PARAMETER;
  auto d = DeviceOf(s);
  if (!d) return ACAMERA_ERROR_SESSION_CLOSED;
  std::lock_guard<std::mutex> g(d->lock);
  if (s->closed) return ACAMERA_ERROR_SESSION_CLOSED;
  d->flushing = d->busy;
  JavaCall c;
  jlong last = c->CallLongMethod(d->it, J(c.env).flush);
  camera_status_t status = StatusOf(c);
  if (d->repeating >= 0) Stopped(d.get(), status == ACAMERA_OK ? last : kNoFrames);
  return status;
}
EXPORT camera_status_t ACameraCaptureSession_getDevice(ACameraCaptureSession* s, ACameraDevice** out) {
  if (!s || !out) return ACAMERA_ERROR_INVALID_PARAMETER;
  auto d = DeviceOf(s);
  *out = d.get();
  return d ? ACAMERA_OK : ACAMERA_ERROR_SESSION_CLOSED;
}
EXPORT void ACameraCaptureSession_close(ACameraCaptureSession* s) {
  if (!s) return;
  std::shared_ptr<ACameraCaptureSession> own;
  auto d = DeviceOf(s);
  if (!d) {
    own.swap(s->own);
    return;
  }
  std::lock_guard<std::mutex> g(d->lock);
  own.swap(s->own);
  if (own) CloseSession(d.get(), own);
}
EXPORT camera_status_t ACameraCaptureSession_updateSharedOutput(ACameraCaptureSession*, ACaptureSessionOutput*) {
  return ACAMERA_ERROR_UNSUPPORTED_OPERATION;
}
EXPORT camera_status_t ACameraCaptureSession_setWindowPreparedCallback(ACameraCaptureSession* s, void* context,
                                                                       ACameraCaptureSession_prepareCallback callback) {
  auto d = DeviceOf(s);
  if (!d || !callback) return ACAMERA_ERROR_INVALID_PARAMETER;
  std::lock_guard<std::mutex> g(d->lock);
  s->preparedContext = context;
  s->prepared = callback;
  return ACAMERA_OK;
}
EXPORT camera_status_t ACameraCaptureSession_prepareWindow(ACameraCaptureSession* s, ANativeWindow* window) {
  auto d = DeviceOf(s);
  if (!d || !window) return ACAMERA_ERROR_INVALID_PARAMETER;
  std::lock_guard<std::mutex> g(d->lock);
  if (!s->own || s->closed) return ACAMERA_ERROR_SESSION_CLOSED;
  if (!s->prepared) return ACAMERA_ERROR_INVALID_OPERATION;
  // (Buffers are made as frames come: nothing takes time.)
  Post(d.get(), [s = s->own, window, context = s->preparedContext, fn = s->prepared] { fn(context, window, s.get()); });
  return ACAMERA_OK;
}

EXPORT camera_status_t ACameraDevice_close(ACameraDevice* device) {
  if (!device) return ACAMERA_ERROR_INVALID_PARAMETER;
  std::shared_ptr<ACameraDevice> d;
  d.swap(device->own);
  if (!d) return ACAMERA_ERROR_INVALID_PARAMETER;
  {
    std::lock_guard<std::mutex> g(d->lock);
    if (d->session) d->session->closed = true;
    d->error = ACAMERA_ERROR_CAMERA_DISCONNECTED;
  }
  {
    JavaCall c;
    c->CallVoidMethod(d->it, J(c.env).close);  // (waits for a callback that is running)
    StatusOf(c);
  }
  // What the sequences and sessions hold; the sessions are the app's to close.
  std::lock_guard<std::mutex> g(d->lock);
  d->sequences.clear();
  d->closing.clear();
  d->session = nullptr;
  JavaCall c;
  c->DeleteGlobalRef(d->it);
  d->it = nullptr;
  return ACAMERA_OK;
}
EXPORT const char* ACameraDevice_getId(const ACameraDevice* d) { return d ? d->id.c_str() : nullptr; }

EXPORT camera_status_t ACameraDevice_createCaptureRequest(const ACameraDevice* d, int kind, ACaptureRequest** out) {
  if (!d || !out) return ACAMERA_ERROR_INVALID_PARAMETER;
  *out = nullptr;
  if (kind < 1 || kind > 6) return ACAMERA_ERROR_INVALID_PARAMETER;
  if (kind == 6) return ACAMERA_ERROR_INVALID_PARAMETER;  // (no manual control of the sensor)
  if (!d->it) return ACAMERA_ERROR_CAMERA_DISCONNECTED;
  JavaCall c;
  jobject o = c->CallObjectMethod(d->it, J(c.env).templates, kind);
  if (camera_status_t status = StatusOf(c)) return status;
  std::unique_ptr<ACameraMetadata> m(Copy(c, o));
  if (!m) return ACAMERA_ERROR_UNKNOWN;
  *out = new ACaptureRequest;
  (*out)->settings.entries = std::move(m->entries);
  return ACAMERA_OK;
}
EXPORT camera_status_t ACameraDevice_createCaptureRequest_withPhysicalIds(const ACameraDevice* d, int kind,
                                                                          const ACameraIdList*, ACaptureRequest** out) {
  return ACameraDevice_createCaptureRequest(d, kind, out);
}

EXPORT camera_status_t ACameraDevice_createCaptureSession(ACameraDevice* device,
                                                          const ACaptureSessionOutputContainer* outputs,
                                                          const ACameraCaptureSession_stateCallbacks* callbacks,
                                                          ACameraCaptureSession** out) {
  if (!device || !outputs || !callbacks || !out) return ACAMERA_ERROR_INVALID_PARAMETER;
  *out = nullptr;
  auto d = device->shared_from_this();
  std::unique_lock<std::mutex> g(d->lock);
  if (d->error != ACAMERA_OK) return d->error;
  if (d->session) CloseSession(d.get(), d->session);
  JavaCall c;
  const Ids& j = J(c.env);
  auto n = static_cast<jsize>(outputs->outputs.size());
  jobjectArray streams = c->NewObjectArray(n, c->FindClass("[Landroid/view/Surface;"), nullptr);
  std::vector<jint> sizes;
  for (jsize i = 0; i < n; i++) {
    auto& windows = outputs->outputs[static_cast<size_t>(i)].windows;
    c->SetObjectArrayElement(streams, i, Surfaces(c, windows));
    sizes.push_back(ANativeWindow_getWidth(windows[0]));  // (as ANativeWindow_setBuffersGeometry set it)
    sizes.push_back(ANativeWindow_getHeight(windows[0]));
  }
  jintArray size = c->NewIntArray(n * 2);
  c->SetIntArrayRegion(size, 0, n * 2, sizes.data());
  // The old session's captures are finished first: their callbacks take the lock.
  g.unlock();
  auto ids = static_cast<jintArray>(c->CallObjectMethod(d->it, j.configure, streams, size));
  if (StatusOf(c) != ACAMERA_OK) return ACAMERA_ERROR_STREAM_CONFIGURE_FAIL;
  std::vector<jint> made(static_cast<size_t>(n));
  c->GetIntArrayRegion(ids, 0, n, made.data());
  auto s = std::make_shared<ACameraCaptureSession>();
  s->device = d;
  s->state = *callbacks;
  s->own = s;
  for (size_t i = 0; i < made.size(); i++) s->streams.push_back({made[i], outputs->outputs[i].windows});
  g.lock();
  d->session = s;
  if (!d->busy) PostTell(d.get(), s, &ACameraCaptureSession_stateCallbacks::onReady);
  *out = s.get();
  return ACAMERA_OK;
}
EXPORT camera_status_t ACameraDevice_createCaptureSessionWithSessionParameters(
    ACameraDevice* d, const ACaptureSessionOutputContainer* outputs, const ACaptureRequest*,
    const ACameraCaptureSession_stateCallbacks* callbacks, ACameraCaptureSession** out) {
  return ACameraDevice_createCaptureSession(d, outputs, callbacks, out);
}
EXPORT camera_status_t ACameraDevice_isSessionConfigurationSupported(const ACameraDevice* d,
                                                                     const ACaptureSessionOutputContainer* outputs) {
  return d && outputs ? ACAMERA_OK : ACAMERA_ERROR_INVALID_PARAMETER;
}

// ---- ACameraManager ------------------------------------------------------------------------------

struct ACameraManager {
  std::mutex lock;
  struct Listener {
    std::unique_ptr<ACameraManager_AvailabilityCallbacks> callbacks;
    jobject it;  // (global) NdkCamera.Listener
  };
  std::vector<Listener> listeners;
};

EXPORT ACameraManager* ACameraManager_create() { return new ACameraManager; }

EXPORT camera_status_t ACameraManager_getCameraIdList(ACameraManager* m, ACameraIdList** out) {
  if (!m || !out) return ACAMERA_ERROR_INVALID_PARAMETER;
  JavaCall c;
  if (!c.env) return ACAMERA_ERROR_UNKNOWN;
  jint n = c->CallStaticIntMethod(J(c.env).camera, J(c.env).count);
  if (camera_status_t status = StatusOf(c)) return status;
  auto* ids = new const char*[static_cast<size_t>(n)];
  for (int i = 0; i < n; i++) ids[i] = strdup(std::to_string(i).c_str());
  *out = new ACameraIdList{n, ids};
  return ACAMERA_OK;
}
EXPORT void ACameraManager_deleteCameraIdList(ACameraIdList* l) {
  if (!l) return;
  for (int i = 0; i < l->numCameras; i++) free(const_cast<char*>(l->cameraIds[i]));
  delete[] l->cameraIds;
  delete l;
}

EXPORT camera_status_t ACameraManager_getCameraCharacteristics(ACameraManager* m, const char* id, ACameraMetadata** out) {
  if (!m || !id || !out) return ACAMERA_ERROR_INVALID_PARAMETER;
  *out = nullptr;
  JavaCall c;
  if (!c.env) return ACAMERA_ERROR_UNKNOWN;
  jobject o = c->CallStaticObjectMethod(J(c.env).camera, J(c.env).characteristics, c->NewStringUTF(id));
  if (camera_status_t status = StatusOf(c)) return status;
  *out = Copy(c, o);
  if (!*out) return ACAMERA_ERROR_UNKNOWN;
  PublicFormats(*out);
  return ACAMERA_OK;
}

EXPORT camera_status_t ACameraManager_openCamera(ACameraManager* m, const char* id, ACameraDevice_StateCallbacks* callbacks,
                                                 ACameraDevice** out) {
  if (!m || !id || !callbacks || !out) return ACAMERA_ERROR_INVALID_PARAMETER;
  *out = nullptr;
  JavaCall c;
  if (!c.env) return ACAMERA_ERROR_UNKNOWN;
  auto d = std::make_shared<ACameraDevice>();
  d->id = id;
  d->state = *callbacks;
  jobject it = c->CallStaticObjectMethod(J(c.env).camera, J(c.env).open, reinterpret_cast<jlong>(d.get()), c->NewStringUTF(id));
  if (camera_status_t status = StatusOf(c)) return status;
  d->it = c->NewGlobalRef(it);
  d->own = d;
  *out = d.get();
  return ACAMERA_OK;
}

EXPORT camera_status_t ACameraManager_registerAvailabilityCallback(ACameraManager* m,
                                                                   const ACameraManager_AvailabilityCallbacks* callbacks) {
  if (!m || !callbacks) return ACAMERA_ERROR_INVALID_PARAMETER;
  auto copy = std::make_unique<ACameraManager_AvailabilityCallbacks>(*callbacks);
  JavaCall c;
  if (!c.env) return ACAMERA_ERROR_UNKNOWN;
  jobject it = c->CallStaticObjectMethod(J(c.env).listener, J(c.env).reg, reinterpret_cast<jlong>(copy.get()));
  if (camera_status_t status = StatusOf(c)) return status;
  std::lock_guard<std::mutex> g(m->lock);
  m->listeners.push_back({std::move(copy), c->NewGlobalRef(it)});
  return ACAMERA_OK;
}
EXPORT camera_status_t ACameraManager_unregisterAvailabilityCallback(
    ACameraManager* m, const ACameraManager_AvailabilityCallbacks* callbacks) {
  if (!m || !callbacks) return ACAMERA_ERROR_INVALID_PARAMETER;
  std::vector<ACameraManager::Listener> gone;
  {
    std::lock_guard<std::mutex> g(m->lock);
    for (size_t i = 0; i < m->listeners.size(); i++) {
      auto& have = *m->listeners[i].callbacks;
      if (have.context != callbacks->context || have.onCameraAvailable != callbacks->onCameraAvailable ||
          have.onCameraUnavailable != callbacks->onCameraUnavailable) {
        continue;
      }
      gone.push_back(std::move(m->listeners[i]));
      m->listeners.erase(m->listeners.begin() + static_cast<ptrdiff_t>(i--));
    }
  }
  for (auto& l : gone) {  // (waits for a callback that is running)
    JavaCall c;
    c->CallVoidMethod(l.it, J(c.env).unreg);
    StatusOf(c);
    c->DeleteGlobalRef(l.it);
  }
  return ACAMERA_OK;
}
// (What the longer structure has besides does not happen here.)
EXPORT camera_status_t ACameraManager_registerExtendedAvailabilityCallback(
    ACameraManager* m, const ACameraManager_ExtendedAvailabilityCallbacks* callbacks) {
  return ACameraManager_registerAvailabilityCallback(m, callbacks ? &callbacks->availabilityCallbacks : nullptr);
}
EXPORT camera_status_t ACameraManager_unregisterExtendedAvailabilityCallback(
    ACameraManager* m, const ACameraManager_ExtendedAvailabilityCallbacks* callbacks) {
  return ACameraManager_unregisterAvailabilityCallback(m, callbacks ? &callbacks->availabilityCallbacks : nullptr);
}
EXPORT camera_status_t ACameraManager_getTagFromName(ACameraManager* m, const char* id, const char* name, uint32_t* tag) {
  if (!m || !id || !name || !tag) return ACAMERA_ERROR_INVALID_PARAMETER;
  return andropkg_camera::TagOf(name, tag) ? ACAMERA_OK : ACAMERA_ERROR_METADATA_NOT_FOUND;
}

EXPORT void ACameraManager_delete(ACameraManager* m) {
  if (!m) return;
  while (!m->listeners.empty()) {
    ACameraManager_AvailabilityCallbacks c = *m->listeners.front().callbacks;
    ACameraManager_unregisterAvailabilityCallback(m, &c);
  }
  delete m;
}
