// andropkg: Matroska and WebM files (RFC 9559). Each track goes through the clusters on its own, from block to block.
// See demuxer.h.
#include <cmath>
#include <deque>

#include "bits.h"
#include "demuxer.h"

namespace andropkg_media {
namespace {

enum : uint32_t {
  kSegment = 0x18538067, kInfo = 0x1549a966, kTracks = 0x1654ae6b, kCues = 0x1c53bb6b, kCluster = 0x1f43b675,
  kSeekHead = 0x114d9b74, kTags = 0x1254c367, kChapters = 0x1043a770, kAttachments = 0x1941a469,
};

struct Element {
  uint32_t id = 0;
  int64_t at = 0, body = 0, end = 0;
  // `end` is that of what it is in: its size isn't known (a live stream's), or it is larger (cut off, or broken).
  bool open = false, cut = false;
};

/// The elements inside of a piece of memory.
class Elements {
 public:
  Elements(const uint8_t* d, size_t n) : d_(d), n_(n) {}
  bool Next() {
    uint64_t v;
    if (!Number(true, &v)) return false;
    id = uint32_t(v);
    if (!Number(false, &v) || v > n_ - at_) return false;
    body = d_ + at_;
    size = size_t(v);
    at_ += size;
    return true;
  }
  uint64_t Int() const {
    uint64_t v = 0;
    for (size_t i = 0; i < size && i < 8; i++) v = v << 8 | body[i];
    return v;
  }
  double Float() const {
    double v = 0;
    if (size == 4) {
      const uint32_t bits = Be32(body);
      float f;
      memcpy(&f, &bits, 4);
      v = double(f);
    } else if (size == 8) {
      const uint64_t bits = Be64(body);
      memcpy(&v, &bits, 8);
    }
    return std::isfinite(v) ? v : 0;
  }
  std::string Text() const { return std::string(reinterpret_cast<const char*>(body), strnlen(reinterpret_cast<const char*>(body), size)); }
  uint32_t id = 0;
  const uint8_t* body = nullptr;
  size_t size = 0;

 private:
  bool Number(bool marker, uint64_t* out) {
    if (at_ >= n_ || !d_[at_]) return false;
    const int more = __builtin_clz(d_[at_]) - 24;
    if (size_t(more) >= n_ - at_) return false;
    uint64_t v = marker ? d_[at_] : d_[at_] & (0x7f >> more);
    for (int i = 1; i <= more; i++) v = v << 8 | d_[at_ + size_t(i)];
    at_ += size_t(more) + 1;
    *out = v;
    return true;
  }
  const uint8_t* d_;
  size_t n_, at_ = 0;
};

struct Frame {
  int64_t at = 0, time_us = 0;
  size_t size = 0;
  bool sync = true;
};

struct Track {
  uint64_t number = 0;
  bool video = false;
  bool vorbis = false;
  int nal_length = 0;
  int64_t frame_ns = 0;  // DefaultDuration
  Bytes stripped;        // what was left out at the beginning of each frame
  // Where it is: the next element to look at, inside of a cluster or not, and the frames of the last block.
  int64_t next = 0, cluster_end = 0, cluster_time = 0;
  bool in_cluster = false, open_cluster = false;
  std::deque<Frame> frames;
};

struct Cue {
  int64_t time_us, cluster;
  uint64_t track;
};

class MatroskaDemuxer : public Demuxer {
 public:
  explicit MatroskaDemuxer(std::shared_ptr<Reader> in) : in_(std::move(in)) {}

  bool Open() {
    Element e;
    if (!ElementAt(0, in_->end(), &e) || e.id != 0x1a45dfa3) return false;
    const Bytes head = in_->Get(e.body, size_t(std::min<int64_t>(e.end - e.body, 4096)));
    for (Elements h(head.data(), head.size()); h.Next();) if (h.id == 0x4282 && h.Text() == "webm") webm_ = true;
    if (!ElementAt(e.end, in_->end(), &e) || e.id != kSegment) return false;
    segment_ = e.body;
    segment_end_ = e.end;
    int64_t cues = -1, tracks_at = -1;
    for (int64_t at = segment_; ElementAt(at, segment_end_, &e); at = e.end) {
      if (e.id == kCluster) {
        first_cluster_ = e.at;
        break;
      }
      if (e.id == kSeekHead) {
        const Bytes b = Whole(e);
        for (Elements s(b.data(), b.size()); s.Next();) {
          if (s.id != 0x4dbb) continue;
          uint64_t what = 0, where = 0;
          for (Elements k(s.body, s.size); k.Next();) {
            if (k.id == 0x53ab) what = k.Int();
            if (k.id == 0x53ac) where = k.Int();
          }
          if (what == kCues) cues = Place(where);
          if (what == kTracks) tracks_at = Place(where);
        }
      }
      if (e.id == kInfo) Info(Whole(e));
      if (e.id == kTracks) Tracks(Whole(e));
      if (e.id == kCues) Cues(Whole(e));
      if (e.open) break;
    }
    if (tracks_.empty() && tracks_at > 0 && ElementAt(tracks_at, segment_end_, &e) && e.id == kTracks) Tracks(Whole(e));
    if (tracks_.empty() || first_cluster_ < 0) return false;
    if (cues_.empty() && cues > 0 && ElementAt(cues, segment_end_, &e) && e.id == kCues) Cues(Whole(e));
    bool video = false;
    for (size_t i = 0; i < tracks_.size(); i++) {
      tracks_[i].next = first_cluster_;
      video |= tracks_[i].video;
      if (duration_us_ > 0) tracks[i].duration_us = duration_us_;
    }
    container_ = webm_ ? (video ? "video/webm" : "audio/webm") : video ? "video/x-matroska" : "audio/x-matroska";
    return true;
  }

  const char* container() const override { return container_; }

  bool At(int track, Sample* s) override {
    Track& t = tracks_[size_t(track)];
    if (!More(&t)) return false;
    s->time_us = t.frames[0].time_us;
    s->sync = t.frames[0].sync;
    return true;
  }

  bool Read(int track, Bytes* data) override {
    Track& t = tracks_[size_t(track)];
    if (!More(&t)) return false;
    const Frame& f = t.frames[0];
    *data = in_->Get(f.at, f.size);
    if (data->size() != f.size) return false;
    if (!t.stripped.empty()) data->insert(data->begin(), t.stripped.begin(), t.stripped.end());
    if (t.vorbis) data->insert(data->end(), 4, 0xff);
    return !t.nal_length || ToStartCodes(t.nal_length, data);
  }

  void Next(int track) override {
    Track& t = tracks_[size_t(track)];
    if (More(&t)) t.frames.pop_front();
  }

  void Seek(int track, int64_t us, SeekMode mode) override {
    Track& t = tracks_[size_t(track)];
    us = std::clamp<int64_t>(us, -kLongest, kLongest);
    Enter(&t, ClusterBefore(us, t));
    // From there to the key frames around the time (a sound track has nothing else).
    Track before, after;
    bool have_before = false, have_after = false;
    for (int64_t from = t.next, back = 1;; back *= 4) {
      while (More(&t)) {
        const Frame& f = t.frames[0];
        if (f.sync && f.time_us <= us) {
          before = t;
          have_before = true;
        }
        if (f.sync && f.time_us >= us) {
          after = t;
          have_after = true;
          break;
        }
        // (Nothing of a later cluster is shown before it begins, but for a few pictures: no key frame.)
        if (mode == SeekMode::kPrevious && have_before && t.in_cluster && Us(t.cluster_time) > us) break;
        t.frames.pop_front();
      }
      if (have_before || from <= first_cluster_) break;
      // No key frame since then: further back, by more each time.
      const int64_t earlier = ClusterBefore(std::max(-kLongest, TimeOf(from) - back), t);
      from = earlier < from && back < kLongest / 4 ? earlier : first_cluster_;
      Enter(&t, from);
      have_after = false;
    }
    bool later = !have_before;
    if (mode == SeekMode::kNext) {
      if (!have_after) return;  // the end
      later = true;
    } else if (mode == SeekMode::kClosest && have_before && have_after) {
      later = after.frames[0].time_us - us < us - before.frames[0].time_us;
    }
    if (later && have_after) t = after;
    else if (have_before) t = before;
    else Enter(&t, first_cluster_);
  }

 private:
  static constexpr int64_t kLongest = int64_t(1) << 60;

  int64_t Us(int64_t time) const { return std::clamp(Scale(time, scale_ns_, 1000), -kLongest, kLongest); }
  static int Int(uint64_t v) { return int(std::min<uint64_t>(v, 1 << 24)); }
  /// Positions are said from the segment's beginning on.
  int64_t Place(uint64_t at) const { return at < uint64_t(kLongest) ? segment_ + int64_t(at) : -1; }

  /// The head of the element at a place.
  bool ElementAt(int64_t at, int64_t end, Element* e) {
    uint8_t h[12];
    const size_t n = in_->Some(at, h, size_t(std::clamp<int64_t>(end - at, 0, 12)));
    if (n < 2 || !h[0]) return false;
    const size_t id_size = size_t(__builtin_clz(h[0]) - 24) + 1;
    if (id_size > 4 || id_size >= n || !h[id_size]) return false;
    e->id = 0;
    for (size_t i = 0; i < id_size; i++) e->id = e->id << 8 | h[i];
    const size_t size_size = size_t(__builtin_clz(h[id_size]) - 24) + 1;
    if (id_size + size_size > n) return false;
    uint64_t size = h[id_size] & (0x7f >> (size_size - 1)), all = uint64_t(1) << (7 * size_size);
    for (size_t i = 1; i < size_size; i++) size = size << 8 | h[id_size + i];
    e->at = at;
    e->body = at + int64_t(id_size + size_size);
    e->open = size == all - 1;
    e->cut = !e->open && size > uint64_t(std::max<int64_t>(0, end - e->body));
    e->end = e->open || e->cut ? end : e->body + int64_t(size);
    return true;
  }

  Bytes Whole(const Element& e) { return in_->Get(e.body, size_t(std::min<int64_t>(e.end - e.body, 64 << 20))); }

  void Info(const Bytes& b) {
    double length = 0;
    for (Elements e(b.data(), b.size()); e.Next();) {
      if (e.id == 0x2ad7b1) scale_ns_ = std::max<int64_t>(1, int64_t(e.Int()));
      if (e.id == 0x4489) length = e.Float();
    }
    length *= double(scale_ns_) / 1000;
    duration_us_ = length > 0 && length < double(kLongest) ? int64_t(length) : -1;
  }

  void Cues(const Bytes& b) {
    for (Elements e(b.data(), b.size()); e.Next();) {
      if (e.id != 0xbb) continue;
      int64_t time = 0;
      for (Elements c(e.body, e.size); c.Next();) {
        if (c.id == 0xb3) time = Us(int64_t(c.Int()));
        if (c.id != 0xb7) continue;
        Cue cue{time, -1, 0};
        for (Elements p(c.body, c.size); p.Next();) {
          if (p.id == 0xf7) cue.track = p.Int();
          if (p.id == 0xf1) cue.cluster = Place(p.Int());
        }
        if (cue.cluster > 0) cues_.push_back(cue);
      }
    }
    std::stable_sort(cues_.begin(), cues_.end(), [](const Cue& a, const Cue& c) { return a.time_us < c.time_us; });
  }

  void Tracks(const Bytes& b) {
    for (Elements e(b.data(), b.size()); e.Next();) {
      if (e.id != 0xae || tracks_.size() >= 64) continue;
      Track t;
      TrackFormat f;
      if (OneTrack(e.body, e.size, &t, &f)) {
        tracks_.push_back(std::move(t));
        tracks.push_back(std::move(f));
      }
    }
  }

  bool OneTrack(const uint8_t* d, size_t n, Track* t, TrackFormat* f) {
    std::string codec;
    Bytes own;  // CodecPrivate
    uint64_t kind = 0, unit = 0;
    int64_t delay = -1, preroll = -1;
    int bits = 16;
    f->language = "eng";  // (what it is when a file doesn't say)
    for (Elements e(d, n); e.Next();) {
      switch (e.id) {
        case 0xd7: t->number = e.Int(); f->id = Int(t->number); break;
        case 0x83: kind = e.Int(); break;
        case 0x86: codec = e.Text(); break;
        case 0x63a2: own.assign(e.body, e.body + e.size); break;
        case 0x22b59c: f->language = e.Text(); break;
        case 0x23e383: t->frame_ns = int64_t(e.Int()); break;
        case 0x56aa: delay = int64_t(e.Int()); break;
        case 0x56bb: preroll = int64_t(e.Int()); break;
        case 0xe0:
          for (Elements v(e.body, e.size); v.Next();) {
            if (v.id == 0xb0) f->width = Int(v.Int());
            if (v.id == 0xba) f->height = Int(v.Int());
            if (v.id == 0x54b0) f->display_width = Int(v.Int());
            if (v.id == 0x54ba) f->display_height = Int(v.Int());
            if (v.id == 0x54b2) unit = v.Int();
            if (v.id == 0x55b0) Colors(v.body, v.size, f);
          }
          break;
        case 0xe1:
          f->rate = 8000;
          f->channels = 1;
          for (Elements a(e.body, e.size); a.Next();) {
            if (a.id == 0xb5) f->rate = int(std::clamp(a.Float(), 0.0, 1e6));
            if (a.id == 0x9f) f->channels = Int(std::min<uint64_t>(a.Int(), 255));
            if (a.id == 0x6264) bits = Int(a.Int());
          }
          break;
        case 0x6d80:
          for (Elements c(e.body, e.size); c.Next();) {
            if (c.id != 0x6240) continue;
            for (Elements k(c.body, c.size); k.Next();) {
              if (k.id == 0x5035) return false;  // encrypted
              if (k.id != 0x5034) continue;
              uint64_t how = 0;
              Bytes with;
              for (Elements z(k.body, k.size); z.Next();) {
                if (z.id == 0x4254) how = z.Int();
                if (z.id == 0x4255) with.assign(z.body, z.body + z.size);
              }
              if (how != 3) return false;  // (compressed subtitles)
              t->stripped = with;
            }
          }
          break;
        default: break;
      }
    }
    t->video = kind == 1;
    if (kind != 1 && kind != 2) return false;
    if (kind == 1 && t->frame_ns > 0) f->frame_rate = float(1e9 / double(t->frame_ns));
    if (kind == 1) f->rate = f->channels = 0;
    if (f->display_width <= 0 || f->display_height <= 0 || unit > 3) {
      f->display_width = f->display_height = 0;
    } else if (unit) {  // not in pixels: centimeters, inches, or only how wide it is for its height
      const int64_t w = f->width, h = f->height, shown_w = f->display_width, shown_h = f->display_height;
      f->display_width = Int(uint64_t(std::max(w, h * shown_w / shown_h)));
      f->display_height = Int(uint64_t(std::max(h, w * shown_h / shown_w)));
    }
    const uint8_t* p = own.data();
    auto begins = [&](const char* with) { return codec.rfind(with, 0) == 0; };
    if (codec == "V_VP8") {
      f->mime = "video/x-vnd.on2.vp8";
    } else if (codec == "V_VP9") {
      f->mime = "video/x-vnd.on2.vp9";
      for (size_t i = 0; i + 2 < own.size() && i + 2 + p[i + 1] <= own.size(); i += 2 + p[i + 1]) {  // {what, size, value}
        if (p[i] == 1) f->profile = 1 << (p[i + 2] & 3);
      }
    } else if (codec == "V_AV1") {
      f->mime = "video/av01";
      ReadAv1Config(p, own.size(), f);
    } else if (codec == "V_MPEG4/ISO/AVC") {
      f->mime = "video/avc";
      t->nal_length = ReadAvcConfig(p, own.size(), f);
    } else if (codec == "V_MPEGH/ISO/HEVC") {
      f->mime = "video/hevc";
      t->nal_length = ReadHevcConfig(p, own.size(), f);
    } else if (begins("V_MPEG4/ISO/")) {
      f->mime = "video/mp4v-es";
      f->csd = {own};
    } else if (codec == "A_OPUS") {
      f->mime = "audio/opus";
      if (own.size() >= 19) {
        if (delay < 0) delay = int64_t(Le16(p + 10)) * 1000000000 / 48000;
        f->csd = {own, Nanoseconds(delay), Nanoseconds(preroll < 0 ? 80000000 : preroll)};
      }
      f->rate = 48000;
    } else if (codec == "A_VORBIS") {
      f->mime = "audio/vorbis";
      t->vorbis = true;
      // Three headers behind their sizes; the comments aren't needed.
      size_t at = 1, sizes[2] = {};
      if (own.empty() || p[0] != 2) return false;
      for (size_t& size : sizes) {
        while (at < own.size() && p[at] == 255) size += 255, at++;
        if (at >= own.size()) return false;
        size += p[at++];
      }
      if (at + sizes[0] + sizes[1] >= own.size()) return false;
      f->csd = {Bytes(p + at, p + at + sizes[0]), Bytes(p + at + sizes[0] + sizes[1], p + own.size())};
    } else if (begins("A_AAC")) {
      f->mime = "audio/mp4a-latm";
      if (own.size() < 2) {  // an old way: A_AAC/MPEG4/LC
        static const int kRates[] = {96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350};
        const bool twice = codec.find("SBR") != std::string::npos;
        int index = 4;
        for (int i = 0; i < 13; i++) if (kRates[i] == (twice ? f->rate / 2 : f->rate)) index = i;
        const int type = codec.find("MAIN") != std::string::npos ? 1 : 2;
        own = {uint8_t(type << 3 | index >> 1), uint8_t((index & 1) << 7 | f->channels << 3)};
      }
      f->csd = {own};
      ReadAacConfig(own.data(), own.size(), f);
    } else if (codec == "A_MPEG/L3") {
      f->mime = "audio/mpeg";
    } else if (codec == "A_FLAC") {
      f->mime = "audio/flac";
      f->csd = {own};
    } else if (codec == "A_AC3" || begins("A_AC3/")) {
      f->mime = "audio/ac3";
    } else if (codec == "A_EAC3") {
      f->mime = "audio/eac3";
    } else if (codec == "A_ALAC") {
      f->mime = "audio/alac";
      f->csd = {own};
    } else if (codec == "A_PCM/INT/LIT" || codec == "A_PCM/FLOAT/IEEE") {
      f->mime = "audio/raw";
      f->pcm_encoding = codec[6] == 'F' ? (bits == 32 ? 4 : 0) : bits == 8 ? 3 : bits == 16 ? 2 : bits == 24 ? 21 : bits == 32 ? 22 : 0;
      if (!f->pcm_encoding) return false;
    } else {
      return false;
    }
    f->max_size = kind == 1 ? size_t(std::max(1, f->width)) * size_t(std::max(1, f->height)) * 3 / 2 : 32768;
    return true;
  }

  static void Colors(const uint8_t* d, size_t n, TrackFormat* f) {
    int primaries = 2, transfer = 2, matrix = 2, range = -1;
    uint64_t most = 0, average = 0;
    double light[10] = {};  // red, green, blue, white; the brightest and the darkest
    for (Elements e(d, n); e.Next();) {
      switch (e.id) {
        case 0x55b1: matrix = int(e.Int()); break;
        case 0x55b9: range = e.Int() == 2 ? 1 : e.Int() == 1 ? 0 : -1; break;
        case 0x55ba: transfer = int(e.Int()); break;
        case 0x55bb: primaries = int(e.Int()); break;
        case 0x55bc: most = e.Int(); break;
        case 0x55bd: average = e.Int(); break;
        case 0x55d0:
          for (Elements m(e.body, e.size); m.Next();) if (m.id >= 0x55d1 && m.id <= 0x55da) light[m.id - 0x55d1] = m.Float();
          break;
        default: break;
      }
    }
    SetColors(primaries, transfer, matrix, range, f);
    if (light[8] <= 0) return;
    f->hdr.assign(25, 0);
    auto put = [&](size_t at, double v) {
      const auto u = uint32_t(std::clamp(v, 0.0, 65535.0) + 0.5);
      f->hdr[at] = uint8_t(u);
      f->hdr[at + 1] = uint8_t(u >> 8);
    };
    for (size_t i = 0; i < 8; i++) put(1 + i * 2, light[i] * 50000);
    put(17, light[8]);
    put(19, light[9] * 10000);
    put(21, double(most));
    put(23, double(average));
  }

  // ---- going through

  void Enter(Track* t, int64_t cluster) {
    t->next = cluster;
    t->in_cluster = false;
    t->frames.clear();
  }

  /// Makes sure that there is a frame. False: there are no more.
  bool More(Track* t) {
    while (t->frames.empty()) {
      if (t->in_cluster && t->next >= t->cluster_end) t->in_cluster = false;
      Element e;
      if (!ElementAt(t->next, t->in_cluster ? t->cluster_end : segment_end_, &e) || (e.cut && e.id != kCluster)) {
        if (t->in_cluster && !t->open_cluster) {  // something broken: the next cluster may be whole
          t->next = t->cluster_end;
          t->in_cluster = false;
          if (t->next < segment_end_) continue;
        }
        return false;
      }
      if (e.id == kCluster) {
        t->next = e.body;
        t->cluster_end = e.end;
        t->cluster_time = 0;
        t->in_cluster = true;
        t->open_cluster = e.open;
        continue;
      }
      if (e.end <= t->next) return false;
      t->next = e.end;
      if (!t->in_cluster) continue;
      if (e.id == 0xe7) {
        t->cluster_time = int64_t(Number(e) & INT64_MAX >> 1);
      } else if (e.id == 0xa3) {
        Block(e.body, e.end, t, -1);
      } else if (e.id == 0xa0) {  // a group: a key frame refers to no other
        Element k, block;
        bool sync = true;
        for (int64_t at = e.body; at < e.end && ElementAt(at, e.end, &k); at = k.end) {
          if (k.id == 0xa1) block = k;
          if (k.id == 0xfb) sync = false;
          if (k.end <= at) break;
        }
        if (block.id) Block(block.body, block.end, t, sync);
      } else if (e.open) {
        return false;
      }
    }
    return true;
  }

  uint64_t Number(const Element& e) {
    uint8_t b[8];
    const size_t n = in_->Some(e.body, b, size_t(std::clamp<int64_t>(e.end - e.body, 0, 8)));
    uint64_t v = 0;
    for (size_t i = 0; i < n; i++) v = v << 8 | b[i];
    return v;
  }

  /// `sync`: -1: its flags say it.
  void Block(int64_t at, int64_t end, Track* t, int sync) {
    uint8_t h[2048];
    const size_t n = in_->Some(at, h, size_t(std::clamp<int64_t>(end - at, 0, 16)));
    if (n < 4 || !h[0]) return;
    size_t p = size_t(__builtin_clz(h[0]) - 24) + 1;
    uint64_t number = h[0] & (0x7f >> (p - 1));
    for (size_t i = 1; i < p && i < n; i++) number = number << 8 | h[i];
    if (number != t->number || p + 3 > n) return;
    const int64_t time = t->cluster_time + int16_t(Be16(h + p));
    const int flags = h[p + 2];
    p += 3;
    Frame f;
    f.time_us = Us(time);
    f.sync = sync < 0 ? flags & 0x80 : sync > 0;
    if (!t->video) f.sync = true;
    const int lacing = flags >> 1 & 3;
    std::vector<size_t> sizes;
    if (lacing) {
      const size_t have = in_->Some(at, h, size_t(std::clamp<int64_t>(end - at, 0, sizeof h)));
      auto number_at = [&](int64_t* v) {  // an EBML number; its bits in `length`
        if (p >= have || !h[p]) return 0;
        const int length = __builtin_clz(h[p]) - 24 + 1;
        if (p + size_t(length) > have) return 0;
        *v = h[p] & (0x7f >> (length - 1));
        for (int i = 1; i < length; i++) *v = *v << 8 | h[p + size_t(i)];
        p += size_t(length);
        return length;
      };
      if (p >= have) return;
      const size_t count = size_t(h[p++]) + 1;
      size_t sum = 0;
      if (lacing == 1) {  // Xiph's
        for (size_t i = 0; i + 1 < count; i++) {
          size_t size = 0;
          while (p < have && h[p] == 255) size += 255, p++;
          if (p >= have) return;
          size += h[p++];
          sizes.push_back(size);
          sum += size;
        }
      } else if (lacing == 3) {  // EBML's: the first, then differences
        int64_t size = 0, v = 0;
        for (size_t i = 0; i + 1 < count; i++) {
          const int length = number_at(&v);
          if (!length) return;
          size = i == 0 ? v : size + v - ((int64_t(1) << (7 * length - 1)) - 1);
          if (size < 0) return;
          sizes.push_back(size_t(size));
          sum += size_t(size);
        }
      } else {  // all the same
        const size_t each = size_t(std::max<int64_t>(0, end - at - int64_t(p))) / count;
        sizes.assign(count - 1, each);
        sum = each * (count - 1);
      }
      const int64_t left = end - at - int64_t(p) - int64_t(sum);
      if (left < 0) return;
      sizes.push_back(size_t(left));
    } else {
      sizes.push_back(size_t(std::max<int64_t>(0, end - at - int64_t(p))));
    }
    f.at = at + int64_t(p);
    for (size_t i = 0; i < sizes.size(); i++) {
      f.size = sizes[i];
      t->frames.push_back(f);
      f.at += int64_t(f.size);
      f.time_us += t->frame_ns / 1000;
    }
  }

  // ---- where to begin

  /// The last cluster that begins at or before a time: by the cues, or, without them, from cluster to cluster.
  int64_t ClusterBefore(int64_t us, const Track& t) {
    int64_t at = first_cluster_;
    bool own = false;
    for (const Cue& c : cues_) own |= c.track == t.number;
    for (const Cue& c : cues_) {
      if (c.time_us > us) break;
      if (!own || c.track == t.number) at = std::max(at, c.cluster);
    }
    if (!cues_.empty()) return at;
    while (clusters_.empty() || clusters_.back().first <= us) {
      Element e;
      int64_t next = first_cluster_;
      if (!clusters_.empty()) {
        if (!ElementAt(clusters_.back().second, segment_end_, &e)) break;
        next = e.open ? e.body : e.end;  // (a live stream's go on until another one begins)
      }
      while (ElementAt(next, segment_end_, &e) && e.id != kCluster && e.end > next) next = e.end;
      if (e.id != kCluster || e.at != next) break;
      clusters_.push_back({TimeOf(next), next});
    }
    for (const auto& c : clusters_) if (c.first <= us) at = c.second;
    return at;
  }

  /// When a cluster begins.
  int64_t TimeOf(int64_t cluster) {
    Element c, e;
    if (!ElementAt(cluster, segment_end_, &c) || c.id != kCluster) return 0;
    for (int64_t at = c.body; ElementAt(at, c.end, &e) && e.end > at; at = e.end) {
      if (e.id == 0xe7) return Us(int64_t(Number(e)));
      if (e.id == 0xa3 || e.id == 0xa0) break;
    }
    return 0;
  }

  std::shared_ptr<Reader> in_;
  std::vector<Track> tracks_;
  std::vector<Cue> cues_;
  std::vector<std::pair<int64_t, int64_t>> clusters_;  // when, where
  int64_t segment_ = 0, segment_end_ = 0, first_cluster_ = -1, scale_ns_ = 1000000, duration_us_ = -1;
  bool webm_ = false;
  const char* container_ = "video/webm";
};

}  // namespace

std::unique_ptr<Demuxer> OpenMatroska(std::shared_ptr<Reader> in) {
  auto x = std::make_unique<MatroskaDemuxer>(std::move(in));
  if (!x->Open()) return nullptr;
  return x;
}

}  // namespace andropkg_media
