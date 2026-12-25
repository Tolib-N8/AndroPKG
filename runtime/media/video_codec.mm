// andropkg: the decoder of pictures (codecs.h): VideoToolbox. And what the player and the retriever have in common.
#import <CoreMedia/CoreMedia.h>
#import <Foundation/Foundation.h>
#import <VideoToolbox/VideoToolbox.h>

#include <string.h>

#include <utility>

#include "../graphics/surface_consumer.h"
#include "codecs.h"
#include "image_core.h"

namespace andropkg_media {

Format FormatOf(const TrackFormat& t) {
  Format f;
  f.strings["mime"] = t.mime;
  f.ints = {{"width", t.width}, {"height", t.height}, {"sample-rate", t.rate}, {"channel-count", t.channels},
            {"color-standard", t.color_standard}, {"color-transfer", t.color_transfer}, {"color-range", t.color_range}};
  for (size_t i = 0; i < t.csd.size(); i++) f.buffers["csd-" + std::to_string(i)] = t.csd[i];
  return f;
}

std::pair<int, int> ShownSize(const TrackFormat& t, int w, int h) {
  if (t.sar_width > 0 && t.sar_height > 0) {
    w = int(int64_t(w) * t.sar_width / t.sar_height);
  } else if (t.display_width > 0 && t.display_height > 0 && w > 0 && h > 0) {
    if (int64_t(h) * t.display_width / t.display_height > w) h = int(int64_t(w) * t.display_height / t.display_width);
    else w = int(int64_t(h) * t.display_width / t.display_height);
  }
  if (t.rotation % 180) std::swap(w, h);
  return {w, h};
}

bool HardwareDecodes(CMVideoCodecType type) {
  if (type == kCMVideoCodecType_VP9) {  // (iOS has it for those who ask)
    if (@available(iOS 26.2, macOS 11.0, *)) VTRegisterSupplementalVideoDecoderIfAvailable(type);
  }
  return VTIsHardwareDecodeSupported(type);
}

bool VideoDecoder::Knows(const std::string& mime) {
  if (mime == "video/avc" || mime == "video/hevc") return true;
  return mime == "video/x-vnd.on2.vp9" ? HardwareDecodes(kCMVideoCodecType_VP9) : mime == "video/av01" && HardwareDecodes(kCMVideoCodecType_AV1);
}

namespace {
/// The NAL units of an access unit, whether they have start codes or their lengths before them.
std::vector<std::pair<const uint8_t*, size_t>> SplitNals(const uint8_t* d, size_t n) {
  std::vector<std::pair<const uint8_t*, size_t>> out;
  size_t i = 0, start = SIZE_MAX;
  while (i + 3 <= n) {
    if (d[i] == 0 && d[i + 1] == 0 && d[i + 2] == 1) {
      if (start != SIZE_MAX) {
        size_t end = i;
        while (end > start && d[end - 1] == 0) end--;  // trailing zeros of a 4-byte start code
        out.push_back({d + start, end - start});
      }
      i += 3;
      start = i;
    } else {
      i++;
    }
  }
  if (start != SIZE_MAX && start < n) out.push_back({d + start, n - start});
  if (out.empty() && n > 4) {  // not Annex-B: length-prefixed (AVCC/HVCC)
    size_t p = 0;
    while (p + 4 <= n) {
      size_t len = (size_t)d[p] << 24 | d[p + 1] << 16 | d[p + 2] << 8 | d[p + 3];
      if (len == 0 || p + 4 + len > n) break;
      out.push_back({d + p + 4, len});
      p += 4 + len;
    }
  }
  return out;
}
}  // namespace

VideoDecoder::~VideoDecoder() {
  Teardown();
  for (auto& f : frames_) CVPixelBufferRelease(f.second);
}

bool VideoDecoder::Init(const Format& f) {
  width = (int)f.Int("width", 0);
  height = (int)f.Int("height", 0);
  if (vp9_ || av1_) {
    const Bytes* csd = f.Buffer("csd-0");  // AV1: what is in an MP4's "av1C" box
    VideoHeader h;
    if (av1_ && csd && csd->size() > 4) ReadAv1Unit(csd->data() + 4, csd->size() - 4, &h);
    // What the file says of its colors counts more than what the stream does (android.media.MediaFormat's numbers).
    const int standard = (int)f.Int("color-standard", 0), transfer = (int)f.Int("color-transfer", 0);
    range_ = (int)f.Int("color-range", 0);
    primaries_ = standard == 1 ? 1 : standard == 2 ? 5 : standard == 4 ? 6 : standard == 6 ? 9 : 0;
    transfer_ = transfer == 1 ? 8 : transfer == 3 ? (standard == 6 ? 14 : 1) : transfer == 6 ? 16 : transfer == 7 ? 18 : 0;
    if (!h.sequence.empty()) Use(h);
    return true;
  }
  for (const char* k : {"csd-0", "csd-1", "csd-2"}) {
    if (const Bytes* b = f.Buffer(k)) ScanParameterSets(b->data(), b->size());
  }
  return true;
}

bool VideoDecoder::Decode(const uint8_t* data, size_t size, int64_t ptsUs) {
  @autoreleasepool {  // (called on app threads, which have no autorelease pool to drain)
    if (!vp9_ && !av1_) return DecodeUnit(data, size, ptsUs);
    VideoHeader h;
    Bytes unit = av1_ ? ReadAv1Unit(data, size, &h) : Bytes(data, data + size);
    if (av1_ ? !h.sequence.empty() : ReadVp9Header(data, size, &h)) Use(h);
    return unit.empty() || Send(unit, ptsUs);
  }
}

bool VideoDecoder::DecodeUnit(const uint8_t* data, size_t size, int64_t ptsUs) {
  std::vector<std::pair<const uint8_t*, size_t>> nals = SplitNals(data, size);
  Bytes avcc;
  for (auto& [p, n] : nals) {
    if (n == 0) continue;
    int type = hevc_ ? (p[0] >> 1) & 0x3f : p[0] & 0x1f;
    if (IsParameterSet(type)) {
      Remember(type, p, n);
      continue;
    }
    if (hevc_ ? type == 35 : type == 9) continue;  // access unit delimiter
    uint32_t len = CFSwapInt32HostToBig((uint32_t)n);
    avcc.insert(avcc.end(), reinterpret_cast<uint8_t*>(&len), reinterpret_cast<uint8_t*>(&len) + 4);
    avcc.insert(avcc.end(), p, p + n);
  }
  return avcc.empty() || Send(avcc, ptsUs);
}

bool VideoDecoder::Send(const Bytes& unit, int64_t ptsUs) {
  if (!session_ && !CreateSession()) return false;
  CMBlockBufferRef block = nullptr;
  void* mem = malloc(unit.size());
  memcpy(mem, unit.data(), unit.size());
  if (CMBlockBufferCreateWithMemoryBlock(nullptr, mem, unit.size(), kCFAllocatorMalloc, nullptr, 0, unit.size(), 0,
                                         &block) != noErr) {
    free(mem);
    return false;
  }
  CMSampleTimingInfo timing = {kCMTimeInvalid, CMTimeMake(ptsUs, 1000000), kCMTimeInvalid};
  size_t sampleSize = unit.size();
  CMSampleBufferRef sample = nullptr;
  OSStatus st = CMSampleBufferCreateReady(nullptr, block, format_, 1, 1, &timing, 1, &sampleSize, &sample);
  CFRelease(block);
  if (st != noErr) return false;
  VTDecodeInfoFlags info = 0;
  st = VTDecompressionSessionDecodeFrame(session_, sample, 0, nullptr, &info);  // synchronous
  CFRelease(sample);
  if (st == kVTInvalidSessionErr) {  // e.g. after the app went to the background: start over
    Teardown();
    lost_ = true;
    return true;
  }
  return st == noErr;
}

bool VideoDecoder::Take(CVPixelBufferRef* frame, int64_t* ptsUs) {
  if (frames_.empty() || (!draining_ && !vp9_ && !av1_ && frames_.size() <= kReorder)) return false;
  auto it = frames_.begin();
  *ptsUs = it->first;
  *frame = it->second;
  frames_.erase(it);
  return true;
}

void VideoDecoder::Flush() {
  if (session_) VTDecompressionSessionWaitForAsynchronousFrames(session_);
  for (auto& f : frames_) CVPixelBufferRelease(f.second);
  frames_.clear();
  draining_ = false;
}

void VideoDecoder::ScanParameterSets(const uint8_t* d, size_t n) {
  for (auto& [p, len] : SplitNals(d, n)) {
    if (len == 0) continue;
    int type = hevc_ ? (p[0] >> 1) & 0x3f : p[0] & 0x1f;
    if (IsParameterSet(type)) Remember(type, p, len);
  }
}

void VideoDecoder::Remember(int type, const uint8_t* p, size_t n) {
  Bytes& slot = hevc_ ? (type == 32 ? vps_ : type == 33 ? sps_ : pps_) : (type == 7 ? sps_ : pps_);
  if (slot.size() == n && memcmp(slot.data(), p, n) == 0) return;
  slot.assign(p, p + n);
  Teardown();  // new parameters: a new format description and session
}

/// VP9, AV1: what the stream is from here on.
void VideoDecoder::Use(VideoHeader h) {
  if (primaries_) h.primaries = primaries_, h.matrix = primaries_;
  if (transfer_) h.transfer = transfer_;
  if (range_) h.full_range = range_ == 1;
  const Bytes config = CodecConfiguration(h, av1_);
  if (config == config_ && h.width == header_.width && h.height == header_.height) return;
  config_ = config;
  header_ = h;
  Teardown();
}

bool VideoDecoder::CreateSession() {
  if (vp9_ || av1_ ? config_.empty() : sps_.empty() || pps_.empty() || (hevc_ && vps_.empty())) return false;
  OSStatus st;
  if (vp9_ || av1_) {
    st = MakeVideoFormat(header_, av1_, &format_);
  } else if (hevc_) {
    const uint8_t* sets[] = {vps_.data(), sps_.data(), pps_.data()};
    size_t sizes[] = {vps_.size(), sps_.size(), pps_.size()};
    st = CMVideoFormatDescriptionCreateFromHEVCParameterSets(nullptr, 3, sets, sizes, 4, nullptr, &format_);
  } else {
    const uint8_t* sets[] = {sps_.data(), pps_.data()};
    size_t sizes[] = {sps_.size(), pps_.size()};
    st = CMVideoFormatDescriptionCreateFromH264ParameterSets(nullptr, 2, sets, sizes, 4, &format_);
  }
  if (st != noErr) return false;
  CMVideoDimensions dim = CMVideoFormatDescriptionGetDimensions(format_);
  if (dim.width != width || dim.height != height) {
    width = dim.width;
    height = dim.height;
    sizeChanged = true;
  }
  NSDictionary* attrs = @{
    (id)kCVPixelBufferPixelFormatTypeKey :
        @(toMemory || toYuv ? kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange : kCVPixelFormatType_32BGRA),
    (id)kCVPixelBufferMetalCompatibilityKey : @YES,
    (id)kCVPixelBufferIOSurfacePropertiesKey : @{},
  };
  VTDecompressionOutputCallbackRecord cb = {&VideoDecoder::Output, this};
  st = VTDecompressionSessionCreate(nullptr, format_, nullptr, (__bridge CFDictionaryRef)attrs, &cb, &session_);
  return st == noErr;
}

void VideoDecoder::Teardown() {
  if (session_) {
    VTDecompressionSessionWaitForAsynchronousFrames(session_);
    VTDecompressionSessionInvalidate(session_);
    CFRelease(session_);
    session_ = nullptr;
  }
  if (format_) {
    CFRelease(format_);
    format_ = nullptr;
  }
}

void VideoDecoder::Output(void* self, void*, OSStatus status, VTDecodeInfoFlags, CVImageBufferRef image, CMTime pts, CMTime) {
  if (status != noErr || image == nullptr) return;
  auto* d = static_cast<VideoDecoder*>(self);
  int64_t us = CMTIME_IS_VALID(pts) ? CMTimeConvertScale(pts, 1000000, kCMTimeRoundingMethod_Default).value : 0;
  CVPixelBufferRetain(image);
  auto it = d->frames_.find(us);
  if (it != d->frames_.end()) {  // same pts twice: keep the newer
    CVPixelBufferRelease(it->second);
    it->second = image;
  } else {
    d->frames_[us] = image;
  }
}

void PostToSurface(int64_t surface, CVPixelBufferRef frame, int rotation, int64_t timestamp) {
  static auto post = ANDROPKG_HOST(andropkg_surface_post_pixel_buffer);
  static auto postTurned = ANDROPKG_HOST(andropkg_surface_post_camera_frame);
  if (rotation == 0) {
    if (post) post(surface, frame, timestamp);
  } else if (postTurned) {
    int w = (int)CVPixelBufferGetWidth(frame), h = (int)CVPixelBufferGetHeight(frame);
    postTurned(surface, frame, w, h, rotation, false, timestamp);
  }
}

}  // namespace andropkg_media
