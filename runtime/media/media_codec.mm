// andropkg: android.media.MediaCodecList / MediaCodec.
//
// Decoders (software, named like the platform's so apps' heuristics hold):
//   c2.android.vorbis.decoder  Tremolo's DSP API (csd-0 identification, csd-1 setup headers;
//                              each packet ends with Android's 4-byte page-sample count)
//   c2.android.opus.decoder    libopus (csd-0 OpusHead; csd-1 codec delay in ns)
//   c2.android.aac.decoder     Core Audio's AudioConverter (csd-0 AudioSpecificConfig -> esds)
//   c2.android.mp3.decoder     AudioConverter; so are FLAC, AMR, ALAC and Dolby's AC-3 and E-AC-3
//   c2.android.g711.*.decoder  telephones' 8 bits, by arithmetic
//   c2.android.raw.decoder     PCM passthrough
// They decode an access unit when it is queued, into 16-bit (or float, per pcm-encoding) PCM, its channels in
// Android's order (channels.h).
// Synchronous (dequeue*) and asynchronous (setCallback: events through postEventFromNative)
// modes. No secure codecs. Encoders: codec_encoder.mm.
//
// Video (VideoToolbox; VideoDecoder below):
//   c2.android.avc.decoder     H.264, Annex-B access units; SPS/PPS from csd-0/csd-1 or in-band
//   c2.android.hevc.decoder    H.265, VPS/SPS/PPS likewise
//   c2.android.vp9.decoder     VP9 and AV1, where the chip decodes them (video_headers.h)
//   c2.android.av1.decoder
// Frames come out in presentation order as CVPixelBuffers. With an output Surface they are BGRA
// and Metal-compatible, and releaseOutputBuffer(render) shows one on it (window_jni.cc); without,
// 4:2:0 and copied into the output buffers (NV12, or I420 if the app asks for the planar format).
#import <AudioToolbox/AudioToolbox.h>
#import <AVFoundation/AVFoundation.h>
#import <CoreMedia/CoreMedia.h>
#import <VideoToolbox/VideoToolbox.h>

#include <dlfcn.h>
#include <fcntl.h>
#include "andropkg/paths.h"
#include <jni.h>
#include <sys/stat.h>
#include <unistd.h>

#include <algorithm>
#include <chrono>
#include <cmath>
#include <condition_variable>
#include <cstring>
#include <deque>
#include <map>
#include <memory>
#include <mutex>
#include <string>
#include <utility>
#include <vector>

#include "../graphics/surface_consumer.h"
#include "channels.h"
#include "codec_encoder.h"
#include "decoder.h"
#include "demuxer.h"
#include "frame_convert.h"
#include "image_core.h"
#include "jni_defaults.h"
#include "media_extractor.h"
#include "media_util.h"
#include "opus.h"
#include "opus_multistream.h"
#include "video_headers.h"
#include "vorbis_headers.h"


namespace {

using namespace andropkg_media;

// ---- the codecs ------------------------------------------------------------------------------
struct CodecDesc {
  const char* name;
  const char* mime;
  bool encoder = false;
  CMVideoCodecType hardware = 0;  // (there only if this device's chip decodes it)
};

bool HardwareDecodes(CMVideoCodecType type) {
  if (type == kCMVideoCodecType_VP9) {  // (iOS has it for those who ask)
    if (@available(iOS 26.2, macOS 11.0, *)) VTRegisterSupplementalVideoDecoderIfAvailable(type);
  }
  return VTIsHardwareDecodeSupported(type);
}

const std::vector<CodecDesc>& Codecs() {
  static const auto* codecs = [] {
    static const CodecDesc kAll[] = {
        {"c2.android.aac.decoder", "audio/mp4a-latm"}, {"c2.android.mp3.decoder", "audio/mpeg"},
        {"c2.android.vorbis.decoder", "audio/vorbis"}, {"c2.android.opus.decoder", "audio/opus"},
        {"c2.android.flac.decoder", "audio/flac"}, {"c2.android.raw.decoder", "audio/raw"},
        {"c2.android.amrnb.decoder", "audio/3gpp"}, {"c2.android.amrwb.decoder", "audio/amr-wb"},
        {"c2.android.g711.alaw.decoder", "audio/g711-alaw"}, {"c2.android.g711.mlaw.decoder", "audio/g711-mlaw"},
        {"c2.apple.alac.decoder", "audio/alac"}, {"c2.apple.ac3.decoder", "audio/ac3"},
        {"c2.apple.eac3.decoder", "audio/eac3"},
        {"c2.android.avc.decoder", "video/avc"}, {"c2.android.hevc.decoder", "video/hevc"},
        {"c2.android.vp9.decoder", "video/x-vnd.on2.vp9", false, kCMVideoCodecType_VP9},
        {"c2.android.av1.decoder", "video/av01", false, kCMVideoCodecType_AV1},
        {"c2.android.avc.encoder", "video/avc", true}, {"c2.android.hevc.encoder", "video/hevc", true},
        {"c2.android.aac.encoder", "audio/mp4a-latm", true}, {"c2.android.opus.encoder", "audio/opus", true},
    };
    auto* list = new std::vector<CodecDesc>;
    for (const CodecDesc& c : kAll) if (!c.hardware || HardwareDecodes(c.hardware)) list->push_back(c);
    return list;
  }();
  return *codecs;
}
const CodecDesc& CodecAt(int i) { return Codecs()[size_t(i)]; }
int NumCodecs() { return int(Codecs().size()); }
bool IsVideo(int desc) { return strncmp(CodecAt(desc).mime, "video/", 6) == 0; }

int CodecByName(const std::string& name) {
  for (int i = 0; i < NumCodecs(); i++) {
    if (name == CodecAt(i).name) return i;
    if (name == std::string(CodecAt(i).name).replace(0, 11, "OMX.google.")) return i;  // old names
  }
  return -1;
}
int CodecByMime(const std::string& mime, bool encoder) {
  for (int i = 0; i < NumCodecs(); i++) {
    if (CodecAt(i).encoder == encoder && strcasecmp(mime.c_str(), CodecAt(i).mime) == 0) return i;
  }
  return -1;
}

/// One codec instance's decoding: an access unit in, interleaved float PCM out.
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

// Vorbis: Tremolo's DSP layer.
class VorbisDecoder : public Decoder {
 public:
  ~VorbisDecoder() override {
    if (dsp_) vorbis_dsp_destroy(dsp_);
  }
  bool Init(const Format& f) override {
    const Bytes* id = f.Buffer("csd-0");
    const Bytes* setup = f.Buffer("csd-1");
    if (!id || !setup || !headers_.Read(*id, *setup)) return false;
    dsp_ = vorbis_dsp_create(&headers_.info);
    rate = (int)headers_.info.rate;
    channels = headers_.info.channels;
    return dsp_ != nullptr && channels <= 8;
  }
  bool Decode(const uint8_t* data, size_t size, std::vector<float>* out) override {
    if (size < 4) return true;
    size -= 4;  // Android's own: how many samples of sound the Ogg page has that begins here. -1: it goes on
    int32_t on_page;
    memcpy(&on_page, data + size, 4);
    if (on_page >= 0) left_ = on_page;
    VorbisPacket p(data, size);
    p.packet.packetno = packetno_++;
    if (vorbis_dsp_synthesis(dsp_, &p.packet, 1) != 0) return true;  // a bad packet: skip it
    int16_t pcm[4096 * 8];
    int n;
    while ((n = vorbis_dsp_pcmout(dsp_, pcm, 4096)) > 0) {
      vorbis_dsp_read(dsp_, n);
      if (left_ >= 0) {  // (the last page's packets have more than belongs to it)
        n = std::min(n, left_);
        left_ -= n;
      }
      const size_t had = out->size();
      for (int i = 0; i < n * channels; i++) out->push_back(pcm[i] / 32768.f);
      FromVorbisOrder(out->data() + had, n, channels);
    }
    return true;
  }
  void Flush() override {
    if (dsp_) vorbis_dsp_restart(dsp_);
    left_ = -1;
  }

 private:
  VorbisHeaders headers_;
  int left_ = -1;
  vorbis_dsp_state* dsp_ = nullptr;
  int64_t packetno_ = 3;
};

// Opus: libopus at 48 kHz; the codec delay (pre-skip) is dropped from the start.
class OpusDecoderImpl : public Decoder {
 public:
  ~OpusDecoderImpl() override {
    if (dec_) opus_multistream_decoder_destroy(dec_);
  }
  bool Init(const Format& f) override {
    const Bytes* head = f.Buffer("csd-0");
    channels = (int)f.Int("channel-count", 2);
    int streams = 1, coupled = -1;
    uint8_t mapping[8] = {0, 1};
    if (head && head->size() >= 19 && !memcmp(head->data(), "OpusHead", 8)) {
      channels = (*head)[9];
      skip_ = (*head)[10] | ((*head)[11] << 8);
      if ((*head)[18] != 0 && channels <= 8 && head->size() >= 21 + (size_t)channels) {
        surround_ = (*head)[18] == 1;
        streams = (*head)[19];
        coupled = (*head)[20];
        memcpy(mapping, head->data() + 21, (size_t)channels);
      }
    }
    if (const Bytes* delay = f.Buffer("csd-1"); delay && delay->size() == 8) {
      int64_t ns;
      memcpy(&ns, delay->data(), 8);
      skip_ = (int)(ns * 48000 / 1000000000LL);
    }
    if (coupled < 0) {  // one stream, for one or two channels
      if (channels < 1 || channels > 2) channels = 2;
      coupled = channels - 1;
    }
    rate = 48000;
    int err = 0;
    dec_ = opus_multistream_decoder_create(48000, channels, streams, coupled, mapping, &err);
    return dec_ && err == OPUS_OK;
  }
  bool Decode(const uint8_t* data, size_t size, std::vector<float>* out) override {
    if (size == 0) return true;
    if (size >= 8 && !memcmp(data, "OpusHead", 8)) return true;  // (headers in-band)
    if (size >= 8 && !memcmp(data, "OpusTags", 8)) return true;
    pcm_.resize(5760 * (size_t)channels);
    int n = opus_multistream_decode_float(dec_, data, (opus_int32)size, pcm_.data(), 5760, 0);
    if (n <= 0) return true;
    if (surround_) FromVorbisOrder(pcm_.data(), n, channels);
    int start = std::min(skip_, n);
    skip_ -= start;
    out->insert(out->end(), pcm_.data() + start * channels, pcm_.data() + n * channels);
    return true;
  }
  void Flush() override {
    opus_multistream_decoder_ctl(dec_, OPUS_RESET_STATE);
    skip_ = 0;  // (a seek: the stream's preroll is the app's business)
  }

 private:
  OpusMSDecoder* dec_ = nullptr;
  int skip_ = 0;
  bool surround_ = false;
  std::vector<float> pcm_;
};

// What Core Audio decodes: an AudioConverter fed one packet at a time.
class ConverterDecoder : public Decoder {
 public:
  ~ConverterDecoder() override {
    if (conv_) AudioConverterDispose(conv_);
  }
  bool Decode(const uint8_t* data, size_t size, std::vector<float>* out) override {
    return size == 0 || Packet(data, size, out);
  }
  void Flush() override {
    if (conv_) AudioConverterReset(conv_);
  }

 protected:
  /// Opens it for `rate` and `channels`: `frames` are in each packet (0: not always as many).
  bool Open(AudioFormatID id, UInt32 flags, int frames, const Bytes& cookie) {
    if (conv_) AudioConverterDispose(conv_);
    conv_ = nullptr;
    AudioStreamBasicDescription in{};
    in.mFormatID = id;
    in.mFormatFlags = flags;
    in.mFramesPerPacket = (UInt32)frames;
    in.mSampleRate = rate;
    in.mChannelsPerFrame = (UInt32)channels;
    AudioStreamBasicDescription out{};
    out.mSampleRate = rate;
    out.mFormatID = kAudioFormatLinearPCM;
    out.mFormatFlags = kAudioFormatFlagIsFloat | kAudioFormatFlagIsPacked;
    out.mChannelsPerFrame = (UInt32)channels;
    out.mBitsPerChannel = 32;
    out.mBytesPerFrame = out.mBytesPerPacket = 4 * (UInt32)channels;
    out.mFramesPerPacket = 1;
    if (AudioConverterNew(&in, &out, &conv_) != noErr) return false;
    if (!cookie.empty())
      AudioConverterSetProperty(conv_, kAudioConverterDecompressionMagicCookie, (UInt32)cookie.size(), cookie.data());
    UseAndroidOrder(conv_, channels);
    return true;
  }
  bool Packet(const uint8_t* data, size_t size, std::vector<float>* out) {
    Feed feed{data, size, false, {}};
    feed.desc.mDataByteSize = (UInt32)size;
    pcm_.resize(4096 * (size_t)channels);
    for (;;) {
      AudioBufferList list{};
      list.mNumberBuffers = 1;
      list.mBuffers[0].mNumberChannels = (UInt32)channels;
      list.mBuffers[0].mDataByteSize = (UInt32)(pcm_.size() * sizeof(float));
      list.mBuffers[0].mData = pcm_.data();
      UInt32 frames = 4096;
      OSStatus st = AudioConverterFillComplexBuffer(conv_, Input, &feed, &frames, &list, nullptr);
      out->insert(out->end(), pcm_.begin(), pcm_.begin() + frames * channels);
      if (st != noErr || frames == 0) break;  // (kNoMoreInput: this packet is consumed)
    }
    return true;
  }
  /// What it has kept back, at the end of the stream.
  void Drain(std::vector<float>* out) {
    Feed none{nullptr, 0, false, {}};
    pcm_.resize(4096 * (size_t)channels);
    AudioBufferList list{1, {{(UInt32)channels, (UInt32)(pcm_.size() * sizeof(float)), pcm_.data()}}};
    UInt32 frames = 4096;
    const auto end = [](AudioConverterRef, UInt32* packets, AudioBufferList* list, AudioStreamPacketDescription**, void*) -> OSStatus {
      *packets = 0;
      list->mBuffers[0].mDataByteSize = 0;
      return noErr;
    };
    if (AudioConverterFillComplexBuffer(conv_, end, &none, &frames, &list, nullptr) == noErr) {
      out->insert(out->end(), pcm_.begin(), pcm_.begin() + frames * channels);
    }
  }
  AudioConverterRef conv_ = nullptr;

 private:
  struct Feed {
    const uint8_t* data;
    size_t size;
    bool given;
    AudioStreamPacketDescription desc;
  };
  static constexpr OSStatus kNoMoreInput = 'nomo';
  static OSStatus Input(AudioConverterRef, UInt32* packets, AudioBufferList* list,
                        AudioStreamPacketDescription** descs, void* user) {
    auto* f = static_cast<Feed*>(user);
    if (f->given) {
      *packets = 0;
      return kNoMoreInput;
    }
    f->given = true;
    list->mBuffers[0].mData = const_cast<uint8_t*>(f->data);
    list->mBuffers[0].mDataByteSize = (UInt32)f->size;
    if (descs) *descs = &f->desc;
    *packets = 1;
    return noErr;
  }
  std::vector<float> pcm_;
};

class Mp3Decoder : public ConverterDecoder {
 public:
  bool Init(const Format& f) override {
    rate = (int)f.Int("sample-rate", 44100);
    channels = (int)f.Int("channel-count", 2);
    return Open(kAudioFormatMPEGLayer3, 0, rate < 32000 ? 576 : 1152, {});
  }
  // (The first 529 frames, its own delay, it leaves out, as Android's does; as many come at the end.)
  void Finish(std::vector<float>* out) override { Drain(out); }
};

// AAC: LC, HE (v1, v2), LD, ELD and xHE (USAC), as the AudioSpecificConfig says; or with ADTS headers.
class AacDecoder : public ConverterDecoder {
 public:
  bool Init(const Format& f) override {
    rate = (int)f.Int("sample-rate", 44100);
    channels = (int)f.Int("channel-count", 2);
    const Bytes* asc = f.Buffer("csd-0");
    adts_ = f.Int("is-adts", 0) != 0;
    if (asc && asc->size() >= 2) return Configure(*asc);
    int idx = 4;
    for (int i = 0; i < 13; i++) if (kRates[i] == rate) idx = i;
    return Configure(Config({{2, 5}, {idx, 4}, {channels == 8 ? 7 : channels, 4}, {0, 3}}));
  }
  bool Decode(const uint8_t* data, size_t size, std::vector<float>* out) override {
    if (size == 0) return true;
    if (!adts_) return Take(data, size, out);
    while (size > 7 && data[0] == 0xff && (data[1] & 0xf6) == 0xf0) {
      const size_t head = data[1] & 1 ? 7 : 9, length = (size_t)(data[3] & 3) << 11 | (size_t)data[4] << 3 | data[5] >> 5;
      if (length <= head || length > size) break;
      const Bytes asc = Config({{(data[2] >> 6) + 1, 5}, {data[2] >> 2 & 15, 4}, {(data[2] & 1) << 2 | data[3] >> 6, 4}, {0, 3}});
      if (asc != stream_) {
        Finish(out);
        stream_ = asc;
        if (!Configure(asc)) return false;
      }
      Take(data + head, length - head, out);
      data += length;
      size -= length;
    }
    return true;
  }
  void Flush() override {
    ConverterDecoder::Flush();
    held_.clear();
  }
  bool Holds() const override { return !held_.empty(); }
  void Finish(std::vector<float>* out) override {
    for (const Bytes& p : held_) Packet(p.data(), p.size(), out);
    held_.clear();
  }

 private:
  static constexpr int kRates[16] = {96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350};

  /// An AudioSpecificConfig of {value, bits}.
  static Bytes Config(std::initializer_list<std::pair<int, int>> fields) {
    Bytes b;
    int at = 0;
    for (auto [value, bits] : fields) {
      for (int i = bits - 1; i >= 0; i--, at++) {
        if (at % 8 == 0) b.push_back(0);
        b.back() |= (value >> i & 1) << (7 - at % 8);
      }
    }
    return b;
  }

  bool Configure(const Bytes& asc) {
    BitReader b(asc.data(), asc.size());
    int type = (int)b.Get(5);
    if (type == 31) type = 32 + (int)b.Get(6);
    rate_index_ = (int)b.Get(4);
    const int r = rate_index_ == 15 ? (int)b.Get(24) : kRates[rate_index_];
    if (r > 0) rate = r;
    channel_config_ = (int)b.Get(4);
    if (channel_config_ > 0 && channel_config_ < 8) channels = channel_config_ == 7 ? 8 : channel_config_;
    const Bytes cookie = Esds(asc);
    AudioFormatInfo info{};
    info.mMagicCookie = cookie.data();
    info.mMagicCookieSize = (UInt32)cookie.size();
    AudioStreamBasicDescription& in = info.mASBD;
    in.mFormatID = type == 42 ? kAudioFormatMPEGD_USAC : type == 39 ? kAudioFormatMPEG4AAC_ELD
                 : type == 23 ? kAudioFormatMPEG4AAC_LD : kAudioFormatMPEG4AAC;
    in.mSampleRate = rate;
    in.mChannelsPerFrame = (UInt32)channels;
    in.mFramesPerPacket = in.mFormatID == kAudioFormatMPEG4AAC ? 1024 : 0;
    // Core Audio knows the rest, best first: HE-AAC in full (twice the rate, stereo), before its AAC-LC core.
    UInt32 size = 0;
    AudioFormatGetPropertyInfo(kAudioFormatProperty_FormatList, sizeof info, &info, &size);
    std::vector<AudioFormatListItem> all(size / sizeof(AudioFormatListItem));
    if (!all.empty() && AudioFormatGetProperty(kAudioFormatProperty_FormatList, sizeof info, &info, &size, all.data()) == noErr) {
      in = all[0].mASBD;
    }
    rate = (int)in.mSampleRate;
    channels = (int)in.mChannelsPerFrame;
    known_ = type != 2 || in.mFormatID != kAudioFormatMPEG4AAC || rate > 24000 || rate_index_ > 11;
    return Open(in.mFormatID, in.mFormatFlags, (int)in.mFramesPerPacket, cookie);
  }

  /// Many radio stations send HE-AAC and don't say so: what is announced is its AAC-LC core. The first packets wait
  /// until it is known (a silent one doesn't tell).
  bool Take(const uint8_t* data, size_t size, std::vector<float>* out) {
    if (known_) return Packet(data, size, out);
    held_.emplace_back(data, data + size);
    if (LookForMore(data, size) || held_.size() >= 8) {
      known_ = true;
      Finish(out);
    }
    return true;
  }

  /// Core Audio's reader of ADTS files tells what a packet holds. False: not from this one.
  bool LookForMore(const uint8_t* data, size_t size) {
    const size_t n = size + 7;
    if (n > 8191) return false;
    const uint8_t head[7] = {0xff, 0xf1, (uint8_t)(1 << 6 | rate_index_ << 2 | channel_config_ >> 2),
                             (uint8_t)((channel_config_ & 3) << 6 | n >> 11), (uint8_t)(n >> 3), (uint8_t)((n & 7) << 5 | 0x1f), 0xfc};
    Bytes file;
    for (int i = 0; i < 2; i++) {  // (it may want to see a second one)
      file.insert(file.end(), head, head + 7);
      file.insert(file.end(), data, data + size);
    }
    AudioFileStreamID stream = nullptr;
    auto property = [](void*, AudioFileStreamID, AudioFileStreamPropertyID, AudioFileStreamPropertyFlags*) {};
    auto packets = [](void*, UInt32, UInt32, const void*, AudioStreamPacketDescription*) {};
    if (AudioFileStreamOpen(nullptr, property, packets, kAudioFileAAC_ADTSType, &stream) != noErr) return true;
    AudioFileStreamParseBytes(stream, (UInt32)file.size(), file.data(), 0);
    AudioFormatListItem best[4] = {};
    UInt32 got = sizeof best;
    const OSStatus st = AudioFileStreamGetProperty(stream, kAudioFileStreamProperty_FormatList, &got, best);
    AudioFileStreamClose(stream);
    if (st != noErr) return false;
    const AudioFormatID id = best[0].mASBD.mFormatID;
    if (id != kAudioFormatMPEG4AAC_HE && id != kAudioFormatMPEG4AAC_HE_V2) return true;
    MLOG("aac: HE%s, unannounced", id == kAudioFormatMPEG4AAC_HE_V2 ? " v2" : "");
    const int twice = rate_index_ - 3;  // (the rates are in threes, each half of the ones before)
    Configure(Config({{id == kAudioFormatMPEG4AAC_HE_V2 ? 29 : 5, 5}, {rate_index_, 4}, {channel_config_, 4}, {twice, 4}, {2, 5}, {0, 3}}));
    return true;
  }

  // An MPEG-4 ES descriptor around the AudioSpecificConfig: Core Audio's AAC cookie.
  static Bytes Esds(const Bytes& asc) {
    auto desc = [](uint8_t tag, const Bytes& body) {
      Bytes d{tag, 0x80, 0x80, 0x80, (uint8_t)body.size()};
      d.insert(d.end(), body.begin(), body.end());
      return d;
    };
    Bytes dsi = desc(5, asc);
    Bytes dcd{0x40, 0x15, 0, 0x18, 0, 0, 0, 0, 0, 0, 0, 0, 0};  // AAC, audio stream, sizes 0
    dcd.insert(dcd.end(), dsi.begin(), dsi.end());
    Bytes es{0, 0, 0};  // ES_ID, flags
    Bytes d = desc(4, dcd);
    es.insert(es.end(), d.begin(), d.end());
    Bytes sl = desc(6, Bytes{2});
    es.insert(es.end(), sl.begin(), sl.end());
    return desc(3, es);
  }
  bool adts_ = false, known_ = true;
  int rate_index_ = 0, channel_config_ = 0;
  Bytes stream_;  // what the last ADTS header said
  std::vector<Bytes> held_;
};

// FLAC, one frame at a time. csd-0 has what a file begins with: "fLaC", then its STREAMINFO.
class FlacDecoder : public ConverterDecoder {
 public:
  bool Init(const Format& f) override {
    const Bytes* csd = f.Buffer("csd-0");
    if (!csd) return false;
    size_t at = csd->size() >= 4 && !memcmp(csd->data(), "fLaC", 4) ? 4 : 0;
    if (csd->size() >= at + 38 && ((*csd)[at] & 0x7f) == 0 && (*csd)[at + 1] == 0 && (*csd)[at + 2] == 0 && (*csd)[at + 3] == 34) at += 4;
    if (csd->size() < at + 34) return false;
    const uint8_t* info = csd->data() + at;
    BitReader b(info, 34);
    b.Get(16);
    const int block = (int)b.Get(16);
    b.Get(48);
    rate = (int)b.Get(20);
    channels = (int)b.Get(3) + 1;
    const int bits = (int)b.Get(5) + 1;
    if (rate <= 0 || block <= 0) return false;
    Bytes cookie = {0, 0, 0, 50, 'd', 'f', 'L', 'a', 0, 0, 0, 0, 0x80, 0, 0, 34};  // as in an MP4
    cookie.insert(cookie.end(), info, info + 34);
    return Open(kAudioFormatFLAC, SourceBits(bits), block, cookie);
  }
  /// (Core Audio's flags of lossless formats.)
  static UInt32 SourceBits(int bits) {
    return bits <= 16 ? kAppleLosslessFormatFlag_16BitSourceData : bits <= 20 ? kAppleLosslessFormatFlag_20BitSourceData
         : bits <= 24 ? kAppleLosslessFormatFlag_24BitSourceData : kAppleLosslessFormatFlag_32BitSourceData;
  }
};

// Apple Lossless: csd-0 is its "magic cookie", an MP4's "alac" box without the header.
class AlacDecoder : public ConverterDecoder {
 public:
  bool Init(const Format& f) override {
    const Bytes* csd = f.Buffer("csd-0");
    if (!csd || csd->size() < 24) return false;
    const uint8_t* c = csd->data();
    if (csd->size() >= 36 && !memcmp(c + 4, "alac", 4)) c += 12;  // (the whole box)
    BitReader b(c, 24);
    const int block = (int)b.Get(32);
    b.Get(8);
    const int bits = (int)b.Get(8);
    b.Get(24);
    channels = (int)b.Get(8);
    b.Get(16);
    b.Get(32);
    b.Get(32);
    rate = (int)b.Get(32);
    if (rate <= 0 || channels < 1 || channels > 8) return false;
    return Open(kAudioFormatAppleLossless, FlacDecoder::SourceBits(bits), block, Bytes(c, c + 24));
  }
};

// Dolby Digital, and Plus.
class DolbyDecoder : public ConverterDecoder {
 public:
  explicit DolbyDecoder(bool plus) : plus_(plus) {}
  bool Init(const Format& f) override {
    rate = (int)f.Int("sample-rate", 48000);
    channels = (int)f.Int("channel-count", 2);
    return Open(plus_ ? kAudioFormatEnhancedAC3 : kAudioFormatAC3, 0, 1536, {});
  }

 private:
  bool plus_;
};

// AMR, narrow or wide: frames of 20 ms, each behind a byte that says how long it is.
class AmrDecoder : public ConverterDecoder {
 public:
  explicit AmrDecoder(bool wide) : wide_(wide) {}
  bool Init(const Format&) override {
    rate = wide_ ? 16000 : 8000;
    channels = 1;
    if (!Open(wide_ ? kAudioFormatAMR_WB : kAudioFormatAMR, 0, rate / 50, {})) return false;
    AudioConverterPrimeInfo all{0, 0};  // (every frame gives its 20 ms)
    AudioConverterSetProperty(conv_, kAudioConverterPrimeInfo, sizeof all, &all);
    return true;
  }
  bool Decode(const uint8_t* data, size_t size, std::vector<float>* out) override {
    static const uint8_t kNarrow[16] = {12, 13, 15, 17, 19, 20, 26, 31, 5, 6, 5, 5}, kWide[16] = {17, 23, 32, 36, 40, 46, 50, 58, 60, 5};
    while (size > 0) {
      const size_t n = 1 + (size_t)(wide_ ? kWide : kNarrow)[data[0] >> 3 & 15];
      if (n > size) break;
      Packet(data, n, out);
      data += n;
      size -= n;
    }
    return true;
  }

 private:
  bool wide_;
};

// Telephones' 8 bits a sample (ITU-T G.711).
class G711Decoder : public Decoder {
 public:
  explicit G711Decoder(bool alaw) : alaw_(alaw) {}
  bool Init(const Format& f) override {
    rate = (int)f.Int("sample-rate", 8000);
    channels = (int)f.Int("channel-count", 1);
    return true;
  }
  bool Decode(const uint8_t* data, size_t size, std::vector<float>* out) override {
    for (size_t i = 0; i < size; i++) out->push_back((alaw_ ? Alaw(data[i]) : Mulaw(data[i])) / 32768.f);
    return true;
  }

 private:
  static int Alaw(int v) {
    v ^= 0x55;
    const int exponent = v >> 4 & 7;
    int t = (v & 15) << 4 | 8;
    if (exponent) t = (t | 0x100) << (exponent - 1);
    return v & 0x80 ? t : -t;
  }
  static int Mulaw(int v) {
    v = ~v & 0xff;
    const int t = (((v & 15) << 3 | 0x84) << (v >> 4 & 7)) - 0x84;
    return v & 0x80 ? -t : t;
  }
  bool alaw_;
};

std::unique_ptr<Decoder> MakeDecoder(const std::string& mime) {
  if (mime == "audio/mp4a-latm") return std::make_unique<AacDecoder>();
  if (mime == "audio/mpeg") return std::make_unique<Mp3Decoder>();
  if (mime == "audio/vorbis") return std::make_unique<VorbisDecoder>();
  if (mime == "audio/opus") return std::make_unique<OpusDecoderImpl>();
  if (mime == "audio/flac") return std::make_unique<FlacDecoder>();
  if (mime == "audio/alac") return std::make_unique<AlacDecoder>();
  if (mime == "audio/ac3") return std::make_unique<DolbyDecoder>(false);
  if (mime == "audio/eac3") return std::make_unique<DolbyDecoder>(true);
  if (mime == "audio/3gpp") return std::make_unique<AmrDecoder>(false);
  if (mime == "audio/amr-wb") return std::make_unique<AmrDecoder>(true);
  if (mime == "audio/g711-alaw") return std::make_unique<G711Decoder>(true);
  if (mime == "audio/g711-mlaw") return std::make_unique<G711Decoder>(false);
  return nullptr;
}

// ---- video: VideoToolbox ------------------------------------------------------------------
// H.264 and HEVC: Annex-B access units in (start codes 00 00 01 / 00 00 00 01), CVPixelBuffers out in
// presentation order. VideoToolbox emits frames in decode order, so up to kReorder are held
// back and released lowest-pts first (all of them at end of stream).
// VP9: frames or superframes; AV1: temporal units. Both are shown in the order they come.
class VideoDecoder {
 public:
  explicit VideoDecoder(const std::string& mime)
      : hevc_(mime == "video/hevc"), vp9_(mime == "video/x-vnd.on2.vp9"), av1_(mime == "video/av01") {}
  ~VideoDecoder() {
    Teardown();
    for (auto& f : frames_) CVPixelBufferRelease(f.second);
  }

  bool Init(const Format& f) {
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

  // One access unit. Parameter sets in it (or config-only buffers) update the session.
  bool Decode(const uint8_t* data, size_t size, int64_t ptsUs) {
    @autoreleasepool {  // (called on app threads, which have no autorelease pool to drain)
      if (!vp9_ && !av1_) return DecodeUnit(data, size, ptsUs);
      VideoHeader h;
      Bytes unit = av1_ ? ReadAv1Unit(data, size, &h) : Bytes(data, data + size);
      if (av1_ ? !h.sequence.empty() : ReadVp9Header(data, size, &h)) Use(h);
      return unit.empty() || Send(unit, ptsUs);
    }
  }

  bool DecodeUnit(const uint8_t* data, size_t size, int64_t ptsUs) {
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

  bool Send(const Bytes& unit, int64_t ptsUs) {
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
      return true;
    }
    return st == noErr;
  }

  // Next frame in presentation order (retained), if one may go out.
  bool Take(CVPixelBufferRef* frame, int64_t* ptsUs) {
    if (frames_.empty() || (!draining_ && !vp9_ && !av1_ && frames_.size() <= kReorder)) return false;
    auto it = frames_.begin();
    *ptsUs = it->first;
    *frame = it->second;
    frames_.erase(it);
    return true;
  }
  void Drain() { draining_ = true; }
  bool Drained() const { return draining_ && frames_.empty(); }
  size_t Pending() const { return frames_.size(); }  // decoded, not yet in an output buffer
  void Flush() {
    if (session_) VTDecompressionSessionWaitForAsynchronousFrames(session_);
    for (auto& f : frames_) CVPixelBufferRelease(f.second);
    frames_.clear();
    draining_ = false;
  }

  int width = 0, height = 0;
  bool sizeChanged = false;
  bool toMemory = false;  // the app reads the frames: 4:2:0, not BGRA
  bool toYuv = false;     // ... from an ImageReader

 private:
  static constexpr size_t kReorder = 4;

  bool IsParameterSet(int type) const { return hevc_ ? (type >= 32 && type <= 34) : (type == 7 || type == 8); }

  static std::vector<std::pair<const uint8_t*, size_t>> SplitNals(const uint8_t* d, size_t n) {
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

  void ScanParameterSets(const uint8_t* d, size_t n) {
    for (auto& [p, len] : SplitNals(d, n)) {
      if (len == 0) continue;
      int type = hevc_ ? (p[0] >> 1) & 0x3f : p[0] & 0x1f;
      if (IsParameterSet(type)) Remember(type, p, len);
    }
  }

  void Remember(int type, const uint8_t* p, size_t n) {
    Bytes& slot = hevc_ ? (type == 32 ? vps_ : type == 33 ? sps_ : pps_) : (type == 7 ? sps_ : pps_);
    if (slot.size() == n && memcmp(slot.data(), p, n) == 0) return;
    slot.assign(p, p + n);
    Teardown();  // new parameters: a new format description and session
  }

  /// VP9, AV1: what the stream is from here on.
  void Use(VideoHeader h) {
    if (primaries_) h.primaries = primaries_, h.matrix = primaries_;
    if (transfer_) h.transfer = transfer_;
    if (range_) h.full_range = range_ == 1;
    const Bytes config = CodecConfiguration(h, av1_);
    if (config == config_ && h.width == header_.width && h.height == header_.height) return;
    config_ = config;
    header_ = h;
    Teardown();
  }

  bool CreateSession() {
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

  void Teardown() {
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

  static void Output(void* self, void*, OSStatus status, VTDecodeInfoFlags, CVImageBufferRef image, CMTime pts,
                     CMTime) {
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

  bool hevc_, vp9_, av1_;
  Bytes vps_, sps_, pps_;
  VideoHeader header_;  // (VP9, AV1)
  Bytes config_;
  int primaries_ = 0, transfer_ = 0, range_ = 0;  // what the app says of the colors (0: nothing)
  CMVideoFormatDescriptionRef format_ = nullptr;
  VTDecompressionSessionRef session_ = nullptr;
  std::map<int64_t, CVPixelBufferRef> frames_;  // decoded, by pts
  bool draining_ = false;
};

// window_jni.cc (libandroid_runtime, loaded first): shows a decoded frame on a Surface (its
// mNativeObject), turned clockwise as its file says (an ImageReader gets it as it is coded).
void PostToSurface(int64_t surface, CVPixelBufferRef frame, int rotation, int64_t timestampNs) {
  static auto post = ANDROPKG_HOST(andropkg_surface_post_pixel_buffer);
  static auto postTurned = ANDROPKG_HOST(andropkg_surface_post_camera_frame);
  if (rotation == 0) {
    if (post) post(surface, frame, timestampNs);
  } else if (postTurned) {
    int w = (int)CVPixelBufferGetWidth(frame), h = (int)CVPixelBufferGetHeight(frame);
    postTurned(surface, frame, w, h, rotation, false, timestampNs);
  }
}
// An ImageReader for YUV: the decoder's own planes go there, not an RGB picture.
bool TakesYuv(int64_t surface) {
  static auto get = ANDROPKG_HOST(andropkg_surface_get_info);
  andropkg_surface_info info;
  return surface && get && get(surface, &info) && info.consumer && info.format == andropkg_image::kYuv;
}
jfieldID gSurfaceNative;  // android.view.Surface.mNativeObject

// ---- MediaCodec ----------------------------------------------------------------------------
constexpr int kNumInput = 4, kNumOutput = 8;
// Decoded video frames waiting for a free output buffer (or an output buffer's worth of sound), beyond which input buffers are held
// back (a hardware codec's backpressure). Without it a player that queues input faster than it
// renders (ExoPlayer, before its surface shows) piled up frames: gigabytes on the iPhone.
constexpr size_t kMaxPendingFrames = 6;
constexpr size_t kInputSize = 128 * 1024, kOutputSize = 128 * 1024;
enum { INFO_TRY_AGAIN_LATER = -1, INFO_OUTPUT_FORMAT_CHANGED = -2, INFO_OUTPUT_BUFFERS_CHANGED = -3 };
enum { FLAG_END_OF_STREAM = 4, FLAG_CODEC_CONFIG = 2 };
enum { EVENT_CALLBACK = 1, EVENT_FRAME_RENDERED = 3, CB_INPUT_AVAILABLE = 1, CB_OUTPUT_AVAILABLE = 2, CB_ERROR = 3, CB_OUTPUT_FORMAT_CHANGE = 4 };

struct Codec {
  int desc;
  std::unique_ptr<EncoderCodec> enc;  // an encoder, once configured: it does everything below itself
  jobject self = nullptr;  // (global) the Java MediaCodec, for async events
  std::mutex lock;
  std::condition_variable changed;  // a buffer came back or was filled (with `lock`)
  std::mutex posting;               // PostOutputs
  Format format;
  std::unique_ptr<Decoder> dec;
  bool raw = false;                          // audio/raw goes out as it comes in
  int rawRate = 44100, rawChannels = 2;
  int encoding = 2;                          // of the PCM that goes out (AudioFormat.ENCODING_PCM_*)
  bool started = false, async = false, formatPending = true, eosQueued = false;
  Bytes in[kNumInput], out[kNumOutput];
  bool inFree[kNumInput], outFree[kNumOutput];
  size_t outSize[kNumOutput] = {};  // the valid bytes of each output buffer
  struct Ready {
    int index;
    size_t size;
    int64_t pts;
    int flags;
    bool format = false;  // another format begins with it: the app hears of that first
  };
  std::deque<Ready> ready;           // filled output buffers, not yet dequeued
  std::vector<int> heldInputs;       // input buffers kept back while what is decoded piles up
  Bytes pending;                     // decoded PCM waiting for a free output buffer
  size_t pendingAt = 0;              // (what of it went out)
  int64_t pendingPts = 0;
  // Frames of silence that the encoder put before and behind the sound (encoder-delay, encoder-padding), at the
  // format's rate: they are left out. (The first ones once: not again after a flush.)
  int64_t delay = 0, padding = 0;
  bool pendingEos = false;
  jobject inBufs = nullptr, outBufs = nullptr;  // (global) ByteBuffer[] views
  // Video: the decoder, the output Surface (mNativeObject) and the frame each output holds.
  std::unique_ptr<VideoDecoder> vdec;
  int64_t surface = 0;
  int rotation = 0;
  bool tellRendered = false;  // MediaCodec.OnFrameRenderedListener
  bool planar = false, buffersChanged = false;  // (no Surface) I420; the output buffers were replaced
  CVPixelBufferRef frame[kNumOutput] = {};
  int64_t framePts[kNumOutput] = {};
  void DropFrames() {
    for (auto& f : frame) {
      if (f) CVPixelBufferRelease(f);
      f = nullptr;
    }
  }

  Codec() {
    for (auto& b : in) b.resize(kInputSize);
    for (auto& b : out) b.resize(kOutputSize);
    std::fill(std::begin(inFree), std::end(inFree), true);
    std::fill(std::begin(outFree), std::end(outFree), true);
  }
  int rate() const { return std::max(1, dec ? dec->rate : rawRate); }
  int channels() const { return std::max(1, dec ? dec->channels : rawChannels); }
  size_t bytesPerFrame() const { return (size_t)channels() * SampleSize(encoding); }
  /// The bytes of so many frames at the format's rate. (HE-AAC comes out at twice of it, if the format doesn't know.)
  size_t InBytes(int64_t frames) const {
    return (size_t)Scale(frames, rate(), std::max<int64_t>(1, format.Int("sample-rate", rate()))) * bytesPerFrame();
  }
  /// What may go out: the last frames stay here until it's known whether they are the padding.
  size_t Waiting() const {
    const size_t n = pending.size() - pendingAt;
    return eosQueued || !padding ? n : n - std::min(n, InBytes(padding));
  }
  /// No more input for now: what is decoded waits for the app to take it.
  bool Full() const { return vdec ? vdec->Pending() > kMaxPendingFrames : Waiting() > kOutputSize; }
  static size_t SampleSize(int encoding) { return encoding == 3 ? 1 : encoding == 2 ? 2 : encoding == 21 ? 3 : encoding == 4 || encoding == 22 ? 4 : 0; }
};

int16_t ToShort(float v) { return (int16_t)std::max(-32768L, std::min(32767L, lrintf(v * 32768.f))); }

jfieldID gCodecContext;
jmethodID gPostEvent;

void EnsureCodecIds(JNIEnv* env, jobject codec) {
  if (gCodecContext) return;
  jclass c = env->GetObjectClass(codec);  // MediaCodec (final): initialized by now
  gPostEvent = env->GetMethodID(c, "postEventFromNative", "(IIILjava/lang/Object;)V");
  gCodecContext = env->GetFieldID(c, "mNativeContext", "J");
  env->DeleteLocalRef(c);
}
int64_t SurfaceNative(JNIEnv* env, jobject surface) {
  if (!surface) return 0;
  if (!gSurfaceNative) {
    jclass c = env->FindClass("android/view/Surface");
    gSurfaceNative = env->GetFieldID(c, "mNativeObject", "J");
    env->DeleteLocalRef(c);
  }
  return env->GetLongField(surface, gSurfaceNative);
}

Codec* GetCodec(JNIEnv* env, jobject thiz) {
  EnsureCodecIds(env, thiz);
  auto* c = reinterpret_cast<Codec*>(env->GetLongField(thiz, gCodecContext));
  if (!c) Throw(env, "java/lang/IllegalStateException", "released");
  return c;
}

jobject BufferInfo(JNIEnv* env, size_t offset, size_t size, int64_t pts, int flags) {
  jclass c = env->FindClass("android/media/MediaCodec$BufferInfo");
  jobject info = env->NewObject(c, env->GetMethodID(c, "<init>", "()V"));
  env->CallVoidMethod(info, env->GetMethodID(c, "set", "(IIJI)V"), (jint)offset, (jint)size, (jlong)pts, (jint)flags);
  env->DeleteLocalRef(c);
  return info;
}

jobject OutputFormatMap(JNIEnv* env, Codec* c) {
  JMap m(env);
  if (c->vdec) {
    int w = c->vdec->width, h = c->vdec->height;
    m.PutString("mime", "video/raw");
    m.PutInt("width", w);
    m.PutInt("height", h);
    m.PutInt("stride", w);
    m.PutInt("slice-height", h);
    m.PutInt("crop-left", 0);
    m.PutInt("crop-top", 0);
    m.PutInt("crop-right", w - 1);
    m.PutInt("crop-bottom", h - 1);
    m.PutInt("color-format", c->surface ? 0x7F000789 /* Surface */ : c->planar ? 19 : 21 /* I420, NV12 */);
    return m.get();
  }
  m.PutString("mime", "audio/raw");
  m.PutInt("sample-rate", c->rate());
  m.PutInt("channel-count", c->channels());
  m.PutInt("pcm-encoding", c->encoding);
  return m.get();
}

void Post(JNIEnv* env, Codec* c, int what, int index, jobject obj) {
  if (!c->self) return;
  env->CallVoidMethod(c->self, gPostEvent, EVENT_CALLBACK, what, index, obj);
  if (obj) env->DeleteLocalRef(obj);
}

/// What was decoded, as it goes out (lock held).
void Append(Codec* c, const std::vector<float>& pcm) {
  const size_t at = c->pending.size();
  c->pending.resize(at + pcm.size() * Codec::SampleSize(c->encoding));
  if (c->encoding == 4) {
    if (!pcm.empty()) memcpy(c->pending.data() + at, pcm.data(), pcm.size() * 4);
    return;
  }
  auto* to = reinterpret_cast<int16_t*>(c->pending.data() + at);
  for (size_t i = 0; i < pcm.size(); i++) to[i] = ToShort(pcm[i]);
}

void Give(Codec* c, Codec::Ready r) {
  r.format = std::exchange(c->formatPending, false);
  c->ready.push_back(r);
}

/// Moves decoded PCM into free output buffers (lock held).
void FillOutputs(Codec* c) {
  const size_t frame = c->bytesPerFrame();
  while (c->Waiting() > 0 || c->pendingEos) {
    int idx = -1;
    for (int i = 0; i < kNumOutput; i++) if (c->outFree[i]) { idx = i; break; }
    if (idx < 0) break;
    const size_t size = std::min(c->Waiting() / frame, kOutputSize / frame) * frame;
    if (size) memcpy(c->out[idx].data(), c->pending.data() + c->pendingAt, size);
    c->pendingAt += size;
    if (c->pending.size() - c->pendingAt < frame) {
      c->pending.clear();
      c->pendingAt = 0;
    } else if (c->pendingAt > 4 * kOutputSize) {
      c->pending.erase(c->pending.begin(), c->pending.begin() + (long)c->pendingAt);
      c->pendingAt = 0;
    }
    int flags = 0;
    if (c->pending.empty() && c->pendingEos) {
      flags = FLAG_END_OF_STREAM;
      c->pendingEos = false;
    }
    if (size == 0 && flags == 0) break;
    c->outFree[idx] = false;
    c->outSize[idx] = size;
    Give(c, {idx, size, c->pendingPts, flags});
    c->pendingPts += (int64_t)(size / frame) * 1000000 / c->rate();
  }
}

size_t YuvSize(int w, int h) { return (size_t)w * h + (size_t)((w + 1) / 2) * ((h + 1) / 2) * 2; }

/// A decoded frame into an output buffer: NV12 or I420, rows without padding.
void CopyFrame(Codec* c, int index) {
  CVPixelBufferRef pb = c->frame[index];
  int w = c->vdec->width, h = c->vdec->height, cw = (w + 1) / 2, ch = (h + 1) / 2;
  Bytes& out = c->out[index];
  if (out.size() < YuvSize(w, h)) {  // (it is free: the app has no view of it but getOutputBuffers()'s)
    out.assign(YuvSize(w, h), 0);
    c->buffersChanged = true;
  }
  if (CVPixelBufferLockBaseAddress(pb, kCVPixelBufferLock_ReadOnly) != kCVReturnSuccess) return;
  auto row = [pb](size_t plane, int r) {
    return static_cast<const uint8_t*>(CVPixelBufferGetBaseAddressOfPlane(pb, plane)) +
           (size_t)r * CVPixelBufferGetBytesPerRowOfPlane(pb, plane);
  };
  if (CVPixelBufferGetPlaneCount(pb) == 2 && (int)CVPixelBufferGetWidth(pb) >= w && (int)CVPixelBufferGetHeight(pb) >= h) {
    uint8_t* to = out.data();
    for (int r = 0; r < h; r++, to += w) memcpy(to, row(0, r), (size_t)w);
    if (!c->planar) {
      for (int r = 0; r < ch; r++, to += cw * 2) memcpy(to, row(1, r), (size_t)cw * 2);
    } else {
      uint8_t *u = to, *v = to + (size_t)cw * ch;
      for (int r = 0; r < ch; r++, u += cw, v += cw) {
        const uint8_t* uv = row(1, r);
        for (int x = 0; x < cw; x++) u[x] = uv[x * 2], v[x] = uv[x * 2 + 1];
      }
    }
  }
  CVPixelBufferUnlockBaseAddress(pb, kCVPixelBufferLock_ReadOnly);
}

/// Moves decoded frames into free output buffers (lock held).
void FillVideoOutputs(Codec* c) {
  for (;;) {
    int idx = -1;
    for (int i = 0; i < kNumOutput; i++) if (c->outFree[i]) { idx = i; break; }
    if (idx < 0) break;
    CVPixelBufferRef f = nullptr;
    int64_t pts = 0;
    int flags = 0;
    if (!c->vdec->Take(&f, &pts)) {
      if (!(c->pendingEos && c->vdec->Drained())) break;
      flags = FLAG_END_OF_STREAM;  // an empty buffer after the last frame
      c->pendingEos = false;
      pts = c->pendingPts;
    }
    if (c->vdec->sizeChanged) {  // dimensions known (or changed): format change first
      c->vdec->sizeChanged = false;
      c->formatPending = true;
    }
    c->outFree[idx] = false;
    c->frame[idx] = f;
    size_t size = f ? YuvSize(c->vdec->width, c->vdec->height) : 0;
    c->outSize[idx] = c->surface ? 0 : size;
    if (f && !c->surface) CopyFrame(c, idx);
    if (f) c->pendingPts = pts;
    c->framePts[idx] = pts;
    Give(c, {idx, size, pts, flags});
  }
}

void Fill(Codec* c) { c->vdec ? FillVideoOutputs(c) : FillOutputs(c); }

/// Asynchronous mode: tells the app of what is ready, in its order, whichever of its threads is here (no lock held).
void PostOutputs(JNIEnv* env, Codec* c) {
  std::lock_guard<std::mutex> order(c->posting);
  std::deque<Codec::Ready> ready;
  {
    std::lock_guard<std::mutex> g(c->lock);
    ready.swap(c->ready);
  }
  for (const Codec::Ready& r : ready) {
    if (r.format) Post(env, c, CB_OUTPUT_FORMAT_CHANGE, 0, OutputFormatMap(env, c));
    Post(env, c, CB_OUTPUT_AVAILABLE, r.index, BufferInfo(env, 0, r.size, r.pts, r.flags));
  }
}

void cs_init(JNIEnv*, jclass) {}

void cs_setup(JNIEnv* env, jobject thiz, jstring name, jboolean nameIsType, jboolean encoder, jint, jint) {
  std::string n = Str(env, name);
  int d = nameIsType ? CodecByMime(n, encoder) : CodecByName(n);
  MLOG("codec setup %s type=%d encoder=%d -> %d", n.c_str(), nameIsType, encoder, d);
  if (d < 0) {
    Throw(env, "java/lang/IllegalArgumentException", "no codec for " + n + (encoder ? " (encoder)" : ""));
    return;
  }
  EnsureCodecIds(env, thiz);
  auto* c = new Codec;
  c->desc = d;
  c->self = env->NewGlobalRef(thiz);
  env->SetLongField(thiz, gCodecContext, reinterpret_cast<jlong>(c));
}

void ReleaseCodec(JNIEnv* env, jobject thiz) {
  EnsureCodecIds(env, thiz);
  auto* c = reinterpret_cast<Codec*>(env->GetLongField(thiz, gCodecContext));
  if (!c) return;
  env->SetLongField(thiz, gCodecContext, 0);
  c->enc.reset();  // (no events to `self` after it)
  if (c->self) env->DeleteGlobalRef(c->self);
  c->DropFrames();
  if (c->inBufs) env->DeleteGlobalRef(c->inBufs);
  if (c->outBufs) env->DeleteGlobalRef(c->outBufs);
  delete c;
}
void cs_release(JNIEnv* env, jobject thiz) { ReleaseCodec(env, thiz); }
void cs_finalize(JNIEnv* env, jobject thiz) { ReleaseCodec(env, thiz); }

void cs_configure(JNIEnv* env, jobject thiz, jobjectArray keys, jobjectArray values, jobject surface, jobject crypto,
                  jobject, jint flags) {
  Codec* c = GetCodec(env, thiz);
  MLOG("codec configure %p flags=%d crypto=%d", c, flags, crypto != nullptr);
  if (!c) return;
  if (bool(flags & 1) != CodecAt(c->desc).encoder) {
    Throw(env, "java/lang/IllegalArgumentException",
          std::string(CodecAt(c->desc).name) + (flags & 1 ? " is no encoder" : " is an encoder"));
    return;
  }
  if (flags & 1) {
    std::string why;
    c->enc = EncoderCodec::Create(CodecAt(c->desc).mime, Format::From(env, keys, values), &why);
    MLOG("encoder %s %s", CodecAt(c->desc).name, c->enc ? "configured" : why.c_str());
    if (!c->enc) Throw(env, "java/lang/IllegalArgumentException", std::string("can't configure ") + CodecAt(c->desc).name + ": " + why);
    return;
  }
  std::lock_guard<std::mutex> g(c->lock);
  c->formatPending = true;
  c->format = Format::From(env, keys, values);
  // Input buffers hold what the app says one access unit may take (max-input-size); a video
  // key frame can be far larger than an audio packet: at least an uncompressed 4:2:0 frame.
  size_t inSize = std::max<size_t>(kInputSize, (size_t)std::max<int64_t>(0, c->format.Int("max-input-size", 0)));
  if (IsVideo(c->desc)) {
    int64_t w = c->format.Int("width", 1920), h = c->format.Int("height", 1080);
    inSize = std::max(inSize, (size_t)std::max<int64_t>(w * h * 3 / 2, 1 << 20));
  }
  if (c->in[0].size() != inSize) {
    for (auto& b : c->in) b.assign(inSize, 0);
    if (c->inBufs) {  // views of the old buffers
      env->DeleteGlobalRef(c->inBufs);
      c->inBufs = nullptr;
    }
  }
  if (IsVideo(c->desc)) {
    c->vdec = std::make_unique<VideoDecoder>(CodecAt(c->desc).mime);
    c->vdec->Init(c->format);
    c->surface = SurfaceNative(env, surface);
    c->vdec->toMemory = c->surface == 0;
    c->vdec->toYuv = TakesYuv(c->surface);
    c->rotation = (int)((c->format.Int("rotation-degrees", 0) % 360 + 360) % 360);
    c->planar = c->format.Int("color-format", 0) == 19;
    if (!c->surface && c->vdec->width > 0 && c->vdec->height > 0) {
      for (auto& b : c->out) b.assign(YuvSize(c->vdec->width, c->vdec->height), 0);
    }
    MLOG("video codec %s %dx%d surface=%lld", CodecAt(c->desc).name, c->vdec->width, c->vdec->height,
         (long long)c->surface);
    return;
  }
  c->delay = std::clamp<int64_t>(c->format.Int("encoder-delay", 0), 0, 1 << 20);
  c->padding = std::clamp<int64_t>(c->format.Int("encoder-padding", 0), 0, 1 << 20);
  c->encoding = (int)c->format.Int("pcm-encoding", 2);
  c->raw = strcmp(CodecAt(c->desc).mime, "audio/raw") == 0;
  if (c->raw && Codec::SampleSize(c->encoding)) {
    c->rawRate = (int)c->format.Int("sample-rate", 44100);
    c->rawChannels = (int)c->format.Int("channel-count", 2);
    return;
  }
  if (c->encoding != 4) c->encoding = 2;
  c->dec = MakeDecoder(CodecAt(c->desc).mime);
  if (!c->dec || !c->dec->Init(c->format)) {
    c->dec.reset();
    Throw(env, "java/lang/IllegalArgumentException", std::string("can't configure ") + CodecAt(c->desc).name);
  }
}

void cs_setCallback(JNIEnv* env, jobject thiz, jobject cb) {
  if (Codec* c = GetCodec(env, thiz)) c->async = cb != nullptr;
}

JavaVM* gCodecVm;

void StartEncoder(JNIEnv* env, Codec* c) {
  env->GetJavaVM(&gCodecVm);
  EncoderCodec::EventFn events;
  if (c->async) {
    events = [c](const EncoderCodec::Event& e) {  // (on VideoToolbox's thread, too)
      JNIEnv* env = nullptr;
      bool attached = false;
      if (gCodecVm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK) {
        if (gCodecVm->AttachCurrentThread(&env, nullptr) != JNI_OK) return;
        attached = true;
      }
      jobject arg = e.what == EncoderCodec::kFormat            ? c->enc->OutputFormat(env)
                    : e.what == EncoderCodec::kOutputAvailable ? BufferInfo(env, 0, e.size, e.pts, e.flags) : nullptr;
      if (!env->ExceptionCheck()) Post(env, c, e.what, e.index, arg);
      if (attached) gCodecVm->DetachCurrentThread();
    };
  }
  c->enc->Start(std::move(events));
}

void cs_start(JNIEnv* env, jobject thiz) {
  Codec* c = GetCodec(env, thiz);
  MLOG("codec start %p", c);
  if (!c) return;
  if (c->enc) {
    StartEncoder(env, c);
    return;
  }
  if (!c->dec && !c->vdec && !c->raw) {
    Throw(env, "java/lang/IllegalStateException", "not configured");
    return;
  }
  std::vector<int> avail;
  {
    std::lock_guard<std::mutex> g(c->lock);
    c->started = true;
    for (int i = 0; i < kNumInput; i++) if (c->inFree[i]) avail.push_back(i);
  }
  if (c->async) for (int i : avail) Post(env, c, CB_INPUT_AVAILABLE, i, nullptr);
}

void ResetQueues(Codec* c) {
  std::fill(std::begin(c->inFree), std::end(c->inFree), true);
  std::fill(std::begin(c->outFree), std::end(c->outFree), true);
  c->heldInputs.clear();
  for (const Codec::Ready& r : c->ready) c->formatPending |= r.format;
  c->ready.clear();
  c->pending.clear();
  c->pendingAt = 0;
  c->pendingEos = false;
  c->eosQueued = false;
  c->DropFrames();
  if (c->vdec) c->vdec->Flush();
}

void cs_stop(JNIEnv* env, jobject thiz) {
  Codec* c = GetCodec(env, thiz);
  if (!c) return;
  if (c->enc) {
    c->enc->Stop();
    return;
  }
  std::lock_guard<std::mutex> g(c->lock);
  c->started = false;
  ResetQueues(c);
  if (c->dec) c->dec->Flush();
}
void cs_reset(JNIEnv* env, jobject thiz) {
  cs_stop(env, thiz);
  if (Codec* c = GetCodec(env, thiz)) {
    c->dec.reset();
    c->raw = false;
    c->vdec.reset();
    c->enc.reset();
  }
}

void cs_flush(JNIEnv* env, jobject thiz) {
  Codec* c = GetCodec(env, thiz);
  if (!c) return;
  if (c->enc) {
    c->enc->Flush();
    return;
  }
  std::vector<int> avail;
  {
    std::lock_guard<std::mutex> g(c->lock);
    ResetQueues(c);
    if (c->dec) c->dec->Flush();
    for (int i = 0; i < kNumInput; i++) avail.push_back(i);
  }
  // (async: buffers come back after start(), which apps call after flush)
}

// Decoding is done when input is queued, so only another thread can bring what `ready` looks for:
// a short wait, that keeps apps' loops from spinning, whatever they ask for.
template <typename F>
void WaitFor(Codec* c, std::unique_lock<std::mutex>& g, int64_t timeoutUs, F ready) {
  if (ready() || timeoutUs == 0) return;
  c->changed.wait_for(g, std::chrono::microseconds(timeoutUs < 0 ? 10000 : std::min<int64_t>(timeoutUs, 10000)), ready);
}

jint cs_dequeueInput(JNIEnv* env, jobject thiz, jlong timeoutUs) {
  Codec* c = GetCodec(env, thiz);
  MLOG("codec dequeueInput %p timeout=%lld", c, (long long)timeoutUs);
  if (!c) return INFO_TRY_AGAIN_LATER;
  if (c->enc) {
    if (c->enc->started() && !c->enc->hasSurface()) return c->enc->DequeueInput(timeoutUs);
    Throw(env, "java/lang/IllegalStateException", c->enc->hasSurface() ? "the input is a Surface" : "not started");
    return INFO_TRY_AGAIN_LATER;
  }
  std::unique_lock<std::mutex> g(c->lock);
  if (!c->started) {
    Throw(env, "java/lang/IllegalStateException", "not started");
    return INFO_TRY_AGAIN_LATER;
  }
  if (c->eosQueued) return INFO_TRY_AGAIN_LATER;
  // Input is consumed when queued: there is none only while the outputs are full.
  int found = INFO_TRY_AGAIN_LATER;
  WaitFor(c, g, timeoutUs, [&] {
    for (int i = 0; i < kNumInput && found < 0; i++) if (c->inFree[i]) found = i;
    return found >= 0;
  });
  if (found >= 0) c->inFree[found] = false;
  return found;
}

void QueueInput(JNIEnv* env, Codec* c, int index, int offset, int size, int64_t pts, int flags) {
  bool inputBack = false;
  {
    std::lock_guard<std::mutex> g(c->lock);
    if (index < 0 || index >= kNumInput || offset < 0 || size < 0 || (size_t)offset + size > c->in[index].size()) {
      Throw(env, "java/lang/IllegalArgumentException", "bad input buffer");
      return;
    }
    if (c->vdec) {
      if (size > 0) c->vdec->Decode(c->in[index].data() + offset, (size_t)size, pts);
      if (flags & FLAG_END_OF_STREAM) {
        c->vdec->Drain();
        c->pendingEos = true;
        c->eosQueued = true;
        c->pendingPts = pts;
      }
    } else {
      if (size > 0 && c->Waiting() == 0 && !(c->dec && c->dec->Holds())) {  // (some may be kept back as padding)
        c->pendingPts = pts - Scale(int64_t((c->pending.size() - c->pendingAt) / c->bytesPerFrame()), 1000000, c->rate());
      }
      const uint8_t* data = c->in[index].data() + offset;
      std::vector<float> pcm;
      const int rate = c->rate(), channels = c->channels();
      if (c->raw) {
        c->pending.insert(c->pending.end(), data, data + size);
      } else if (!(flags & FLAG_CODEC_CONFIG) && size > 0) {
        c->dec->Decode(data, (size_t)size, &pcm);
      }
      const bool last = flags & FLAG_END_OF_STREAM;
      if (last && c->dec) c->dec->Finish(&pcm);
      if (c->rate() != rate || c->channels() != channels) {  // the decoder knows better now, or the stream changed
        c->pending.clear();
        c->pendingAt = 0;
        c->formatPending = true;
      }
      Append(c, pcm);
      if (c->delay > 0 && c->pending.size() > c->pendingAt) {
        const size_t all = c->InBytes(c->delay), n = std::min(all, c->pending.size() - c->pendingAt);
        c->pendingAt += n;
        c->pendingPts += Scale(int64_t(n / c->bytesPerFrame()), 1000000, c->rate());
        c->delay -= n == all ? c->delay : Scale(c->delay, int64_t(n), int64_t(all));
      }
      if (last) {
        c->pending.resize(c->pendingAt + c->Waiting());
        c->pendingEos = true;
        c->eosQueued = true;
      }
    }
    Fill(c);
    c->inFree[index] = c->eosQueued || !c->Full();
    inputBack = !c->eosQueued && c->inFree[index];
    if (!c->inFree[index]) c->heldInputs.push_back(index);  // back once the app takes outputs (cs_releaseOutput)
  }
  if (c->async) {
    PostOutputs(env, c);
  } else {
    c->changed.notify_all();
  }
  if (c->async && inputBack) {
    {
      std::lock_guard<std::mutex> g(c->lock);
      c->inFree[index] = false;
    }
    Post(env, c, CB_INPUT_AVAILABLE, index, nullptr);
  }
}

void cs_queueInput(JNIEnv* env, jobject thiz, jint index, jint offset, jint size, jlong pts, jint flags) {
  Codec* c = GetCodec(env, thiz);
  if (!c) return;
  if (c->enc) {
    if (!c->enc->started()) Throw(env, "java/lang/IllegalStateException", "not started");
    else if (offset < 0 || size < 0 || !c->enc->QueueInput(index, (size_t)offset, (size_t)size, pts, flags))
      Throw(env, "java/lang/IllegalArgumentException", "bad input buffer");
    return;
  }
  if (!c->started) {
    Throw(env, "java/lang/IllegalStateException", "not started");
    return;
  }
  QueueInput(env, c, index, offset, size, pts, flags);
}
void cs_queueSecureInput(JNIEnv* env, jobject, jint, jint, jobject, jlong, jint) {
  Throw(env, "android/media/MediaCodec$CryptoException", "no secure codecs");
}

void DropBufferCache(JNIEnv* env, jobject* buffers) {
  if (*buffers) env->DeleteGlobalRef(*buffers);
  *buffers = nullptr;
}

jint cs_dequeueOutput(JNIEnv* env, jobject thiz, jobject info, jlong timeoutUs) {
  Codec* c = GetCodec(env, thiz);
  MLOG("codec dequeueOutput %p timeout=%lld", c, (long long)timeoutUs);
  if (!c) return INFO_TRY_AGAIN_LATER;
  auto give = [&](size_t size, int64_t pts, int flags) {
    jclass bi = env->GetObjectClass(info);
    env->CallVoidMethod(info, env->GetMethodID(bi, "set", "(IIJI)V"), 0, (jint)size, (jlong)pts, (jint)flags);
    env->DeleteLocalRef(bi);
  };
  if (c->enc) {
    if (!c->enc->started()) {
      Throw(env, "java/lang/IllegalStateException", "not started");
      return INFO_TRY_AGAIN_LATER;
    }
    EncoderCodec::Event e;
    int r = c->enc->DequeueOutput(timeoutUs, &e);
    if (r >= 0) give(e.size, e.pts, e.flags);
    if (r == INFO_OUTPUT_BUFFERS_CHANGED) DropBufferCache(env, &c->outBufs);
    return r;
  }
  std::unique_lock<std::mutex> g(c->lock);
  if (!c->started) {
    Throw(env, "java/lang/IllegalStateException", "not started");
    return INFO_TRY_AGAIN_LATER;
  }
  WaitFor(c, g, timeoutUs, [&] {
    if (c->ready.empty()) Fill(c);
    return !c->ready.empty();
  });
  if (!c->ready.empty() && std::exchange(c->ready.front().format, false)) return INFO_OUTPUT_FORMAT_CHANGED;
  if (c->buffersChanged) {
    c->buffersChanged = false;
    DropBufferCache(env, &c->outBufs);
    return INFO_OUTPUT_BUFFERS_CHANGED;
  }
  if (c->ready.empty()) return INFO_TRY_AGAIN_LATER;
  Codec::Ready r = c->ready.front();
  c->ready.pop_front();
  give(r.size, r.pts, r.flags);
  return r.index;
}

CVPixelBufferRef ToRgb(CVPixelBufferRef in) {  // (takes `in`)
  CVPixelBufferRef out = nullptr;
  NSDictionary* attrs = @{(id)kCVPixelBufferIOSurfacePropertiesKey : @{}, (id)kCVPixelBufferMetalCompatibilityKey : @YES};
  CVPixelBufferCreate(nullptr, CVPixelBufferGetWidth(in), CVPixelBufferGetHeight(in), kCVPixelFormatType_32BGRA,
                      (__bridge CFDictionaryRef)attrs, &out);
  FrameConverter converter;
  bool ok = out && converter.Into(in, out);
  CVPixelBufferRelease(in);
  if (!ok && out) CVPixelBufferRelease(out);
  return ok ? out : nullptr;
}

void cs_enableRendered(JNIEnv* env, jobject thiz, jboolean on) {
  Codec* c = GetCodec(env, thiz);
  if (!c) return;
  std::lock_guard<std::mutex> g(c->lock);
  c->tellRendered = on;
}

void cs_releaseOutput(JNIEnv* env, jobject thiz, jint index, jboolean render, jboolean atTime, jlong timeNs) {
  Codec* c = GetCodec(env, thiz);
  if (!c) return;
  if (c->enc) {
    c->enc->ReleaseOutput(index);
    return;
  }
  std::vector<int> resumed;  // held input buffers given back
  CVPixelBufferRef show = nullptr;
  int64_t surface = 0, timestampNs = 0, ptsUs = 0;
  int rotation = 0;
  bool tell = false;
  {
    std::lock_guard<std::mutex> g(c->lock);
    if (index < 0 || index >= kNumOutput) return;
    c->outFree[index] = true;
    if (c->vdec) {
      if (render && c->surface && c->frame[index]) {
        show = c->frame[index];
        surface = c->surface;
        ptsUs = c->framePts[index];
        timestampNs = atTime ? timeNs : ptsUs * 1000;
        rotation = c->rotation;
        tell = c->tellRendered;
      } else if (c->frame[index]) {
        CVPixelBufferRelease(c->frame[index]);
      }
      c->frame[index] = nullptr;
    }
    Fill(c);  // with what waited for this buffer
    if (!c->heldInputs.empty() && !c->Full()) {
      resumed.swap(c->heldInputs);
      if (!c->async) for (int i : resumed) c->inFree[i] = true;  // (async: posted below)
    }
    c->changed.notify_all();
  }
  if (show) {
    if (CVPixelBufferGetPixelFormatType(show) != kCVPixelFormatType_32BGRA && !TakesYuv(surface)) {
      show = ToRgb(show);  // (setOutputSurface, after an ImageReader's)
    }
    if (show) PostToSurface(surface, show, rotation, timestampNs);
    CVPixelBufferRelease(show);
    if (tell && c->self) {
      JMap m(env);
      m.PutLong("0-media-time-us", ptsUs);
      m.PutLong("0-system-nano", (int64_t)clock_gettime_nsec_np(CLOCK_UPTIME_RAW));
      env->CallVoidMethod(c->self, gPostEvent, EVENT_FRAME_RENDERED, 0, 0, m.get());
    }
  }
  if (c->async) {
    PostOutputs(env, c);
    for (int i : resumed) Post(env, c, CB_INPUT_AVAILABLE, i, nullptr);
  }
}

void cs_setSurface(JNIEnv* env, jobject thiz, jobject surface) {  // MediaCodec.setOutputSurface
  Codec* c = GetCodec(env, thiz);
  if (!c) return;
  std::lock_guard<std::mutex> g(c->lock);
  c->surface = SurfaceNative(env, surface);
}
void cs_setVideoScalingMode(JNIEnv*, jobject, jint) {}

jobject MakeView(JNIEnv* env, uint8_t* data, size_t size) {
  jobject buf = env->NewDirectByteBuffer(data, (jlong)size);
  jclass bo = env->FindClass("java/nio/ByteOrder");
  jobject native = env->CallStaticObjectMethod(bo, env->GetStaticMethodID(bo, "nativeOrder", "()Ljava/nio/ByteOrder;"));
  jclass bbc = env->FindClass("java/nio/ByteBuffer");
  jobject r = env->CallObjectMethod(buf, env->GetMethodID(bbc, "order", "(Ljava/nio/ByteOrder;)Ljava/nio/ByteBuffer;"), native);
  if (r) env->DeleteLocalRef(r);
  env->DeleteLocalRef(native);
  env->DeleteLocalRef(bo);
  env->DeleteLocalRef(bbc);
  return buf;
}

jobject cs_getBuffer(JNIEnv* env, jobject thiz, jboolean input, jint index) {
  Codec* c = GetCodec(env, thiz);
  if (!c) return nullptr;
  if (index < 0 || index >= (input ? kNumInput : kNumOutput)) return nullptr;
  // On a Surface, video frames stay in the decoder's pixel buffers: as on Android there is no
  // output ByteBuffer (players then size nothing by the frame's bytes).
  if (!input && c->vdec && c->surface) return nullptr;
  jobject buf;
  if (c->enc) {
    EncoderCodec::Buffer* b = input ? c->enc->input(index) : c->enc->output(index);
    if (!b) return nullptr;
    buf = MakeView(env, b->data, b->capacity);
  } else {
    Bytes& b = input ? c->in[index] : c->out[index];
    buf = MakeView(env, b.data(), b.size());
  }
  if (!input) {  // the valid part: [0, size)
    size_t size;
    if (c->enc) {
      size = c->enc->output(index)->size;
    } else {
      std::lock_guard<std::mutex> g(c->lock);
      size = c->outSize[index];
    }
    jclass bbc = env->FindClass("java/nio/Buffer");
    jobject r = env->CallObjectMethod(buf, env->GetMethodID(bbc, "limit", "(I)Ljava/nio/Buffer;"), (jint)size);
    if (r) env->DeleteLocalRef(r);
    env->DeleteLocalRef(bbc);
  }
  return buf;
}

jobjectArray cs_getBuffers(JNIEnv* env, jobject thiz, jboolean input) {
  Codec* c = GetCodec(env, thiz);
  if (!c) return nullptr;
  if (!input && c->vdec && c->surface) {  // (see cs_getBuffer) an array of nulls
    jclass bbc = env->FindClass("java/nio/ByteBuffer");
    jobjectArray a = env->NewObjectArray(kNumOutput, bbc, nullptr);
    env->DeleteLocalRef(bbc);
    return a;
  }
  jobject& cache = input ? c->inBufs : c->outBufs;
  if (!cache) {
    int n = input ? kNumInput : kNumOutput;
    jclass bbc = env->FindClass("java/nio/ByteBuffer");
    jobjectArray a = env->NewObjectArray(n, bbc, nullptr);
    for (int i = 0; i < n; i++) {
      EncoderCodec::Buffer* b = !c->enc ? nullptr : input ? c->enc->input(i) : c->enc->output(i);
      if (c->enc && !b) continue;  // (the input is a Surface)
      Bytes& own = input ? c->in[i] : c->out[i];
      jobject v = b ? MakeView(env, b->data, b->capacity) : MakeView(env, own.data(), own.size());
      env->SetObjectArrayElement(a, i, v);
      env->DeleteLocalRef(v);
    }
    cache = env->NewGlobalRef(a);
    env->DeleteLocalRef(a);
    env->DeleteLocalRef(bbc);
  }
  return static_cast<jobjectArray>(env->NewLocalRef(cache));
}

jobject cs_getOutputFormat(JNIEnv* env, jobject thiz, jint) {
  Codec* c = GetCodec(env, thiz);
  if (!c) return nullptr;
  return c->enc ? c->enc->OutputFormat(env) : OutputFormatMap(env, c);
}

/// MediaCodec.getInputImage / getOutputImage: the buffer's 4:2:0 planes (a MediaCodec.MediaImage).
jobject cs_getImage(JNIEnv* env, jobject thiz, jboolean input, jint index) {
  Codec* c = GetCodec(env, thiz);
  if (!c) return nullptr;
  uint8_t* data;
  int w, h;
  bool planar;
  int64_t pts = 0;
  if (c->enc) {
    EncoderCodec::Buffer* b = input && c->enc->video() ? c->enc->input(index) : nullptr;
    if (!b) return nullptr;
    data = b->data;
    w = c->enc->width();
    h = c->enc->height();
    planar = c->enc->planar();
  } else {
    if (input || !c->vdec || c->surface || index < 0 || index >= kNumOutput) return nullptr;
    std::lock_guard<std::mutex> g(c->lock);
    w = c->vdec->width;
    h = c->vdec->height;
    if (!c->frame[index] || c->out[index].size() < YuvSize(w, h)) return nullptr;
    data = c->out[index].data();
    planar = c->planar;
    pts = c->framePts[index];
  }
  const uint32_t cw = uint32_t(w + 1) / 2, ch = uint32_t(h + 1) / 2, luma = uint32_t(w) * uint32_t(h);
  // struct MediaImage2: type YUV, planes, width, height, bits (allocated), then for each of (up to)
  // four planes: offset, column and row increments, horizontal and vertical subsampling.
  const uint32_t info[26] = {
      1, 3, uint32_t(w), uint32_t(h), 8, 8,
      0, 1, uint32_t(w), 1, 1,
      luma, planar ? 1u : 2u, planar ? cw : cw * 2, 2, 2,
      planar ? luma + cw * ch : luma + 1, planar ? 1u : 2u, planar ? cw : cw * 2, 2, 2,
  };
  Bytes infoBytes(reinterpret_cast<const uint8_t*>(info), reinterpret_cast<const uint8_t*>(info) + sizeof info);
  jobject jinfo = NewDirect(env, infoBytes);
  jclass bo = env->FindClass("java/nio/ByteOrder"), bb = env->FindClass("java/nio/ByteBuffer");
  jobject native = env->CallStaticObjectMethod(bo, env->GetStaticMethodID(bo, "nativeOrder", "()Ljava/nio/ByteOrder;"));
  env->CallObjectMethod(jinfo, env->GetMethodID(bb, "order", "(Ljava/nio/ByteOrder;)Ljava/nio/ByteBuffer;"), native);
  jobject buffer = MakeView(env, data, YuvSize(w, h));
  jclass image = env->FindClass("android/media/MediaCodec$MediaImage");
  return env->NewObject(image, env->GetMethodID(image, "<init>", "(Ljava/nio/ByteBuffer;Ljava/nio/ByteBuffer;ZJIILandroid/graphics/Rect;)V"),
                        buffer, jinfo, jboolean(!input), jlong(pts), 0, 0, nullptr);
}

template <typename F>
F Host(const char* name) {  // (the surface functions live in libandroid_runtime)
  return reinterpret_cast<F>(dlsym(RTLD_DEFAULT, name));
}

jobject cs_createInputSurface(JNIEnv* env, jobject thiz) {
  Codec* c = GetCodec(env, thiz);
  if (!c) return nullptr;
  int64_t s = c->enc && !c->enc->started() ? c->enc->CreateInputSurface() : 0;
  auto toJava = Host<decltype(&andropkg_surface_to_java)>("andropkg_surface_to_java");
  if (s && toJava) return toJava(env, s);
  Throw(env, "java/lang/IllegalStateException", "no input Surface in this state");
  return nullptr;
}

void cs_setInputSurface(JNIEnv* env, jobject thiz, jobject surface) {
  Codec* c = GetCodec(env, thiz);
  if (!c) return;
  if (!c->enc || c->enc->started() || !c->enc->SetInputSurface(SurfaceNative(env, surface)))
    Throw(env, "java/lang/IllegalStateException", "no input Surface in this state");
}

jobject cs_createPersistentSurface(JNIEnv* env, jclass) {
  auto create = Host<decltype(&andropkg_surface_create_consumer)>("andropkg_surface_create_consumer");
  if (!create) return nullptr;
  jclass c = env->FindClass("android/media/MediaCodec$PersistentSurface");
  jobject r = env->NewObject(c, env->GetMethodID(c, "<init>", "()V"));
  if (!r) return nullptr;
  SurfaceNative(env, r);  // (gSurfaceNative)
  int64_t s = create(1, 1, 0x22 /* PRIVATE */, 0, 1 << 16 /* USAGE_VIDEO_ENCODE */, nullptr, nullptr);
  env->SetLongField(r, gSurfaceNative, s);
  env->SetLongField(r, env->GetFieldID(c, "mPersistentObject", "J"), s);
  return r;
}

void cs_releasePersistentSurface(JNIEnv* env, jclass, jobject surface) {
  auto detach = Host<decltype(&andropkg_surface_detach_consumer)>("andropkg_surface_detach_consumer");
  int64_t s = SurfaceNative(env, surface);
  if (s && detach) detach(s);
}
jobject cs_getFormat(JNIEnv* env, jobject thiz, jboolean input) {
  Codec* c = GetCodec(env, thiz);
  if (!c) return nullptr;
  if (c->enc) return input ? c->enc->InputFormat(env) : c->enc->OutputFormat(env);
  if (!input) return OutputFormatMap(env, c);
  JMap m(env);
  m.PutString("mime", CodecAt(c->desc).mime);
  if (c->vdec) {
    m.PutInt("width", c->vdec->width);
    m.PutInt("height", c->vdec->height);
    m.PutInt("max-input-size", (int)c->in[0].size());
    return m.get();
  }
  m.PutInt("sample-rate", c->dec ? c->dec->rate : 44100);
  m.PutInt("channel-count", c->dec ? c->dec->channels : 2);
  m.PutInt("max-input-size", (int)c->in[0].size());
  return m.get();
}

jobject cs_getMetrics(JNIEnv* env, jobject thiz) {
  Codec* c = GetCodec(env, thiz);
  if (!c) return nullptr;
  const CodecDesc& d = CodecAt(c->desc);
  Metrics m(env);
  m.Put("android.media.mediacodec.codec", d.name);
  m.Put("android.media.mediacodec.mime", d.mime);
  m.Put("android.media.mediacodec.mode", IsVideo(c->desc) ? "video" : "audio");
  m.Put("android.media.mediacodec.encoder", d.encoder ? 1 : 0);
  m.Put("android.media.mediacodec.secure", 0);
  if (c->vdec) {
    m.Put("android.media.mediacodec.width", c->vdec->width);
    m.Put("android.media.mediacodec.height", c->vdec->height);
    m.Put("android.media.mediacodec.rotation", c->rotation);
  }
  return m.get();
}

jstring cs_getCanonicalName(JNIEnv* env, jobject thiz) {
  Codec* c = GetCodec(env, thiz);
  return c ? env->NewStringUTF(CodecAt(c->desc).name) : nullptr;
}
void cs_setParameters(JNIEnv* env, jobject thiz, jobjectArray keys, jobjectArray values) {
  Codec* c = GetCodec(env, thiz);
  if (c && c->enc) c->enc->SetParameters(Format::From(env, keys, values));
}
void cs_signalEos(JNIEnv* env, jobject thiz) {
  Codec* c = GetCodec(env, thiz);
  if (c && (!c->enc || !c->enc->SignalEndOfInput())) Throw(env, "java/lang/IllegalStateException", "no input surface");
}

// ---- MediaCodecList / MediaCodecInfo ---------------------------------------------------------
jobject Capabilities(JNIEnv* env, int i) {
  jclass pl = env->FindClass("android/media/MediaCodecInfo$CodecProfileLevel");
  jobjectArray levels;
  jintArray colors;
  JMap def(env);
  def.PutString("mime", CodecAt(i).mime);
  JMap caps(env);
  const bool encoder = CodecAt(i).encoder;
  if (IsVideo(i)) {
    // What VideoToolbox decodes on iPhones: AVC Baseline/Main/High (level 5.2), HEVC Main/Main10 (5.1), VP9's
    // profiles 0 and 2 (5.1), AV1 Main with 8 and 10 bits (5.1).
    const std::string mime = CodecAt(i).mime;
    std::vector<std::pair<int, int>> pls;
    if (mime == "video/avc") pls = {{1, 0x10000}, {2, 0x10000}, {8, 0x10000}};
    if (mime == "video/hevc") pls = {{1, 0x10000}, {2, 0x10000}};
    if (mime == "video/x-vnd.on2.vp9") pls = {{1, 0x200}, {4, 0x200}};
    if (mime == "video/av01") pls = {{1, 0x2000}, {2, 0x2000}};
    if (encoder && mime == "video/hevc") pls = {{1, 0x10000}};  // (8-bit input)
    if (encoder && mime == "video/avc") pls.push_back({0x10000, 0x10000});  // ConstrainedBaseline
    levels = env->NewObjectArray((jsize)pls.size(), pl, nullptr);
    jmethodID ctor = env->GetMethodID(pl, "<init>", "()V");
    jfieldID fp = env->GetFieldID(pl, "profile", "I"), fl = env->GetFieldID(pl, "level", "I");
    for (size_t k = 0; k < pls.size(); k++) {
      jobject o = env->NewObject(pl, ctor);
      env->SetIntField(o, fp, pls[k].first);
      env->SetIntField(o, fl, pls[k].second);
      env->SetObjectArrayElement(levels, (jsize)k, o);
      env->DeleteLocalRef(o);
    }
    jint fmts[] = {0x7F420888, 0x7F000789, 21, 19};  // YUV420Flexible, Surface, SemiPlanar, Planar
    colors = env->NewIntArray(4);
    env->SetIntArrayRegion(colors, 0, 4, fmts);
    caps.PutString("size-range", encoder ? "16x16-4096x4096" : "2x2-4096x4096");
    caps.PutString("alignment", "2x2");
    caps.PutString("block-size", "16x16");
    caps.PutString("blocks-per-second-range", "1-1958400");
    caps.PutString("frame-rate-range", "1-240");
    caps.PutString("bitrate-range", "1-240000000");
    if (encoder) {
      caps.PutString("feature-bitrate-modes", "VBR,CBR,CQ");
      caps.PutString("quality-range", "1-100");
      caps.PutString("quality-default", "80");
    } else {
      caps.PutInt("feature-adaptive-playback", 1);  // features are Integers (CodecCapabilities)
    }
  } else if (encoder) {
    bool aac = strcmp(CodecAt(i).mime, "audio/mp4a-latm") == 0;
    levels = env->NewObjectArray(aac ? 1 : 0, pl, nullptr);
    if (aac) {
      jobject o = env->NewObject(pl, env->GetMethodID(pl, "<init>", "()V"));
      env->SetIntField(o, env->GetFieldID(pl, "profile", "I"), 2);  // AACObjectLC
      env->SetObjectArrayElement(levels, 0, o);
      env->DeleteLocalRef(o);
    }
    colors = env->NewIntArray(0);
    caps.PutString("max-channel-count", "2");
    caps.PutString("sample-rate-ranges", aac ? "8000,11025,12000,16000,22050,24000,32000,44100,48000" : "8000,12000,16000,24000,48000");
    caps.PutString("bitrate-range", aac ? "8000-320000" : "6000-510000");
    caps.PutString("feature-bitrate-modes", "VBR,CBR");
  } else {
    const std::string mime = CodecAt(i).mime;
    const bool telephone = mime == "audio/3gpp" || mime == "audio/amr-wb";
    std::vector<int> profiles;
    if (mime == "audio/mp4a-latm") profiles = {2, 5, 29, 23, 39, 42};  // LC, HE, HE v2, LD, ELD, xHE
    levels = env->NewObjectArray((jsize)profiles.size(), pl, nullptr);
    for (size_t k = 0; k < profiles.size(); k++) {
      jobject o = env->NewObject(pl, env->GetMethodID(pl, "<init>", "()V"));
      env->SetIntField(o, env->GetFieldID(pl, "profile", "I"), profiles[k]);
      env->SetObjectArrayElement(levels, (jsize)k, o);
      env->DeleteLocalRef(o);
    }
    colors = env->NewIntArray(0);
    caps.PutString("max-channel-count", telephone ? "1" : "8");
    caps.PutString("sample-rate-ranges", mime == "audio/3gpp" ? "8000" : mime == "audio/amr-wb" ? "16000" : "7350-192000");
    caps.PutString("bitrate-range", telephone ? "4750-23850" : "8000-9216000");
  }
  jclass cc = env->FindClass("android/media/MediaCodecInfo$CodecCapabilities");
  jobject r = env->NewObject(cc,
                             env->GetMethodID(cc, "<init>",
                                              "([Landroid/media/MediaCodecInfo$CodecProfileLevel;[IZLjava/util/Map;Ljava/util/Map;)V"),
                             levels, colors, jboolean(encoder), def.get(), caps.get());
  env->DeleteLocalRef(cc);
  env->DeleteLocalRef(pl);
  return r;
}

// ANDROPKG_TEST_NO_CODECS: an empty MediaCodecList (debugging apps that choose formats by it).
jint cl_count(JNIEnv* env, jclass) {
  MLOG("codec list queried");
  if (MediaTrace()) {  // who asks (Thread.dumpStack() prints to stderr)
    jclass t = env->FindClass("java/lang/Thread");
    env->CallStaticVoidMethod(t, env->GetStaticMethodID(t, "dumpStack", "()V"));
    env->ExceptionClear();
  }
  return getenv("ANDROPKG_TEST_NO_CODECS") ? 0 : NumCodecs();
}
jstring cl_name(JNIEnv* env, jclass, jint i) { return i >= 0 && i < NumCodecs() ? env->NewStringUTF(CodecAt(i).name) : nullptr; }
// MediaCodecInfo's flags: encoder (1); hardware accelerated (8: VideoToolbox) or software only (4).
int Attributes(int i) { return (CodecAt(i).encoder ? 1 : 0) | (IsVideo(i) ? 8 : 4); }
jint cl_attributes(JNIEnv*, jclass, jint i) { return i >= 0 && i < NumCodecs() ? Attributes(i) : 0; }
jobjectArray cl_types(JNIEnv* env, jclass, jint i) {
  if (i < 0 || i >= NumCodecs()) return nullptr;
  jobjectArray a = env->NewObjectArray(1, env->FindClass("java/lang/String"), nullptr);
  env->SetObjectArrayElement(a, 0, env->NewStringUTF(CodecAt(i).mime));
  return a;
}
jobject cl_caps(JNIEnv* env, jclass, jint i, jstring) { return i >= 0 && i < NumCodecs() ? Capabilities(env, i) : nullptr; }
jint cl_find(JNIEnv* env, jclass, jstring name) { return CodecByName(Str(env, name)); }
jobject cl_global(JNIEnv* env, jclass) { return JMap(env).get(); }

jobject cs_getOwnCodecInfo(JNIEnv* env, jobject thiz) {
  Codec* c = GetCodec(env, thiz);
  if (!c) return nullptr;
  jclass cc = env->FindClass("android/media/MediaCodecInfo$CodecCapabilities");
  jobjectArray caps = env->NewObjectArray(1, cc, nullptr);
  jobject cap = Capabilities(env, c->desc);
  env->SetObjectArrayElement(caps, 0, cap);
  jclass ci = env->FindClass("android/media/MediaCodecInfo");
  jstring name = env->NewStringUTF(CodecAt(c->desc).name);
  return env->NewObject(ci, env->GetMethodID(ci, "<init>", "(Ljava/lang/String;Ljava/lang/String;I[Landroid/media/MediaCodecInfo$CodecCapabilities;)V"),
                        name, name, Attributes(c->desc), caps);
}

#define M(n, s, f) {n, s, reinterpret_cast<void*>(f)}

}  // namespace

namespace andropkg_media {

void RegisterCodecs(JNIEnv* env) {
  // Field and method IDs are looked up on first use (EnsureIds), not here: GetFieldID would
  // initialize MediaCodec/MediaExtractor, whose static initializers load this very library;
  // with one thread loading it from MediaCodec.<clinit> and another in MediaExtractor.<clinit>,
  // each waited for the other.
  if (env->ExceptionCheck()) {
    env->ExceptionDescribe();
    env->ExceptionClear();
    return;
  }
  static const JNINativeMethod kCodec[] = {
      M("native_init", "()V", cs_init),
      M("native_setup", "(Ljava/lang/String;ZZII)V", cs_setup),
      M("native_release", "()V", cs_release),
      M("native_finalize", "()V", cs_finalize),
      M("native_reset", "()V", cs_reset),
      M("native_configure",
        "([Ljava/lang/String;[Ljava/lang/Object;Landroid/view/Surface;Landroid/media/MediaCrypto;Landroid/os/IHwBinder;I)V",
        cs_configure),
      M("native_setCallback", "(Landroid/media/MediaCodec$Callback;)V", cs_setCallback),
      M("native_start", "()V", cs_start),
      M("native_stop", "()V", cs_stop),
      M("native_flush", "()V", cs_flush),
      M("native_enableOnFrameRenderedListener", "(Z)V", cs_enableRendered),
      M("native_dequeueInputBuffer", "(J)I", cs_dequeueInput),
      M("native_queueInputBuffer", "(IIIJI)V", cs_queueInput),
      M("native_queueSecureInputBuffer", "(IILandroid/media/MediaCodec$CryptoInfo;JI)V", cs_queueSecureInput),
      M("native_dequeueOutputBuffer", "(Landroid/media/MediaCodec$BufferInfo;J)I", cs_dequeueOutput),
      M("releaseOutputBuffer", "(IZZJ)V", cs_releaseOutput),
      M("getBuffer", "(ZI)Ljava/nio/ByteBuffer;", cs_getBuffer),
      M("getBuffers", "(Z)[Ljava/nio/ByteBuffer;", cs_getBuffers),
      M("getOutputFormatNative", "(I)Ljava/util/Map;", cs_getOutputFormat),
      M("getFormatNative", "(Z)Ljava/util/Map;", cs_getFormat),
      M("getCanonicalName", "()Ljava/lang/String;", cs_getCanonicalName),
      M("native_getMetrics", "()Landroid/os/PersistableBundle;", cs_getMetrics),
      M("getOwnCodecInfo", "()Landroid/media/MediaCodecInfo;", cs_getOwnCodecInfo),
      M("setParameters", "([Ljava/lang/String;[Ljava/lang/Object;)V", cs_setParameters),
      M("signalEndOfInputStream", "()V", cs_signalEos),
      M("getImage", "(ZI)Landroid/media/Image;", cs_getImage),
      M("createInputSurface", "()Landroid/view/Surface;", cs_createInputSurface),
      M("native_setInputSurface", "(Landroid/view/Surface;)V", cs_setInputSurface),
      M("native_createPersistentInputSurface", "()Landroid/media/MediaCodec$PersistentSurface;", cs_createPersistentSurface),
      M("native_releasePersistentInputSurface", "(Landroid/view/Surface;)V", cs_releasePersistentSurface),
      M("native_setSurface", "(Landroid/view/Surface;)V", cs_setSurface),
      M("setVideoScalingMode", "(I)V", cs_setVideoScalingMode),
  };
  RegisterDeclared(env, "android/media/MediaCodec", kCodec, sizeof kCodec / sizeof *kCodec);
  static const JNINativeMethod kList[] = {
      M("native_init", "()V", cs_init),
      M("native_getCodecCount", "()I", cl_count),
      M("getCodecName", "(I)Ljava/lang/String;", cl_name),
      M("getCanonicalName", "(I)Ljava/lang/String;", cl_name),
      M("getAttributes", "(I)I", cl_attributes),
      M("getSupportedTypes", "(I)[Ljava/lang/String;", cl_types),
      M("getCodecCapabilities", "(ILjava/lang/String;)Landroid/media/MediaCodecInfo$CodecCapabilities;", cl_caps),
      M("findCodecByName", "(Ljava/lang/String;)I", cl_find),
      M("native_getGlobalSettings", "()Ljava/util/Map;", cl_global),
  };
  RegisterDeclared(env, "android/media/MediaCodecList", kList, sizeof kList / sizeof *kList);
  RegisterExtractor(env);
}

}  // namespace andropkg_media
