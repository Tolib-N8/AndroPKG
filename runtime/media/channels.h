// andropkg: sound of more than two channels.
//
// Android has a frame's channels in the order of the bits of its channel mask, which is WAVE's: front left and
// right, center, LFE, back left and right, ... Codecs have orders of their own (AAC and ALAC begin with the center,
// Vorbis and Opus have it second), and the iPhone's speakers and most headphones have two channels.
#pragma once
#include <AudioToolbox/AudioToolbox.h>
#include <stdint.h>

#include <vector>

namespace andropkg_media {

/// Core Audio's name of Android's order, for a stream that Core Audio has in `from`'s order (0: leave it as it is).
inline AudioChannelLayoutTag AndroidOrder(int channels, AudioChannelLayoutTag from) {
  switch (channels) {
    case 3: return kAudioChannelLayoutTag_MPEG_3_0_A;  // L R C
    case 4:                                            // with a center (L R C Cs), or the usual four
      return from == kAudioChannelLayoutTag_MPEG_4_0_B || from == kAudioChannelLayoutTag_AC3_3_1
                 ? kAudioChannelLayoutTag_MPEG_4_0_A : 0;
    case 5: return kAudioChannelLayoutTag_MPEG_5_0_A;  // L R C Ls Rs
    case 6: return kAudioChannelLayoutTag_MPEG_5_1_A;  // L R C LFE Ls Rs
    case 7: return kAudioChannelLayoutTag_MPEG_6_1_A;  // L R C LFE Ls Rs Cs
    case 8: return kAudioChannelLayoutTag_WAVE_7_1;    // L R C LFE Rls Rrs Ls Rs
  }
  return 0;
}

/// Has a converter that decodes give its channels in Android's order.
inline void UseAndroidOrder(AudioConverterRef converter, int channels) {
  if (channels < 3) return;
  UInt32 size = 0;
  AudioChannelLayoutTag from = 0;
  if (AudioConverterGetPropertyInfo(converter, kAudioConverterInputChannelLayout, &size, nullptr) == noErr && size) {
    std::vector<uint8_t> b(size);
    auto* l = reinterpret_cast<AudioChannelLayout*>(b.data());
    if (AudioConverterGetProperty(converter, kAudioConverterInputChannelLayout, &size, l) == noErr) from = l->mChannelLayoutTag;
  }
  AudioChannelLayout to = {};
  to.mChannelLayoutTag = AndroidOrder(channels, from);
  if (to.mChannelLayoutTag) AudioConverterSetProperty(converter, kAudioConverterOutputChannelLayout, sizeof to, &to);
}

/// Where each of Android's channels is in a frame of Vorbis or Opus (null: at its place).
inline const uint8_t* VorbisOrder(int channels) {
  static const uint8_t k3[] = {0, 2, 1}, k5[] = {0, 2, 1, 3, 4}, k6[] = {0, 2, 1, 5, 3, 4}, k7[] = {0, 2, 1, 6, 3, 4, 5},
                       k8[] = {0, 2, 1, 7, 5, 6, 3, 4};
  switch (channels) {
    case 3: return k3;
    case 5: return k5;
    case 6: return k6;
    case 7: return k7;
    case 8: return k8;
  }
  return nullptr;
}

/// Puts frames of Vorbis or Opus into Android's order.
inline void FromVorbisOrder(float* pcm, int frames, int channels) {
  const uint8_t* order = VorbisOrder(channels);
  if (!order) return;
  for (float* f = pcm; f < pcm + frames * channels; f += channels) {
    float in[8];
    for (int c = 0; c < channels; c++) in[c] = f[c];
    for (int c = 0; c < channels; c++) f[c] = in[order[c]];
  }
}

/// Many channels as two, as Android mixes them for a phone's speakers (audio_utils' ChannelMix): a film's voices are
/// in the center.
class StereoMix {
 public:
  /// `mask`: the channels, in the bits of Java's AudioFormat.CHANNEL_OUT_* (0: the usual ones for that many).
  explicit StereoMix(int channels, uint32_t mask = 0) : channels_(channels) {
    if (__builtin_popcount(mask) != channels) mask = Usual(channels);
    constexpr float k3dB = 0.70710678f;
    for (; mask; mask &= mask - 1) {
      switch (mask & -mask) {
        case 0x4: case 0x4000: case 0x400000: case 0x4000000: Add(1, 0); break;          // front left (top, bottom, wide)
        case 0x8: case 0x10000: case 0x1000000: case 0x8000000: Add(0, 1); break;        // front right
        case 0x40: case 0x800: case 0x20000: case 0x100000: Add(k3dB, 0); break;         // back and side left
        case 0x80: case 0x1000: case 0x80000: case 0x200000: Add(0, k3dB); break;        // back and side right
        case 0x100: Add(0.6057043f, 0.2508910f); break;                                  // front left of center
        case 0x200: Add(0.2508910f, 0.6057043f); break;                                  // front right of center
        case 0x400: case 0x40000: Add(0.5f, 0.5f); break;                                // back center
        default: Add(k3dB, k3dB); break;                                                 // center, LFE
      }
    }
    while (int(gains_.size()) < channels) Add(0.5f, 0.5f);  // (channels without a place)
  }
  int channels() const { return channels_; }
  void Frame(const float* in, float* out) const {
    float l = 0, r = 0;
    for (int c = 0; c < channels_; c++) l += in[c] * gains_[size_t(c)].left, r += in[c] * gains_[size_t(c)].right;
    out[0] = l;
    out[1] = r;
  }

 private:
  struct Gain {
    float left, right;
  };
  static uint32_t Usual(int channels) {
    switch (channels) {
      case 1: return 0x10;
      case 2: return 0xc;
      case 3: return 0x1c;
      case 4: return 0xcc;
      case 5: return 0xdc;
      case 6: return 0xfc;
      case 7: return 0x4fc;
      case 8: return 0x18fc;
      case 10: return 0xb40fc;  // 5.1.4
      case 12: return 0xb58fc;  // 7.1.4
    }
    return 0;
  }
  void Add(float left, float right) { gains_.push_back({left, right}); }
  int channels_;
  std::vector<Gain> gains_;
};

}  // namespace andropkg_media
