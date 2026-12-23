// andropkg: video and audio encoding, for MediaCodec's encoders (codec_encoder.mm) and
// MediaRecorder (media_recorder.mm).
#pragma once

#import <CoreMedia/CoreMedia.h>
#import <CoreVideo/CoreVideo.h>
#import <VideoToolbox/VideoToolbox.h>
#include <stdint.h>

#include <atomic>
#include <deque>
#include <functional>
#include <memory>
#include <mutex>
#include <string>
#include <vector>

#include "media_util.h"

namespace andropkg_media {

struct Packet {
  Bytes data;  // video: an Annex B access unit
  int64_t ptsUs = 0;
  bool key = true;
};
using PacketFn = std::function<void(Packet&&)>;

struct VideoEncoderConfig {
  bool hevc = false;
  int width = 0, height = 0, bitrate = 0;
  float fps = 30;
  float keyFrameSeconds = 1;  // 0: only key frames; < 0: only the first is one
  int bitrateMode = 1;        // MediaFormat.KEY_BITRATE_MODE: 0 CQ, 1 VBR, 2 CBR
  int quality = 80;           // (CQ) 0..100
  int profile = 0, level = 0; // MediaCodecInfo.CodecProfileLevel; 0: the encoder's choice
  bool realtime = false;
  bool headersInKeyFrames = false;  // KEY_PREPEND_HEADER_TO_SYNC_FRAMES
};

// H.264 / H.265 by VideoToolbox, without frame reordering: packets come in the frames' order, on
// a thread of VideoToolbox's.
class VideoEncoder {
 public:
  // `onHeaders`: once, before the first packet: csd-0, csd-1 (SPS, PPS), or HEVC's one csd-0.
  static std::unique_ptr<VideoEncoder> Create(const VideoEncoderConfig& config,
                                              std::function<void(const std::vector<Bytes>&)> onHeaders, PacketFn onPacket);
  ~VideoEncoder();

  // A frame of any size and format (scaled to the video's size: its centre, if the aspect ratio
  // differs). One thread at a time.
  bool Encode(CVPixelBufferRef frame, int64_t ptsUs);
  // Frames of width x height 4:2:0 bytes: `chroma` 1: U and V planes, 2: interleaved UV.
  bool EncodeYuv(const uint8_t* y, int yStride, const uint8_t* u, const uint8_t* v, int uvStride, int chroma, int64_t ptsUs);
  bool EncodeRgba(const uint32_t* pixels, int width, int height, int64_t ptsUs);
  void RequestKeyFrame() { keyWanted_ = true; }
  void SetBitrate(int bitsPerSecond);
  void Finish();  // waits for the packets of all frames
  int inFlight() const { return inFlight_; }

 private:
  VideoEncoder() = default;
  static void Output(void* self, void*, OSStatus status, VTEncodeInfoFlags, CMSampleBufferRef sample);
  void Emit(CMSampleBufferRef sample);
  CVPixelBufferRef NewFrame(OSType type, int width, int height);
  bool Submit(CVPixelBufferRef frame, int64_t ptsUs);

  VideoEncoderConfig config_;
  std::function<void(const std::vector<Bytes>&)> onHeaders_;
  PacketFn onPacket_;
  VTCompressionSessionRef session_ = nullptr;
  VTPixelTransferSessionRef transfer_ = nullptr;
  CVPixelBufferPoolRef pool_ = nullptr;
  OSType poolType_ = 0;
  int poolWidth_ = 0, poolHeight_ = 0;
  int64_t lastPts_ = INT64_MIN;
  std::atomic<bool> keyWanted_{false};
  std::atomic<int> inFlight_{0};
  Bytes headers_;  // Annex B; Output's
};

// PCM in, packets of a fixed number of frames out, on the caller's thread.
class AudioEncoder {
 public:
  virtual ~AudioEncoder() = default;
  // AAC-LC ("audio/mp4a-latm") by Core Audio or Opus ("audio/opus") by libopus. Null: unsupported.
  static std::unique_ptr<AudioEncoder> Create(const std::string& mime, int rate, int channels, int bitrate);

  // Interleaved PCM whose first frame is at ptsUs.
  void Encode(const float* pcm, size_t frames, int64_t ptsUs, const PacketFn& out);
  void Finish(const PacketFn& out);  // the rest, padded
  void Reset();

  int rate = 0, channels = 0;
  int packetFrames = 0;       // PCM frames in a packet
  int delay = 0;              // PCM frames of silence a decoder gives out before the sound
  std::vector<Bytes> csd;

 protected:
  // One packet out of what is in pcm_. False: it needs more (never with `last`, until all is out).
  virtual bool Next(bool last, Bytes* packet) = 0;
  virtual void ResetCodec() = 0;
  size_t Buffered() const { return pcm_.size() / size_t(channels); }
  std::deque<float> pcm_;  // not yet taken by the codec

 private:
  void Drain(bool last, const PacketFn& out);
  int64_t fed_ = 0, made_ = 0;  // frames in; frames that the packets so far stand for
  std::deque<std::pair<int64_t, int64_t>> anchors_;  // frame position -> its pts
};

}  // namespace andropkg_media
