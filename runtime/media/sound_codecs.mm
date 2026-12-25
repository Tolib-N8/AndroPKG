// andropkg: the decoders of sound (codecs.h): Tremolo (Vorbis), libopus, Core Audio's AudioConverter, arithmetic.
#import <AudioToolbox/AudioToolbox.h>

#include <string.h>

#include <algorithm>
#include <initializer_list>
#include <utility>

#include "channels.h"
#include "codecs.h"
#include "opus.h"
#include "opus_multistream.h"
#include "video_headers.h"
#include "vorbis_headers.h"

namespace andropkg_media {
namespace {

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

}  // namespace

std::unique_ptr<Decoder> MakeDecoder(const std::string& mime) {
  // (macOS decodes AMR, iOS doesn't.)
  static const bool narrow = AmrDecoder(false).Init({}), wide = AmrDecoder(true).Init({});
  if (mime == "audio/mp4a-latm") return std::make_unique<AacDecoder>();
  if (mime == "audio/mpeg") return std::make_unique<Mp3Decoder>();
  if (mime == "audio/vorbis") return std::make_unique<VorbisDecoder>();
  if (mime == "audio/opus") return std::make_unique<OpusDecoderImpl>();
  if (mime == "audio/flac") return std::make_unique<FlacDecoder>();
  if (mime == "audio/alac") return std::make_unique<AlacDecoder>();
  if (mime == "audio/ac3") return std::make_unique<DolbyDecoder>(false);
  if (mime == "audio/eac3") return std::make_unique<DolbyDecoder>(true);
  if (mime == "audio/3gpp" && narrow) return std::make_unique<AmrDecoder>(false);
  if (mime == "audio/amr-wb" && wide) return std::make_unique<AmrDecoder>(true);
  if (mime == "audio/g711-alaw") return std::make_unique<G711Decoder>(true);
  if (mime == "audio/g711-mlaw") return std::make_unique<G711Decoder>(false);
  return nullptr;
}

}  // namespace andropkg_media
