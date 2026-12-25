// andropkg: android.media.audiofx without audioflinger.
//
// An effect belongs to an audio session, and applies to whatever of the app's plays in it: each
// source (audio_effects.h) runs its sound through its own filters, set as the effect is. As in
// audioflinger, all AudioEffects of one kind in a session are one effect, which the one with the
// highest priority controls; the others hear what it does.
//
// The echo canceller, the noise suppressor and the gain control are iOS's: here is only whether
// the session that records wants them (audio_input.mm).
#include "audio_effects.h"

#include <jni.h>
#include <math.h>
#include <pthread.h>
#include <string.h>
#include <strings.h>
#include <time.h>

#include <algorithm>
#include <atomic>
#include <condition_variable>
#include <map>
#include <memory>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

#include "attached_env.h"
#include "audio_dsp.h"
#include "jni_defaults.h"

#define EXPORT extern "C" __attribute__((visibility("default")))

namespace {

using namespace andropkg_dsp;

// ---- what there is --------------------------------------------------------------------------------

// In the order in which they are applied (a Visualizer shows what the app plays).
enum Kind {
  kVisualizer, kEqualizer, kDynamics, kEnvironmentalReverb, kPresetReverb, kBassBoost, kVirtualizer, kLoudness,
  kEchoCanceler, kNoiseSuppressor, kGainControl,
};

struct Description {
  Kind kind;
  const char *type, *uuid, *mode, *name;
  bool auxiliary() const { return !strcmp(mode, "Auxiliary"); }
};

// (The ids are those of Android's own effects, except the three that are not: WebRTC takes those
// for slow software and does without.)
const Description kDescriptions[] = {
    {kEqualizer, "0bed4300-ddd6-11db-8f34-0002a5d5c51b", "ce772f20-847d-11df-bb17-0002a5d5c51b", "Insert", "Equalizer"},
    {kBassBoost, "0634f220-ddd4-11db-a0fc-0002a5d5c51b", "8631f300-72e2-11df-b57e-0002a5d5c51b", "Insert",
     "Dynamic Bass Boost"},
    {kVirtualizer, "37cc2c00-dddd-11db-8577-0002a5d5c51b", "1d4033c0-8557-11df-9f2d-0002a5d5c51b", "Insert", "Virtualizer"},
    {kEnvironmentalReverb, "c2e5d5f0-94bd-4763-9cac-4e234d06839e", "4a387fc0-8ab3-11df-8bad-0002a5d5c51b", "Auxiliary",
     "Auxiliary Environmental Reverb"},
    {kEnvironmentalReverb, "c2e5d5f0-94bd-4763-9cac-4e234d06839e", "c7a511a0-a3bb-11df-860e-0002a5d5c51b", "Insert",
     "Insert Environmental Reverb"},
    {kPresetReverb, "47382d60-ddd8-11db-bf3a-0002a5d5c51b", "f29a1400-a3bb-11df-8ddc-0002a5d5c51b", "Auxiliary",
     "Auxiliary Preset Reverb"},
    {kPresetReverb, "47382d60-ddd8-11db-bf3a-0002a5d5c51b", "172cdf00-a3bc-11df-a72f-0002a5d5c51b", "Insert",
     "Insert Preset Reverb"},
    {kVisualizer, "e46b26a0-dddd-11db-8afd-0002a5d5c51b", "d069d9e0-8329-11df-9168-0002a5d5c51b", "Insert", "Visualizer"},
    {kLoudness, "fe3199be-aed0-413f-87bb-11260eb63cf1", "fa415329-2034-4bea-b5dc-5b381c8d1e2c", "Insert", "Loudness Enhancer"},
    {kDynamics, "7261676f-6d75-7369-6364-28e2fd3ac39e", "e0e6539b-1781-7261-676f-6d7573696340", "Insert",
     "Dynamics Processing"},
    {kEchoCanceler, "7b491460-8d4d-11e0-bd61-0002a5d5c51b", "3f1c6a4e-52d0-4b8a-9a5e-61b0c7f2d801", "Pre Processing",
     "Acoustic Echo Canceler"},
    {kNoiseSuppressor, "58b4b260-8e06-11e0-aa8e-0002a5d5c51b", "3f1c6a4e-52d0-4b8a-9a5e-61b0c7f2d802", "Pre Processing",
     "Noise Suppression"},
    {kGainControl, "0a8abfe0-654c-11e0-ba26-0002a5d5c51b", "3f1c6a4e-52d0-4b8a-9a5e-61b0c7f2d803", "Pre Processing",
     "Automatic Gain Control"},
};
constexpr char kImplementor[] = "andropkg";
constexpr char kNullType[] = "ec7178ec-e5e1-4432-a3f4-4657e6795210";

const char* const kPresetNames[] = {"Normal", "Classical", "Dance", "Flat", "Folk", "Heavy Metal", "Hip Hop", "Jazz", "Pop", "Rock"};
constexpr int kPresets = 10;
constexpr int8_t kPresetGains[kPresets][Equalizer::kBands] = {  // dB
    {3, 0, 0, 0, 3}, {5, 3, -2, 4, 4}, {6, 0, 2, 4, 1}, {0, 0, 0, 0, 0}, {3, 0, 0, 2, -1},
    {4, 1, 9, 3, 0}, {5, 3, 0, 1, 3}, {4, 2, -2, 2, 5}, {-1, 2, 5, 1, -2}, {5, 3, -1, 3, 5},
};
constexpr int32_t kBandRanges[Equalizer::kBands][2] = {  // mHz
    {30000, 120000}, {120001, 460000}, {460001, 1800000}, {1800001, 7000000}, {7000001, 20000000},
};
constexpr int16_t kMaxLevel = 1500;

const ReverbSettings kReverbPresets[] = {
    {-9600, 0, 100, 1000, -9600, 0, -9600, 0, 0, 0},           // none
    {-400, -600, 1100, 830, -400, 5, 500, 10, 1000, 1000},     // small room
    {-400, -600, 1300, 830, -1000, 20, -200, 20, 1000, 1000},  // medium room
    {-400, -600, 1500, 830, -1600, 5, -1000, 40, 1000, 1000},  // large room
    {-400, -600, 1800, 700, -1300, 15, -800, 30, 1000, 1000},  // medium hall
    {-400, -600, 1800, 700, -2000, 30, -1400, 60, 1000, 1000},  // large hall
    {-400, -200, 1300, 900, 0, 2, 0, 10, 1000, 750},           // plate
};

// ---- parameters: each effect's own layout, as its Java class writes it -------------------------------

constexpr int kOk = 0, kNoInit = -19, kBadValue = -22, kInvalidOperation = -38, kAlreadyExists = -17;

int JavaStatus(int status) {
  switch (status) {
    case kOk: return 0;
    case kAlreadyExists: return -2;
    case kNoInit: return -3;
    case kBadValue: return -4;
    case kInvalidOperation: return -5;
    default: return -1;
  }
}

/// Values one after the other, not aligned.
class Reader {
 public:
  Reader(const uint8_t* p, int size) : p_(p), left_(size) {}
  template <typename T> T Next(T otherwise = T()) {
    T v = otherwise;
    if (left_ >= int(sizeof(T))) {
      memcpy(&v, p_, sizeof(T));
      p_ += sizeof(T);
      left_ -= int(sizeof(T));
    } else {
      failed_ = true;
      left_ = 0;
    }
    return v;
  }
  bool failed() const { return failed_; }

 private:
  const uint8_t* p_;
  int left_;
  bool failed_ = false;
};

class Writer {
 public:
  explicit Writer(std::vector<uint8_t>* to) : to_(to) {}
  template <typename T> Writer& operator<<(T v) {
    auto* p = reinterpret_cast<const uint8_t*>(&v);
    to_->insert(to_->end(), p, p + sizeof(T));
    return *this;
  }

 private:
  std::vector<uint8_t>* to_;
};

struct Settings {
  int16_t preset = -1, levels[Equalizer::kBands] = {300, 0, 0, 0, 300};
  int16_t strength = 0;
  int32_t loudness = 0, virtualization = 0;
  int16_t reverb_preset = 0;
  ReverbSettings reverb;
  // DynamicsProcessing's, as set: a parameter with its channel and band.
  std::map<std::vector<int32_t>, std::vector<uint8_t>> dynamics;
};

enum {  // DynamicsProcessing.PARAM_*
  kDynamicsChannels = 0x10, kDynamicsInput = 0x20, kDynamicsEngine = 0x30, kDynamicsPre = 0x40, kDynamicsPreBand = 0x45,
  kDynamicsCompressor = 0x50, kDynamicsCompressorBand = 0x55, kDynamicsPost = 0x60, kDynamicsPostBand = 0x65,
  kDynamicsLimiter = 0x70,
};
constexpr int kDynamicsMaxChannels = 2;

std::vector<DynamicsSettings> ReadDynamics(const Settings& s) {
  auto find = [&s](std::vector<int32_t> key) {
    auto it = s.dynamics.find(key);
    static const std::vector<uint8_t> none;
    const auto& v = it == s.dynamics.end() ? none : it->second;
    return Reader(v.data(), int(v.size()));
  };
  Reader engine = find({kDynamicsEngine});
  engine.Next<int32_t>();  // variant
  engine.Next<float>();    // preferred frame duration
  bool pre = engine.Next<int32_t>(), unused = engine.Next<int32_t>();
  bool compressor = engine.Next<int32_t>(), unused2 = engine.Next<int32_t>();
  bool post = engine.Next<int32_t>(), unused3 = engine.Next<int32_t>();
  bool limiter = engine.Next<int32_t>();
  (void)unused, (void)unused2, (void)unused3;
  std::vector<DynamicsSettings> all(kDynamicsMaxChannels);
  for (int c = 0; c < kDynamicsMaxChannels; c++) {
    DynamicsSettings& d = all[size_t(c)];
    d.input = find({kDynamicsInput, c}).Next<float>();
    auto stage = [&](bool in_use, int param, int band_param, std::vector<DynamicsSettings::Band>* bands) {
      Reader r = find({param, c});
      in_use = in_use && r.Next<int32_t>();
      bool enabled = r.Next<int32_t>();
      int count = std::clamp(r.Next<int32_t>(), 0, 128);
      if (!in_use || !enabled) return;
      for (int b = 0; b < count; b++) {
        Reader v = find({band_param, c, b});
        DynamicsSettings::Band band;
        band.enabled = v.Next<int32_t>();
        band.cutoff = v.Next<float>();
        if (band_param == kDynamicsCompressorBand) {
          band.attack = v.Next<float>();
          band.release = v.Next<float>();
          band.ratio = v.Next<float>();
          band.threshold = v.Next<float>();
          band.knee = v.Next<float>();
          band.gate = v.Next<float>();
          band.expander = v.Next<float>();
          band.pre = v.Next<float>();
          band.post = v.Next<float>();
        } else {
          band.gain = v.Next<float>();
        }
        bands->push_back(band);
      }
    };
    stage(pre, kDynamicsPre, kDynamicsPreBand, &d.pre);
    stage(compressor, kDynamicsCompressor, kDynamicsCompressorBand, &d.compressor);
    stage(post, kDynamicsPost, kDynamicsPostBand, &d.post);
    Reader r = find({kDynamicsLimiter, c});
    bool in_use = r.Next<int32_t>();
    d.limiter.enabled = r.Next<int32_t>() && in_use && limiter;
    r.Next<int32_t>();  // link group
    d.limiter.attack = r.Next<float>();
    d.limiter.release = r.Next<float>();
    d.limiter.ratio = r.Next<float>();
    d.limiter.threshold = r.Next<float>();
    d.limiter.post = r.Next<float>();
  }
  return all;
}

int BandOf(int32_t millihertz) {
  for (int b = 0; b < Equalizer::kBands; b++) {
    if (millihertz >= kBandRanges[b][0] && millihertz <= kBandRanges[b][1]) return b;
  }
  return -1;
}

int GetEqualizer(const Settings& s, Reader& param, Writer& out) {
  int what = param.Next<int32_t>(-1), index = param.Next<int32_t>();
  bool band = index >= 0 && index < Equalizer::kBands;
  switch (what) {
    case 0: out << int16_t(Equalizer::kBands); return kOk;
    case 1: out << int16_t(-kMaxLevel) << kMaxLevel; return kOk;
    case 2: if (!band) return kBadValue; out << s.levels[index]; return kOk;
    case 3: if (!band) return kBadValue; out << int32_t(Equalizer::kCenters[index] * 1000); return kOk;
    case 4: if (!band) return kBadValue; out << kBandRanges[index][0] << kBandRanges[index][1]; return kOk;
    case 5: out << int16_t(BandOf(index)); return kOk;
    case 6: out << s.preset; return kOk;
    case 7: out << int16_t(kPresets); return kOk;
    case 8: {
      if (index < 0 || index >= kPresets) return kBadValue;
      for (const char* p = kPresetNames[index];; p++) {
        out << *p;
        if (!*p) return kOk;
      }
    }
    case 9:
      out << s.preset << int16_t(Equalizer::kBands);
      for (int16_t level : s.levels) out << level;
      return kOk;
    default: return kBadValue;
  }
}

int SetEqualizer(Settings& s, Reader& param, Reader& value) {
  int what = param.Next<int32_t>(-1), index = param.Next<int32_t>();
  auto preset = [&s](int16_t p) {
    if (p < 0 || p >= kPresets) return kBadValue;
    s.preset = p;
    for (int b = 0; b < Equalizer::kBands; b++) s.levels[b] = int16_t(kPresetGains[p][b] * 100);
    return kOk;
  };
  switch (what) {
    case 2: {
      auto level = value.Next<int16_t>();
      if (index < 0 || index >= Equalizer::kBands || level < -kMaxLevel || level > kMaxLevel) return kBadValue;
      s.levels[index] = level;
      s.preset = -1;
      return kOk;
    }
    case 6: return preset(value.Next<int16_t>(-1));
    case 9: {
      auto p = value.Next<int16_t>(-1);
      if (p >= 0) return preset(p);
      if (value.Next<int16_t>() != Equalizer::kBands) return kBadValue;
      s.preset = -1;
      for (int16_t& level : s.levels) level = std::clamp<int16_t>(value.Next<int16_t>(), -kMaxLevel, kMaxLevel);
      return value.failed() ? kBadValue : kOk;
    }
    default: return kBadValue;
  }
}

constexpr int kStereo = 0x3, kMono = 0x1;  // audio_channel_mask_t

int GetVirtualizer(const Settings& s, Reader& param, Writer& out) {
  switch (param.Next<int32_t>(-1)) {
    case 0: out << int32_t(1); return kOk;
    case 1: out << s.strength; return kOk;
    case 2: {  // the angles of the speakers that it pretends to have, for headphones
      int mask = param.Next<int32_t>();
      if (mask == kStereo) {
        out << int32_t(0x1) << int32_t(-90) << int32_t(0) << int32_t(0x2) << int32_t(90) << int32_t(0);
      } else if (mask == kMono) {
        out << int32_t(0x1) << int32_t(0) << int32_t(0);
      } else {
        return kBadValue;
      }
      return kOk;
    }
    case 4: out << s.virtualization; return kOk;
    default: return kBadValue;
  }
}

int GetReverb(const ReverbSettings& r, Reader& param, Writer& out) {
  switch (param.Next<int32_t>(-1)) {
    case 0: out << r.room; return kOk;
    case 1: out << r.room_hf; return kOk;
    case 2: out << r.decay; return kOk;
    case 3: out << r.decay_hf; return kOk;
    case 4: out << r.reflections; return kOk;
    case 5: out << r.reflections_delay; return kOk;
    case 6: out << r.level; return kOk;
    case 7: out << r.delay; return kOk;
    case 8: out << r.diffusion; return kOk;
    case 9: out << r.density; return kOk;
    case 10:
      out << r.room << r.room_hf << r.decay << r.decay_hf << r.reflections << r.reflections_delay << r.level << r.delay
          << r.diffusion << r.density;
      return kOk;
    default: return kBadValue;
  }
}

int SetReverb(ReverbSettings& r, Reader& param, Reader& value) {
  switch (param.Next<int32_t>(-1)) {
    case 0: r.room = value.Next<int16_t>(); break;
    case 1: r.room_hf = value.Next<int16_t>(); break;
    case 2: r.decay = value.Next<int32_t>(); break;
    case 3: r.decay_hf = value.Next<int16_t>(); break;
    case 4: r.reflections = value.Next<int16_t>(); break;
    case 5: r.reflections_delay = value.Next<int32_t>(); break;
    case 6: r.level = value.Next<int16_t>(); break;
    case 7: r.delay = value.Next<int32_t>(); break;
    case 8: r.diffusion = value.Next<int16_t>(); break;
    case 9: r.density = value.Next<int16_t>(); break;
    case 10: {
      ReverbSettings n;
      n.room = value.Next<int16_t>();
      n.room_hf = value.Next<int16_t>();
      n.decay = value.Next<int32_t>();
      n.decay_hf = value.Next<int16_t>();
      n.reflections = value.Next<int16_t>();
      n.reflections_delay = value.Next<int32_t>();
      n.level = value.Next<int16_t>();
      n.delay = value.Next<int32_t>();
      n.diffusion = value.Next<int16_t>();
      n.density = value.Next<int16_t>();
      if (value.failed()) return kBadValue;
      r = n;
      return kOk;
    }
    default: return kBadValue;
  }
  return value.failed() ? kBadValue : kOk;
}

int GetParameter(Kind kind, const Settings& s, const uint8_t* p, int size, std::vector<uint8_t>* value) {
  Reader param(p, size);
  Writer out(value);
  switch (kind) {
    case kEqualizer: return GetEqualizer(s, param, out);
    case kBassBoost:
      switch (param.Next<int32_t>(-1)) {
        case 0: out << int32_t(1); return kOk;
        case 1: out << s.strength; return kOk;
        default: return kBadValue;
      }
    case kVirtualizer: return GetVirtualizer(s, param, out);
    case kLoudness:
      if (param.Next<int32_t>(-1) != 0) return kBadValue;
      out << s.loudness;
      return kOk;
    case kPresetReverb:
      if (param.Next<int32_t>(-1) != 0) return kBadValue;
      out << s.reverb_preset;
      return kOk;
    case kEnvironmentalReverb: return GetReverb(s.reverb, param, out);
    case kDynamics: {
      std::vector<int32_t> key;
      for (int i = 0; i < size / 4; i++) key.push_back(param.Next<int32_t>());
      if (!key.empty() && key[0] == kDynamicsChannels) {
        out << int32_t(kDynamicsMaxChannels);
        return kOk;
      }
      auto it = s.dynamics.find(key);
      if (it == s.dynamics.end()) return kBadValue;
      *value = it->second;
      return kOk;
    }
    case kEchoCanceler:  // (its delay and mode: none to set)
    case kNoiseSuppressor:
    case kGainControl: out << int32_t(0); return kOk;
    default: return kBadValue;
  }
}

int SetParameter(Kind kind, Settings& s, const uint8_t* p, int psize, const uint8_t* v, int vsize) {
  Reader param(p, psize), value(v, vsize);
  switch (kind) {
    case kEqualizer: return SetEqualizer(s, param, value);
    case kBassBoost:
    case kVirtualizer:
      switch (param.Next<int32_t>(-1)) {
        case 1: {
          auto strength = value.Next<int16_t>(-1);
          if (strength < 0 || strength > 1000) return kBadValue;
          s.strength = strength;
          return kOk;
        }
        case 3:
          s.virtualization = value.Next<int32_t>();
          return kind == kVirtualizer ? kOk : kBadValue;
        default: return kBadValue;
      }
    case kLoudness:
      if (param.Next<int32_t>(-1) != 0) return kBadValue;
      s.loudness = std::clamp(value.Next<int32_t>(), -9600, 6000);
      return kOk;
    case kPresetReverb: {
      auto preset = value.Next<int16_t>(-1);
      if (param.Next<int32_t>(-1) != 0 || preset < 0 || preset >= int(std::size(kReverbPresets))) return kBadValue;
      s.reverb_preset = preset;
      s.reverb = kReverbPresets[preset];
      return kOk;
    }
    case kEnvironmentalReverb: return SetReverb(s.reverb, param, value);
    case kDynamics: {
      std::vector<int32_t> key;
      for (int i = 0; i < psize / 4; i++) key.push_back(param.Next<int32_t>());
      if (key.empty() || key.size() > 3) return kBadValue;
      s.dynamics[key].assign(v, v + vsize);
      return kOk;
    }
    case kEchoCanceler:
    case kNoiseSuppressor:
    case kGainControl: return kOk;
    default: return kBadValue;
  }
}

// ---- the effects that the app has made ------------------------------------------------------------------

int64_t NowNs() { return int64_t(clock_gettime_nsec_np(CLOCK_UPTIME_RAW)); }

/// What one source played, for a Visualizer: the last second or so.
struct Tap {
  static constexpr int kSize = 1 << 16;
  std::mutex lock;
  std::vector<float> sum = std::vector<float>(kSize);     // of all channels
  std::vector<float> peak = std::vector<float>(kSize);    // of any of them
  std::vector<float> square = std::vector<float>(kSize);  // their mean square
  int64_t count = 0, last_ns = 0;
  int rate = 48000, channels = 2, delay_ms = 0;
};

struct Handle;

struct Effect {
  int id = 0, session = 0;
  const Description* what = nullptr;
  std::vector<Handle*> handles;  // by priority: the first one has control
  std::atomic<bool> enabled{false};
  Settings settings;
  std::atomic<uint32_t> version{1};  // of the settings
  std::vector<std::weak_ptr<Tap>> taps;  // (a Visualizer's)
};

/// A Java AudioEffect.
struct Handle {
  std::shared_ptr<Effect> effect;  // (none: a probe)
  int priority = 0;
  jobject weak = nullptr;
};

std::mutex gLock;  // all of the below, and what is in the effects
std::vector<std::shared_ptr<Effect>> gEffects;
std::atomic<int> gCount{0};         // of gEffects
std::atomic<uint32_t> gVersion{1};  // of gEffects
std::vector<std::pair<void (*)(void*), void*>> gWatchers;
std::atomic<int> gNextId{1000};     // (sessions and effects are of one kind of id)

std::recursive_mutex gTelling;  // whoever is unwatched meanwhile waits; before gLock

void Tell() {  // (not under gLock)
  std::lock_guard<std::recursive_mutex> t(gTelling);
  std::vector<std::pair<void (*)(void*), void*>> watchers;
  {
    std::lock_guard<std::mutex> l(gLock);
    watchers = gWatchers;
  }
  for (auto& w : watchers) w.first(w.second);
}

void AddLocked(const std::shared_ptr<Effect>& e) {
  gEffects.push_back(e);
  gCount = int(gEffects.size());
  gVersion++;
}

void RemoveLocked(const std::shared_ptr<Effect>& e) {
  gEffects.erase(std::remove(gEffects.begin(), gEffects.end(), e), gEffects.end());
  gCount = int(gEffects.size());
  gVersion++;
}

bool Plays(const Effect& e) { return e.what->kind < kEchoCanceler; }

// ---- what plays --------------------------------------------------------------------------------------------

/// One effect on one source.
class Stage {
 public:
  Stage(std::shared_ptr<Effect> effect, int rate, bool send) : effect_(std::move(effect)), send_(send), rate_(rate) {
    switch (kind()) {
      case kVisualizer: tap_ = std::make_shared<Tap>(); break;
      case kEqualizer: equalizer_ = std::make_unique<Equalizer>(rate); break;
      case kDynamics: dynamics_ = std::make_unique<Dynamics>(rate); break;
      case kEnvironmentalReverb:
      case kPresetReverb: reverb_ = std::make_unique<Reverb>(rate); break;
      case kBassBoost: bass_ = std::make_unique<Bass>(rate); break;
      case kVirtualizer: wide_ = std::make_unique<Wide>(rate); break;
      case kLoudness: gain_ = std::make_unique<Gain>(rate); break;
      default: break;
    }
  }

  const std::shared_ptr<Effect>& effect() const { return effect_; }
  const std::shared_ptr<Tap>& tap() const { return tap_; }
  Kind kind() const { return effect_->what->kind; }
  bool send() const { return send_; }
  int rate() const { return rate_; }

  /// True if the sound may be louder than it was.
  bool Run(Block& x, int channels, int n, float level, int delay_ms) {
    bool on = effect_->enabled;
    if (tap_) {
      if (on) Watch(x, channels, n, delay_ms);
      return false;
    }
    if (!on && mix_ == 0) return false;
    uint32_t version = effect_->version;
    if (version != version_) {
      Settings s;
      {
        std::lock_guard<std::mutex> l(gLock);
        s = effect_->settings;
      }
      Set(s, version_ == 0);
      version_ = version;
    }
    // Turning it on and off takes some 10 ms, so that it is not heard as a click.
    float from = mix_, to = std::clamp(mix_ + (on ? 1 : -1) * float(n) * 100 / float(rate_), 0.f, 1.f);
    mix_ = to;
    Block dry;
    if (from < 1 || to < 1) memcpy(dry, x, sizeof(float) * kBlock * size_t(channels));
    if (equalizer_) equalizer_->Run(x, channels, n);
    if (dynamics_) dynamics_->Run(x, channels, n);
    if (reverb_) reverb_->Run(x, channels, n, level);
    if (bass_) bass_->Run(x, channels, n);
    if (wide_) wide_->Run(x, channels, n);
    if (gain_) gain_->Run(x, channels, n);
    if (from < 1 || to < 1) {
      for (int c = 0; c < channels; c++) {
        for (int i = 0; i < n; i++) x[c][i] = dry[c][i] + (x[c][i] - dry[c][i]) * (from + (to - from) * float(i + 1) / float(n));
      }
    }
    return true;
  }

 private:
  void Set(const Settings& s, bool first) {
    if (equalizer_) equalizer_->Set(s.levels, first);
    if (dynamics_) dynamics_->Set(ReadDynamics(s));
    if (reverb_) reverb_->Set(s.reverb);
    if (bass_) bass_->Set(s.strength);
    if (wide_) wide_->Set(s.strength);
    if (gain_) gain_->Set(s.loudness);
  }

  void Watch(const Block& x, int channels, int n, int delay_ms) {
    std::lock_guard<std::mutex> l(tap_->lock);
    tap_->rate = rate_;
    tap_->channels = channels;
    tap_->delay_ms = delay_ms;
    tap_->last_ns = NowNs();
    for (int i = 0; i < n; i++) {
      float sum = 0, peak = 0, square = 0;
      for (int c = 0; c < channels; c++) {
        sum += x[c][i];
        peak = std::max(peak, fabsf(x[c][i]));
        square += x[c][i] * x[c][i];
      }
      size_t at = size_t(tap_->count++ & (Tap::kSize - 1));
      tap_->sum[at] = sum;
      tap_->peak[at] = peak;
      tap_->square[at] = square / float(channels);
    }
  }

  std::shared_ptr<Effect> effect_;
  const bool send_;
  const int rate_;
  uint32_t version_ = 0;
  float mix_ = 0;
  std::shared_ptr<Tap> tap_;
  std::unique_ptr<Equalizer> equalizer_;
  std::unique_ptr<Dynamics> dynamics_;
  std::unique_ptr<Reverb> reverb_;
  std::unique_ptr<Bass> bass_;
  std::unique_ptr<Wide> wide_;
  std::unique_ptr<Gain> gain_;
};

class Source {
 public:
  Source(int session, int delay_ms) : session_(session), delay_ms_(delay_ms) {}

  void SetSession(int session) {
    std::lock_guard<std::mutex> l(lock_);
    session_ = session;
    seen_ = 0;
  }

  void SetDelay(int ms) { delay_ms_ = std::clamp(ms, 0, 1000); }

  bool SetSend(int effect_id, float level) {
    if (effect_id != 0) {
      std::lock_guard<std::mutex> l(gLock);
      bool found = false;
      for (auto& e : gEffects) found |= e->id == effect_id && e->what->auxiliary();
      if (!found) return false;
    }
    std::lock_guard<std::mutex> l(lock_);
    send_to_ = effect_id;
    send_level_ = std::clamp(level, 0.f, 1.f);
    seen_ = 0;
    return true;
  }

  bool Wanted() {
    std::lock_guard<std::mutex> l(lock_);
    std::lock_guard<std::mutex> g(gLock);
    for (auto& e : gEffects) {
      if (Applies(*e)) return true;
    }
    return false;
  }

  bool Idle() const { return gCount.load(std::memory_order_relaxed) == 0 && !any_.load(std::memory_order_relaxed); }

  void Process(float* const* channels, int count, int stride, int frames, int rate) {
    if (Idle()) return;
    if (count < 1 || frames < 1 || rate < 1) return;
    std::lock_guard<std::mutex> l(lock_);
    if (gVersion != seen_ || rate != rate_) Collect(rate);
    if (stages_.empty()) return;
    int used = std::min(count, kMaxChannels);
    Block x;
    for (int at = 0; at < frames; at += kBlock) {
      int n = std::min(kBlock, frames - at);
      for (int c = 0; c < used; c++) {
        const float* p = channels[c] + size_t(at) * size_t(stride);
        for (int i = 0; i < n; i++) x[c][i] = p[i * stride];
      }
      bool changed = false;
      for (int part = 0; part < 2; part++) {  // the session's effects, then those of the output mix
        bool louder = false;
        for (size_t i = part ? mix_ : 0; i < (part ? stages_.size() : mix_); i++) {
          Stage& s = *stages_[i];
          louder |= s.Run(x, used, n, s.send() ? send_level_ : 1.f, delay_ms_);
        }
        if (louder) limiter_[part].Run(x, used, n, rate);
        changed |= louder;
      }
      if (!changed) continue;
      for (int c = 0; c < used; c++) {
        float* p = channels[c] + size_t(at) * size_t(stride);
        for (int i = 0; i < n; i++) p[i * stride] = x[c][i];
      }
    }
  }

 private:
  bool Applies(const Effect& e) const {
    if (!Plays(e)) return false;
    if (e.what->auxiliary()) return e.id == send_to_;
    return e.session == session_ || e.session == 0;
  }

  void Collect(int rate) {
    std::vector<std::unique_ptr<Stage>> stages;
    std::lock_guard<std::mutex> g(gLock);
    seen_ = gVersion;
    rate_ = rate;
    for (auto& e : gEffects) {
      if (!Applies(*e)) continue;
      std::unique_ptr<Stage> stage;
      for (auto& s : stages_) {
        if (s && s->effect() == e && s->rate() == rate) stage = std::move(s);
      }
      if (!stage) {
        stage = std::make_unique<Stage>(e, rate, e->what->auxiliary());
        if (stage->tap()) e->taps.push_back(stage->tap());
      }
      stages.push_back(std::move(stage));
    }
    auto of_mix = [](const Stage& s) { return s.effect()->session == 0 && !s.send(); };
    std::stable_sort(stages.begin(), stages.end(), [of_mix](const auto& a, const auto& b) {
      return of_mix(*a) != of_mix(*b) ? of_mix(*b) : a->kind() < b->kind();
    });
    mix_ = 0;
    while (mix_ < stages.size() && !of_mix(*stages[mix_])) mix_++;
    stages_ = std::move(stages);
    any_ = !stages_.empty();
  }

  std::mutex lock_;
  int session_;
  std::atomic<int> delay_ms_;
  int send_to_ = 0;
  float send_level_ = 0;
  int rate_ = 0;
  uint32_t seen_ = 0;
  std::atomic<bool> any_{false};
  std::vector<std::unique_ptr<Stage>> stages_;
  size_t mix_ = 0;  // where the output mix's begin
  Limiter limiter_[2];
};

// ---- android.media.audiofx.AudioEffect ----------------------------------------------------------------------

JavaVM* gVm;
jclass gAudioEffect, gDescriptor;
jfieldID gNativeEffect;     // AudioEffect.mNativeAudioEffect
jmethodID gPostEffectEvent;  // static void postEventFromNative(Object, int, int, int, Object)
jmethodID gNewDescriptor;
constexpr int kControlStatus = 0, kEnabledStatus = 1, kParameterChanged = 2;

struct Event {
  jobject to;  // a local reference
  int what, arg;
  jbyteArray data;
};

void Post(JNIEnv* env, std::vector<Event>& events) {
  for (auto& e : events) {
    env->CallStaticVoidMethod(gAudioEffect, gPostEffectEvent, e.to, e.what, e.arg, 0, e.data);
    if (env->ExceptionCheck()) env->ExceptionClear();
    env->DeleteLocalRef(e.to);
    if (e.data) env->DeleteLocalRef(e.data);
  }
  events.clear();
}

jobject DescriptorOf(JNIEnv* env, const Description& d) {
  jstring type = env->NewStringUTF(d.type), uuid = env->NewStringUTF(d.uuid), mode = env->NewStringUTF(d.mode),
          name = env->NewStringUTF(d.name), implementor = env->NewStringUTF(kImplementor);
  jobject o = env->NewObject(gDescriptor, gNewDescriptor, type, uuid, mode, name, implementor);
  for (jobject s : {type, uuid, mode, name, implementor}) env->DeleteLocalRef(s);
  return o;
}

Handle* Get(JNIEnv* env, jobject thiz) { return reinterpret_cast<Handle*>(env->GetLongField(thiz, gNativeEffect)); }

/// The effect of this type or with this id; for a type, the one that suits the session.
const Description* Find(const std::string& type, const std::string& uuid, int session) {
  const Description* found = nullptr;
  bool by_id = strcasecmp(uuid.c_str(), kNullType) != 0;
  for (const auto& d : kDescriptions) {
    if (strcasecmp(by_id ? d.uuid : d.type, (by_id ? uuid : type).c_str()) != 0) continue;
    if (!found || d.auxiliary() == (session == 0)) found = &d;
  }
  return found;
}

std::string Utf(JNIEnv* env, jstring s) {
  if (!s) return "";
  const char* c = env->GetStringUTFChars(s, nullptr);
  std::string r(c);
  env->ReleaseStringUTFChars(s, c);
  return r;
}

jint ae_setup(JNIEnv* env, jobject thiz, jobject weak, jstring jtype, jstring juuid, jint priority, jint session, jint,
              jstring, jintArray jid, jobjectArray jdescriptor, jobject, jboolean probe) {
  const Description* what = Find(Utf(env, jtype), Utf(env, juuid), session);
  if (!what || session < 0) return JavaStatus(kBadValue);
  jobject descriptor = DescriptorOf(env, *what);
  if (jdescriptor) env->SetObjectArrayElement(jdescriptor, 0, descriptor);
  env->DeleteLocalRef(descriptor);
  auto h = std::make_unique<Handle>();
  h->priority = priority;
  int status = kOk;
  bool made = false;
  std::vector<Event> events;
  if (!probe) {
    h->weak = env->NewGlobalRef(weak);
    std::lock_guard<std::mutex> l(gLock);
    for (auto& e : gEffects) {
      if (e->session == session && e->what == what) h->effect = e;
    }
    if (!h->effect) {
      h->effect = std::make_shared<Effect>();
      h->effect->id = gNextId++;
      h->effect->session = session;
      h->effect->what = what;
      AddLocked(h->effect);
      made = true;
    }
    auto& handles = h->effect->handles;
    size_t at = 0;
    while (at < handles.size() && handles[at]->priority > priority) at++;
    if (at > 0) status = kAlreadyExists;
    else if (!handles.empty()) events.push_back({env->NewLocalRef(handles[0]->weak), kControlStatus, 0, nullptr});
    handles.insert(handles.begin() + long(at), h.get());
    jint id = h->effect->id;
    env->SetIntArrayRegion(jid, 0, 1, &id);
  }
  env->SetLongField(thiz, gNativeEffect, reinterpret_cast<jlong>(h.release()));
  Post(env, events);
  if (made) Tell();
  return JavaStatus(status);
}

void ae_release(JNIEnv* env, jobject thiz) {
  std::unique_ptr<Handle> h(Get(env, thiz));
  if (!h) return;
  env->SetLongField(thiz, gNativeEffect, 0);
  std::vector<Event> events;
  if (h->effect) {
    std::lock_guard<std::mutex> l(gLock);
    auto& handles = h->effect->handles;
    bool first = handles[0] == h.get();
    handles.erase(std::remove(handles.begin(), handles.end(), h.get()), handles.end());
    if (handles.empty()) {
      RemoveLocked(h->effect);
    } else if (first) {
      events.push_back({env->NewLocalRef(handles[0]->weak), kControlStatus, 1, nullptr});
    }
  }
  if (h->weak) env->DeleteGlobalRef(h->weak);
  Post(env, events);
  if (h->effect && !Plays(*h->effect)) Tell();
}

/// The handle, if it has control; else the status to return.
Handle* Controls(JNIEnv* env, jobject thiz, int* status) {
  Handle* h = Get(env, thiz);
  if (!h) {
    *status = kNoInit;
    return nullptr;
  }
  if (h->effect) {
    std::lock_guard<std::mutex> l(gLock);
    if (h->effect->handles[0] == h) return h;
  }
  *status = kInvalidOperation;
  return nullptr;
}

/// References to all but the handle `h` of its effect, under gLock.
void OthersLocked(JNIEnv* env, Handle* h, int what, int arg, jbyteArray data, std::vector<Event>* events) {
  for (Handle* other : h->effect->handles) {
    if (other == h) continue;
    events->push_back({env->NewLocalRef(other->weak), what, arg,
                       data ? static_cast<jbyteArray>(env->NewLocalRef(data)) : nullptr});
  }
}

jint ae_setEnabled(JNIEnv* env, jobject thiz, jboolean on) {
  int status = kOk;
  Handle* h = Controls(env, thiz, &status);
  if (!h) return JavaStatus(status);
  std::vector<Event> events;
  bool changed;
  {
    std::lock_guard<std::mutex> l(gLock);
    changed = h->effect->enabled.exchange(on) != bool(on);
    if (changed) OthersLocked(env, h, kEnabledStatus, on ? 1 : 0, nullptr, &events);
  }
  Post(env, events);
  if (changed && !Plays(*h->effect)) Tell();
  return 0;
}

jboolean ae_getEnabled(JNIEnv* env, jobject thiz) {
  Handle* h = Get(env, thiz);
  return h && h->effect && h->effect->enabled;
}

jboolean ae_hasControl(JNIEnv* env, jobject thiz) {
  int status;
  return Controls(env, thiz, &status) != nullptr;
}

std::vector<uint8_t> Bytes(JNIEnv* env, jbyteArray a, int size) {
  std::vector<uint8_t> v(size_t(std::clamp(size, 0, a ? int(env->GetArrayLength(a)) : 0)));
  if (!v.empty()) env->GetByteArrayRegion(a, 0, jsize(v.size()), reinterpret_cast<jbyte*>(v.data()));
  return v;
}

jint ae_setParameter(JNIEnv* env, jobject thiz, jint psize, jbyteArray jparam, jint vsize, jbyteArray jvalue) {
  int status = kOk;
  Handle* h = Controls(env, thiz, &status);
  if (!h) return JavaStatus(status);
  if (!jparam || !jvalue) return JavaStatus(kBadValue);
  std::vector<uint8_t> param = Bytes(env, jparam, psize), value = Bytes(env, jvalue, vsize);
  std::vector<Event> events;
  {
    std::lock_guard<std::mutex> l(gLock);
    status = SetParameter(h->effect->what->kind, h->effect->settings, param.data(), int(param.size()), value.data(),
                          int(value.size()));
    if (status == kOk) h->effect->version++;
    if (status == kOk && h->effect->handles.size() > 1) {  // effect_param_t: status, sizes, both padded to words
      std::vector<uint8_t> data;
      Writer(&data) << int32_t(0) << int32_t(param.size()) << int32_t(value.size());
      data.insert(data.end(), param.begin(), param.end());
      data.resize((data.size() + 3) & ~size_t(3));
      jint at = jint(data.size());
      data.insert(data.end(), value.begin(), value.end());
      jbyteArray jdata = env->NewByteArray(jsize(data.size()));
      env->SetByteArrayRegion(jdata, 0, jsize(data.size()), reinterpret_cast<const jbyte*>(data.data()));
      OthersLocked(env, h, kParameterChanged, at, jdata, &events);
      env->DeleteLocalRef(jdata);
    }
  }
  Post(env, events);
  return JavaStatus(status);
}

jint ae_getParameter(JNIEnv* env, jobject thiz, jint psize, jbyteArray jparam, jint vsize, jbyteArray jvalue) {
  Handle* h = Get(env, thiz);
  if (!h) return JavaStatus(kNoInit);
  if (!h->effect) return JavaStatus(kInvalidOperation);
  if (!jparam || !jvalue) return JavaStatus(kBadValue);
  std::vector<uint8_t> param = Bytes(env, jparam, psize), value;
  int status;
  {
    std::lock_guard<std::mutex> l(gLock);
    status = GetParameter(h->effect->what->kind, h->effect->settings, param.data(), int(param.size()), &value);
  }
  if (status != kOk) return JavaStatus(status);
  int n = std::min({int(value.size()), int(vsize), int(env->GetArrayLength(jvalue))});
  env->SetByteArrayRegion(jvalue, 0, n, reinterpret_cast<const jbyte*>(value.data()));
  return n;
}

jint ae_command(JNIEnv* env, jobject thiz, jint, jint, jbyteArray, jint, jbyteArray) {
  int status = kOk;
  return Controls(env, thiz, &status) ? 0 : JavaStatus(status);
}

jobjectArray Descriptors(JNIEnv* env, const std::vector<const Description*>& all) {
  jobjectArray a = env->NewObjectArray(jsize(all.size()), gDescriptor, nullptr);
  for (size_t i = 0; a && i < all.size(); i++) {
    jobject d = DescriptorOf(env, *all[i]);
    env->SetObjectArrayElement(a, jsize(i), d);
    env->DeleteLocalRef(d);
  }
  return a;
}

jobjectArray ae_query(JNIEnv* env, jclass) {
  std::vector<const Description*> all;
  for (const auto& d : kDescriptions) all.push_back(&d);
  return Descriptors(env, all);
}

jobjectArray ae_queryPreProcessing(JNIEnv* env, jclass, jint session) {
  std::vector<const Description*> all;
  {
    std::lock_guard<std::mutex> l(gLock);
    for (auto& e : gEffects) {
      if (e->session == session && !Plays(*e)) all.push_back(e->what);
    }
  }
  return Descriptors(env, all);
}

void ae_init(JNIEnv*, jclass) {}

// ---- android.media.audiofx.Visualizer --------------------------------------------------------------------------

jclass gVisualizer;
jfieldID gNativeVisualizer;  // Visualizer.mNativeVisualizer
jfieldID gPeak, gRms;        // Visualizer.MeasurementPeakRms
jmethodID gPostCapture;      // static void postEventFromNative(Object, int, int, byte[])
constexpr int kMinCapture = 128, kMaxCapture = 1024, kMaxCaptureRate = 20000;  // (the rate in mHz)
constexpr int kSilent = -9600;  // mB

class Visualizer {
 public:
  Visualizer(JNIEnv* env, jobject weak, int session) : weak_(env->NewGlobalRef(weak)), effect_(std::make_shared<Effect>()) {
    for (const auto& d : kDescriptions) {
      if (d.kind == kVisualizer) effect_->what = &d;
    }
    effect_->id = gNextId++;
    effect_->session = session;
    {
      std::lock_guard<std::mutex> l(gLock);
      AddLocked(effect_);
    }
    Tell();
  }

  void Release(JNIEnv* env) {
    SetEnabled(false);
    {
      std::lock_guard<std::mutex> l(gLock);
      RemoveLocked(effect_);
    }
    env->DeleteGlobalRef(weak_);
  }

  int id() const { return effect_->id; }
  bool enabled() const { return effect_->enabled; }

  void SetEnabled(bool on) {
    if (effect_->enabled.exchange(on) == on) return;
    if (on) Watch();
    else Unwatch();
  }

  int SetSize(int size) {
    if (enabled()) return kInvalidOperation;
    if (size < kMinCapture || size > kMaxCapture || (size & (size - 1))) return kBadValue;
    size_ = size;
    return kOk;
  }
  int size() const { return size_; }
  int scaling = 0, measurement = 0;

  int Periodic(int millihertz, bool wave, bool fft) {
    if (millihertz > kMaxCaptureRate) return kBadValue;
    Unwatch();
    millihertz_ = millihertz;
    wave_ = wave;
    fft_ = fft;
    if (enabled()) Watch();
    return kOk;
  }

  /// In mHz.
  int Rate() {
    for (auto& t : Taps()) {
      std::lock_guard<std::mutex> l(t->lock);
      if (t->count) return t->rate * 1000;
    }
    return 48000 * 1000;
  }

  /// What is heard now: 8 bits, 128 is silence.
  void Wave(uint8_t* out) {
    std::vector<float> all(size_t(size_), 0.f);
    int64_t now = NowNs();
    int channels = 0;
    for (auto& t : Taps()) {
      std::lock_guard<std::mutex> l(t->lock);
      int64_t end = End(*t, now);
      if (end < 0) continue;
      channels = std::max(channels, t->channels);
      for (int i = 0; i < size_; i++) {
        int64_t at = end - size_ + i;
        if (at >= 0) all[size_t(i)] += t->sum[size_t(at & (Tap::kSize - 1))];
      }
    }
    float peak = 0;
    for (float v : all) peak = std::max(peak, fabsf(v));
    float scale = scaling == 0 ? (peak > 0 ? 0.99f / peak : 1) : 1.f / float(std::max(channels, 1));
    for (int i = 0; i < size_; i++) out[i] = uint8_t(std::clamp(lrintf(all[size_t(i)] * scale * 128) + 128, 0l, 255l));
  }

  /// As Android's: the real parts of the first and of the last frequency, then both parts of those
  /// between, in 8 bits; what does not fit is halved until it does.
  void Fft(const uint8_t* wave, int8_t* out) {
    std::vector<std::complex<float>> v(static_cast<size_t>(size_));
    for (int i = 0; i < size_; i++) v[size_t(i)] = float(int(wave[i]) - 128);
    andropkg_dsp::Fft(v.data(), size_, false);
    auto fit = [this](float x) {
      int i = int(floorf(x * 8 / float(size_)));
      while (i > 127 || i < -128) i >>= 1;
      return int8_t(i);
    };
    out[0] = fit(v[0].real());
    out[1] = fit(v[size_t(size_) / 2].real());
    for (int i = 1; i < size_ / 2; i++) {
      out[2 * i] = fit(v[size_t(i)].real());
      out[2 * i + 1] = fit(v[size_t(i)].imag());
    }
  }

  void Measure(int* peak_mb, int* rms_mb) {
    float peak = 0;
    double square = 0;
    int64_t now = NowNs(), count = 0;
    for (auto& t : Taps()) {
      std::lock_guard<std::mutex> l(t->lock);
      int64_t end = End(*t, now);
      if (end < 0) continue;
      int64_t n = std::min<int64_t>(end, t->rate / 2);  // the last half second
      for (int64_t at = end - n; at < end; at++) {
        peak = std::max(peak, t->peak[size_t(at & (Tap::kSize - 1))]);
        square += double(t->square[size_t(at & (Tap::kSize - 1))]);
      }
      count = std::max(count, n);
    }
    auto mb = [](double v) { return v < 0.000016 ? kSilent : int(2000 * log10(v)); };
    *peak_mb = mb(double(peak));
    *rms_mb = count ? mb(sqrt(square / double(count))) : kSilent;
  }

 private:
  std::vector<std::shared_ptr<Tap>> Taps() {
    std::vector<std::shared_ptr<Tap>> all;
    std::lock_guard<std::mutex> l(gLock);
    auto& taps = effect_->taps;
    taps.erase(std::remove_if(taps.begin(), taps.end(), [](auto& t) { return t.expired(); }), taps.end());
    for (auto& t : taps) {
      if (auto p = t.lock()) all.push_back(std::move(p));
    }
    return all;
  }

  /// The end of what is heard now, or -1 if the source is silent.
  static int64_t End(const Tap& t, int64_t now) {
    int64_t since = now - t.last_ns;
    if (t.count == 0 || since > int64_t(t.delay_ms + 200) * 1000000) return -1;
    return std::min(t.count, t.count - int64_t(t.delay_ms) * t.rate / 1000 + since * t.rate / 1000000000);
  }

  void Watch() {
    if (millihertz_ <= 0 || (!wave_ && !fft_)) return;
    stop_ = false;
    thread_ = std::thread([this] { Capture(); });
  }

  void Unwatch() {
    {
      std::lock_guard<std::mutex> l(wait_lock_);
      stop_ = true;
    }
    wait_.notify_all();
    if (!thread_.joinable()) return;
    if (thread_.get_id() == std::this_thread::get_id()) thread_.detach();
    else thread_.join();
  }

  void Capture() {
    pthread_setname_np("Visualizer");
    AttachedEnv env(gVm);
    if (!env) return;
    std::vector<uint8_t> wave(static_cast<size_t>(size_));
    std::vector<int8_t> fft(static_cast<size_t>(size_));
    std::unique_lock<std::mutex> l(wait_lock_);
    while (!wait_.wait_for(l, std::chrono::microseconds(1000000000ll / millihertz_), [this] { return stop_; })) {
      Wave(wave.data());
      if (wave_) Send(env.get(), 0, reinterpret_cast<const jbyte*>(wave.data()));
      if (!fft_) continue;
      Fft(wave.data(), fft.data());
      Send(env.get(), 1, fft.data());
    }
  }

  void Send(JNIEnv* env, int what, const jbyte* data) {
    jbyteArray a = env->NewByteArray(size_);
    if (!a) return;
    env->SetByteArrayRegion(a, 0, size_, data);
    env->CallStaticVoidMethod(gVisualizer, gPostCapture, weak_, what, Rate(), a);
    if (env->ExceptionCheck()) env->ExceptionClear();
    env->DeleteLocalRef(a);
  }

  jobject weak_;
  std::shared_ptr<Effect> effect_;
  int size_ = kMaxCapture;
  int millihertz_ = 0;
  bool wave_ = false, fft_ = false;
  std::mutex wait_lock_;
  std::condition_variable wait_;
  bool stop_ = false;
  std::thread thread_;
};

Visualizer* GetV(JNIEnv* env, jobject thiz) { return reinterpret_cast<Visualizer*>(env->GetLongField(thiz, gNativeVisualizer)); }

jint vi_setup(JNIEnv* env, jobject thiz, jobject weak, jint session, jintArray jid, jobject) {
  if (session < 0) return JavaStatus(kBadValue);
  auto* v = new Visualizer(env, weak, session);
  jint id = v->id();
  env->SetIntArrayRegion(jid, 0, 1, &id);
  env->SetLongField(thiz, gNativeVisualizer, reinterpret_cast<jlong>(v));
  return 0;
}

void vi_release(JNIEnv* env, jobject thiz) {
  Visualizer* v = GetV(env, thiz);
  if (!v) return;
  env->SetLongField(thiz, gNativeVisualizer, 0);
  v->Release(env);
  delete v;
}

void vi_init(JNIEnv*, jclass) {}
jint vi_setEnabled(JNIEnv* env, jobject thiz, jboolean on) {
  Visualizer* v = GetV(env, thiz);
  if (!v) return JavaStatus(kNoInit);
  v->SetEnabled(on);
  return 0;
}
jboolean vi_getEnabled(JNIEnv* env, jobject thiz) { Visualizer* v = GetV(env, thiz); return v && v->enabled(); }
jintArray vi_sizeRange(JNIEnv* env, jclass) {
  const jint range[] = {kMinCapture, kMaxCapture};
  jintArray a = env->NewIntArray(2);
  if (a) env->SetIntArrayRegion(a, 0, 2, range);
  return a;
}
jint vi_maxRate(JNIEnv*, jclass) { return kMaxCaptureRate; }
jint vi_setSize(JNIEnv* env, jobject thiz, jint size) { Visualizer* v = GetV(env, thiz); return JavaStatus(v ? v->SetSize(size) : kNoInit); }
jint vi_getSize(JNIEnv* env, jobject thiz) { Visualizer* v = GetV(env, thiz); return v ? v->size() : -1; }
jint vi_setScaling(JNIEnv* env, jobject thiz, jint mode) {
  Visualizer* v = GetV(env, thiz);
  if (!v || mode < 0 || mode > 1) return JavaStatus(v ? kBadValue : kNoInit);
  v->scaling = mode;
  return 0;
}
jint vi_getScaling(JNIEnv* env, jobject thiz) { Visualizer* v = GetV(env, thiz); return v ? v->scaling : -1; }
jint vi_setMeasurement(JNIEnv* env, jobject thiz, jint mode) {
  Visualizer* v = GetV(env, thiz);
  if (!v || mode < 0 || mode > 1) return JavaStatus(v ? kBadValue : kNoInit);
  v->measurement = mode;
  return 0;
}
jint vi_getMeasurement(JNIEnv* env, jobject thiz) { Visualizer* v = GetV(env, thiz); return v ? v->measurement : 0; }
jint vi_rate(JNIEnv* env, jobject thiz) { Visualizer* v = GetV(env, thiz); return v ? v->Rate() : -1; }

jint Capture(JNIEnv* env, jobject thiz, jbyteArray out, bool fft) {
  Visualizer* v = GetV(env, thiz);
  if (!v) return JavaStatus(kNoInit);
  if (!out || env->GetArrayLength(out) != v->size()) return JavaStatus(kBadValue);
  std::vector<uint8_t> wave(size_t(v->size()), 128);
  if (v->enabled()) v->Wave(wave.data());
  std::vector<int8_t> spectrum(wave.size());
  if (fft) v->Fft(wave.data(), spectrum.data());
  env->SetByteArrayRegion(out, 0, v->size(), fft ? spectrum.data() : reinterpret_cast<const jbyte*>(wave.data()));
  return 0;
}
jint vi_wave(JNIEnv* env, jobject thiz, jbyteArray out) { return Capture(env, thiz, out, false); }
jint vi_fft(JNIEnv* env, jobject thiz, jbyteArray out) { return Capture(env, thiz, out, true); }

jint vi_measure(JNIEnv* env, jobject thiz, jobject out) {
  Visualizer* v = GetV(env, thiz);
  if (!v) return JavaStatus(kNoInit);
  if (!out) return JavaStatus(kBadValue);
  int peak = kSilent, rms = kSilent;
  if (v->enabled() && v->measurement == 1) v->Measure(&peak, &rms);
  env->SetIntField(out, gPeak, peak);
  env->SetIntField(out, gRms, rms);
  return 0;
}

jint vi_periodic(JNIEnv* env, jobject thiz, jint rate, jboolean wave, jboolean fft) {
  Visualizer* v = GetV(env, thiz);
  return JavaStatus(v ? v->Periodic(rate, wave, fft) : kNoInit);
}

#define M(name, sig, fn) {const_cast<char*>(name), const_cast<char*>(sig), reinterpret_cast<void*>(fn)}
const JNINativeMethod kAudioEffect[] = {
    M("native_init", "()V", ae_init),
    M("native_setup",
      "(Ljava/lang/Object;Ljava/lang/String;Ljava/lang/String;IIILjava/lang/String;[I[Ljava/lang/Object;Landroid/os/Parcel;Z)I",
      ae_setup),
    M("native_finalize", "()V", ae_release),
    M("native_release", "()V", ae_release),
    M("native_setEnabled", "(Z)I", ae_setEnabled),
    M("native_getEnabled", "()Z", ae_getEnabled),
    M("native_hasControl", "()Z", ae_hasControl),
    M("native_setParameter", "(I[BI[B)I", ae_setParameter),
    M("native_getParameter", "(I[BI[B)I", ae_getParameter),
    M("native_command", "(II[BI[B)I", ae_command),
    M("native_query_effects", "()[Ljava/lang/Object;", ae_query),
    M("native_query_pre_processing", "(I)[Ljava/lang/Object;", ae_queryPreProcessing),
};
const JNINativeMethod kVisualizerMethods[] = {
    M("native_init", "()V", vi_init),
    M("native_setup", "(Ljava/lang/Object;I[ILandroid/os/Parcel;)I", vi_setup),
    M("native_finalize", "()V", vi_release),
    M("native_release", "()V", vi_release),
    M("native_setEnabled", "(Z)I", vi_setEnabled),
    M("native_getEnabled", "()Z", vi_getEnabled),
    M("getCaptureSizeRange", "()[I", vi_sizeRange),
    M("getMaxCaptureRate", "()I", vi_maxRate),
    M("native_setCaptureSize", "(I)I", vi_setSize),
    M("native_getCaptureSize", "()I", vi_getSize),
    M("native_setScalingMode", "(I)I", vi_setScaling),
    M("native_getScalingMode", "()I", vi_getScaling),
    M("native_setMeasurementMode", "(I)I", vi_setMeasurement),
    M("native_getMeasurementMode", "()I", vi_getMeasurement),
    M("native_getSamplingRate", "()I", vi_rate),
    M("native_getWaveForm", "([B)I", vi_wave),
    M("native_getFft", "([B)I", vi_fft),
    M("native_getPeakRms", "(Landroid/media/audiofx/Visualizer$MeasurementPeakRms;)I", vi_measure),
    M("native_setPeriodicCapture", "(IZZ)I", vi_periodic),
};
#undef M

jclass Global(JNIEnv* env, const char* name) {
  jclass c = env->FindClass(name);
  jclass g = static_cast<jclass>(env->NewGlobalRef(c));
  env->DeleteLocalRef(c);
  return g;
}

}  // namespace

// ---- for whatever plays (audio_effects.h) ------------------------------------------------------------------------

EXPORT int andropkg_new_audio_session(void) { return gNextId++; }

EXPORT void* andropkg_effects_source(int session, int delay_ms) { return new Source(session, delay_ms); }

EXPORT void andropkg_effects_source_session(void* source, int session) {
  if (source) static_cast<Source*>(source)->SetSession(session);
}

EXPORT void andropkg_effects_source_delay(void* source, int delay_ms) {
  if (source) static_cast<Source*>(source)->SetDelay(delay_ms);
}

EXPORT int andropkg_effects_source_send(void* source, int effect_id, float level) {
  return source && static_cast<Source*>(source)->SetSend(effect_id, level);
}

EXPORT void andropkg_effects_source_free(void* source) { delete static_cast<Source*>(source); }

EXPORT void andropkg_effects_process(void* source, float* const* channels, int count, int stride, int frames, int rate) {
  if (source) static_cast<Source*>(source)->Process(channels, count, stride, frames, rate);
}

EXPORT void andropkg_effects_process_pcm(void* source, void* pcm, int is_float, int channels, int frames, int rate) {
  auto* s = static_cast<Source*>(source);
  if (!s || s->Idle() || channels < 1 || channels > kMaxChannels || frames < 1) return;
  static thread_local std::vector<float> converted;
  auto* shorts = static_cast<int16_t*>(pcm);
  auto* floats = static_cast<float*>(pcm);
  size_t samples = size_t(frames) * size_t(channels);
  if (!is_float) {
    converted.resize(samples);
    for (size_t i = 0; i < samples; i++) converted[i] = float(shorts[i]) / 32768.f;
    floats = converted.data();
  }
  float* planes[kMaxChannels];
  for (int c = 0; c < channels; c++) planes[c] = floats + c;
  s->Process(planes, channels, channels, frames, rate);
  if (is_float) return;
  for (size_t i = 0; i < samples; i++) shorts[i] = int16_t(std::clamp(lrintf(floats[i] * 32768.f), -32768l, 32767l));
}

EXPORT int andropkg_effects_wanted(void* source) { return source && static_cast<Source*>(source)->Wanted(); }

EXPORT void andropkg_effects_watch(void (*fn)(void*), void* ctx) {
  std::lock_guard<std::mutex> l(gLock);
  gWatchers.push_back({fn, ctx});
}

EXPORT void andropkg_effects_unwatch(void* ctx) {
  std::lock_guard<std::recursive_mutex> t(gTelling);
  std::lock_guard<std::mutex> l(gLock);
  gWatchers.erase(std::remove_if(gWatchers.begin(), gWatchers.end(), [ctx](auto& w) { return w.second == ctx; }), gWatchers.end());
}

EXPORT int andropkg_effects_voice(int session) {
  int wanted = 0;
  std::lock_guard<std::mutex> l(gLock);
  for (auto& e : gEffects) {
    if (e->session != session || !e->enabled) continue;
    if (e->what->kind == kEchoCanceler) wanted |= ANDROPKG_VOICE_AEC;
    if (e->what->kind == kNoiseSuppressor) wanted |= ANDROPKG_VOICE_NS;
    if (e->what->kind == kGainControl) wanted |= ANDROPKG_VOICE_AGC;
  }
  return wanted;
}

/// libaudioeffect_jni, which AudioEffect and Visualizer load (builtin_libraries.cc).
void andropkg_load_audio_effects(JNIEnv* env) {
  static bool done = false;
  if (done) return;
  done = true;
  env->GetJavaVM(&gVm);
  gAudioEffect = Global(env, "android/media/audiofx/AudioEffect");
  gDescriptor = Global(env, "android/media/audiofx/AudioEffect$Descriptor");
  gVisualizer = Global(env, "android/media/audiofx/Visualizer");
  jclass measurement = env->FindClass("android/media/audiofx/Visualizer$MeasurementPeakRms");
  // Looking up a field or a static method initializes the class, which calls its native_init:
  // both classes' natives come first.
  using andropkg_media::RegisterDeclared;
  RegisterDeclared(env, "android/media/audiofx/AudioEffect", kAudioEffect, std::size(kAudioEffect));
  RegisterDeclared(env, "android/media/audiofx/Visualizer", kVisualizerMethods, std::size(kVisualizerMethods));
  andropkg_media::RegisterNativeDefaults(env, "android/media/audiofx/SourceDefaultEffect");
  andropkg_media::RegisterNativeDefaults(env, "android/media/audiofx/StreamDefaultEffect");
  gNativeEffect = env->GetFieldID(gAudioEffect, "mNativeAudioEffect", "J");
  gPostEffectEvent = env->GetStaticMethodID(gAudioEffect, "postEventFromNative", "(Ljava/lang/Object;IIILjava/lang/Object;)V");
  gNewDescriptor = env->GetMethodID(gDescriptor, "<init>",
      "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)V");
  gNativeVisualizer = env->GetFieldID(gVisualizer, "mNativeVisualizer", "J");
  gPostCapture = env->GetStaticMethodID(gVisualizer, "postEventFromNative", "(Ljava/lang/Object;II[B)V");
  gPeak = env->GetFieldID(measurement, "mPeak", "I");
  gRms = env->GetFieldID(measurement, "mRms", "I");
  env->DeleteLocalRef(measurement);
}
