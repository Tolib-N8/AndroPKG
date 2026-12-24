// andropkg: MediaCodec's encoders (codec_encoder.h):
//   c2.android.avc.encoder, c2.android.hevc.encoder   VideoToolbox; input: 4:2:0 buffers
//                                                     (getInputImage, NV12 or I420) or a Surface
//   c2.android.aac.encoder, c2.android.opus.encoder   PCM buffers, 16-bit or float
//
// Output is what Android's give: the format with csd-0/1, a buffer with the codec's configuration
// (BUFFER_FLAG_CODEC_CONFIG), then the packets, key frames marked.
//
// As on Android, input is held back while the app does not take the output: input buffers do not
// come back, and whoever draws on the input surface waits.
#include "codec_encoder.h"

#include <dlfcn.h>
#include <time.h>

#include <chrono>

namespace andropkg_media {

namespace {

constexpr int kFlagKey = 1, kFlagConfig = 2, kFlagEnd = 4;  // MediaCodec.BUFFER_FLAG_*
constexpr int kColorPlanar = 19, kColorSemiPlanar = 21, kColorSurface = 0x7F000789, kColorFlexible = 0x7F420888;

template <typename F>
F Host(const char* name) {  // (the surface functions live in libandroid_runtime)
  return reinterpret_cast<F>(dlsym(RTLD_DEFAULT, name));
}

std::chrono::steady_clock::time_point Deadline(int64_t timeoutUs) {
  return std::chrono::steady_clock::now() + std::chrono::microseconds(std::min<int64_t>(timeoutUs, 3600LL * 1000000));
}

}  // namespace

// Outlives the codec: a producer may be about to post a frame.
struct EncoderCodec::Sink {
  std::mutex lock;
  EncoderCodec* codec = nullptr;
};

void EncoderCodec::OnSurfaceFrame(void* ctx, const andropkg_surface_frame* frame) {
  auto sink = *static_cast<std::shared_ptr<Sink>*>(ctx);
  std::lock_guard<std::mutex> g(sink->lock);
  if (sink->codec) sink->codec->OnFrame(*frame);
}

void EncoderCodec::Allocate(Buffer* b, size_t capacity) {
  if (b->data) retired_.push_back(b->data);
  b->data = static_cast<uint8_t*>(calloc(1, capacity));
  b->capacity = capacity;
}

std::unique_ptr<EncoderCodec> EncoderCodec::Create(const std::string& mime, const Format& f, std::string* error) {
  std::unique_ptr<EncoderCodec> c(new EncoderCodec);
  EncoderCodec* self = c.get();
  c->mime_ = mime;
  c->format_ = f;
  size_t inSize = size_t(std::max<int64_t>(0, f.Int("max-input-size", 0))), outSize;
  if (mime.compare(0, 6, "video/") == 0) {
    VideoEncoderConfig& v = c->config_;
    v.hevc = mime == "video/hevc";
    v.width = int(f.Int("width", 0));
    v.height = int(f.Int("height", 0));
    v.bitrate = int(f.Int("bitrate", 0));
    v.bitrateMode = int(f.Int("bitrate-mode", 1));
    v.quality = int(f.Int("quality", 80));
    v.fps = f.Float("frame-rate", 30);
    v.keyFrameSeconds = f.Float("i-frame-interval", 1);
    v.profile = int(f.Int("profile", 0));
    v.level = int(f.Int("level", 0));
    v.realtime = f.Int("priority", 1) == 0;
    v.headersInKeyFrames = f.Int("prepend-sps-pps-to-idr-frames", 0) != 0;
    int color = int(f.Int("color-format", 0));
    if (color != 0 && color != kColorPlanar && color != kColorSemiPlanar && color != kColorSurface && color != kColorFlexible) {
      *error = "color format " + std::to_string(color);
      return nullptr;
    }
    if (v.bitrate <= 0 && v.bitrateMode != 0) {
      *error = "no bitrate";
      return nullptr;
    }
    c->planar_ = color == kColorPlanar;
    c->video_ = VideoEncoder::Create(v, [self](const std::vector<Bytes>& csd) { self->OnHeaders(csd); },
                                     [self](Packet&& p) { self->OnPacket(std::move(p)); });
    if (!c->video_) {
      *error = "size " + std::to_string(v.width) + "x" + std::to_string(v.height);
      return nullptr;
    }
    size_t frame = size_t(v.width) * size_t(v.height) + size_t((v.width + 1) / 2) * size_t((v.height + 1) / 2) * 2;
    inSize = std::max(inSize, frame);
    outSize = std::max<size_t>(frame / 2, 256 * 1024);
  } else {
    int rate = int(f.Int("sample-rate", 44100)), channels = int(f.Int("channel-count", 1));
    c->audio_ = AudioEncoder::Create(mime, rate, channels, int(f.Int("bitrate", 0)));
    if (!c->audio_) {
      *error = std::to_string(rate) + " Hz, " + std::to_string(channels) + " channels";
      return nullptr;
    }
    inSize = std::max<size_t>(inSize, 16 * 1024);
    outSize = 8 * 1024;
  }
  for (auto& b : c->in_) c->Allocate(&b, inSize);
  for (auto& b : c->out_) c->Allocate(&b, outSize);
  return c;
}

EncoderCodec::~EncoderCodec() {
  Stop();
  if (sink_) {
    std::lock_guard<std::mutex> g(sink_->lock);
    sink_->codec = nullptr;
  }
  video_.reset();  // (its last callbacks come here)
  for (auto& b : in_) free(b.data);
  for (auto& b : out_) free(b.data);
  for (uint8_t* p : retired_) free(p);
}

// ---- the input surface --------------------------------------------------------------------------------

int64_t EncoderCodec::CreateInputSurface() {
  auto create = Host<decltype(&andropkg_surface_create_consumer)>("andropkg_surface_create_consumer");
  if (!create || !video_ || sink_) return 0;
  constexpr uint64_t kVideoEncoder = 1 << 16;  // HardwareBuffer.USAGE_VIDEO_ENCODE
  int64_t s = create(config_.width, config_.height, 0x22 /* PRIVATE */, 0, kVideoEncoder, nullptr, nullptr);
  return SetInputSurface(s) ? s : 0;
}

bool EncoderCodec::SetInputSurface(int64_t surface) {
  auto attach = Host<decltype(&andropkg_surface_attach_consumer)>("andropkg_surface_attach_consumer");
  if (!attach || !video_ || !surface || sink_) return false;
  sink_ = std::make_shared<Sink>();
  sink_->codec = this;
  surface_ = surface;
  // (The surface's reference to the sink is never given back: surfaces live forever.)
  attach(surface, config_.width, config_.height, OnSurfaceFrame, new std::shared_ptr<Sink>(sink_));
  return true;
}

// The producer's back-pressure: an app that takes the packets slowly slows its drawing down, but
// one that does not take them at all must not hang here: the frame is dropped.
bool EncoderCodec::WaitForRoom() {
  std::unique_lock<std::mutex> g(lock_);
  auto room = [this] { return !started_ || inputEnded_ || LoadLocked() < LoadLimit() * 2; };
  // (Packets that finish in the encoder are announced by OnPacket.)
  changed_.wait_for(g, std::chrono::milliseconds(kMaxWaitMs), room);
  return started_ && !inputEnded_ && LoadLocked() < LoadLimit() * 2;
}

void EncoderCodec::OnFrame(const andropkg_surface_frame& f) {
  if (dropping_ || !WaitForRoom()) return;
  std::lock_guard<std::mutex> e(encoding_);
  int64_t pts = f.timestamp_ns / 1000 + timeOffsetUs_;
  if (f.pixel_buffer) video_->Encode(static_cast<CVPixelBufferRef>(f.pixel_buffer), pts);
  else if (f.rgba) video_->EncodeRgba(f.rgba, f.width, f.height, pts);
}

bool EncoderCodec::SignalEndOfInput() {
  if (!sink_ || !started_) return false;
  EndOfInput(0);
  return true;
}

// ---- state ------------------------------------------------------------------------------------------------

void EncoderCodec::Start(EventFn async) {
  {
    std::lock_guard<std::mutex> g(lock_);
    async_ = std::move(async);
    started_ = true;
    if (audio_ && csd_.empty()) {
      csd_ = audio_->csd;
      formatPending_ = true;
      PushConfigLocked();
      FillLocked();
    }
    OfferInputsLocked();
  }
  Pump();
}

void EncoderCodec::Stop() {
  {
    std::lock_guard<std::mutex> g(lock_);
    if (!started_) return;
    started_ = false;
    changed_.notify_all();
  }
  std::lock_guard<std::mutex> e(encoding_);
  if (video_) video_->Finish();
  std::scoped_lock g(pumping_, lock_);
  events_.clear();
  packets_.clear();
  ready_.clear();
  async_ = nullptr;
}

void EncoderCodec::Flush() {
  std::lock_guard<std::mutex> e(encoding_);
  if (video_) {
    video_->Finish();
    video_->RequestKeyFrame();
  }
  if (audio_) audio_->Reset();
  std::scoped_lock g(pumping_, lock_);
  events_.clear();
  packets_.clear();
  ready_.clear();
  inputEnded_ = false;
  for (auto& b : in_) b.free = true;
  for (auto& b : out_) b.free = true;
  if (async_) started_ = false;  // (the app calls start() to go on)
}

void EncoderCodec::SetParameters(const Format& p) {
  if (!video_) return;
  if (p.Has("request-sync")) video_->RequestKeyFrame();
  if (int64_t b = p.Int("video-bitrate", 0)) video_->SetBitrate(int(b));
  if (p.Has("drop-input-frames")) dropping_ = p.Int("drop-input-frames", 0) != 0;
  if (p.Has("time-offset-us")) timeOffsetUs_ = p.Int("time-offset-us", 0);
}

// ---- input buffers -------------------------------------------------------------------------------------------

int EncoderCodec::DequeueInput(int64_t timeoutUs) {
  std::unique_lock<std::mutex> g(lock_);
  int found = kTryAgain;
  auto look = [&] {
    if (!started_ || inputEnded_ || sink_) return true;
    if (LoadLocked() >= LoadLimit()) return false;
    for (int i = 0; i < kInputs && found < 0; i++) if (in_[i].free) found = i;
    return found >= 0;
  };
  if (timeoutUs < 0) changed_.wait(g, look);
  else changed_.wait_until(g, Deadline(timeoutUs), look);
  if (found >= 0) in_[found].free = false;
  return found;
}

bool EncoderCodec::QueueInput(int index, size_t offset, size_t size, int64_t ptsUs, int flags) {
  if (index < 0 || index >= kInputs || sink_ || offset + size > in_[index].capacity) return false;
  Buffer& b = in_[index];
  {
    std::lock_guard<std::mutex> e(encoding_);
    const uint8_t* data = b.data + offset;
    if (video_ && size > 0) {
      const int w = config_.width, h = config_.height, cw = (w + 1) / 2, ch = (h + 1) / 2;
      const size_t luma = size_t(w) * size_t(h), chroma = size_t(cw) * size_t(ch);
      if (size >= luma + chroma * 2) {
        const uint8_t* u = data + luma;
        if (planar_) video_->EncodeYuv(data, w, u, u + chroma, cw, 1, ptsUs + timeOffsetUs_);
        else video_->EncodeYuv(data, w, u, u + 1, cw * 2, 2, ptsUs + timeOffsetUs_);
      } else {
        fprintf(stderr, "andropkg-media W a video frame of %zu bytes instead of %zu: not encoded\n", size, luma + chroma * 2);
      }
    } else if (audio_ && size > 0) {
      const bool isFloat = format_.Int("pcm-encoding", 2) == 4;
      std::vector<float> pcm(size / (isFloat ? 4 : 2));
      if (isFloat) {
        memcpy(pcm.data(), data, pcm.size() * 4);
      } else {
        for (size_t i = 0; i < pcm.size(); i++) {
          int16_t s;
          memcpy(&s, data + i * 2, 2);
          pcm[i] = float(s) / 32768.f;
        }
      }
      audio_->Encode(pcm.data(), pcm.size() / size_t(audio_->channels), ptsUs, [this](Packet&& p) { OnPacket(std::move(p)); });
    }
  }
  if (flags & kFlagEnd) EndOfInput(ptsUs);
  {
    std::lock_guard<std::mutex> g(lock_);
    b.free = true;
    OfferInputsLocked();
    changed_.notify_all();
  }
  Pump();
  return true;
}

void EncoderCodec::EndOfInput(int64_t ptsUs) {
  {
    std::lock_guard<std::mutex> g(lock_);
    if (inputEnded_) return;
    inputEnded_ = true;
    changed_.notify_all();
  }
  {
    std::lock_guard<std::mutex> e(encoding_);
    if (video_) video_->Finish();
    if (audio_) audio_->Finish([this](Packet&& p) { OnPacket(std::move(p)); });
  }
  {
    std::lock_guard<std::mutex> g(lock_);
    packets_.push_back({{}, std::max(ptsUs, lastPts_), kFlagEnd});
    FillLocked();
    changed_.notify_all();
  }
  Pump();
}

void EncoderCodec::OfferInputsLocked() {
  if (!async_ || !started_ || inputEnded_ || sink_) return;
  for (int i = 0; i < kInputs && LoadLocked() < LoadLimit(); i++) {
    if (!in_[i].free) continue;
    in_[i].free = false;
    events_.push_back({kInputAvailable, i, 0, 0, 0});
  }
}

// ---- output buffers ------------------------------------------------------------------------------------------

void EncoderCodec::OnHeaders(const std::vector<Bytes>& csd) {
  std::lock_guard<std::mutex> g(lock_);
  csd_ = csd;
  formatPending_ = true;
  PushConfigLocked();
}

void EncoderCodec::PushConfigLocked() {
  Bytes all;
  if (video_) for (const Bytes& b : csd_) all.insert(all.end(), b.begin(), b.end());
  else if (!csd_.empty()) all = csd_[0];
  if (!all.empty()) packets_.push_back({std::move(all), 0, kFlagConfig});
}

void EncoderCodec::OnPacket(Packet&& p) {
  {
    std::lock_guard<std::mutex> g(lock_);
    if (!started_) return;
    lastPts_ = p.ptsUs;
    packets_.push_back({std::move(p.data), p.ptsUs, video_ && p.key ? kFlagKey : 0});
    FillLocked();
    OfferInputsLocked();
    changed_.notify_all();
  }
  Pump();
}

void EncoderCodec::FillLocked() {
  if (async_ && formatPending_ && !packets_.empty()) {  // the format goes before the first packet
    formatPending_ = false;
    events_.push_back({kFormat, 0, 0, 0, 0});
  }
  while (!packets_.empty()) {
    int i = 0;
    while (i < kOutputs && !out_[i].free) i++;
    if (i == kOutputs) return;
    Pending& p = packets_.front();
    Buffer& b = out_[i];
    if (p.data.size() > b.capacity) {
      Allocate(&b, p.data.size() * 3 / 2);
      buffersChanged_ = true;  // (for apps that keep getOutputBuffers()'s array)
    }
    if (!p.data.empty()) memcpy(b.data, p.data.data(), p.data.size());
    b.size = p.data.size();
    b.free = false;
    Event e{kOutputAvailable, i, b.size, p.pts, p.flags};
    packets_.pop_front();
    if (async_) events_.push_back(e);
    else ready_.push_back(e);
  }
}

int EncoderCodec::DequeueOutput(int64_t timeoutUs, Event* out) {
  std::unique_lock<std::mutex> g(lock_);
  auto look = [&] { return !started_ || formatPending_ || !ready_.empty(); };
  if (timeoutUs < 0) changed_.wait(g, look);
  else changed_.wait_until(g, Deadline(timeoutUs), look);
  if (formatPending_ && started_) {
    formatPending_ = false;
    return kFormatChanged;
  }
  if (buffersChanged_ && !ready_.empty()) {
    buffersChanged_ = false;
    return kBuffersChanged;
  }
  if (ready_.empty()) return kTryAgain;
  *out = ready_.front();
  ready_.pop_front();
  return out->index;
}

void EncoderCodec::ReleaseOutput(int index) {
  if (index < 0 || index >= kOutputs) return;
  {
    std::lock_guard<std::mutex> g(lock_);
    out_[index].free = true;
    FillLocked();
    OfferInputsLocked();
    changed_.notify_all();
  }
  Pump();
}

void EncoderCodec::Pump() {
  for (;;) {
    std::unique_lock<std::mutex> p(pumping_, std::try_to_lock);
    if (!p.owns_lock()) return;  // whoever holds it looks again below
    for (;;) {
      Event e;
      EventFn fn;
      {
        std::lock_guard<std::mutex> g(lock_);
        if (events_.empty() || !async_) break;
        e = events_.front();
        events_.pop_front();
        fn = async_;
      }
      fn(e);
    }
    p.unlock();
    std::lock_guard<std::mutex> g(lock_);
    if (events_.empty() || !async_) return;
  }
}

// ---- formats ------------------------------------------------------------------------------------------------------

jobject EncoderCodec::OutputFormat(JNIEnv* env) {
  std::lock_guard<std::mutex> g(lock_);
  JMap m(env);
  m.PutString("mime", mime_);
  if (video_) {
    m.PutInt("width", config_.width);
    m.PutInt("height", config_.height);
    m.PutInt("bitrate", config_.bitrate);
    m.PutInt("bitrate-mode", config_.bitrateMode);
    m.PutInt("frame-rate", int(config_.fps + 0.5f));
    m.PutFloat("i-frame-interval", config_.keyFrameSeconds);
    m.PutInt("max-bitrate", config_.bitrate);
    m.PutInt("profile", config_.profile ? config_.profile : config_.hevc ? 1 : 8);
    if (config_.level) m.PutInt("level", config_.level);
    m.PutInt("color-standard", config_.height >= 720 || config_.width >= 1280 ? 1 : 4);  // BT709, BT601_NTSC
    m.PutInt("color-range", 2);     // limited
    m.PutInt("color-transfer", 3);  // SDR video
  } else {
    m.PutInt("sample-rate", audio_->rate);
    m.PutInt("channel-count", audio_->channels);
    m.PutInt("bitrate", int(format_.Int("bitrate", 0)));
    m.PutInt("max-bitrate", int(format_.Int("bitrate", 0)));
    m.PutInt("encoder-delay", audio_->delay);
    if (mime_ == "audio/mp4a-latm") m.PutInt("aac-profile", 2);
  }
  for (size_t i = 0; i < csd_.size(); i++) m.PutBuffer(("csd-" + std::to_string(i)).c_str(), csd_[i]);
  return m.get();
}

jobject EncoderCodec::InputFormat(JNIEnv* env) {
  JMap m(env);
  if (video_) {
    m.PutString("mime", "video/raw");
    m.PutInt("width", config_.width);
    m.PutInt("height", config_.height);
    m.PutInt("stride", config_.width);
    m.PutInt("slice-height", config_.height);
    m.PutInt("color-format", sink_ ? kColorSurface : planar_ ? kColorPlanar : kColorSemiPlanar);
  } else {
    m.PutString("mime", "audio/raw");
    m.PutInt("sample-rate", audio_->rate);
    m.PutInt("channel-count", audio_->channels);
    m.PutInt("pcm-encoding", int(format_.Int("pcm-encoding", 2)));
  }
  m.PutInt("max-input-size", int(in_[0].capacity));
  return m.get();
}

}  // namespace andropkg_media
