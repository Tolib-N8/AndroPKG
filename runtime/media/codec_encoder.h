// andropkg: an android.media.MediaCodec that encodes: MediaCodec's buffers, queues and events
// around the encoders of encoders.h. media_codec.mm holds one behind an encoder's MediaCodec.
#pragma once

#include <jni.h>

#include <condition_variable>
#include <deque>
#include <functional>
#include <memory>
#include <mutex>
#include <string>

#include "../graphics/surface_consumer.h"
#include "encoders.h"
#include "media_util.h"

namespace andropkg_media {

class EncoderCodec {
 public:
  static constexpr int kInputs = 4, kOutputs = 8;
  // Codec.dequeueOutputBuffer's answers, and MediaCodec.Callback's events.
  enum { kTryAgain = -1, kFormatChanged = -2, kBuffersChanged = -3 };
  enum { kInputAvailable = 1, kOutputAvailable = 2, kError = 3, kFormat = 4 };
  struct Event {
    int what, index;
    size_t size;
    int64_t pts;
    int flags;
  };
  using EventFn = std::function<void(const Event&)>;  // on any thread, one after the other, no lock held

  // Null (and why) if there is no such encoder.
  static std::unique_ptr<EncoderCodec> Create(const std::string& mime, const Format& format, std::string* error);
  ~EncoderCodec();

  // A surface (surface_consumer.h) whose frames are encoded, instead of input buffers.
  int64_t CreateInputSurface();
  bool SetInputSurface(int64_t surface);  // a persistent one
  bool hasSurface() const { return sink_ != nullptr; }

  void Start(EventFn async);  // `async` null: the app dequeues
  void Stop();
  void Flush();
  bool started() const { return started_; }

  int DequeueInput(int64_t timeoutUs);
  bool QueueInput(int index, size_t offset, size_t size, int64_t ptsUs, int flags);
  int DequeueOutput(int64_t timeoutUs, Event* out);
  void ReleaseOutput(int index);
  bool SignalEndOfInput();
  void SetParameters(const Format& p);

  struct Buffer {  // (calloc: a large one costs memory only where it is used)
    uint8_t* data = nullptr;
    size_t capacity = 0, size = 0;
    bool free = true;  // with the codec, not with the app
  };
  Buffer* input(int i) { return i >= 0 && i < kInputs && !sink_ ? &in_[i] : nullptr; }
  Buffer* output(int i) { return i >= 0 && i < kOutputs ? &out_[i] : nullptr; }
  bool video() const { return video_ != nullptr; }
  int width() const { return config_.width; }
  int height() const { return config_.height; }
  bool planar() const { return planar_; }  // input buffers: I420, else NV12

  jobject OutputFormat(JNIEnv* env);  // a java.util.Map
  jobject InputFormat(JNIEnv* env);

  // The lock's holder may be waiting for the app to take packets: at most this long.
  static constexpr int kMaxWaitMs = 1000;

 private:
  EncoderCodec() = default;
  struct Sink;  // what the surface's frames go through
  static void OnSurfaceFrame(void* sink, const andropkg_surface_frame* frame);
  void OnFrame(const andropkg_surface_frame& frame);
  bool WaitForRoom();           // true: a frame can be encoded
  void OnPacket(Packet&& p);
  void OnHeaders(const std::vector<Bytes>& csd);
  void PushConfigLocked();
  void EndOfInput(int64_t ptsUs);
  void FillLocked();            // packets -> free output buffers
  void OfferInputsLocked();     // (async) input buffers -> the app
  void Pump();                  // delivers events_
  int LoadLocked() const { return int(packets_.size()) + (video_ ? video_->inFlight() : 0); }
  int LoadLimit() const { return video_ ? 8 : 64; }
  void Allocate(Buffer* b, size_t capacity);

  std::string mime_;
  Format format_;
  VideoEncoderConfig config_;
  bool planar_ = false;
  std::unique_ptr<VideoEncoder> video_;
  std::unique_ptr<AudioEncoder> audio_;
  std::mutex encoding_;          // one frame or block at a time goes into the encoder; before lock_
  std::shared_ptr<Sink> sink_;
  int64_t surface_ = 0;
  int64_t timeOffsetUs_ = 0;
  bool dropping_ = false;        // PARAMETER_KEY_SUSPEND

  std::mutex lock_;              // all below
  std::condition_variable changed_;
  bool started_ = false, inputEnded_ = false, formatPending_ = false, buffersChanged_ = false;
  std::vector<Bytes> csd_;
  Buffer in_[kInputs], out_[kOutputs];
  std::vector<uint8_t*> retired_;  // replaced buffers: the app may still hold views of them
  struct Pending {
    Bytes data;
    int64_t pts;
    int flags;
  };
  std::deque<Pending> packets_;  // waiting for an output buffer
  std::deque<Event> ready_;      // filled, not dequeued
  int64_t lastPts_ = 0;

  EventFn async_;
  std::mutex pumping_;           // before lock_
  std::deque<Event> events_;
};

}  // namespace andropkg_media
