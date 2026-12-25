// andropkg: android.media.MediaMuxer and android.media.MediaRecorder.
//
// The muxer is ContainerWriter behind Java's calls. The recorder puts a microphone
// (audio_input.mm), a surface or the old android.hardware.Camera, the encoders (encoders.h) and a
// ContainerWriter together:
//   microphone thread   PCM -> AAC / Opus -> file
//   producer's thread   frame -> VideoEncoder; VideoToolbox's thread: packets -> file
// Times are the frames' own, on System.nanoTime()'s clock as the microphone's are, less the time
// the recording was paused.
//
// There are no AMR encoders on iOS: voice recorded "as AMR" is AAC in the same kind of file.
#import <Foundation/Foundation.h>
#include <dlfcn.h>
#include <fcntl.h>
#include <jni.h>
#include <math.h>
#include <time.h>
#include <unistd.h>

#include <atomic>
#include <memory>
#include <mutex>
#include <string>
#include <vector>

#include "../graphics/surface_consumer.h"
#include "audio_input.h"
#include "container_writer.h"
#include "encoders.h"
#include "jni_defaults.h"
#include "media_util.h"

namespace {

using namespace andropkg_media;

template <typename F>
F Host(const char* name) {  // (the microphone and the surfaces live in libandroid_runtime)
  return reinterpret_cast<F>(dlsym(RTLD_DEFAULT, name));
}

int DupFd(JNIEnv* env, jobject descriptor) {
  if (!descriptor) return -1;
  jclass c = env->FindClass("java/io/FileDescriptor");
  int fd = env->GetIntField(descriptor, env->GetFieldID(c, "descriptor", "I"));
  env->DeleteLocalRef(c);
  return fd < 0 ? -1 : fcntl(fd, F_DUPFD_CLOEXEC, 0);
}

int64_t NowNs() {  // System.nanoTime()'s clock
  struct timespec ts;
  clock_gettime(CLOCK_UPTIME_RAW, &ts);
  return int64_t(ts.tv_sec) * 1000000000 + ts.tv_nsec;
}

constexpr const char* kIllegalState = "java/lang/IllegalStateException";
constexpr const char* kIllegalArgument = "java/lang/IllegalArgumentException";

// ---- MediaMuxer -----------------------------------------------------------------------------------------

struct Muxer {
  std::mutex lock;
  std::unique_ptr<ContainerWriter> writer;
};
Muxer* M_(jlong p) { return reinterpret_cast<Muxer*>(p); }

jlong mm_setup(JNIEnv* env, jclass, jobject fd, jint format) {
  ContainerWriter::Kind kind;
  switch (format) {  // MediaMuxer.OutputFormat
    case 0: kind = ContainerWriter::kMp4; break;
    case 2: kind = ContainerWriter::k3gp; break;
    case 4: kind = ContainerWriter::kOgg; break;
    default:
      Throw(env, kIllegalArgument, "MediaMuxer: output format " + std::to_string(format) + " is not supported");
      return 0;
  }
  int own = DupFd(env, fd);
  if (own < 0) {
    Throw(env, kIllegalArgument, "bad file descriptor");
    return 0;
  }
  auto* m = new Muxer;
  m->writer = ContainerWriter::Create(kind, own);
  return reinterpret_cast<jlong>(m);
}
void mm_release(JNIEnv*, jclass, jlong p) { delete M_(p); }

jint mm_addTrack(JNIEnv* env, jclass, jlong p, jobjectArray keys, jobjectArray values) {
  Format f = Format::From(env, keys, values);
  TrackInfo t;
  t.mime = f.String("mime");
  t.width = int(f.Int("width", 0));
  t.height = int(f.Int("height", 0));
  t.rate = int(f.Int("sample-rate", 0));
  t.channels = int(f.Int("channel-count", 0));
  t.delay = int(f.Int("encoder-delay", 0));
  t.bitrate = int(f.Int("bitrate", f.Int("max-bitrate", 0)));
  for (const char* k : {"csd-0", "csd-1", "csd-2"}) if (const Bytes* b = f.Buffer(k)) t.csd.push_back(*b);
  std::lock_guard<std::mutex> g(M_(p)->lock);
  int i = M_(p)->writer->AddTrack(t);
  if (i < 0) Throw(env, kIllegalState, "Failed to add the track to the muxer (" + t.mime + ")");
  return i;
}
void mm_start(JNIEnv* env, jclass, jlong p) {
  std::lock_guard<std::mutex> g(M_(p)->lock);
  if (!M_(p)->writer->Start()) Throw(env, kIllegalState, "Failed to start the muxer");
}
void mm_stop(JNIEnv* env, jclass, jlong p) {
  std::lock_guard<std::mutex> g(M_(p)->lock);
  if (!M_(p)->writer->Finish()) Throw(env, kIllegalState, "Failed to stop the muxer");
}
void mm_setOrientation(JNIEnv*, jclass, jlong p, jint degrees) { M_(p)->writer->SetOrientation(degrees); }
void mm_setLocation(JNIEnv*, jclass, jlong p, jint lat, jint lon) { M_(p)->writer->SetLocation(lat / 10000., lon / 10000.); }

void mm_write(JNIEnv* env, jclass, jlong p, jint track, jobject buffer, jint offset, jint size, jlong pts, jint flags) {
  constexpr int kKey = 1, kConfig = 2, kEnd = 4;
  std::lock_guard<std::mutex> g(M_(p)->lock);
  if (flags & kConfig) return;  // (the format has it)
  if (size == 0) {
    if (flags & kEnd) M_(p)->writer->EndTrack(track, pts);
    return;
  }
  bool ok;
  if (auto* data = static_cast<uint8_t*>(env->GetDirectBufferAddress(buffer))) {
    ok = M_(p)->writer->Write(track, data + offset, size_t(size), pts, flags & kKey);
  } else {
    jclass c = env->FindClass("java/nio/ByteBuffer");
    auto array = static_cast<jbyteArray>(env->CallObjectMethod(buffer, env->GetMethodID(c, "array", "()[B")));
    if (env->ExceptionCheck()) return;
    int base = env->CallIntMethod(buffer, env->GetMethodID(c, "arrayOffset", "()I"));
    Bytes copy(static_cast<size_t>(size));
    env->GetByteArrayRegion(array, base + offset, size, reinterpret_cast<jbyte*>(copy.data()));
    if (env->ExceptionCheck()) return;
    ok = M_(p)->writer->Write(track, copy.data(), copy.size(), pts, flags & kKey);
  }
  if (!ok) Throw(env, kIllegalState, "writeSampleData returned an error");
}

// ---- MediaRecorder ----------------------------------------------------------------------------------------

JavaVM* gVm;
struct {
  jclass recorder;    // android.media.MediaRecorder
  jfieldID context;   // .mNativeContext
  jfieldID surface;   // .mSurface: the preview (setPreviewDisplay)
  jmethodID post;     // static void postEventFromNative(Object ref, int what, int arg1, int arg2, Object obj)
} gIds;

class ScopedEnv {
 public:
  ScopedEnv() {
    if (gVm->GetEnv(reinterpret_cast<void**>(&env_), JNI_VERSION_1_6) == JNI_OK) return;
    attached_ = gVm->AttachCurrentThread(&env_, nullptr) == JNI_OK;
  }
  ~ScopedEnv() {
    if (attached_) gVm->DetachCurrentThread();
  }
  JNIEnv* get() const { return env_; }

 private:
  JNIEnv* env_ = nullptr;
  bool attached_ = false;
};

constexpr int kEventInfo = 2;  // MediaRecorder.EventHandler.MEDIA_RECORDER_EVENT_INFO
constexpr int kInfoMaxDuration = 800, kInfoMaxFileSize = 801, kInfoFileSizeNear = 802, kInfoNextFile = 803;
constexpr int kSourceCamera = 1, kSourceSurface = 2;  // MediaRecorder.VideoSource

class Recorder {
 public:
  // What the app sets. `audio*` and `video*`: MediaRecorder's constants.
  struct {
    int audioSource = -1, videoSource = 0, format = 0, audioEncoder = 0, videoEncoder = 0;
    int width = 0, height = 0, fps = 0, videoBitrate = 0;
    int rate = 0, channels = 0, audioBitrate = 0;
    float keyFrameSeconds = 1;
    int profile = 0, level = 0;
    int rotation = 0;
    bool located = false;
    double latitude = 0, longitude = 0;
    int64_t maxDurationMs = 0, maxBytes = 0;
    float captureFps = 0;  // (time lapse) frames are played at `fps`
  } config;
  bool audio() const { return config.audioSource >= 0; }
  bool video() const { return config.videoSource != 0; }

  jobject weak = nullptr;       // (global) WeakReference<MediaRecorder>
  jobject camera = nullptr;     // (global) android.hardware.Camera of setCamera
  jobject jsurface = nullptr;   // (global) getSurface()'s
  int fd = -1, nextFd = -1;

  ~Recorder() { Close(); }

  bool prepared() const { return prepared_; }
  bool recording() const { return recording_; }

  // The app's persistent surface instead of one of its own.
  void UseSurface(int64_t s) { surface_ = s; }
  int64_t surface() const { return surface_; }

  bool Prepare(std::string* why) {
    if (fd < 0) return Fail(why, "no output file");
    if (!audio() && !video()) return Fail(why, "no source");
    switch (config.format) {  // MediaRecorder.OutputFormat
      case 6: kind_ = ContainerWriter::kAdts; break;
      case 11: kind_ = ContainerWriter::kOgg; break;
      case 1: case 3: case 4: kind_ = ContainerWriter::k3gp; break;  // THREE_GPP, AMR_NB, AMR_WB
      case 0: case 2: kind_ = ContainerWriter::kMp4; break;
      default: return Fail(why, "output format " + std::to_string(config.format));
    }
    if (audio()) {
      const bool opus = config.audioEncoder == 7 || kind_ == ContainerWriter::kOgg;  // AudioEncoder.OPUS
      int rate = config.rate, bitrate = config.audioBitrate, channels = std::clamp(config.channels, 1, 2);
      if (rate <= 0) rate = config.audioEncoder == 1 ? 8000 : config.audioEncoder == 2 ? 16000 : opus ? 48000 : 44100;
      rate = Nearest(rate, opus);
      if (bitrate <= 0) bitrate = 64000 * channels;
      if (config.audioEncoder == 1 || config.audioEncoder == 2) bitrate = std::max(bitrate, 24000);  // (AMR's are lower)
      audioEncoder_ = AudioEncoder::Create(opus ? "audio/opus" : "audio/mp4a-latm", rate, channels, bitrate);
      if (!audioEncoder_) return Fail(why, "no audio encoder for " + std::to_string(rate) + " Hz");
      audioTrack_.mime = opus ? "audio/opus" : "audio/mp4a-latm";
      audioTrack_.rate = rate;
      audioTrack_.channels = channels;
      audioTrack_.packetFrames = audioEncoder_->packetFrames;
      audioTrack_.delay = audioEncoder_->delay;
      audioTrack_.bitrate = bitrate;
      audioTrack_.csd = audioEncoder_->csd;
    }
    if (video()) {
      if (kind_ != ContainerWriter::kMp4 && kind_ != ContainerWriter::k3gp) return Fail(why, "no video in this output format");
      VideoEncoderConfig v;
      v.hevc = config.videoEncoder == 5;
      v.width = config.width > 0 ? config.width : 640;
      v.height = config.height > 0 ? config.height : 480;
      v.fps = float(config.fps > 0 ? config.fps : 30);
      v.bitrate = config.videoBitrate > 0 ? config.videoBitrate : std::max(192000, v.width * v.height * 4);
      v.keyFrameSeconds = config.keyFrameSeconds;
      v.profile = config.profile;
      v.realtime = true;
      videoEncoder_ = VideoEncoder::Create(v, [this](const std::vector<Bytes>& csd) { videoTrack_.csd = csd; },
                                           [this](Packet&& p) { OnVideo(std::move(p)); });
      if (!videoEncoder_) return Fail(why, "no video encoder for " + std::to_string(v.width) + "x" + std::to_string(v.height));
      videoTrack_.mime = v.hevc ? "video/hevc" : "video/avc";
      videoTrack_.width = v.width;
      videoTrack_.height = v.height;
      sink_ = std::make_shared<Sink>();
      sink_->recorder = this;
      auto* ctx = new std::shared_ptr<Sink>(sink_);  // (the surface's forever)
      constexpr uint64_t kVideoEncoder = 1 << 16;     // HardwareBuffer.USAGE_VIDEO_ENCODE
      if (!surface_) {
        surface_ = Host<decltype(&andropkg_surface_create_consumer)>("andropkg_surface_create_consumer")(
            v.width, v.height, 0x22 /* PRIVATE */, 0, kVideoEncoder, OnFrame, ctx);
      } else {
        Host<decltype(&andropkg_surface_attach_consumer)>("andropkg_surface_attach_consumer")(surface_, v.width, v.height,
                                                                                           OnFrame, ctx);
      }
    }
    prepared_ = true;
    return true;
  }

  bool Start(std::string* why) {
    {
      std::lock_guard<std::mutex> g(lock_);
      if (!OpenFile(std::exchange(fd, -1))) return Fail(why, "the output file");
      startedNs_ = NowNs();
      recording_ = true;
    }
    if (audio()) {
      auto open = Host<decltype(&andropkg_mic_open)>("andropkg_mic_open");
      mic_ = open ? open(audioTrack_.rate, audioTrack_.channels, 0, config.audioSource, 0, OnSound, this) : nullptr;
      if (!mic_) {
        Stop();
        return Fail(why, "the microphone does not start (is RECORD_AUDIO granted?)");
      }
    }
    return true;
  }

  // Ends the file. False if nothing was recorded.
  bool Stop() {
    if (mic_) Host<decltype(&andropkg_mic_close)>("andropkg_mic_close")(std::exchange(mic_, nullptr));
    if (sink_) {
      std::lock_guard<std::mutex> g(sink_->lock);
      sink_->recorder = nullptr;
    }
    if (audioEncoder_ && recording_) audioEncoder_->Finish([this](Packet&& p) { OnAudio(std::move(p)); });
    if (videoEncoder_) videoEncoder_->Finish();
    std::lock_guard<std::mutex> g(lock_);
    recording_ = prepared_ = false;
    return CloseFile();
  }

  void Close() {
    Stop();
    videoEncoder_.reset();
    audioEncoder_.reset();
    for (int* f : {&fd, &nextFd}) {
      if (*f >= 0) close(*f);
      *f = -1;
    }
  }

  void Pause(bool on) {
    std::lock_guard<std::mutex> g(lock_);
    if (on == paused_) return;
    paused_ = on;
    if (on) {
      pausedSince_ = NowNs();
    } else {
      pausedNs_ += NowNs() - pausedSince_;
      if (videoEncoder_) videoEncoder_->RequestKeyFrame();
    }
  }

  int TakeMaxAmplitude() { return amplitude_.exchange(0); }

 private:
  // Outlives the recorder: a producer may be about to post a frame.
  struct Sink {
    std::mutex lock;
    Recorder* recorder = nullptr;
  };

  static bool Fail(std::string* why, const std::string& what) {
    *why = what;
    return false;
  }
  static int Nearest(int rate, bool opus) {
    static const int kAac[] = {8000, 11025, 12000, 16000, 22050, 24000, 32000, 44100, 48000}, kOpus[] = {8000, 12000, 16000, 24000, 48000};
    int best = 48000;
    for (int r : opus ? std::vector<int>(std::begin(kOpus), std::end(kOpus)) : std::vector<int>(std::begin(kAac), std::end(kAac))) {
      if (std::abs(r - rate) < std::abs(best - rate)) best = r;
    }
    return best;
  }

  static void OnFrame(void* ctx, const andropkg_surface_frame* f) {
    auto sink = *static_cast<std::shared_ptr<Sink>*>(ctx);
    std::lock_guard<std::mutex> g(sink->lock);
    if (sink->recorder) sink->recorder->Frame(*f);
  }
  void Frame(const andropkg_surface_frame& f) {
    int64_t now = NowNs(), t = f.timestamp_ns;
    if (std::llabs(t - now) > 10000000000) t = now;  // (a producer with a clock of its own)
    {
      std::lock_guard<std::mutex> g(lock_);
      if (!recording_ || paused_ || t < startedNs_) return;
      t -= pausedNs_;
      if (config.captureFps > 0 && config.fps > 0) {  // time lapse, slow motion
        if (firstFrame_ < 0) firstFrame_ = t;
        t = firstFrame_ + int64_t(double(t - firstFrame_) * config.captureFps / config.fps);
      }
    }
    if (videoEncoder_->inFlight() >= 8) return;  // the encoder is behind: the frame is lost
    if (f.pixel_buffer) videoEncoder_->Encode(static_cast<CVPixelBufferRef>(f.pixel_buffer), t / 1000);
    else if (f.rgba) videoEncoder_->EncodeRgba(f.rgba, f.width, f.height, t / 1000);
  }

  static void OnSound(void* ctx, const float* pcm, int frames, int64_t t) { static_cast<Recorder*>(ctx)->Sound(pcm, frames, t); }
  void Sound(const float* pcm, int frames, int64_t t) {
    {
      std::lock_guard<std::mutex> g(lock_);
      if (!recording_ || paused_) return;
      t -= pausedNs_;
    }
    float top = 0;
    for (int i = 0; i < frames * audioTrack_.channels; i++) top = std::max(top, fabsf(pcm[i]));
    int peak = int(std::min(top, 1.f) * 32767.f);
    if (peak > amplitude_) amplitude_ = peak;
    audioEncoder_->Encode(pcm, size_t(frames), t / 1000, [this](Packet&& p) { OnAudio(std::move(p)); });
  }

  // ---- packets -> the file, under lock_

  void OnAudio(Packet&& p) {
    std::vector<int> events;
    {
      std::lock_guard<std::mutex> g(lock_);
      if (!writer_) return;
      if (!started_) {
        // With video, the file starts when the video's format is known, at most a moment later.
        early_.push_back(std::move(p));
        if (!video() || early_.size() > 200) StartWriter(false);
      } else if (audioIndex_ >= 0) {
        writer_->Write(audioIndex_, p.data.data(), p.data.size(), p.ptsUs, true);
        Written(p.ptsUs, &events);
      }
    }
    PostInfo(events);
  }
  void OnVideo(Packet&& p) {
    std::vector<int> events;
    {
      std::lock_guard<std::mutex> g(lock_);
      if (!writer_) return;
      if (p.key && nextNow_) NextFile(&events);
      if (!started_) {
        if (!p.key) return;
        StartWriter(true);
      }
      if (videoIndex_ >= 0) writer_->Write(videoIndex_, p.data.data(), p.data.size(), p.ptsUs, p.key);
      Written(p.ptsUs, &events);
    }
    PostInfo(events);
  }

  bool OpenFile(int f) {
    if (f < 0) return false;
    writer_ = ContainerWriter::Create(kind_, f);
    started_ = false;
    audioIndex_ = videoIndex_ = -1;
    near_ = false;
    fileStartUs_ = -1;
    return true;
  }
  void StartWriter(bool withVideo) {
    if (withVideo) {
      writer_->SetOrientation(config.rotation);
      videoIndex_ = writer_->AddTrack(videoTrack_);
    }
    if (audio()) audioIndex_ = writer_->AddTrack(audioTrack_);
    if (config.located) writer_->SetLocation(config.latitude, config.longitude);
    writer_->Start();
    started_ = true;
    for (Packet& p : early_) writer_->Write(audioIndex_, p.data.data(), p.data.size(), p.ptsUs, true);
    if (!early_.empty()) fileStartUs_ = early_[0].ptsUs;
    early_.clear();
  }
  bool CloseFile() {
    if (!writer_) return false;
    if (!started_ && !early_.empty()) StartWriter(false);
    bool ok = started_ && writer_->Finish();
    writer_.reset();
    started_ = false;
    return ok;
  }

  // Limits: Android ends the recording there; the app gets the event and calls stop().
  void Written(int64_t ptsUs, std::vector<int>* events) {
    if (fileStartUs_ < 0) fileStartUs_ = ptsUs;
    if (firstUs_ < 0) firstUs_ = ptsUs;
    if (config.maxBytes > 0) {
      int64_t n = writer_->written() + 64 * 1024;  // (and the index)
      if (!near_ && n > config.maxBytes * 9 / 10) {
        near_ = true;
        events->push_back(kInfoFileSizeNear);
      }
      if (n > config.maxBytes * 98 / 100 && near_) {
        if (nextFd >= 0) {
          if (video()) {
            if (!nextNow_) videoEncoder_->RequestKeyFrame();
            nextNow_ = true;
          } else {
            NextFile(events);
          }
        } else {
          events->push_back(kInfoMaxFileSize);
          recording_ = false;
          CloseFile();
          finished_ = true;
          return;
        }
      }
    }
    if (config.maxDurationMs > 0 && ptsUs - firstUs_ >= config.maxDurationMs * 1000) {
      events->push_back(kInfoMaxDuration);
      recording_ = false;
      CloseFile();
      finished_ = true;
    }
  }
  void NextFile(std::vector<int>* events) {
    nextNow_ = false;
    CloseFile();
    if (OpenFile(std::exchange(nextFd, -1))) events->push_back(kInfoNextFile);
  }

  void PostInfo(const std::vector<int>& events) {
    if (events.empty() || !weak) return;
    ScopedEnv env;
    if (!env.get()) return;
    for (int what : events) env.get()->CallStaticVoidMethod(gIds.recorder, gIds.post, weak, kEventInfo, what, 0, nullptr);
    if (env.get()->ExceptionCheck()) env.get()->ExceptionClear();
  }

 public:
  bool finished() const { return finished_; }  // by a limit: the file is complete

 private:
  std::unique_ptr<AudioEncoder> audioEncoder_;
  std::unique_ptr<VideoEncoder> videoEncoder_;
  TrackInfo audioTrack_, videoTrack_;
  ContainerWriter::Kind kind_ = ContainerWriter::kMp4;
  void* mic_ = nullptr;
  int64_t surface_ = 0;
  std::shared_ptr<Sink> sink_;
  std::atomic<int> amplitude_{0};
  bool prepared_ = false;

  std::mutex lock_;  // all below; after a Sink's and the encoders' own
  std::atomic<bool> recording_{false};
  bool paused_ = false, started_ = false, near_ = false, nextNow_ = false;
  std::atomic<bool> finished_{false};
  int64_t startedNs_ = 0, pausedSince_ = 0, pausedNs_ = 0, firstUs_ = -1, fileStartUs_ = -1, firstFrame_ = -1;
  std::unique_ptr<ContainerWriter> writer_;
  std::vector<Packet> early_;  // sound before the first frame
  int audioIndex_ = -1, videoIndex_ = -1;
};

// ---- its natives --------------------------------------------------------------------------------------------

Recorder* R(JNIEnv* env, jobject thiz) {
  auto* r = reinterpret_cast<Recorder*>(env->GetLongField(thiz, gIds.context));
  if (!r) Throw(env, kIllegalState, "MediaRecorder was released");
  return r;
}

// dev.andropkg.system.LegacyCamera.record: the frames of a Camera (null: one of its own) go to a
// surface, too; a null surface: no more.
void RecordCamera(JNIEnv* env, jobject camera, jobject preview, jobject surface, int w, int h) {
  jclass loaderClass = env->FindClass("java/lang/ClassLoader");
  jobject loader = env->CallStaticObjectMethod(
      loaderClass, env->GetStaticMethodID(loaderClass, "getSystemClassLoader", "()Ljava/lang/ClassLoader;"));
  auto c = static_cast<jclass>(env->CallObjectMethod(
      loader, env->GetMethodID(loaderClass, "loadClass", "(Ljava/lang/String;)Ljava/lang/Class;"),
      env->NewStringUTF("dev.andropkg.system.LegacyCamera")));
  if (env->ExceptionCheck()) return;
  jmethodID m = env->GetStaticMethodID(c, "record", "(Landroid/hardware/Camera;Landroid/view/Surface;Landroid/view/Surface;II)V");
  if (m) env->CallStaticVoidMethod(c, m, camera, preview, surface, w, h);
}

// Ends a recording and forgets the settings, as after `new MediaRecorder()`.
void Clear(JNIEnv* env, Recorder* r) {
  if (r->config.videoSource == kSourceCamera && r->jsurface) {
    jthrowable pending = env->ExceptionOccurred();
    env->ExceptionClear();
    RecordCamera(env, r->camera, nullptr, nullptr, 0, 0);
    env->ExceptionClear();
    if (pending) env->Throw(pending);
  }
  r->Close();
  for (jobject* o : {&r->camera, &r->jsurface}) {
    if (*o) env->DeleteGlobalRef(*o);
    *o = nullptr;
  }
}
void Renew(JNIEnv* env, jobject thiz) {
  Recorder* old = R(env, thiz);
  if (!old) return;
  Clear(env, old);
  auto* r = new Recorder;
  r->weak = std::exchange(old->weak, nullptr);
  delete old;
  env->SetLongField(thiz, gIds.context, reinterpret_cast<jlong>(r));
}

void mr_init(JNIEnv* env, jclass c) {
  gIds.recorder = static_cast<jclass>(env->NewGlobalRef(c));
  gIds.context = env->GetFieldID(c, "mNativeContext", "J");
  gIds.surface = env->GetFieldID(c, "mSurface", "Landroid/view/Surface;");
  gIds.post = env->GetStaticMethodID(c, "postEventFromNative", "(Ljava/lang/Object;IIILjava/lang/Object;)V");
}
void mr_setup(JNIEnv* env, jobject thiz, jobject weak, jstring, jobject) {
  auto* r = new Recorder;
  r->weak = env->NewGlobalRef(weak);
  env->SetLongField(thiz, gIds.context, reinterpret_cast<jlong>(r));
}
void mr_release(JNIEnv* env, jobject thiz) {
  auto* r = reinterpret_cast<Recorder*>(env->GetLongField(thiz, gIds.context));
  if (!r) return;
  env->SetLongField(thiz, gIds.context, 0);
  Clear(env, r);
  if (r->weak) env->DeleteGlobalRef(r->weak);
  delete r;
}
void mr_reset(JNIEnv* env, jobject thiz) { Renew(env, thiz); }

// Settings, before prepare().
Recorder* Setting(JNIEnv* env, jobject thiz, bool allowed(const Recorder&), const char* what) {
  Recorder* r = R(env, thiz);
  if (!r) return nullptr;
  if (!r->prepared() && !r->recording() && allowed(*r)) return r;
  Throw(env, kIllegalState, std::string(what) + " in this state");
  return nullptr;
}
bool Any(const Recorder&) { return true; }
bool NoFormat(const Recorder& r) { return r.config.format == 0; }
bool HasSource(const Recorder& r) { return r.audio() || r.video(); }
bool HasAudio(const Recorder& r) { return r.audio() && r.config.format != 0; }
bool HasVideo(const Recorder& r) { return r.video() && r.config.format != 0; }

void mr_setAudioSource(JNIEnv* env, jobject thiz, jint v) {
  if (Recorder* r = Setting(env, thiz, NoFormat, "setAudioSource")) {
    auto allowed = Host<decltype(&andropkg_mic_allowed)>("andropkg_mic_allowed");
    if (allowed && !allowed()) Throw(env, "java/lang/RuntimeException", "setAudioSource failed.");  // (no RECORD_AUDIO)
    else r->config.audioSource = v;
  }
}
void mr_setVideoSource(JNIEnv* env, jobject thiz, jint v) {
  if (Recorder* r = Setting(env, thiz, NoFormat, "setVideoSource")) r->config.videoSource = v == kSourceSurface ? v : kSourceCamera;
}
void mr_setOutputFormat(JNIEnv* env, jobject thiz, jint v) {
  if (Recorder* r = Setting(env, thiz, HasSource, "setOutputFormat")) r->config.format = v == 0 ? 2 : v;
}
void mr_setAudioEncoder(JNIEnv* env, jobject thiz, jint v) {
  if (Recorder* r = Setting(env, thiz, HasAudio, "setAudioEncoder")) r->config.audioEncoder = v;
}
void mr_setVideoEncoder(JNIEnv* env, jobject thiz, jint v) {
  if (Recorder* r = Setting(env, thiz, HasVideo, "setVideoEncoder")) r->config.videoEncoder = v;
}
void mr_setVideoSize(JNIEnv* env, jobject thiz, jint w, jint h) {
  Recorder* r = Setting(env, thiz, HasVideo, "setVideoSize");
  if (!r) return;
  if (w <= 0 || h <= 0) {
    Throw(env, kIllegalArgument, "invalid video size");
    return;
  }
  r->config.width = w;
  r->config.height = h;
}
void mr_setVideoFrameRate(JNIEnv* env, jobject thiz, jint v) {
  Recorder* r = Setting(env, thiz, HasVideo, "setVideoFrameRate");
  if (!r) return;
  if (v <= 0) Throw(env, kIllegalArgument, "invalid frame rate");
  else r->config.fps = v;
}
void mr_setMaxDuration(JNIEnv* env, jobject thiz, jint ms) {
  if (Recorder* r = Setting(env, thiz, Any, "setMaxDuration")) r->config.maxDurationMs = ms;
}
void mr_setMaxFileSize(JNIEnv* env, jobject thiz, jlong bytes) {
  if (Recorder* r = Setting(env, thiz, Any, "setMaxFileSize")) r->config.maxBytes = bytes;
}
void mr_setCamera(JNIEnv* env, jobject thiz, jobject camera) {
  Recorder* r = R(env, thiz);
  if (!r) return;
  if (r->camera) env->DeleteGlobalRef(r->camera);
  r->camera = camera ? env->NewGlobalRef(camera) : nullptr;
}
void mr_setOutputFile(JNIEnv* env, jobject thiz, jobject fd) {
  Recorder* r = R(env, thiz);
  if (!r) return;
  if (r->fd >= 0) close(r->fd);
  if ((r->fd = DupFd(env, fd)) < 0) Throw(env, kIllegalArgument, "bad file descriptor");
}
void mr_setNextOutputFile(JNIEnv* env, jobject thiz, jobject fd) {
  Recorder* r = R(env, thiz);
  if (!r) return;
  if (r->nextFd >= 0) close(r->nextFd);
  r->nextFd = DupFd(env, fd);
}
void mr_setInputSurface(JNIEnv* env, jobject thiz, jobject surface) {
  auto of = Host<decltype(&andropkg_surface_of)>("andropkg_surface_of");
  if (Recorder* r = R(env, thiz)) r->UseSurface(of ? of(env, surface) : 0);
}

// "name=value": what Java's other setters, and apps by reflection, come here with.
void mr_setParameter(JNIEnv* env, jobject thiz, jstring jp) {
  Recorder* r = R(env, thiz);
  if (!r) return;
  std::string p = Str(env, jp);
  size_t eq = p.find('=');
  if (eq == std::string::npos) return;
  std::string name = p.substr(0, eq);
  double v = strtod(p.c_str() + eq + 1, nullptr);
  auto& c = r->config;
  if (name == "video-param-rotation-angle-degrees") c.rotation = int(v);
  else if (name == "video-param-encoding-bitrate") c.videoBitrate = int(v);
  else if (name == "video-param-i-frames-interval") c.keyFrameSeconds = float(v);
  else if (name == "video-param-encoder-profile") c.profile = int(v);
  else if (name == "video-param-encoder-level") c.level = int(v);
  else if (name == "audio-param-sampling-rate") c.rate = int(v);
  else if (name == "audio-param-encoding-bitrate") c.audioBitrate = int(v);
  else if (name == "audio-param-number-of-channels") c.channels = int(v);
  else if (name == "param-geotag-latitude") c.latitude = v / 10000, c.located = true;
  else if (name == "param-geotag-longitude") c.longitude = v / 10000, c.located = true;
  else if (name == "max-duration") c.maxDurationMs = int64_t(v);
  else if (name == "max-filesize") c.maxBytes = int64_t(v);
  else if (name == "time-lapse-enable" && v == 0) c.captureFps = 0;
  else if (name == "time-lapse-fps" || name == "capture-fps") c.captureFps = float(v);
  else MLOG("MediaRecorder parameter %s", p.c_str());
}

void mr_prepare(JNIEnv* env, jobject thiz) {
  Recorder* r = R(env, thiz);
  if (!r) return;
  if (r->prepared() || r->recording() || r->config.format == 0) {
    Throw(env, kIllegalState, "prepare in this state");
    return;
  }
  std::string why;
  if (!r->Prepare(&why)) {
    fprintf(stderr, "andropkg-media W MediaRecorder: prepare failed: %s\n", why.c_str());
    Throw(env, "java/io/IOException", "prepare failed: " + why);
    return;
  }
  if (r->video()) {
    auto toJava = Host<decltype(&andropkg_surface_to_java)>("andropkg_surface_to_java");
    r->jsurface = env->NewGlobalRef(toJava(env, r->surface()));
    if (r->config.videoSource == kSourceCamera) {
      RecordCamera(env, r->camera, env->GetObjectField(thiz, gIds.surface), r->jsurface, r->config.width, r->config.height);
    }
  }
}
jobject mr_getSurface(JNIEnv* env, jobject thiz) {
  Recorder* r = R(env, thiz);
  if (!r) return nullptr;
  if (!r->prepared() || r->config.videoSource != kSourceSurface) {
    Throw(env, kIllegalState, "failed to get surface");
    return nullptr;
  }
  return env->NewLocalRef(r->jsurface);
}
void mr_start(JNIEnv* env, jobject thiz) {
  Recorder* r = R(env, thiz);
  if (!r) return;
  if (!r->prepared() || r->recording()) {
    Throw(env, kIllegalState, "start in this state");
    return;
  }
  std::string why;
  if (!r->Start(&why)) Throw(env, "java/lang/RuntimeException", "start failed: " + why);
}
void mr_stop(JNIEnv* env, jobject thiz) {
  Recorder* r = R(env, thiz);
  if (!r) return;
  if (!r->recording() && !r->finished()) {
    Throw(env, kIllegalState, "stop in this state");
    return;
  }
  bool ok = r->Stop() || r->finished();
  if (!ok) Throw(env, "java/lang/RuntimeException", "stop failed: -1007");  // (nothing was recorded)
  Renew(env, thiz);
}
void mr_pause(JNIEnv* env, jobject thiz) {
  Recorder* r = R(env, thiz);
  if (r && r->recording()) r->Pause(true);
  else if (r) Throw(env, kIllegalState, "pause in this state");
}
void mr_resume(JNIEnv* env, jobject thiz) {
  Recorder* r = R(env, thiz);
  if (r && r->recording()) r->Pause(false);
  else if (r) Throw(env, kIllegalState, "resume in this state");
}
jint mr_maxAmplitude(JNIEnv* env, jobject thiz) {
  Recorder* r = R(env, thiz);
  if (!r) return 0;
  if (!r->audio()) {
    Throw(env, kIllegalState, "getMaxAmplitude without an audio source");
    return 0;
  }
  return r->TakeMaxAmplitude();
}
jint mr_deviceId(JNIEnv*, jobject) { return 2; }
jboolean mr_setInputDevice(JNIEnv*, jobject, jint) { return JNI_TRUE; }

#define M(name, sig, fn) \
  { const_cast<char*>(name), const_cast<char*>(sig), reinterpret_cast<void*>(fn) }
const JNINativeMethod kMuxer[] = {
    M("nativeSetup", "(Ljava/io/FileDescriptor;I)J", mm_setup),
    M("nativeRelease", "(J)V", mm_release),
    M("nativeStart", "(J)V", mm_start),
    M("nativeStop", "(J)V", mm_stop),
    M("nativeAddTrack", "(J[Ljava/lang/String;[Ljava/lang/Object;)I", mm_addTrack),
    M("nativeSetOrientationHint", "(JI)V", mm_setOrientation),
    M("nativeSetLocation", "(JII)V", mm_setLocation),
    M("nativeWriteSampleData", "(JILjava/nio/ByteBuffer;IIJI)V", mm_write),
};
const JNINativeMethod kRecorder[] = {
    M("native_init", "()V", mr_init),
    M("native_setup", "(Ljava/lang/Object;Ljava/lang/String;Landroid/os/Parcel;)V", mr_setup),
    M("native_finalize", "()V", mr_release),
    M("native_reset", "()V", mr_reset),
    M("release", "()V", mr_release),
    M("setAudioSource", "(I)V", mr_setAudioSource),
    M("setVideoSource", "(I)V", mr_setVideoSource),
    M("setOutputFormat", "(I)V", mr_setOutputFormat),
    M("setAudioEncoder", "(I)V", mr_setAudioEncoder),
    M("setVideoEncoder", "(I)V", mr_setVideoEncoder),
    M("setVideoSize", "(II)V", mr_setVideoSize),
    M("setVideoFrameRate", "(I)V", mr_setVideoFrameRate),
    M("setMaxDuration", "(I)V", mr_setMaxDuration),
    M("setMaxFileSize", "(J)V", mr_setMaxFileSize),
    M("setCamera", "(Landroid/hardware/Camera;)V", mr_setCamera),
    M("_setOutputFile", "(Ljava/io/FileDescriptor;)V", mr_setOutputFile),
    M("_setNextOutputFile", "(Ljava/io/FileDescriptor;)V", mr_setNextOutputFile),
    M("native_setInputSurface", "(Landroid/view/Surface;)V", mr_setInputSurface),
    M("setParameter", "(Ljava/lang/String;)V", mr_setParameter),
    M("_prepare", "()V", mr_prepare),
    M("getSurface", "()Landroid/view/Surface;", mr_getSurface),
    M("start", "()V", mr_start),
    M("stop", "()V", mr_stop),
    M("pause", "()V", mr_pause),
    M("resume", "()V", mr_resume),
    M("getMaxAmplitude", "()I", mr_maxAmplitude),
    M("native_getRoutedDeviceId", "()I", mr_deviceId),
    M("native_setInputDevice", "(I)Z", mr_setInputDevice),
};
#undef M

}  // namespace

namespace andropkg_media {

void RegisterRecorder(JNIEnv* env) {
  env->GetJavaVM(&gVm);
  RegisterDeclared(env, "android/media/MediaMuxer", kMuxer, sizeof kMuxer / sizeof *kMuxer);
  RegisterDeclared(env, "android/media/MediaRecorder", kRecorder, sizeof kRecorder / sizeof *kRecorder);
}

}  // namespace andropkg_media
