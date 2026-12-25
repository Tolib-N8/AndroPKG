// andropkg: the microphone, and android.media.AudioRecord on it.
//
// Each client has an AudioQueue input in its own sample rate (Core Audio resamples), always mono:
// a phone app sees one microphone, and stereo clients get it in both channels. Calls, and whoever
// wants an echo canceller or the like, have iOS' voice processing instead (voice_input.h). While iOS
// has the microphone for something else (a call), it is silent, as on Android.
//
// The Mac (tests) and ANDROPKG_TEST_MIC have a test microphone instead: a 1 kHz tone at half of
// the full scale. ANDROPKG_TEST_MIC=ask: once the app was asked for the permission.
#include "audio_input.h"

#include "attached_env.h"
#include "audio_effects.h"
#include "audio_session.h"

#import <AudioToolbox/AudioToolbox.h>
#import <Foundation/Foundation.h>
#include <TargetConditionals.h>
#include <jni.h>
#include <mach/mach_time.h>
#include <math.h>
#include <time.h>

#include <algorithm>
#include <atomic>
#include <condition_variable>
#include <mutex>
#include <thread>
#include <vector>

#include "host_permissions.h"
#include "jni_defaults.h"
#include "voice_input.h"

#define EXPORT extern "C" __attribute__((visibility("default")))

namespace {

int64_t NowNs() {  // System.nanoTime()'s clock (see audio_track.mm)
  struct timespec ts;
  clock_gettime(CLOCK_UPTIME_RAW, &ts);
  return int64_t(ts.tv_sec) * 1000000000 + ts.tv_nsec;
}

int64_t HostTimeNs(uint64_t host) {  // mach_absolute_time is the same clock in ticks
  static const mach_timebase_info_data_t base = [] {
    mach_timebase_info_data_t b;
    mach_timebase_info(&b);
    return b;
  }();
  return int64_t(__uint128_t(host) * base.numer / base.denom);
}

// ---- the microphone ---------------------------------------------------------------------------------

class Mic {
 public:
  Mic(int rate, int channels, int block, int source, int session, andropkg_mic_fn fn, void* ctx)
      : rate_(rate), channels_(channels), block_(block > 0 ? block : std::max(rate / 50, 64)), source_(source),
        session_(session), fn_(fn), ctx_(ctx) {}

  bool Start() {
    test_ = andropkg_permissions::UseTest(andropkg_permissions::kMicrophone);
    member_ = andropkg_audio_join(1, [](void* self, int event) {
      if (event == ANDROPKG_AUDIO_ROUTE) return;
      static_cast<Mic*>(self)->allowed_ = event == ANDROPKG_AUDIO_BACK;
      static_cast<Mic*>(self)->Later();
    }, this);
    andropkg_effects_watch([](void* self) { static_cast<Mic*>(self)->Later(); }, this);
    int unknown = -1;
    allowed_.compare_exchange_strong(unknown, andropkg_audio_start(member_));
    __block bool ok;
    dispatch_sync(work_, ^{ ok = Apply(); });
    if (!ok) Stop();
    return ok;
  }

  // From the callback itself: nothing follows it, and another thread cleans up after it.
  static void Close(Mic* m) {
    m->stopping_ = true;
    if (m->thread_ == std::this_thread::get_id()) {
      dispatch_async(dispatch_get_global_queue(QOS_CLASS_USER_INITIATED, 0), ^{
        m->Stop();
        delete m;
      });
      return;
    }
    m->Stop();
    delete m;
  }

  void Stop() {
    stopping_ = true;
    andropkg_effects_unwatch(this);
    andropkg_audio_leave(member_);
    member_ = nullptr;
    dispatch_sync(work_, ^{ CloseDevice(); });
    if (generator_.joinable()) generator_.join();
    // A callback that was already running when the queue stopped.
    std::lock_guard<std::mutex> g(calling_);
  }

 private:
  static constexpr int kBuffers = 4;

  void Later() {
    dispatch_async(work_, ^{ Apply(); });
  }

  /// On work_: records in the way that is right by now. False if iOS has no sound for it.
  bool Apply() {
    if (stopping_) return true;
    const bool on = allowed_ > 0;
    if (test_ || !on) {
      if (queue_ && running_) AudioQueuePause(queue_);
#if TARGET_OS_IPHONE
      if (voice_ && running_) voice_->Stop();
#endif
      running_ = false;
      Generate(test_ && on ? 0.5f : 0);
      return true;
    }
    int voice = andropkg_effects_voice(session_);
    if (source_ == kVoiceCommunication) voice |= ANDROPKG_VOICE_AEC | ANDROPKG_VOICE_NS;
    if (queue_ && voice && !voiceless_) CloseDevice();
#if TARGET_OS_IPHONE
    if (voice_ && !voice) CloseDevice();
    if (!queue_ && !voice_ && voice && !voiceless_) {
      voice_ = andropkg_media::VoiceInput::Open(rate_, block_, HostTimeNs,
                                                [this](const float* pcm, int frames, int64_t t) { Deliver(pcm, frames, t); });
      voiceless_ = !voice_ || !voice_->Start();
      running_ = !voiceless_;
      if (voiceless_) voice_.reset();
    }
    if (voice_) {
      voice_->SetGainControl(voice & ANDROPKG_VOICE_AGC);
      if (!running_ && !voice_->Start()) return false;
      running_ = true;
      generating_ = false;
      return true;
    }
#endif
    if (!queue_ && !Open()) {
      CloseDevice();
      return false;
    }
    if (!running_ && !Run()) return false;
    running_ = true;
    generating_ = false;
    return true;
  }

  void CloseDevice() {
    if (queue_) {
      AudioQueueStop(queue_, true);
      AudioQueueDispose(queue_, true);
      queue_ = nullptr;
    }
#if TARGET_OS_IPHONE
    voice_.reset();
#endif
    running_ = false;
  }

  bool Open() {
    AudioStreamBasicDescription f = {};
    f.mSampleRate = rate_;
    f.mFormatID = kAudioFormatLinearPCM;
    f.mFormatFlags = kAudioFormatFlagIsFloat | kAudioFormatFlagIsPacked;
    f.mBitsPerChannel = 32;
    f.mChannelsPerFrame = 1;
    f.mBytesPerFrame = f.mBytesPerPacket = 4;
    f.mFramesPerPacket = 1;
    OSStatus e = AudioQueueNewInput(&f, Input, this, nullptr, nullptr, 0, &queue_);
    for (int i = 0; e == noErr && i < kBuffers; i++) {
      AudioQueueBufferRef b;
      e = AudioQueueAllocateBuffer(queue_, UInt32(block_ * 4), &b);
      if (e == noErr) e = AudioQueueEnqueueBuffer(queue_, b, 0, nullptr);
    }
    if (e != noErr) fprintf(stderr, "andropkg-audio W the microphone does not open: %d\n", int(e));
    return e == noErr;
  }

  bool Run() {
    OSStatus e = AudioQueueStart(queue_, nullptr);
    if (e != noErr) fprintf(stderr, "andropkg-audio W the microphone does not start: %d\n", int(e));
    return e == noErr;
  }

  void Generate(float amplitude) {
    amplitude_ = amplitude;
    generating_ = true;
    if (!generator_.joinable()) generator_ = std::thread([this] { Tone(); });
  }

  void Deliver(const float* mono, int frames, int64_t timeNs) {
    std::lock_guard<std::mutex> g(calling_);
    if (stopping_ || frames <= 0) return;
    if (andropkg_microphone_muted()) {
      silence_.assign(size_t(frames), 0.f);
      mono = silence_.data();
    }
    if (channels_ > 1) {
      all_.resize(size_t(frames) * channels_);
      for (int i = 0; i < frames; i++) std::fill_n(&all_[size_t(i) * channels_], channels_, mono[i]);
      mono = all_.data();
    }
    thread_ = std::this_thread::get_id();
    fn_(ctx_, mono, frames, timeNs);
    thread_ = std::thread::id();
  }

  static void Input(void* self, AudioQueueRef q, AudioQueueBufferRef b, const AudioTimeStamp* start, UInt32,
                    const AudioStreamPacketDescription*) {
    auto* m = static_cast<Mic*>(self);
    int frames = int(b->mAudioDataByteSize / 4);
    int64_t t = start && (start->mFlags & kAudioTimeStampHostTimeValid)
                    ? HostTimeNs(start->mHostTime) : NowNs() - int64_t(frames) * 1000000000 / m->rate_;
    m->Deliver(static_cast<const float*>(b->mAudioData), frames, t);
    if (!m->stopping_) AudioQueueEnqueueBuffer(q, b, 0, nullptr);
  }

  void Tone() {
    pthread_setname_np("andropkg-mic");
    std::vector<float> pcm(static_cast<size_t>(block_));
    int64_t start = NowNs(), done = 0;
    while (!stopping_) {
      for (int i = 0; i < block_; i++) {
        pcm[size_t(i)] = amplitude_ * sinf(float((done + i) % rate_) * 1000.f * 2.f * float(M_PI) / float(rate_));
      }
      int64_t first = start + done * 1000000000 / rate_;
      done += block_;
      int64_t wait = start + done * 1000000000 / rate_ - NowNs();
      if (wait > 0) {
        struct timespec ts = {time_t(wait / 1000000000), long(wait % 1000000000)};
        nanosleep(&ts, nullptr);
      }
      if (generating_) Deliver(pcm.data(), block_, first);
    }
  }

  static constexpr int kVoiceCommunication = 7;  // MediaRecorder.AudioSource, AAUDIO_INPUT_PRESET_*

  const int rate_, channels_, block_, source_, session_;
  const andropkg_mic_fn fn_;
  void* const ctx_;
  void* member_ = nullptr;        // of the audio session
  std::atomic<int> allowed_{-1};  // by it
  bool test_ = false;
  // On work_: where the sound comes from.
  const dispatch_queue_t work_ = dispatch_queue_create("andropkg.microphone", DISPATCH_QUEUE_SERIAL);
  AudioQueueRef queue_ = nullptr;
#if TARGET_OS_IPHONE
  std::unique_ptr<andropkg_media::VoiceInput> voice_;
#endif
  bool running_ = false, voiceless_ = !TARGET_OS_IPHONE;  // (the voice unit does not work)
  std::thread generator_;   // of the test microphone's tone, or of silence
  std::atomic<float> amplitude_{0};
  std::atomic<bool> stopping_{false}, generating_{false};
  std::atomic<std::thread::id> thread_{};  // the one in fn_
  std::mutex calling_;
  std::vector<float> all_, silence_;
};

}  // namespace

EXPORT int andropkg_mic_allowed(void) {
  return andropkg_permissions::Allowed(andropkg_permissions::kMicrophone);
}

EXPORT void* andropkg_mic_open(int rate, int channels, int block_frames, int source, int session, andropkg_mic_fn fn, void* ctx) {
  if (rate < 4000 || rate > 192000 || channels < 1 || channels > 8 || !fn || !andropkg_mic_allowed()) return nullptr;
  auto* m = new Mic(rate, channels, block_frames, source, session, fn, ctx);
  if (m->Start()) return m;
  delete m;
  return nullptr;
}

EXPORT void andropkg_mic_close(void* mic) {
  if (mic) Mic::Close(static_cast<Mic*>(mic));
}

// ---- android.media.AudioRecord --------------------------------------------------------------------

namespace {

JavaVM* gVm;
jfieldID gHandle;      // AudioRecord.mNativeAudioRecordHandle
jclass gAudioRecord;
jmethodID gPostEvent;  // static void postEventFromNative(Object ref, int what, int arg1, int arg2, Object obj)

constexpr int kSuccess = 0, kBadValue = -2, kInvalidOperation = -3;
constexpr int kEventMarker = 2, kEventNewPos = 3, kEventRoute = 1000;  // AudioRecord.NATIVE_EVENT_*

int BytesPerSample(int format) {
  switch (format) {
    case 3: return 1;   // ENCODING_PCM_8BIT
    case 2: return 2;   // ENCODING_PCM_16BIT
    case 21: return 3;  // ENCODING_PCM_24BIT_PACKED
    case 4:             // ENCODING_PCM_FLOAT
    case 22: return 4;  // ENCODING_PCM_32BIT
    default: return 0;
  }
}

void PutSample(float v, int format, uint8_t* to) {
  v = std::max(-1.f, std::min(1.f, v));
  switch (format) {
    case 3: *to = uint8_t(lrintf(v * 127.f) + 128); break;
    case 2: {
      auto s = int16_t(lrintf(v * 32767.f));
      memcpy(to, &s, 2);
      break;
    }
    case 21: {
      auto s = int32_t(lrintf(v * 8388607.f));
      to[0] = uint8_t(s), to[1] = uint8_t(s >> 8), to[2] = uint8_t(s >> 16);
      break;
    }
    case 22: {
      auto s = int32_t(lrint(double(v) * 2147483647.));
      memcpy(to, &s, 4);
      break;
    }
    default: memcpy(to, &v, 4);
  }
}

class Record {
 public:
  Record(JNIEnv* env, jobject weak, int session, int source, int rate, int channels, int format, int capacity)
      : session_(session), source_(source), rate_(rate), channels_(channels), format_(format),
        capacity_(size_t(std::max(capacity, rate / 25))), ring_(capacity_ * size_t(channels)) {
    weak_ = env->NewGlobalRef(weak);
    member_ = andropkg_audio_join(0, [](void* self, int event) {
      auto* r = static_cast<Record*>(self);
      if (event == ANDROPKG_AUDIO_ROUTE && r->watchesRoute) r->Post(kEventRoute, 1);
    }, this);
  }
  void Release(JNIEnv* env) {
    andropkg_audio_leave(member_);
    Stop(env);
    env->DeleteGlobalRef(weak_);
  }

  std::atomic<bool> watchesRoute{false};

  bool Start(JNIEnv* env) {
    {
      std::lock_guard<std::mutex> c(control_);
      if (mic_) return true;
      if (!StartLocked()) return false;
    }
    andropkg_audio_records(env, true, session_, source_, rate_, channels_, format_);
    return true;
  }

  void Stop(JNIEnv* env) {
    {
      std::lock_guard<std::mutex> c(control_);
      {
        std::lock_guard<std::mutex> g(lock_);
        running_ = false;
        cond_.notify_all();
      }
      if (!mic_) return;
      andropkg_mic_close(mic_);
      mic_ = nullptr;
    }
    andropkg_audio_records(env, false, session_, source_, rate_, channels_, format_);
  }
  // Up to `samples`; blocking: all of them, unless recording stops.
  int Read(uint8_t* to, int samples, bool blocking) {
    const size_t want = size_t(samples / channels_);
    const int bps = BytesPerSample(format_);
    size_t got = 0;
    std::unique_lock<std::mutex> g(lock_);
    while (got < want) {
      if (fill_ == 0) {
        if (!blocking || !running_) break;
        cond_.wait(g);
        continue;
      }
      size_t n = std::min(fill_, want - got);
      for (size_t i = 0; i < n; i++) {
        const float* frame = &ring_[head_ * size_t(channels_)];
        for (int c = 0; c < channels_; c++, to += bps) PutSample(frame[c], format_, to);
        head_ = (head_ + 1) % capacity_;
      }
      fill_ -= n;
      got += n;
      read_ += int64_t(n);
    }
    return int(got) * channels_;
  }

  bool Timestamp(int64_t* frames, int64_t* ns) {
    std::lock_guard<std::mutex> g(lock_);
    if (!running_ || captured_ == 0) return false;
    *frames = captured_;
    *ns = capturedNs_;
    return true;
  }

  void SetMarker(int f) {
    std::lock_guard<std::mutex> g(lock_);
    marker_ = f;
    markerReached_ = false;
  }
  void SetPeriod(int f) {
    std::lock_guard<std::mutex> g(lock_);
    period_ = f;
    nextPeriod_ = captured_ + f;
  }
  int marker() const { return marker_; }
  int period() const { return period_; }
  int capacity() const { return int(capacity_); }
  int format() const { return format_; }

 private:
  bool StartLocked() {
    {
      std::lock_guard<std::mutex> g(lock_);
      running_ = true;
      fill_ = head_ = 0;
      captured_ = read_ = 0;
      markerReached_ = false;
      nextPeriod_ = period_;
    }
    mic_ = andropkg_mic_open(rate_, channels_, 0, source_, session_, [](void* self, const float* pcm, int frames, int64_t t) {
      static_cast<Record*>(self)->Captured(pcm, frames, t);
    }, this);
    if (mic_) return true;
    std::lock_guard<std::mutex> g(lock_);
    running_ = false;
    return false;
  }

  void Post(int event, int times) {
    AttachedEnv env(gVm);
    if (!env) return;
    while (times-- > 0) env->CallStaticVoidMethod(gAudioRecord, gPostEvent, weak_, event, 0, 0, nullptr);
    if (env->ExceptionCheck()) env->ExceptionClear();
  }

  void Captured(const float* pcm, int frames, int64_t t) {
    bool marker = false;
    int periods = 0;
    {
      std::lock_guard<std::mutex> g(lock_);
      for (int i = 0; i < frames; i++) {
        if (fill_ == capacity_) {  // the app reads too slowly: it loses the oldest
          head_ = (head_ + 1) % capacity_;
          fill_--;
        }
        std::copy_n(pcm + size_t(i) * channels_, channels_, &ring_[(head_ + fill_) % capacity_ * size_t(channels_)]);
        fill_++;
      }
      captured_ += frames;
      capturedNs_ = t + int64_t(frames) * 1000000000 / rate_;
      if (marker_ > 0 && !markerReached_ && captured_ >= marker_) marker = markerReached_ = true;
      while (period_ > 0 && captured_ >= nextPeriod_) {
        nextPeriod_ += period_;
        periods++;
      }
      cond_.notify_all();
    }
    if (marker) Post(kEventMarker, 1);
    if (periods > 0) Post(kEventNewPos, periods);
  }

  const int session_, source_, rate_, channels_, format_;
  const size_t capacity_;  // frames
  jobject weak_;
  void* member_;           // of the audio session, for its route
  std::mutex control_;     // start, stop; before lock_
  void* mic_ = nullptr;
  std::mutex lock_;        // the rest
  std::condition_variable cond_;
  std::vector<float> ring_;
  size_t head_ = 0, fill_ = 0;
  bool running_ = false, markerReached_ = false;
  int64_t captured_ = 0, capturedNs_ = 0, read_ = 0, nextPeriod_ = 0;
  int marker_ = 0, period_ = 0;
};

Record* Get(JNIEnv* env, jobject thiz) { return reinterpret_cast<Record*>(env->GetLongField(thiz, gHandle)); }

/// AudioAttributes.mSource (MediaRecorder.AudioSource).
int Source(JNIEnv* env, jobject attributes) {
  if (!attributes) return 0;
  jclass c = env->GetObjectClass(attributes);
  int source = env->GetIntField(attributes, env->GetFieldID(c, "mSource", "I"));
  env->DeleteLocalRef(c);
  return std::max(source, 0);
}

jint ar_setup(JNIEnv* env, jobject thiz, jobject weak, jobject attributes, jintArray jrate, jint mask, jint index_mask,
              jint format, jint buffer_bytes, jintArray jsession, jobject /*attribution*/, jlong, jint, jint) {
  andropkg_media_bind_services(env);
  int channels = __builtin_popcount(unsigned(mask)), bps = BytesPerSample(format);
  if (channels == 0) channels = __builtin_popcount(unsigned(index_mask));
  if (channels == 0) return -17;  // ERROR_SETUP_INVALIDCHANNELMASK
  if (bps == 0) return -18;       // ERROR_SETUP_INVALIDFORMAT
  if (!andropkg_permissions::AllowedOrAsk(andropkg_permissions::kMicrophone)) {
    fprintf(stderr, "andropkg-audio W AudioRecord: the app does not have the RECORD_AUDIO permission\n");
    return -20;  // ERROR_NATIVESETUP_AUDIOSYSTEM
  }
  jint rate = 0;
  env->GetIntArrayRegion(jrate, 0, 1, &rate);
  if (rate == 0) {
    rate = 48000;
    env->SetIntArrayRegion(jrate, 0, 1, &rate);
  }
  jint session = 0;
  env->GetIntArrayRegion(jsession, 0, 1, &session);
  if (session == 0) {
    session = andropkg_new_audio_session();
    env->SetIntArrayRegion(jsession, 0, 1, &session);
  }
  auto* r = new Record(env, weak, session, Source(env, attributes), rate, channels, format, buffer_bytes / (channels * bps));
  env->SetLongField(thiz, gHandle, reinterpret_cast<jlong>(r));
  return kSuccess;
}

void ar_release(JNIEnv* env, jobject thiz) {
  Record* r = Get(env, thiz);
  if (!r) return;
  env->SetLongField(thiz, gHandle, 0);
  r->Release(env);
  delete r;
}
jint ar_start(JNIEnv* env, jobject thiz, jint, jint) {
  Record* r = Get(env, thiz);
  return r && r->Start(env) ? kSuccess : kInvalidOperation;
}
void ar_stop(JNIEnv* env, jobject thiz) {
  if (Record* r = Get(env, thiz)) r->Stop(env);
}

// Reads `count` elements of `elem` bytes through a copy: a blocking read must not hold the array.
template <typename Array, typename Elem>
jint ReadArray(JNIEnv* env, jobject thiz, Array to, jint offset, jint count, jboolean blocking,
               void (JNIEnv::*set)(Array, jsize, jsize, const Elem*)) {
  Record* r = Get(env, thiz);
  if (!r) return kInvalidOperation;
  if (!to || offset < 0 || count < 0 || offset + count > env->GetArrayLength(to)) return kBadValue;
  int bps = BytesPerSample(r->format());
  int samples = int(size_t(count) * sizeof(Elem) / size_t(bps));
  std::vector<uint8_t> pcm(size_t(samples) * size_t(bps) + sizeof(Elem));
  int got = r->Read(pcm.data(), samples, blocking);
  int elems = int(size_t(got) * size_t(bps) / sizeof(Elem));
  (env->*set)(to, offset, elems, reinterpret_cast<const Elem*>(pcm.data()));
  return elems;
}
jint ar_readBytes(JNIEnv* env, jobject thiz, jbyteArray to, jint offset, jint count, jboolean blocking) {
  return ReadArray<jbyteArray, jbyte>(env, thiz, to, offset, count, blocking, &JNIEnv::SetByteArrayRegion);
}
jint ar_readShorts(JNIEnv* env, jobject thiz, jshortArray to, jint offset, jint count, jboolean blocking) {
  return ReadArray<jshortArray, jshort>(env, thiz, to, offset, count, blocking, &JNIEnv::SetShortArrayRegion);
}
jint ar_readFloats(JNIEnv* env, jobject thiz, jfloatArray to, jint offset, jint count, jboolean blocking) {
  return ReadArray<jfloatArray, jfloat>(env, thiz, to, offset, count, blocking, &JNIEnv::SetFloatArrayRegion);
}
jint ar_readBuffer(JNIEnv* env, jobject thiz, jobject buffer, jint bytes, jboolean blocking) {
  Record* r = Get(env, thiz);
  if (!r) return kInvalidOperation;
  auto* to = buffer ? static_cast<uint8_t*>(env->GetDirectBufferAddress(buffer)) : nullptr;
  if (!to || bytes < 0 || bytes > env->GetDirectBufferCapacity(buffer)) return kBadValue;
  int bps = BytesPerSample(r->format());
  return r->Read(to, bytes / bps, blocking) * bps;
}

jint ar_bufferSize(JNIEnv* env, jobject thiz) { Record* r = Get(env, thiz); return r ? r->capacity() : kInvalidOperation; }
jint ar_setMarker(JNIEnv* env, jobject thiz, jint f) {
  Record* r = Get(env, thiz);
  if (!r) return kInvalidOperation;
  r->SetMarker(f);
  return kSuccess;
}
jint ar_getMarker(JNIEnv* env, jobject thiz) { Record* r = Get(env, thiz); return r ? r->marker() : 0; }
jint ar_setPeriod(JNIEnv* env, jobject thiz, jint f) {
  Record* r = Get(env, thiz);
  if (!r) return kInvalidOperation;
  r->SetPeriod(f);
  return kSuccess;
}
jint ar_getPeriod(JNIEnv* env, jobject thiz) { Record* r = Get(env, thiz); return r ? r->period() : 0; }
jint ar_timestamp(JNIEnv* env, jobject thiz, jobject out, jint /*timebase*/) {
  Record* r = Get(env, thiz);
  int64_t frames, ns;
  if (!r || !out) return kBadValue;
  if (!r->Timestamp(&frames, &ns)) return kInvalidOperation;
  jclass c = env->GetObjectClass(out);
  env->SetLongField(out, env->GetFieldID(c, "framePosition", "J"), frames);
  env->SetLongField(out, env->GetFieldID(c, "nanoTime", "J"), ns);
  env->DeleteLocalRef(c);
  return kSuccess;
}
jint ar_minBufferSize(JNIEnv*, jclass, jint rate, jint channels, jint format) {
  int bps = BytesPerSample(format);
  if (rate < 4000 || rate > 192000 || channels < 1 || channels > 8 || bps == 0) return kBadValue;
  return std::max(rate / 25, 256) * channels * bps;  // 40 ms
}
jint ar_deviceId(JNIEnv*, jobject) { return andropkg_audio_input(); }
jboolean ar_setInputDevice(JNIEnv*, jobject, jint) { return JNI_TRUE; }
void ar_watchRoute(JNIEnv* env, jobject thiz) {
  if (Record* r = Get(env, thiz)) r->watchesRoute = true;
}
void ar_unwatchRoute(JNIEnv* env, jobject thiz) {
  if (Record* r = Get(env, thiz)) r->watchesRoute = false;
}

}  // namespace

void andropkg_register_audio_record(JNIEnv* env) {
  env->GetJavaVM(&gVm);
  jclass c = env->FindClass("android/media/AudioRecord");
  if (!c) {
    env->ExceptionClear();
    return;
  }
  gAudioRecord = static_cast<jclass>(env->NewGlobalRef(c));
  gHandle = env->GetFieldID(c, "mNativeAudioRecordHandle", "J");
  gPostEvent = env->GetStaticMethodID(c, "postEventFromNative", "(Ljava/lang/Object;IIILjava/lang/Object;)V");
  env->DeleteLocalRef(c);
#define M(name, sig, fn) {const_cast<char*>(name), const_cast<char*>(sig), reinterpret_cast<void*>(fn)}
  static const JNINativeMethod kMethods[] = {
      M("native_setup", "(Ljava/lang/Object;Ljava/lang/Object;[IIIII[ILandroid/os/Parcel;JII)I", ar_setup),
      M("native_release", "()V", ar_release),
      M("native_finalize", "()V", ar_release),
      M("native_start", "(II)I", ar_start),
      M("native_stop", "()V", ar_stop),
      M("native_read_in_byte_array", "([BIIZ)I", ar_readBytes),
      M("native_read_in_short_array", "([SIIZ)I", ar_readShorts),
      M("native_read_in_float_array", "([FIIZ)I", ar_readFloats),
      M("native_read_in_direct_buffer", "(Ljava/lang/Object;IZ)I", ar_readBuffer),
      M("native_get_buffer_size_in_frames", "()I", ar_bufferSize),
      M("native_set_marker_pos", "(I)I", ar_setMarker),
      M("native_get_marker_pos", "()I", ar_getMarker),
      M("native_set_pos_update_period", "(I)I", ar_setPeriod),
      M("native_get_pos_update_period", "()I", ar_getPeriod),
      M("native_get_timestamp", "(Landroid/media/AudioTimestamp;I)I", ar_timestamp),
      M("native_get_min_buff_size", "(III)I", ar_minBufferSize),
      M("native_getRoutedDeviceId", "()I", ar_deviceId),
      M("native_setInputDevice", "(I)Z", ar_setInputDevice),
      M("native_enableDeviceCallback", "()V", ar_watchRoute),
      M("native_disableDeviceCallback", "()V", ar_unwatchRoute),
  };
#undef M
  andropkg_media::RegisterNativeDefaults(env, "android/media/AudioRecord");
  andropkg_media::RegisterDeclared(env, "android/media/AudioRecord", kMethods, sizeof kMethods / sizeof *kMethods);
}
