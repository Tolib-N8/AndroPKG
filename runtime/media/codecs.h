// andropkg: the decoders behind MediaCodec, MediaPlayer and MediaMetadataRetriever.
//   sound     sound_codecs.mm   an access unit in, PCM out
//   pictures  video_codec.mm    VideoToolbox
#pragma once
#include <CoreMedia/CoreMedia.h>
#include <CoreVideo/CoreVideo.h>
#include <VideoToolbox/VideoToolbox.h>
#include <stdint.h>

#include <map>
#include <memory>
#include <string>
#include <utility>
#include <vector>

#include "demuxer.h"
#include "media_util.h"
#include "video_headers.h"

namespace andropkg_media {

/// What a decoder takes of a track's format.
Format FormatOf(const TrackFormat& t);
/// How large a frame of w x h is to be shown.
std::pair<int, int> ShownSize(const TrackFormat& t, int w, int h);

/// One codec instance's decoding: an access unit in, interleaved float PCM out, its channels in Android's order.
class Decoder {
 public:
  virtual ~Decoder() = default;
  virtual bool Init(const Format& f) = 0;
  /// Appends the PCM of one input access unit (may be empty, e.g. headers).
  virtual bool Decode(const uint8_t* data, size_t size, std::vector<float>* out) = 0;
  virtual void Flush() {}
  /// It keeps input to itself, until it knows more of the stream; Finish() decodes that at the end of it.
  virtual bool Holds() const { return false; }
  virtual void Finish(std::vector<float>*) {}
  int rate = 0, channels = 0;
};

/// Null: none for that MIME type on this device (audio/raw needs none).
std::unique_ptr<Decoder> MakeDecoder(const std::string& mime);

/// H.264 and HEVC: Annex B access units in (start codes 00 00 01 / 00 00 00 01), CVPixelBuffers out in presentation
/// order. VideoToolbox gives frames in the order they are decoded: up to kReorder are held back, and the earliest goes
/// out first (all of them at the end of the stream).
/// VP9: frames or superframes; AV1: temporal units. Both are shown in the order they come.
class VideoDecoder {
 public:
  /// Whether there is one for that MIME type on this device.
  static bool Knows(const std::string& mime);

  explicit VideoDecoder(const std::string& mime)
      : hevc_(mime == "video/hevc"), vp9_(mime == "video/x-vnd.on2.vp9"), av1_(mime == "video/av01") {}
  ~VideoDecoder();

  bool Init(const Format& f);
  /// One access unit. Parameter sets in it (or config-only buffers) update the session.
  bool Decode(const uint8_t* data, size_t size, int64_t ptsUs);
  /// The next frame in presentation order (retained), if one may go out.
  bool Take(CVPixelBufferRef* frame, int64_t* ptsUs);
  void Drain() { draining_ = true; }
  bool Drained() const { return draining_ && frames_.empty(); }
  size_t Pending() const { return frames_.size(); }  // decoded, not yet taken
  void Flush();
  /// iOS has taken the decoder away (in the background) since this was asked last: it needs a key frame.
  bool Lost() { return std::exchange(lost_, false); }

  int width = 0, height = 0;
  bool sizeChanged = false;
  bool toMemory = false;  // the app reads the frames: 4:2:0, not BGRA
  bool toYuv = false;     // ... from an ImageReader

 private:
  static constexpr size_t kReorder = 4;

  bool DecodeUnit(const uint8_t* data, size_t size, int64_t ptsUs);
  bool Send(const Bytes& unit, int64_t ptsUs);
  bool IsParameterSet(int type) const { return hevc_ ? (type >= 32 && type <= 34) : (type == 7 || type == 8); }
  void ScanParameterSets(const uint8_t* d, size_t n);
  void Remember(int type, const uint8_t* p, size_t n);
  void Use(VideoHeader h);
  bool CreateSession();
  void Teardown();
  static void Output(void* self, void*, OSStatus status, VTDecodeInfoFlags, CVImageBufferRef image, CMTime pts, CMTime);

  const bool hevc_, vp9_, av1_;
  Bytes vps_, sps_, pps_;
  VideoHeader header_;  // (VP9, AV1)
  Bytes config_;
  int primaries_ = 0, transfer_ = 0, range_ = 0;  // what the app says of the colors (0: nothing)
  CMVideoFormatDescriptionRef format_ = nullptr;
  VTDecompressionSessionRef session_ = nullptr;
  std::map<int64_t, CVPixelBufferRef> frames_;  // decoded, by pts
  bool draining_ = false, lost_ = false;
};

/// Whether the chip decodes it.
bool HardwareDecodes(CMVideoCodecType type);

/// Shows a decoded frame on a Surface (its mNativeObject), turned clockwise as its file says (an ImageReader gets it
/// as it is coded). `timestamp`: System.nanoTime()'s; -1: now.
void PostToSurface(int64_t surface, CVPixelBufferRef frame, int rotation, int64_t timestamp);

}  // namespace andropkg_media
