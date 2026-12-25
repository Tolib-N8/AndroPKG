// andropkg: sound files that are a stream of frames or packets with heads of their own: MP3, AAC with ADTS heads, AMR,
// and Ogg with Vorbis or Opus. See demuxer.h.
#include <deque>
#include <optional>

#include "demuxer.h"
#include "opus.h"
#include "vorbis_headers.h"

namespace andropkg_media {
namespace {

/// Where the sound begins, behind ID3v2 tags.
int64_t BehindTags(Reader* in) {
  int64_t at = 0;
  for (uint8_t h[10]; in->Read(at, h, 10) && !memcmp(h, "ID3", 3);) {
    at += 10 + ((h[6] & 127) << 21 | (h[7] & 127) << 14 | (h[8] & 127) << 7 | (h[9] & 127)) + (h[5] & 0x10 ? 10 : 0);
  }
  return at;
}

/// One track of frames that all last as long. Their places are found when they are needed, and remembered.
class Frames : public Demuxer {
 public:
  bool At(int, Sample* s) override {
    if (!Known(at_)) return false;
    s->time_us = Scale(int64_t(at_), samples_ * 1000000, rate_);
    return true;
  }
  bool Read(int, Bytes* data) override {
    if (!Known(at_)) return false;
    const Frame& f = frames_[at_];
    *data = in_->Get(f.at + f.head, f.size - f.head);
    return data->size() == f.size - f.head;
  }
  void Next(int) override {
    if (Known(at_)) at_++;
  }
  void Seek(int, int64_t us, SeekMode mode) override {
    us = std::clamp<int64_t>(us, 0, INT64_MAX / 4);
    const int64_t each = samples_ * 1000000;
    int64_t i = Scale(us, rate_, each);
    if (Scale(i + 1, each, rate_) <= us) i++;  // (its time, rounded)
    const int64_t over = us - Scale(i, each, rate_);
    at_ = size_t(i);
    if (mode == SeekMode::kNext && over) at_++;
    if (mode == SeekMode::kClosest && over > Scale(i + 1, each, rate_) - us) at_++;
    if (!Known(at_) && mode != SeekMode::kNext && !frames_.empty()) at_ = frames_.size() - 1;
  }

 protected:
  struct Frame {
    int64_t at;
    uint32_t size, head;  // (its head isn't given on)
  };
  explicit Frames(std::shared_ptr<Reader> in) : in_(std::move(in)) {}

  /// The frame at a place, or the first one after it. False: there is none.
  virtual bool FrameAt(int64_t at, Frame* f) = 0;

  bool Known(size_t i) {
    while (frames_.size() <= i && !ended_) {
      Frame f;
      if (!FrameAt(next_, &f) || f.at + f.size > in_->end()) {
        ended_ = true;
        break;
      }
      frames_.push_back(f);
      next_ = f.at + f.size;
    }
    return i < frames_.size();
  }
  /// How long it all is: counted, if that costs little; or by the size of the first frames.
  int64_t Duration() {
    if (in_->local()) {
      Known(SIZE_MAX - 1);
      return Scale(int64_t(frames_.size()), samples_ * 1000000, rate_);
    }
    Known(20);
    if (in_->size() < 0 || frames_.empty()) return -1;
    int64_t bytes = 0;
    for (const Frame& f : frames_) bytes += f.size;
    return Scale((in_->size() - frames_[0].at) * int64_t(frames_.size()), samples_ * 1000000, bytes * rate_);
  }

  std::shared_ptr<Reader> in_;
  std::vector<Frame> frames_;
  int64_t next_ = 0, samples_ = 1024, rate_ = 44100;
  size_t at_ = 0;
  bool ended_ = false;
};

// ---- MP3

struct MpegHead {
  int size, rate, channels, samples, bitrate, layer;
  bool old;  // MPEG 2 or 2.5
};
bool ReadMpegHead(const uint8_t* p, MpegHead* m) {
  if (p[0] != 0xff || (p[1] & 0xe0) != 0xe0) return false;
  const int version = p[1] >> 3 & 3, layer = 4 - (p[1] >> 1 & 3), bitrate = p[2] >> 4, rate = p[2] >> 2 & 3, more = p[2] >> 1 & 1;
  if (version == 1 || layer == 4 || bitrate == 0 || bitrate == 15 || rate == 3) return false;
  static const int kRates[] = {44100, 48000, 32000};
  static const short kBitrates[5][16] = {
      {0, 32, 64, 96, 128, 160, 192, 224, 256, 288, 320, 352, 384, 416, 448},  // MPEG 1's layers
      {0, 32, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 384},
      {0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320},
      {0, 32, 48, 56, 64, 80, 96, 112, 128, 144, 160, 176, 192, 224, 256},     // MPEG 2's first, and the others
      {0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160}};
  m->old = version != 3;
  m->layer = layer;
  m->rate = kRates[rate] >> (version == 3 ? 0 : version == 2 ? 1 : 2);
  m->bitrate = kBitrates[m->old ? (layer == 1 ? 3 : 4) : layer - 1][bitrate] * 1000;
  m->channels = p[3] >> 6 == 3 ? 1 : 2;
  m->samples = layer == 1 ? 384 : layer == 3 && m->old ? 576 : 1152;
  m->size = layer == 1 ? (12 * m->bitrate / m->rate + more) * 4 : m->samples / 8 * m->bitrate / m->rate + more;
  return m->size >= 24;
}

class Mp3Demuxer : public Frames {
 public:
  explicit Mp3Demuxer(std::shared_ptr<Reader> in) : Frames(std::move(in)) {}
  const char* container() const override { return "audio/mpeg"; }

  bool Open() {
    next_ = BehindTags(in_.get());
    Frame f;
    uint8_t h[4];
    if (!FrameAt(next_, &f) || !in_->Read(f.at, h, 4)) return false;
    memcpy(first_, h, 4);
    MpegHead m;
    ReadMpegHead(h, &m);
    samples_ = m.samples;
    rate_ = m.rate;
    next_ = f.at;
    TrackFormat t;
    t.mime = m.layer == 1 ? "audio/mpeg-L1" : m.layer == 2 ? "audio/mpeg-L2" : "audio/mpeg";
    t.rate = m.rate;
    t.channels = m.channels;
    t.bitrate = m.bitrate;
    t.max_size = 4096;
    // The first frame may be silent, and say how many follow (Xing's and LAME's, or Fraunhofer's).
    const Bytes b = in_->Get(f.at, f.size);
    const size_t xing = 4 + (m.old ? (m.channels == 1 ? 9 : 17) : m.channels == 1 ? 17 : 32);
    int64_t count = 0;
    bool said = false;
    if (b.size() > xing + 8 && (!memcmp(&b[xing], "Xing", 4) || !memcmp(&b[xing], "Info", 4))) {
      said = true;
      const uint32_t has = Be32(&b[xing + 4]);
      size_t at = xing + 8;
      if (has & 1 && at + 4 <= b.size()) count = Be32(&b[at]);
      at += (has & 1 ? 4 : 0) + (has & 2 ? 4 : 0) + (has & 4 ? 100 : 0) + (has & 8 ? 4 : 0);
      if (at + 24 <= b.size() && b[at] >= 'A') {  // (its encoder's name begins there)
        t.delay = b[at + 21] << 4 | b[at + 22] >> 4;
        t.padding = (b[at + 22] & 15) << 8 | b[at + 23];
      }
    } else if (b.size() > 36 + 18 && !memcmp(&b[36], "VBRI", 4)) {
      said = true;
      count = Be32(&b[36 + 14]);
    }
    if (said) next_ = f.at + f.size;
    t.duration_us = count > 0 ? Scale(count, samples_ * 1000000, rate_) : Duration();
    if (!said && !in_->local() && in_->size() > 0) t.duration_us = Scale(in_->size() - f.at, 8000000, m.bitrate);
    tracks = {t};
    return Known(0);
  }

 private:
  bool FrameAt(int64_t at, Frame* f) override {
    // (There may be anything between frames.)
    uint8_t b[2048];
    size_t n = 0;
    for (const int64_t from = at; at < from + 128 * 1024; at += int64_t(n) - 3) {
      n = in_->Some(at, b, at == from && first_[0] ? 4 : sizeof b);
      if (n < 4) return false;
      for (size_t i = 0; i + 4 <= n; i++) if (b[i] == 0xff && IsFrame(at + int64_t(i), b + i, at + int64_t(i) == from, f)) return true;
    }
    return false;
  }
  bool IsFrame(int64_t at, const uint8_t* h, bool expected, Frame* f) {
    MpegHead m, n;
    if (!ReadMpegHead(h, &m) || (first_[0] && !Alike(first_, h))) return false;
    *f = {at, uint32_t(m.size), 0};
    if (expected && first_[0]) return true;  // (whatever follows)
    // A place counts if it goes on from there.
    uint8_t next[4];
    int64_t to = at + m.size;
    for (int i = 0; i < 3; i++, to += n.size) {
      if (!in_->Read(to, next, 4)) break;  // (the last ones)
      if (!memcmp(next, "TAG", 3) || !memcmp(next, "APE", 3) || !memcmp(next, "ID3", 3)) break;
      if (!Alike(h, next) || !ReadMpegHead(next, &n)) return false;
    }
    return true;
  }
  /// The same version, layer and rate.
  static bool Alike(const uint8_t* a, const uint8_t* b) { return a[0] == b[0] && ((a[1] ^ b[1]) & 0xfe) == 0 && ((a[2] ^ b[2]) & 0x0c) == 0; }
  uint8_t first_[4] = {};
};

// ---- AAC with ADTS heads

class AdtsDemuxer : public Frames {
 public:
  explicit AdtsDemuxer(std::shared_ptr<Reader> in) : Frames(std::move(in)) {}
  const char* container() const override { return "audio/aac-adts"; }

  bool Open() {
    next_ = BehindTags(in_.get());
    Frame f, g;
    if (!FrameAt(next_, &f)) return false;
    if (f.at + f.size < in_->end() && !FrameAt(f.at + f.size, &g)) return false;
    uint8_t h[4];
    in_->Read(f.at, h, 4);
    const int type = (h[2] >> 6) + 1, index = h[2] >> 2 & 15, channels = (h[2] & 1) << 2 | h[3] >> 6;
    TrackFormat t;
    t.mime = "audio/mp4a-latm";
    t.csd = {{uint8_t(type << 3 | index >> 1), uint8_t((index & 1) << 7 | channels << 3)}};
    ReadAacConfig(t.csd[0].data(), 2, &t);
    if (!t.rate) return false;
    if (!t.channels) t.channels = 2;
    rate_ = t.rate;
    t.duration_us = Duration();
    t.max_size = 8192;
    tracks = {t};
    return Known(0);
  }

 private:
  bool FrameAt(int64_t at, Frame* f) override {
    uint8_t h[7];
    if (!in_->Read(at, h, 7) || h[0] != 0xff || (h[1] & 0xf6) != 0xf0) return false;
    const uint32_t size = (h[3] & 3u) << 11 | h[4] << 3 | h[5] >> 5, head = h[1] & 1 ? 7 : 9;
    if (size <= head) return false;
    *f = {at, size, head};
    return true;
  }
};

// ---- AMR

class AmrDemuxer : public Frames {
 public:
  explicit AmrDemuxer(std::shared_ptr<Reader> in) : Frames(std::move(in)) {}
  const char* container() const override { return wide_ ? "audio/amr-wb" : "audio/amr"; }

  bool Open() {
    char h[9] = {};
    in_->Some(0, h, 9);
    wide_ = !memcmp(h, "#!AMR-WB\n", 9);
    if (!wide_ && memcmp(h, "#!AMR\n", 6)) return false;
    next_ = wide_ ? 9 : 6;
    rate_ = wide_ ? 16000 : 8000;
    samples_ = rate_ / 50;
    TrackFormat t;
    t.mime = wide_ ? "audio/amr-wb" : "audio/3gpp";
    t.rate = int(rate_);
    t.channels = 1;
    t.max_size = 64;
    t.duration_us = Duration();
    tracks = {t};
    return Known(0);
  }

 private:
  bool FrameAt(int64_t at, Frame* f) override {
    static const int8_t kNarrow[] = {12, 13, 15, 17, 19, 20, 26, 31, 5, 6, 5, 5, -1, -1, -1, 0};
    static const int8_t kWide[] = {17, 23, 32, 36, 40, 46, 50, 58, 60, 5, -1, -1, -1, -1, 0, 0};
    uint8_t h;
    if (!in_->Read(at, &h, 1) || h & 0x83) return false;
    const int size = (wide_ ? kWide : kNarrow)[h >> 3 & 15];
    if (size < 0) return false;
    *f = {at, uint32_t(size) + 1, 0};
    return true;
  }
  bool wide_ = false;
};

// ---- Ogg

class OggDemuxer : public Demuxer {
 public:
  explicit OggDemuxer(std::shared_ptr<Reader> in) : in_(std::move(in)) {}
  const char* container() const override { return "audio/ogg"; }

  bool Open() {
    // The heads of all streams come first, one page each.
    Page p;
    int64_t at = 0;
    for (; PageAt(at, &p) && p.first; at = p.end()) {
      const Bytes b = in_->Get(p.body, p.size);
      if (serial_) continue;
      const bool vorbis = b.size() >= 30 && !memcmp(b.data(), "\1vorbis", 7);
      if (!vorbis && !(b.size() >= 19 && !memcmp(b.data(), "OpusHead", 8))) continue;
      serial_ = p.serial;
      vorbis_ = vorbis;
      format_.csd = {b};
    }
    if (!serial_) return false;
    next_ = at;
    Bytes head;
    Packet k;
    for (int more = vorbis_ ? 2 : 1; more; more--) {  // comments; Vorbis' setup, which begins on the same page
      if (!MorePackets()) return false;
      k = packets_.front();
      packets_.pop_front();
    }
    TrackFormat& t = format_;
    t.mime = vorbis_ ? "audio/vorbis" : "audio/opus";
    const Bytes id = t.csd[0];
    if (vorbis_) {
      const Bytes setup = Data(k);
      headers_ = std::make_unique<VorbisHeaders>();
      if (!headers_->Read(id, setup)) return false;
      t.csd.push_back(setup);
      t.channels = id[11];
      t.rate = int(Le32(&id[12]));
      t.bitrate = std::max(0, int(Le32(&id[20])));
    } else {
      skip_ = int(Le16(&id[10]));
      t.csd.push_back(Nanoseconds(int64_t(skip_) * 1000000000 / 48000));
      t.csd.push_back(Nanoseconds(80000000));
      t.channels = id[9];
      t.rate = 48000;
    }
    if (t.rate <= 0 || t.channels <= 0) return false;
    t.max_size = 65536;
    // The sound begins on a page of its own.
    packets_.clear();
    parts_.clear();
    sound_ = next_;
    started_ = true;
    position_ = -1;
    const int64_t last = LastPosition();
    if (last > 0) t.duration_us = Us(last);
    tracks = {t};
    return true;
  }

  bool At(int, Sample* s) override {
    if (packets_.empty() && !MorePackets()) return false;
    s->time_us = packets_.front().time_us;
    return true;
  }
  bool Read(int, Bytes* data) override {
    if (packets_.empty() && !MorePackets()) return false;
    *data = Data(packets_.front());
    if (data->empty()) return false;
    if (vorbis_) for (int i = 0; i < 4; i++) data->push_back(uint8_t(packets_.front().on_page >> i * 8));
    return true;
  }
  void Next(int) override {
    if (packets_.empty() && !MorePackets()) return;
    packets_.pop_front();
  }

  void Seek(int, int64_t us, SeekMode mode) override {
    const int64_t want = Scale(std::max<int64_t>(0, us), format_.rate, 1000000) + skip_;
    // The last page that ends before it, by halves; then packet by packet.
    int64_t low = sound_, high = in_->size() < 0 ? sound_ : in_->size();
    Page p;
    while (high - low > 65536) {
      const int64_t middle = low + (high - low) / 2, at = FindPage(middle, high, &p);
      if (at < 0 || p.position >= want || p.last) high = middle;
      else low = at;
    }
    next_ = low;
    position_ = -1;
    packets_.clear();
    parts_.clear();
    Sample s;
    std::optional<Packet> before;
    while (At(0, &s) && s.time_us < us) {
      before = packets_.front();
      packets_.pop_front();
    }
    bool back = before && mode != SeekMode::kNext;
    if (!packets_.empty() && s.time_us == us) back = false;
    if (back && !packets_.empty() && mode == SeekMode::kClosest) back = us - before->time_us <= s.time_us - us;
    if (back) packets_.push_front(*before);
  }

 private:
  struct Page {
    int64_t at = 0, body = 0, position = -1;
    size_t size = 0;
    uint32_t serial = 0;
    bool first = false, last = false, goes_on = false;
    int count = 0;
    uint8_t lacing[255];
    int64_t end() const { return body + int64_t(size); }
  };
  struct Packet {
    std::vector<std::pair<int64_t, size_t>> parts;
    int64_t time_us = 0;
    int32_t on_page = -1;  // (the first one of a page) how many samples of sound end there
  };

  bool PageAt(int64_t at, Page* p) {
    uint8_t h[27];
    if (!in_->Read(at, h, 27) || memcmp(h, "OggS", 4)) return false;
    p->at = at;
    p->goes_on = h[5] & 1;
    p->first = h[5] & 2;
    p->last = h[5] & 4;
    p->position = int64_t(uint64_t(Le32(h + 10)) << 32 | Le32(h + 6));
    p->serial = Le32(h + 14);
    p->count = h[26];
    if (!in_->Read(at + 27, p->lacing, size_t(p->count))) return false;
    p->body = at + 27 + p->count;
    p->size = 0;
    for (int i = 0; i < p->count; i++) p->size += p->lacing[i];
    return true;
  }
  /// Our stream's first page from a place on. -1: there is none before `end`.
  int64_t FindPage(int64_t at, int64_t end, Page* p) {
    uint8_t b[4096];
    while (at < end) {
      const size_t n = in_->Some(at, b, sizeof b);
      if (n < 27) return -1;
      for (size_t i = 0; i + 4 <= n; i++) {
        if (memcmp(b + i, "OggS", 4) || !PageAt(at + int64_t(i), p) || p->serial != serial_ || p->position < 0) continue;
        return at + int64_t(i) < end ? at + int64_t(i) : -1;
      }
      at += int64_t(n) - 3;
    }
    return -1;
  }
  int64_t LastPosition() {
    int64_t last = -1;
    if (in_->size() < 0) return last;
    Page p;
    for (int64_t back = 65536; last < 0; back *= 4) {
      const int64_t from = std::max(sound_, in_->size() - back);
      for (int64_t at = from; (at = FindPage(at, in_->size(), &p)) >= 0; at = p.end()) last = p.position;
      if (from == sound_) break;
    }
    return last;
  }

  int64_t Us(int64_t position) const { return Scale(std::max<int64_t>(0, position - skip_), 1000000, format_.rate); }
  Bytes Data(const Packet& k) const {
    Bytes all;
    for (const auto& [at, size] : k.parts) {
      const Bytes part = in_->Get(at, size);
      if (part.size() != size) return {};
      all.insert(all.end(), part.begin(), part.end());
    }
    return all;
  }
  /// How many samples it makes.
  int Length(const Packet& k) {
    uint8_t b[8];
    const size_t n = k.parts.empty() ? 0 : in_->Some(k.parts[0].first, b, std::min<size_t>(8, k.parts[0].second));
    if (!vorbis_) return n ? std::max(0, opus_packet_get_nb_samples(b, opus_int32(n), 48000)) : 0;
    const int block = headers_->BlockSize(b, n), had = block_;
    if (block) block_ = block;
    return had && block ? had / 4 + block / 4 : 0;
  }

  /// The packets that end on the next page that has any. False: the end.
  bool MorePackets() {
    while (packets_.empty()) {
      Page p;
      if (!PageAt(next_, &p)) {  // (something broken between pages)
        if (!started_ || FindPage(next_, in_->end(), &p) < 0) return false;
      }
      if (p.end() > in_->end()) return false;  // (the file was cut off)
      next_ = p.end();
      if (p.serial != serial_) continue;
      if (!p.goes_on) parts_.clear();
      bool drop = p.goes_on && parts_.empty();  // (its beginning isn't here)
      int64_t at = p.body;
      size_t size = 0;
      for (int i = 0; i < p.count; i++) {
        size += p.lacing[i];
        if (p.lacing[i] == 255 && i + 1 < p.count) continue;
        if (size) parts_.push_back({at, size});
        at += int64_t(size);
        size = 0;
        if (p.lacing[i] == 255) break;  // goes on on the next page
        if (!drop && !parts_.empty()) packets_.push_back({std::move(parts_), 0, -1});
        parts_.clear();
        drop = false;
      }
      if (packets_.empty() || !started_) continue;
      // A page says where its last packet ends. (The last page of all may end before that: what is over is dropped.)
      if (position_ < 0) block_ = 0;
      std::vector<int> lengths;
      int64_t all = 0;
      for (const Packet& k : packets_) all += lengths.emplace_back(Length(k));
      if (p.position >= 0 && !p.last) position_ = p.position - all;
      else if (position_ < 0) position_ = std::max<int64_t>(0, p.position - all);
      packets_[0].on_page = int32_t(p.last && p.position >= 0 ? std::clamp<int64_t>(p.position - position_, 0, all) : all);
      for (size_t i = 0; i < packets_.size(); i++) {
        packets_[i].time_us = Us(position_);
        position_ += lengths[i];
      }
    }
    return true;
  }

  std::shared_ptr<Reader> in_;
  TrackFormat format_;
  std::unique_ptr<VorbisHeaders> headers_;
  std::deque<Packet> packets_;
  std::vector<std::pair<int64_t, size_t>> parts_;  // of a packet that goes on on the next page
  int64_t next_ = 0, sound_ = 0, position_ = -1;
  int skip_ = 0, block_ = 0;
  uint32_t serial_ = 0;
  bool vorbis_ = false, started_ = false;
};

template <typename T>
std::unique_ptr<Demuxer> OpenAs(std::shared_ptr<Reader> in) {
  auto x = std::make_unique<T>(std::move(in));
  if (!x->Open()) return nullptr;
  return x;
}

}  // namespace

std::unique_ptr<Demuxer> OpenOgg(std::shared_ptr<Reader> in) { return OpenAs<OggDemuxer>(std::move(in)); }
std::unique_ptr<Demuxer> OpenMp3(std::shared_ptr<Reader> in) { return OpenAs<Mp3Demuxer>(std::move(in)); }
std::unique_ptr<Demuxer> OpenAdts(std::shared_ptr<Reader> in) { return OpenAs<AdtsDemuxer>(std::move(in)); }
std::unique_ptr<Demuxer> OpenAmr(std::shared_ptr<Reader> in) { return OpenAs<AmrDemuxer>(std::move(in)); }

}  // namespace andropkg_media
