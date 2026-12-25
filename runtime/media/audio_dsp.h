// andropkg: what the effects of audio_effects.cc do to the sound. Each processor has the state of one
// source, and works on blocks of up to kBlock frames of up to kMaxChannels channels.
#pragma once
#include <math.h>
#include <stdint.h>

#include <algorithm>
#include <array>
#include <complex>
#include <vector>

namespace andropkg_dsp {

constexpr int kMaxChannels = 8, kBlock = 64;
using Block = float[kMaxChannels][kBlock];

inline float DbToGain(float db) { return powf(10.f, db / 20.f); }

/// Second-order filters (R. Bristow-Johnson's cookbook), one state per channel.
struct Biquad {
  float b0 = 1, b1 = 0, b2 = 0, a1 = 0, a2 = 0;
  float z1[kMaxChannels] = {}, z2[kMaxChannels] = {};

  void Peak(float rate, float freq, float q, float db) {
    float a = powf(10.f, db / 40.f), w = 2 * float(M_PI) * freq / rate, alpha = sinf(w) / (2 * q), c = cosf(w);
    Set(1 + alpha * a, -2 * c, 1 - alpha * a, 1 + alpha / a, -2 * c, 1 - alpha / a);
  }

  void LowShelf(float rate, float freq, float db) {
    float a = powf(10.f, db / 40.f), w = 2 * float(M_PI) * freq / rate, c = cosf(w);
    float s = 2 * sqrtf(a) * sinf(w) / 2 * float(M_SQRT2);
    Set(a * ((a + 1) - (a - 1) * c + s), 2 * a * ((a - 1) - (a + 1) * c), a * ((a + 1) - (a - 1) * c - s),
        (a + 1) + (a - 1) * c + s, -2 * ((a - 1) + (a + 1) * c), (a + 1) + (a - 1) * c - s);
  }

  void Run(float* x, int n, int channel) {
    float s1 = z1[channel], s2 = z2[channel];
    for (int i = 0; i < n; i++) {
      float in = x[i], out = b0 * in + s1;
      s1 = b1 * in - a1 * out + s2;
      s2 = b2 * in - a2 * out;
      x[i] = out;
    }
    // (Denormals: a filter that rings out forever costs a hundred times as much.)
    z1[channel] = fabsf(s1) < 1e-20f ? 0 : s1;
    z2[channel] = fabsf(s2) < 1e-20f ? 0 : s2;
  }

 private:
  void Set(float nb0, float nb1, float nb2, float a0, float na1, float na2) {
    b0 = nb0 / a0, b1 = nb1 / a0, b2 = nb2 / a0, a1 = na1 / a0, a2 = na2 / a0;
  }
};

/// A value that follows its target in some 20 ms, so that changes are not heard as clicks.
struct Smooth {
  float now = 0, target = 0;
  bool Step() {
    if (now == target) return false;
    now += (target - now) * 0.2f;
    if (fabsf(target - now) < 0.02f) now = target;
    return true;
  }
};

/// android.media.audiofx.Equalizer: Android's five bands.
class Equalizer {
 public:
  static constexpr int kBands = 5;
  static constexpr float kCenters[kBands] = {60, 230, 910, 3600, 14000};

  explicit Equalizer(int rate) : rate_(float(rate)) {}
  void Set(const int16_t* millibel, bool first) {
    for (int b = 0; b < kBands; b++) {
      gain_[b].target = millibel[b] / 100.f;
      if (first) Tune(b);
    }
  }
  void Run(Block& x, int channels, int n) {
    for (int b = 0; b < kBands; b++) {
      if (kCenters[b] > rate_ * 0.45f) continue;
      if (gain_[b].Step()) Tune(b);
      if (gain_[b].now == 0 && gain_[b].target == 0) continue;
      for (int c = 0; c < channels; c++) band_[b].Run(x[c], n, c);
    }
  }

 private:
  void Tune(int b) { band_[b].Peak(rate_, kCenters[b], 0.96f, gain_[b].now); }
  float rate_;
  Biquad band_[kBands];
  Smooth gain_[kBands];
};

/// BassBoost: up to 15 dB below some 100 Hz.
class Bass {
 public:
  explicit Bass(int rate) : rate_(float(rate)) {}
  void Set(int strength) { gain_.target = strength * 15 / 1000.f; }
  void Run(Block& x, int channels, int n) {
    if (gain_.Step()) shelf_.LowShelf(rate_, 110, gain_.now);
    if (gain_.now == 0) return;
    for (int c = 0; c < channels; c++) shelf_.Run(x[c], n, c);
  }

 private:
  float rate_;
  Biquad shelf_;
  Smooth gain_;
};

/// Virtualizer: a wider stage. What is the same in both channels also comes a little later from
/// the sides.
class Wide {
 public:
  explicit Wide(int rate) : late_(size_t(rate) * 12 / 1000 + 1) {}
  void Set(int strength) { amount_.target = strength / 1000.f; }
  void Run(Block& x, int channels, int n) {
    amount_.Step();
    float s = amount_.now;
    if (channels < 2 || s == 0) return;
    float even = 1 / (1 + 0.35f * s);
    for (int i = 0; i < n; i++) {
      float mid = (x[0][i] + x[1][i]) / 2, side = (x[0][i] - x[1][i]) / 2;
      low_ += (late_[at_] - low_) * 0.35f;
      late_[at_] = mid;
      at_ = (at_ + 1) % late_.size();
      side = side * (1 + s) + low_ * 0.4f * s;
      x[0][i] = (mid + side) * even;
      x[1][i] = (mid - side) * even;
    }
  }

 private:
  std::vector<float> late_;
  size_t at_ = 0;
  float low_ = 0;
  Smooth amount_;
};

/// LoudnessEnhancer: louder; the limiter after the effects keeps it in range.
class Gain {
 public:
  explicit Gain(int) {}
  void Set(int millibel) { db_.target = millibel / 100.f; }
  void Run(Block& x, int channels, int n) {
    float from = DbToGain(db_.now);
    db_.Step();
    float to = DbToGain(db_.now);
    for (int c = 0; c < channels; c++) {
      for (int i = 0; i < n; i++) x[c][i] *= from + (to - from) * float(i + 1) / float(n);
    }
  }

 private:
  Smooth db_;
};

/// What android.media.audiofx.EnvironmentalReverb sets (levels in millibels, times in ms, ratios in
/// permille); also OpenSL ES's I3DL2 presets.
struct ReverbSettings {
  int16_t room = -6000, room_hf = 0;
  int32_t decay = 1490;
  int16_t decay_hf = 420, reflections = -9600;
  int32_t reflections_delay = 0;
  int16_t level = -9600;
  int32_t delay = 0;
  int16_t diffusion = 1000, density = 1000;
};

/// Schroeder's reverb as J. Jot tuned it: comb filters whose echoes fall by 60 dB in the decay time,
/// then all-passes that spread them.
class Reverb {
 public:
  explicit Reverb(int rate) : rate_(rate), input_(size_t(rate) / 2 + 1) {
    static constexpr int kCombs44[kCombs] = {1116, 1188, 1277, 1356, 1422, 1491, 1557, 1617};
    static constexpr int kPasses44[kPasses] = {556, 441, 341, 225};
    for (int side = 0; side < 2; side++) {
      for (int i = 0; i < kCombs; i++) comb_[side][i].line.resize(size_t(int64_t(kCombs44[i] + side * 23) * rate / 44100 + 1));
      for (int i = 0; i < kPasses; i++) pass_[side][i].line.resize(size_t(int64_t(kPasses44[i] + side * 23) * rate / 44100 + 1));
    }
  }

  void Set(const ReverbSettings& s) {
    auto gain = [](int millibel) { return millibel <= -9000 ? 0.f : powf(10.f, millibel / 2000.f); };
    late_ = gain(s.room + s.level);
    early_ = gain(s.room + s.reflections);
    early_at_ = size_t(std::clamp<int64_t>(int64_t(s.reflections_delay) * rate_ / 1000, 0, int64_t(input_.size()) / 2));
    late_at_ = size_t(std::clamp<int64_t>(int64_t(s.reflections_delay + s.delay) * rate_ / 1000, 0, int64_t(input_.size()) - 1));
    tone_ = std::clamp(powf(10.f, s.room_hf / 2000.f), 0.05f, 1.f);
    float seconds = float(std::clamp(s.decay, 100, 20000)) / 1000.f;
    float hf = std::clamp(s.decay_hf / 1000.f, 0.1f, 1.f);
    for (auto& side : comb_) {
      for (auto& c : side) {
        float d = float(c.line.size()) / float(rate_);
        c.feedback = powf(10.f, -3 * d / seconds);
        c.damp = 1 - powf(10.f, -3 * d / (seconds * hf)) / c.feedback;
      }
    }
    spread_ = 0.5f * std::clamp(s.diffusion / 1000.f, 0.f, 1.f);
  }

  /// Adds the reverb of `x` times `send` to `x`.
  void Run(Block& x, int channels, int n, float send) {
    for (int i = 0; i < n; i++) {
      float in = channels > 1 ? (x[0][i] + x[1][i]) / 2 : x[0][i];
      soft_ += (in * send - soft_) * tone_;
      input_[at_] = soft_;
      float late = input_[(at_ + input_.size() - late_at_) % input_.size()] * 0.06f * late_;
      float early = input_[(at_ + input_.size() - early_at_) % input_.size()] * early_ * 0.5f;
      at_ = (at_ + 1) % input_.size();
      float out[2];
      for (int side = 0; side < 2; side++) {
        float sum = 0;
        for (auto& c : comb_[side]) sum += c.Step(late);
        for (auto& p : pass_[side]) sum = p.Step(sum, spread_);
        out[side] = sum + early;
      }
      if (channels > 1) {
        x[0][i] += out[0];
        x[1][i] += out[1];
      } else {
        x[0][i] += (out[0] + out[1]) / 2;
      }
    }
  }

 private:
  static constexpr int kCombs = 8, kPasses = 4;
  struct Comb {
    std::vector<float> line;
    size_t at = 0;
    float feedback = 0, damp = 0, low = 0;
    float Step(float in) {
      float out = line[at];
      low = out * (1 - damp) + low * damp + 1e-20f;
      line[at] = in + low * feedback;
      if (++at == line.size()) at = 0;
      return out;
    }
  };
  struct Pass {
    std::vector<float> line;
    size_t at = 0;
    float Step(float in, float g) {
      float late = line[at], out = late - in * g;
      line[at] = in + out * g;
      if (++at == line.size()) at = 0;
      return out;
    }
  };

  const int rate_;
  std::vector<float> input_;
  size_t at_ = 0, early_at_ = 0, late_at_ = 0;
  float early_ = 0, late_ = 0, tone_ = 1, soft_ = 0, spread_ = 0.5f;
  Comb comb_[2][kCombs];
  Pass pass_[2][kPasses];
};

/// In place, of a power of two (not scaled).
inline void Fft(std::complex<float>* v, int n, bool inverse) {
  for (int i = 1, j = 0; i < n; i++) {
    int bit = n >> 1;
    for (; j & bit; bit >>= 1) j ^= bit;
    j ^= bit;
    if (i < j) std::swap(v[i], v[j]);
  }
  for (int size = 2; size <= n; size *= 2) {
    float angle = (inverse ? 2 : -2) * float(M_PI) / float(size);
    std::complex<float> step(cosf(angle), sinf(angle));
    for (int i = 0; i < n; i += size) {
      std::complex<float> w(1, 0);
      for (int k = 0; k < size / 2; k++) {
        std::complex<float> a = v[i + k], b = v[i + k + size / 2] * w;
        v[i + k] = a + b;
        v[i + k + size / 2] = a - b;
        w *= step;
      }
    }
  }
}

/// What android.media.audiofx.DynamicsProcessing sets for one channel: gains in dB, times in ms.
struct DynamicsSettings {
  struct Band {
    bool enabled = false;
    float cutoff = 0, gain = 0;                                   // (equalizers)
    float attack = 3, release = 80, ratio = 1, threshold = -45, knee = 0, gate = -90, expander = 1, pre = 0, post = 0;
  };
  struct Limiter {
    bool enabled = false;
    float attack = 1, release = 60, ratio = 10, threshold = -2, post = 0;
  };
  float input = 0;
  std::vector<Band> pre, compressor, post;
  Limiter limiter;
};

/// The channels' spectra, half-overlapped: gains by band, then a compressor for each band and for
/// the whole. Late by one spectrum (21 ms at 48 kHz).
class Dynamics {
 public:
  explicit Dynamics(int rate) : rate_(rate), size_(rate > 50000 ? 2048 : 1024), window_(size_t(size_)), spectrum_(size_t(size_)) {
    for (int i = 0; i < size_; i++) window_[size_t(i)] = sinf(float(M_PI) * (float(i) + 0.5f) / float(size_));
    for (auto& c : channel_) {
      c.in.resize(size_t(size_));
      c.out.resize(size_t(size_));
    }
  }

  void Set(const std::vector<DynamicsSettings>& s) { settings_ = s; }

  void Run(Block& x, int channels, int n) {
    if (settings_.empty()) return;
    for (int i = 0; i < n; i++) {
      for (int c = 0; c < channels; c++) {
        Channel& ch = channel_[c];
        ch.in[size_t(size_ / 2 + at_)] = x[c][i];
        x[c][i] = ch.out[size_t(at_)];
      }
      if (++at_ < size_ / 2) continue;
      at_ = 0;
      for (int c = 0; c < channels; c++) Spectrum(channel_[c], settings_[std::min(size_t(c), settings_.size() - 1)]);
    }
  }

 private:
  struct Channel {
    std::vector<float> in, out;
    std::vector<float> envelope;  // dB, of each compressor band
    float peak = -120;
  };

  void Spectrum(Channel& ch, const DynamicsSettings& s) {
    const int half = size_ / 2;
    for (int i = 0; i < size_; i++) spectrum_[size_t(i)] = ch.in[size_t(i)] * window_[size_t(i)];
    std::copy(ch.in.begin() + half, ch.in.end(), ch.in.begin());
    Fft(spectrum_.data(), size_, false);
    Scale(0, half + 1, DbToGain(s.input));
    Equalize(s.pre);
    if (ch.envelope.size() != s.compressor.size()) ch.envelope.assign(s.compressor.size(), -120.f);
    int from = 0;
    for (size_t b = 0; b < s.compressor.size(); b++) {
      const auto& band = s.compressor[b];
      int to = Bin(band.cutoff, b + 1 == s.compressor.size());
      if (band.enabled && to > from) {
        float level = Level(from, to) + band.pre;
        float& e = ch.envelope[b];
        e = Follow(e, level, band.attack, band.release);
        float gain = band.pre + band.post + Compress(e, band.threshold, band.ratio, band.knee);
        if (e < band.gate) gain -= (band.gate - e) * (band.expander - 1);
        Scale(from, to, DbToGain(std::max(gain, -120.f)));
      }
      from = std::max(from, to);
    }
    Equalize(s.post);
    if (s.limiter.enabled) {
      ch.peak = Follow(ch.peak, Level(0, half + 1), s.limiter.attack, s.limiter.release);
      Scale(0, half + 1, DbToGain(Compress(ch.peak, s.limiter.threshold, s.limiter.ratio, 0) + s.limiter.post));
    }
    for (int i = 1; i < half; i++) spectrum_[size_t(size_ - i)] = std::conj(spectrum_[size_t(i)]);
    Fft(spectrum_.data(), size_, true);
    std::copy(ch.out.begin() + half, ch.out.end(), ch.out.begin());
    std::fill(ch.out.end() - half, ch.out.end(), 0.f);
    for (int i = 0; i < size_; i++) ch.out[size_t(i)] += spectrum_[size_t(i)].real() / float(size_) * window_[size_t(i)];
  }

  int Bin(float frequency, bool last) const {
    if (last) return size_ / 2 + 1;
    return std::clamp(int(lrintf(frequency * float(size_) / float(rate_))), 0, size_ / 2 + 1);
  }
  void Scale(int from, int to, float gain) {
    if (gain == 1) return;
    for (int i = from; i < to; i++) spectrum_[size_t(i)] *= gain;
  }
  void Equalize(const std::vector<DynamicsSettings::Band>& bands) {
    int from = 0;
    for (size_t b = 0; b < bands.size(); b++) {
      int to = Bin(bands[b].cutoff, b + 1 == bands.size());
      if (bands[b].enabled && to > from) Scale(from, to, DbToGain(bands[b].gain));
      from = std::max(from, to);
    }
  }
  /// dB of full scale (a sine of amplitude 1 is 0).
  float Level(int from, int to) const {
    float sum = 0;
    for (int i = from; i < to; i++) sum += std::norm(spectrum_[size_t(i)]);
    // (A sine's energy in a sine window's spectrum: (size / 2)^2 * 1/2.)
    return 10 * log10f(sum / (float(size_) * float(size_) / 8) + 1e-12f);
  }
  float Follow(float e, float level, float attack, float release) const {
    float hop = float(size_) / 2 * 1000 / float(rate_);
    float a = expf(-hop / std::max(level > e ? attack : release, 0.1f));
    return level + (e - level) * a;
  }
  static float Compress(float level, float threshold, float ratio, float knee) {
    float over = level - threshold, slope = 1 / std::max(ratio, 1.f) - 1;
    if (knee > 0 && fabsf(over) < knee / 2) return slope * (over + knee / 2) * (over + knee / 2) / (2 * knee);
    return over > 0 ? slope * over : 0;
  }

  const int rate_, size_;
  int at_ = 0;
  std::vector<float> window_;
  std::vector<std::complex<float>> spectrum_;
  std::vector<DynamicsSettings> settings_;
  Channel channel_[kMaxChannels];
};

/// Keeps what the effects made louder within full scale: down at once, back in some 100 ms.
class Limiter {
 public:
  void Run(Block& x, int channels, int n, int rate) {
    float peak = 0;
    for (int c = 0; c < channels; c++) {
      for (int i = 0; i < n; i++) peak = std::max(peak, fabsf(x[c][i]));
    }
    float want = peak > 0.99f ? 0.99f / peak : 1;
    if (want >= 1 && gain_ >= 1) return;
    float to = want < gain_ ? want : std::min(want, gain_ + (1 - gain_) * std::min(1.f, float(n) * 10 / float(rate)) + 1e-4f);
    float step = (to - gain_) / float(std::min(n, 16));
    for (int i = 0; i < n; i++) {
      float g = i < 16 ? gain_ + step * float(i + 1) : to;
      for (int c = 0; c < channels; c++) x[c][i] = std::clamp(x[c][i] * g, -1.f, 1.f);
    }
    gain_ = to;
  }

 private:
  float gain_ = 1;
};

}  // namespace andropkg_dsp
