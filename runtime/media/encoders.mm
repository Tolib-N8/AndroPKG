// andropkg: video encoding on VideoToolbox, AAC on Core Audio, Opus on libopus (encoders.h).
#include "encoders.h"

#import <Accelerate/Accelerate.h>
#import <AudioToolbox/AudioToolbox.h>
#import <Foundation/Foundation.h>

#include <algorithm>
#include <cmath>

#include "opus.h"

namespace andropkg_media {

// ---- video ----------------------------------------------------------------------------------------

namespace {

const uint8_t kStartCode[] = {0, 0, 0, 1};
void AppendNal(Bytes* to, const uint8_t* nal, size_t size) {
  to->insert(to->end(), kStartCode, kStartCode + 4);
  to->insert(to->end(), nal, nal + size);
}

CFStringRef ProfileLevel(const VideoEncoderConfig& c) {
  if (c.hevc) return kVTProfileLevel_HEVC_Main_AutoLevel;
  switch (c.profile) {
    case 1:        // AVCProfileBaseline
      return kVTProfileLevel_H264_Baseline_AutoLevel;
    case 0x10000:  // AVCProfileConstrainedBaseline
      return kVTProfileLevel_H264_ConstrainedBaseline_AutoLevel;
    case 2:        // AVCProfileMain
    case 4:        // AVCProfileExtended
      return kVTProfileLevel_H264_Main_AutoLevel;
    default:
      return kVTProfileLevel_H264_High_AutoLevel;
  }
}

void Set(VTCompressionSessionRef s, CFStringRef key, id value) {
  VTSessionSetProperty(s, key, (__bridge CFTypeRef)value);  // (one it does not know has no effect)
}

}  // namespace

std::unique_ptr<VideoEncoder> VideoEncoder::Create(const VideoEncoderConfig& config,
                                                   std::function<void(const std::vector<Bytes>&)> onHeaders, PacketFn onPacket) {
  if (config.width < 16 || config.height < 16 || config.width > 8192 || config.height > 8192) return nullptr;
  std::unique_ptr<VideoEncoder> e(new VideoEncoder);
  e->config_ = config;
  e->onHeaders_ = std::move(onHeaders);
  e->onPacket_ = std::move(onPacket);
  OSStatus st = VTCompressionSessionCreate(nullptr, config.width, config.height,
                                           config.hevc ? kCMVideoCodecType_HEVC : kCMVideoCodecType_H264, nullptr, nullptr,
                                           nullptr, Output, e.get(), &e->session_);
  if (st != noErr) {
    fprintf(stderr, "andropkg-media W no %s encoder for %dx%d: %d\n", config.hevc ? "HEVC" : "H.264", config.width,
            config.height, int(st));
    e->session_ = nullptr;
    return nullptr;
  }
  VTCompressionSessionRef s = e->session_;
  Set(s, kVTCompressionPropertyKey_ProfileLevel, (__bridge id)ProfileLevel(config));
  Set(s, kVTCompressionPropertyKey_AllowFrameReordering, @NO);
  Set(s, kVTCompressionPropertyKey_RealTime, config.realtime ? @YES : @NO);
  // (A frame's packet is not kept back for the frames after it: apps wait for it.)
  Set(s, kVTCompressionPropertyKey_MaxFrameDelayCount, @0);
  float fps = config.fps > 0 ? config.fps : 30;
  Set(s, kVTCompressionPropertyKey_ExpectedFrameRate, @(fps));
  if (config.keyFrameSeconds > 0) {
    Set(s, kVTCompressionPropertyKey_MaxKeyFrameInterval, @(std::max(1, int(lroundf(config.keyFrameSeconds * fps)))));
    Set(s, kVTCompressionPropertyKey_MaxKeyFrameIntervalDuration, @(config.keyFrameSeconds));
  } else {
    Set(s, kVTCompressionPropertyKey_MaxKeyFrameInterval, config.keyFrameSeconds == 0 ? @1 : @(INT32_MAX));
  }
  if (config.bitrateMode == 0) {
    Set(s, kVTCompressionPropertyKey_Quality, @(std::clamp(config.quality, 1, 100) / 100.f));
  } else {
    e->SetBitrate(config.bitrate);
  }
  NSString* matrix = (__bridge NSString*)(config.height >= 720 || config.width >= 1280 ? kCVImageBufferYCbCrMatrix_ITU_R_709_2
                                                                                       : kCVImageBufferYCbCrMatrix_ITU_R_601_4);
  Set(s, kVTCompressionPropertyKey_YCbCrMatrix, matrix);
  // Apps draw in sRGB. Without a word about the primaries, players take SMPTE C for a small video.
  Set(s, kVTCompressionPropertyKey_ColorPrimaries, (__bridge NSString*)kCVImageBufferColorPrimaries_ITU_R_709_2);
  Set(s, kVTCompressionPropertyKey_TransferFunction, (__bridge NSString*)kCVImageBufferTransferFunction_ITU_R_709_2);
  VTCompressionSessionPrepareToEncodeFrames(s);
  return e;
}

VideoEncoder::~VideoEncoder() {
  if (session_) {
    VTCompressionSessionCompleteFrames(session_, kCMTimeInvalid);
    VTCompressionSessionInvalidate(session_);
    CFRelease(session_);
  }
  if (transfer_) {
    VTPixelTransferSessionInvalidate(transfer_);
    CFRelease(transfer_);
  }
  if (pool_) CVPixelBufferPoolRelease(pool_);
}

void VideoEncoder::SetBitrate(int bps) {
  bps = std::max(bps, 1000);
  Set(session_, kVTCompressionPropertyKey_AverageBitRate, @(bps));
  // Constant: what a second may take beyond the average.
  if (config_.bitrateMode == 2) Set(session_, kVTCompressionPropertyKey_DataRateLimits, @[ @(bps * 1.25 / 8), @1 ]);
}

CVPixelBufferRef VideoEncoder::NewFrame(OSType type, int width, int height) {
  if (!pool_ || poolType_ != type || poolWidth_ != width || poolHeight_ != height) {
    if (pool_) CVPixelBufferPoolRelease(pool_);
    pool_ = nullptr;
    NSDictionary* attrs = @{
      (id)kCVPixelBufferPixelFormatTypeKey : @(type),
      (id)kCVPixelBufferWidthKey : @(width),
      (id)kCVPixelBufferHeightKey : @(height),
      (id)kCVPixelBufferIOSurfacePropertiesKey : @{},
    };
    if (CVPixelBufferPoolCreate(nullptr, nullptr, (__bridge CFDictionaryRef)attrs, &pool_) != kCVReturnSuccess) {
      pool_ = nullptr;
      return nullptr;
    }
    poolType_ = type;
    poolWidth_ = width;
    poolHeight_ = height;
  }
  CVPixelBufferRef pb = nullptr;
  return CVPixelBufferPoolCreatePixelBuffer(nullptr, pool_, &pb) == kCVReturnSuccess ? pb : nullptr;
}

bool VideoEncoder::Submit(CVPixelBufferRef frame, int64_t ptsUs) {
  // VideoToolbox drops a frame that is not after the last one.
  if (lastPts_ != INT64_MIN && ptsUs <= lastPts_) ptsUs = lastPts_ + 1;
  lastPts_ = ptsUs;
  NSDictionary* options = keyWanted_.exchange(false) ? @{(id)kVTEncodeFrameOptionKey_ForceKeyFrame : @YES} : nil;
  inFlight_++;
  OSStatus st = VTCompressionSessionEncodeFrame(session_, frame, CMTimeMake(ptsUs, 1000000), kCMTimeInvalid,
                                                (__bridge CFDictionaryRef)options, nullptr, nullptr);
  if (st == noErr) return true;
  inFlight_--;
  fprintf(stderr, "andropkg-media W encoding a frame: %d\n", int(st));
  return false;
}

bool VideoEncoder::Encode(CVPixelBufferRef frame, int64_t ptsUs) {
  @autoreleasepool {
    int w = int(CVPixelBufferGetWidth(frame)), h = int(CVPixelBufferGetHeight(frame));
    if (w == config_.width && h == config_.height) return Submit(frame, ptsUs);
    if (!transfer_) {
      if (VTPixelTransferSessionCreate(nullptr, &transfer_) != noErr) return false;
      VTSessionSetProperty(transfer_, kVTPixelTransferPropertyKey_ScalingMode, kVTScalingMode_Trim);
    }
    CVPixelBufferRef scaled = NewFrame(kCVPixelFormatType_32BGRA, config_.width, config_.height);
    if (!scaled) return false;
    bool ok = VTPixelTransferSessionTransferImage(transfer_, frame, scaled) == noErr && Submit(scaled, ptsUs);
    CVPixelBufferRelease(scaled);
    return ok;
  }
}

bool VideoEncoder::EncodeYuv(const uint8_t* y, int yStride, const uint8_t* u, const uint8_t* v, int uvStride, int chroma,
                             int64_t ptsUs) {
  @autoreleasepool {
    const int w = config_.width, h = config_.height, cw = (w + 1) / 2, ch = (h + 1) / 2;
    CVPixelBufferRef pb = NewFrame(kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange, w, h);
    if (!pb) return false;
    CVPixelBufferLockBaseAddress(pb, 0);
    auto* dy = static_cast<uint8_t*>(CVPixelBufferGetBaseAddressOfPlane(pb, 0));
    size_t dys = CVPixelBufferGetBytesPerRowOfPlane(pb, 0);
    for (int r = 0; r < h; r++) memcpy(dy + size_t(r) * dys, y + size_t(r) * size_t(yStride), size_t(w));
    auto* dc = static_cast<uint8_t*>(CVPixelBufferGetBaseAddressOfPlane(pb, 1));
    size_t dcs = CVPixelBufferGetBytesPerRowOfPlane(pb, 1);
    for (int r = 0; r < ch; r++) {
      uint8_t* to = dc + size_t(r) * dcs;
      const uint8_t *su = u + size_t(r) * size_t(uvStride), *sv = v + size_t(r) * size_t(uvStride);
      if (chroma == 2 && sv == su + 1) {
        memcpy(to, su, size_t(cw) * 2);
        continue;
      }
      for (int x = 0; x < cw; x++) {
        to[x * 2] = su[x * chroma];
        to[x * 2 + 1] = sv[x * chroma];
      }
    }
    CVPixelBufferUnlockBaseAddress(pb, 0);
    bool ok = Submit(pb, ptsUs);
    CVPixelBufferRelease(pb);
    return ok;
  }
}

bool VideoEncoder::EncodeRgba(const uint32_t* pixels, int width, int height, int64_t ptsUs) {
  @autoreleasepool {
    CVPixelBufferRef pb = NewFrame(kCVPixelFormatType_32BGRA, width, height);
    if (!pb) return false;
    CVPixelBufferLockBaseAddress(pb, 0);
    vImage_Buffer from = {const_cast<uint32_t*>(pixels), vImagePixelCount(height), vImagePixelCount(width), size_t(width) * 4};
    vImage_Buffer to = {CVPixelBufferGetBaseAddress(pb), vImagePixelCount(height), vImagePixelCount(width),
                        CVPixelBufferGetBytesPerRow(pb)};
    const uint8_t swap[4] = {2, 1, 0, 3};
    vImagePermuteChannels_ARGB8888(&from, &to, swap, kvImageNoFlags);
    CVPixelBufferUnlockBaseAddress(pb, 0);
    bool ok = Encode(pb, ptsUs);
    CVPixelBufferRelease(pb);
    return ok;
  }
}

void VideoEncoder::Finish() { VTCompressionSessionCompleteFrames(session_, kCMTimeInvalid); }

void VideoEncoder::Output(void* self, void*, OSStatus status, VTEncodeInfoFlags info, CMSampleBufferRef sample) {
  auto* e = static_cast<VideoEncoder*>(self);
  @autoreleasepool {
    if (status == noErr && sample && !(info & kVTEncodeInfo_FrameDropped) && CMSampleBufferDataIsReady(sample)) {
      e->Emit(sample);
    } else if (status != noErr) {
      fprintf(stderr, "andropkg-media W the video encoder: %d\n", int(status));
    }
  }
  e->inFlight_--;
}

void VideoEncoder::Emit(CMSampleBufferRef sample) {
  auto attachments = (__bridge NSArray*)CMSampleBufferGetSampleAttachmentsArray(sample, false);
  NSDictionary* first = attachments.count ? attachments[0] : nil;
  Packet p;
  p.key = ![first[(__bridge NSString*)kCMSampleAttachmentKey_NotSync] boolValue];
  p.ptsUs = CMTimeConvertScale(CMSampleBufferGetPresentationTimeStamp(sample), 1000000, kCMTimeRoundingMethod_Default).value;

  if (headers_.empty()) {
    CMFormatDescriptionRef f = CMSampleBufferGetFormatDescription(sample);
    std::vector<Bytes> csd;
    size_t count = 0;
    auto get = config_.hevc ? CMVideoFormatDescriptionGetHEVCParameterSetAtIndex : CMVideoFormatDescriptionGetH264ParameterSetAtIndex;
    if (f && get(f, 0, nullptr, nullptr, &count, nullptr) == noErr) {
      for (size_t i = 0; i < count; i++) {
        const uint8_t* set;
        size_t size;
        if (get(f, i, &set, &size, nullptr, nullptr) != noErr) continue;
        if (csd.empty() || !config_.hevc) csd.emplace_back();  // (HEVC: VPS, SPS and PPS together)
        AppendNal(&csd.back(), set, size);
        AppendNal(&headers_, set, size);
      }
    }
    onHeaders_(csd);
  }
  if (p.key && config_.headersInKeyFrames) p.data = headers_;

  CMBlockBufferRef block = CMSampleBufferGetDataBuffer(sample);
  size_t size = block ? CMBlockBufferGetDataLength(block) : 0;
  Bytes avcc(size);
  if (size) CMBlockBufferCopyDataBytes(block, 0, size, avcc.data());
  p.data.reserve(p.data.size() + size + 16);
  for (size_t at = 0; at + 4 <= size;) {  // (VideoToolbox's lengths are 4 bytes)
    size_t n = size_t(avcc[at]) << 24 | size_t(avcc[at + 1]) << 16 | size_t(avcc[at + 2]) << 8 | avcc[at + 3];
    at += 4;
    if (n == 0 || at + n > size) break;
    AppendNal(&p.data, &avcc[at], n);
    at += n;
  }
  onPacket_(std::move(p));
}

// ---- audio ----------------------------------------------------------------------------------------

void AudioEncoder::Encode(const float* pcm, size_t frames, int64_t ptsUs, const PacketFn& out) {
  if (frames == 0) return;
  // Time runs on with the samples; a new anchor only where the caller's clock has left them.
  int64_t expected = anchors_.empty() ? INT64_MIN : anchors_.back().second + (fed_ - anchors_.back().first) * 1000000 / rate;
  if (anchors_.empty() || std::llabs(ptsUs - expected) > 20000) anchors_.push_back({fed_, ptsUs});
  pcm_.insert(pcm_.end(), pcm, pcm + frames * size_t(channels));
  fed_ += int64_t(frames);
  Drain(false, out);
}

void AudioEncoder::Finish(const PacketFn& out) {
  Drain(true, out);
}

void AudioEncoder::Reset() {
  pcm_.clear();
  anchors_.clear();
  fed_ = made_ = 0;
  ResetCodec();
}

void AudioEncoder::Drain(bool last, const PacketFn& out) {
  Bytes data;
  while (Next(last, &data)) {
    while (anchors_.size() > 1 && anchors_[1].first <= made_) anchors_.pop_front();
    Packet p;
    p.data = std::move(data);
    p.ptsUs = anchors_.empty() ? 0 : anchors_[0].second + (made_ - anchors_[0].first) * 1000000 / rate;
    made_ += packetFrames;
    out(std::move(p));
    data.clear();
  }
}

namespace {

class AacEncoder : public AudioEncoder {
 public:
  ~AacEncoder() override {
    if (converter_) AudioConverterDispose(converter_);
  }

  bool Init(int r, int c, int bitrate) {
    static const int kRates[] = {96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000};
    int index = -1;
    for (int i = 0; i < 12; i++) if (kRates[i] == r) index = i;
    if (index < 0 || c < 1 || c > 2) return false;
    rate = r;
    channels = c;
    packetFrames = 1024;
    AudioStreamBasicDescription in = {}, out = {};
    in.mSampleRate = out.mSampleRate = r;
    in.mFormatID = kAudioFormatLinearPCM;
    in.mFormatFlags = kAudioFormatFlagIsFloat | kAudioFormatFlagIsPacked;
    in.mBitsPerChannel = 32;
    in.mChannelsPerFrame = out.mChannelsPerFrame = UInt32(c);
    in.mBytesPerFrame = in.mBytesPerPacket = UInt32(c) * 4;
    in.mFramesPerPacket = 1;
    out.mFormatID = kAudioFormatMPEG4AAC;
    out.mFramesPerPacket = 1024;
    if (AudioConverterNew(&in, &out, &converter_) != noErr) return false;
    if (bitrate > 0) {  // the nearest it offers
      UInt32 size = 0;
      AudioConverterGetPropertyInfo(converter_, kAudioConverterApplicableEncodeBitRates, &size, nullptr);
      std::vector<AudioValueRange> ranges(size / sizeof(AudioValueRange));
      if (size && AudioConverterGetProperty(converter_, kAudioConverterApplicableEncodeBitRates, &size, ranges.data()) == noErr) {
        double best = 0;
        for (const auto& a : ranges) {
          double v = std::clamp(double(bitrate), a.mMinimum, a.mMaximum);
          if (best == 0 || std::fabs(v - bitrate) < std::fabs(best - bitrate)) best = v;
        }
        auto v = UInt32(best);
        if (v) AudioConverterSetProperty(converter_, kAudioConverterEncodeBitRate, sizeof v, &v);
      }
    }
    AudioConverterPrimeInfo prime = {};
    UInt32 size = sizeof prime;
    AudioConverterGetProperty(converter_, kAudioConverterPrimeInfo, &size, &prime);
    delay = prime.leadingFrames ? int(prime.leadingFrames) : 2112;
    size = sizeof maxPacket_;
    if (AudioConverterGetProperty(converter_, kAudioConverterPropertyMaximumOutputPacketSize, &size, &maxPacket_) != noErr ||
        maxPacket_ == 0) {
      maxPacket_ = 2048;
    }
    csd = {Bytes{uint8_t(2 << 3 | index >> 1), uint8_t((index & 1) << 7 | c << 3)}};  // AudioSpecificConfig: AAC-LC
    return true;
  }

 protected:
  bool Next(bool last, Bytes* packet) override {
    if (!last && Buffered() < 1024) return false;
    if (last && done_) return false;
    packet->resize(maxPacket_);
    AudioBufferList list = {1, {{UInt32(channels), UInt32(packet->size()), packet->data()}}};
    UInt32 packets = 1;
    AudioStreamPacketDescription desc = {};
    last_ = last;
    OSStatus st = AudioConverterFillComplexBuffer(converter_, Input, this, &packets, &list, &desc);
    if (packets == 0) {
      if (last) done_ = true;
      if (st != noErr && st != kNeedMore) fprintf(stderr, "andropkg-media W the AAC encoder: %d\n", int(st));
      return false;
    }
    packet->resize(list.mBuffers[0].mDataByteSize);
    return true;
  }
  void ResetCodec() override {
    AudioConverterReset(converter_);
    done_ = false;
  }

 private:
  static constexpr OSStatus kNeedMore = 'more';
  static OSStatus Input(AudioConverterRef, UInt32* packets, AudioBufferList* list, AudioStreamPacketDescription**, void* self) {
    auto* e = static_cast<AacEncoder*>(self);
    size_t frames = std::min<size_t>(*packets, e->Buffered());
    if (frames == 0) {
      *packets = 0;
      list->mBuffers[0].mDataByteSize = 0;
      return e->last_ ? noErr : kNeedMore;  // (noErr with nothing: the end)
    }
    size_t samples = frames * size_t(e->channels);
    e->given_.assign(e->pcm_.begin(), e->pcm_.begin() + long(samples));
    e->pcm_.erase(e->pcm_.begin(), e->pcm_.begin() + long(samples));
    *packets = UInt32(frames);
    list->mBuffers[0].mNumberChannels = UInt32(e->channels);
    list->mBuffers[0].mData = e->given_.data();
    list->mBuffers[0].mDataByteSize = UInt32(samples * 4);
    return noErr;
  }

  AudioConverterRef converter_ = nullptr;
  UInt32 maxPacket_ = 0;
  std::vector<float> given_;  // the converter's until it asks again
  bool last_ = false, done_ = false;
};

class OpusPacketEncoder : public AudioEncoder {
 public:
  ~OpusPacketEncoder() override {
    if (enc_) opus_encoder_destroy(enc_);
  }
  bool Init(int r, int c, int bitrate) {
    if ((r != 8000 && r != 12000 && r != 16000 && r != 24000 && r != 48000) || c < 1 || c > 2) return false;
    int err = 0;
    enc_ = opus_encoder_create(r, c, OPUS_APPLICATION_AUDIO, &err);
    if (!enc_ || err != OPUS_OK) return false;
    rate = r;
    channels = c;
    packetFrames = r / 50;
    if (bitrate > 0) opus_encoder_ctl(enc_, OPUS_SET_BITRATE(std::clamp(bitrate, 6000, 510000)));
    int lookahead = 0;
    opus_encoder_ctl(enc_, OPUS_GET_LOOKAHEAD(&lookahead));
    delay = lookahead;
    int skip = lookahead * (48000 / r);
    Bytes head = {'O', 'p', 'u', 's', 'H', 'e', 'a', 'd', 1, uint8_t(c), uint8_t(skip), uint8_t(skip >> 8),
                  uint8_t(r), uint8_t(r >> 8), uint8_t(r >> 16), uint8_t(r >> 24), 0, 0, 0};
    auto ns = [](int64_t v) {
      Bytes b(8);
      memcpy(b.data(), &v, 8);
      return b;
    };
    csd = {head, ns(int64_t(skip) * 1000000000 / 48000), ns(80000000)};  // OpusHead, codec delay, seek preroll
    return true;
  }

 protected:
  bool Next(bool last, Bytes* packet) override {
    size_t want = size_t(packetFrames) * size_t(channels), n = std::min(want, pcm_.size());
    if (n < want && !(last && (n > 0 || !tail_))) return false;
    if (n < want) tail_ = true;
    std::vector<float> frame(want);
    std::copy_n(pcm_.begin(), n, frame.begin());
    pcm_.erase(pcm_.begin(), pcm_.begin() + long(n));
    packet->resize(4000);
    int size = opus_encode_float(enc_, frame.data(), packetFrames, packet->data(), int(packet->size()));
    if (size <= 0) return false;
    packet->resize(size_t(size));
    return true;
  }
  void ResetCodec() override {
    opus_encoder_ctl(enc_, OPUS_RESET_STATE);
    tail_ = false;
  }

 private:
  OpusEncoder* enc_ = nullptr;
  bool tail_ = false;  // the padded last packet is out
};

}  // namespace

std::unique_ptr<AudioEncoder> AudioEncoder::Create(const std::string& mime, int rate, int channels, int bitrate) {
  if (mime == "audio/mp4a-latm") {
    auto e = std::make_unique<AacEncoder>();
    if (e->Init(rate, channels, bitrate)) return e;
  } else if (mime == "audio/opus") {
    auto e = std::make_unique<OpusPacketEncoder>();
    if (e->Init(rate, channels, bitrate)) return e;
  }
  return nullptr;
}

}  // namespace andropkg_media
