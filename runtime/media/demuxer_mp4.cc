// andropkg: MP4, MOV and 3GP files (ISO/IEC 14496-12, QuickTime), whole or in fragments, with the times and the format
// keys that Android's extractor gives. See demuxer.h.
#include "bits.h"
#include "demuxer.h"

namespace andropkg_media {
namespace {

constexpr uint32_t Tag(const char (&s)[5]) {
  return uint32_t(uint8_t(s[0])) << 24 | uint32_t(uint8_t(s[1])) << 16 | uint32_t(uint8_t(s[2])) << 8 | uint8_t(s[3]);
}

struct Box {
  uint32_t type = 0;
  int64_t at = 0, body = 0, end = 0;
  size_t size() const { return size_t(end - body); }
};

/// The boxes inside of a piece of memory.
class Boxes {
 public:
  Boxes(const uint8_t* d, size_t n) : d_(d), n_(n) {}
  bool Next() {
    at_ = next_;
    if (n_ - at_ < 8) return false;
    size_t size = Be32(d_ + at_), head = 8;
    type = Be32(d_ + at_ + 4);
    if (size == 1 && n_ - at_ >= 16) {
      size = size_t(std::min<uint64_t>(Be64(d_ + at_ + 8), n_));
      head = 16;
    } else if (size == 0) {
      size = n_ - at_;
    }
    if (size < head) return false;
    size = std::min(size, n_ - at_);
    body = d_ + at_ + head;
    this->size = size - head;
    next_ = at_ + size;
    return true;
  }
  uint32_t type = 0;
  const uint8_t* body = nullptr;
  size_t size = 0;

 private:
  const uint8_t* d_;
  size_t n_, at_ = 0, next_ = 0;
};

struct Entry {
  int64_t at, dts;
  uint32_t size : 31, sync : 1;
  int32_t shown;  // later than it is decoded
};

struct Track {
  uint32_t id = 0;
  int64_t timescale = 1, duration = 0;  // (in its own time scale)
  int64_t empty = 0, start = 0;         // the edit list: shown so much later (the movie's time scale); from there on
  int64_t kept = 0;                     // for so long (the movie's time scale)
  bool video = false, audio = false, text = false;
  int nal_length = 0;
  int swap = 0;        // PCM with the high byte first: bytes of a sample
  uint32_t frame = 0;  // PCM: bytes of a frame, of which a "sample" has many
  // What fragments say once for all.
  uint32_t usual_duration = 0, usual_size = 0, usual_flags = 0;
  int64_t next_dts = 0;
  std::vector<Entry> samples;
  size_t at = 0;
};

class Mp4Demuxer : public Demuxer {
 public:
  explicit Mp4Demuxer(std::shared_ptr<Reader> in) : in_(std::move(in)) {}

  bool Open() {
    int64_t at = 0;
    for (Box b; BoxAt(at, in_->end(), &b); at = b.end) {
      if (b.type == Tag("moov")) {
        const Bytes moov = in_->Get(b.body, size_t(std::min<int64_t>(int64_t(b.size()), 256 << 20)));
        Movie(moov.data(), moov.size());
        moov_ = true;
      } else if (b.type == Tag("sidx") && !index_us_) {
        const Bytes sidx = in_->Get(b.body, b.size());
        Index(sidx.data(), sidx.size());
      } else if (b.type == Tag("moof")) {
        break;
      }
      if (moov_ && !fragmented_) break;
    }
    next_box_ = at;
    if (tracks_.empty()) return false;
    if (fragmented_ && in_->local()) {  // (to know how long it is)
      while (MoreFragments()) {
      }
    }
    for (size_t i = 0; i < tracks_.size(); i++) Finish(tracks_[i], &tracks[i]);
    bool video = false;
    for (const Track& t : tracks_) video |= t.video;
    if (!video) container_ = "audio/mp4";
    return true;
  }

  const char* container() const override { return container_; }

  bool At(int track, Sample* s) override {
    Track& t = tracks_[size_t(track)];
    while (t.at >= t.samples.size()) if (!MoreFragments()) return false;
    const Entry& e = t.samples[t.at];
    if (e.at + int64_t(e.size) > in_->end()) return false;  // (the file was cut off)
    s->time_us = Us(t, e.dts + e.shown);
    s->sync = e.sync;
    return true;
  }

  bool Read(int track, Bytes* data) override {
    Track& t = tracks_[size_t(track)];
    if (t.at >= t.samples.size()) return false;
    const Entry& e = t.samples[t.at];
    *data = in_->Get(e.at, e.size);
    if (data->size() != e.size) return false;
    if (t.nal_length && !ToStartCodes(t.nal_length, data)) return false;
    for (size_t i = 0; t.swap > 1 && i + size_t(t.swap) <= data->size(); i += size_t(t.swap)) {
      std::reverse(data->begin() + long(i), data->begin() + long(i) + t.swap);
    }
    return true;
  }

  void Next(int track) override {
    Track& t = tracks_[size_t(track)];
    if (t.at < t.samples.size()) t.at++;
  }

  void Seek(int track, int64_t us, SeekMode mode) override {
    Track& t = tracks_[size_t(track)];
    // Samples are in decoding order: key frames are in order in both.
    while ((t.samples.empty() || Us(t, t.samples.back().dts) <= us) && MoreFragments()) {
    }
    size_t before = SIZE_MAX, after = SIZE_MAX;
    for (size_t i = 0; i < t.samples.size(); i++) {
      if (!t.samples[i].sync) continue;
      const int64_t time = Us(t, t.samples[i].dts + t.samples[i].shown);
      if (time <= us) before = i;
      if (time >= us) {
        after = i;
        break;
      }
    }
    while (after == SIZE_MAX && mode != SeekMode::kPrevious && MoreFragments()) {  // (a key frame may be far off)
      for (size_t i = t.samples.size(); i-- > 0 && Us(t, t.samples[i].dts) >= us;) if (t.samples[i].sync) after = i;
    }
    size_t to = before;
    if (mode == SeekMode::kNext) to = after == SIZE_MAX ? t.samples.size() : after;
    if (mode == SeekMode::kClosest && after != SIZE_MAX) {
      auto off = [&](size_t i) { return std::abs(Us(t, t.samples[i].dts + t.samples[i].shown) - us); };
      if (before == SIZE_MAX || off(after) < off(before)) to = after;
    }
    t.at = to == SIZE_MAX ? 0 : to;
  }

 private:
  bool BoxAt(int64_t at, int64_t end, Box* b) {
    uint8_t h[16];
    if (at < 0 || end - at < 8 || !in_->Read(at, h, 8)) return false;
    uint64_t size = Be32(h);
    b->type = Be32(h + 4);
    b->at = at;
    b->body = at + 8;
    if (size == 1) {
      if (!in_->Read(at + 8, h + 8, 8)) return false;
      size = Be64(h + 8);
      b->body += 8;
    }
    b->end = size == 0 || size > uint64_t(end - at) ? end : at + int64_t(size);
    return b->end >= b->body;
  }

  int64_t Us(const Track& t, int64_t ticks) const {
    return Scale(ticks - t.start, 1000000, t.timescale) + Scale(t.empty, 1000000, timescale_);
  }

  // ---- the movie

  void Movie(const uint8_t* d, size_t n) {
    for (Boxes b(d, n); b.Next();) {
      if (b.type == Tag("mvhd") && b.size >= 20) {
        const bool wide = b.body[0] == 1 && b.size >= 32;
        timescale_ = std::max<uint32_t>(1, Be32(b.body + (wide ? 20 : 12)));
        const uint64_t length = wide ? Be64(b.body + 24) : Be32(b.body + 16);
        if (length != UINT32_MAX && length != UINT64_MAX) movie_us_ = Scale(int64_t(length), 1000000, timescale_);
      }
    }
    for (Boxes b(d, n); b.Next();) {
      if (b.type == Tag("trak")) {
        Track t;
        TrackFormat f;
        if (OneTrack(b.body, b.size, &t, &f) && !f.mime.empty()) {
          tracks_.push_back(std::move(t));
          tracks.push_back(std::move(f));
        }
      }
    }
    for (Boxes b(d, n); b.Next();) {
      if (b.type != Tag("mvex")) continue;
      fragmented_ = true;
      for (Boxes e(b.body, b.size); e.Next();) {
        if (e.type == Tag("mehd") && e.size >= 8) {
          const int64_t length = e.body[0] == 1 && e.size >= 12 ? int64_t(Be64(e.body + 4)) : Be32(e.body + 4);
          if (length > 0) movie_us_ = Scale(length, 1000000, timescale_);
        } else if (e.type == Tag("trex") && e.size >= 24) {
          if (Track* t = Find(Be32(e.body + 4))) {
            t->usual_duration = Be32(e.body + 12);
            t->usual_size = Be32(e.body + 16);
            t->usual_flags = Be32(e.body + 20);
          }
        }
      }
    }
  }

  Track* Find(uint32_t id) {
    for (Track& t : tracks_) if (t.id == id) return &t;
    return nullptr;
  }

  struct Tables {
    Boxes entries{nullptr, 0};
    const uint8_t *stts = nullptr, *ctts = nullptr, *stsc = nullptr, *stsz = nullptr, *stco = nullptr, *stss = nullptr;
    size_t stts_n = 0, ctts_n = 0, stsc_n = 0, stsz_n = 0, stco_n = 0, stss_n = 0;
    bool wide = false, compact = false;  // co64, stz2
  };

  bool OneTrack(const uint8_t* d, size_t n, Track* t, TrackFormat* f) {
    Tables tables;
    const uint8_t* stsd = nullptr;
    size_t stsd_n = 0;
    f->language = "und";
    for (Boxes b(d, n); b.Next();) {
      if (b.type == Tag("tkhd") && b.size >= 84) {
        const uint8_t* p = b.body + (b.body[0] == 1 ? 12 : 0);
        if (size_t(p - b.body) + 84 > b.size) continue;
        t->id = Be32(p + 12);
        f->id = int(t->id);
        const uint8_t* m = p + 40;  // the matrix: a b u c d v x y w
        const int32_t a = int32_t(Be32(m)), b01 = int32_t(Be32(m + 4)), c = int32_t(Be32(m + 12)), d11 = int32_t(Be32(m + 16));
        if (a == 0 && d11 == 0) f->rotation = b01 > 0 && c < 0 ? 90 : b01 < 0 && c > 0 ? 270 : 0;
        else if (a < 0 && d11 < 0 && b01 == 0 && c == 0) f->rotation = 180;
        f->display_width = int(Be32(p + 76) >> 16);
        f->display_height = int(Be32(p + 80) >> 16);
      } else if (b.type == Tag("edts")) {
        for (Boxes e(b.body, b.size); e.Next();) if (e.type == Tag("elst")) Edits(e.body, e.size, t);
      } else if (b.type == Tag("mdia")) {
        for (Boxes m(b.body, b.size); m.Next();) {
          if (m.type == Tag("mdhd") && m.size >= 22) {
            const bool wide = m.body[0] == 1 && m.size >= 34;
            t->timescale = std::max<uint32_t>(1, Be32(m.body + (wide ? 20 : 12)));
            const uint64_t length = wide ? Be64(m.body + 24) : Be32(m.body + 16);
            if (length != UINT32_MAX && length != UINT64_MAX) t->duration = int64_t(length);
            const uint32_t lang = Be16(m.body + (wide ? 32 : 20));
            if (lang >= 0x400 && lang != 0x7fff) {  // (below: QuickTime's own numbers)
              f->language = {char((lang >> 10 & 31) + 0x60), char((lang >> 5 & 31) + 0x60), char((lang & 31) + 0x60)};
            }
          } else if (m.type == Tag("hdlr") && m.size >= 12) {
            const uint32_t kind = Be32(m.body + 8);
            t->video = kind == Tag("vide");
            t->audio = kind == Tag("soun");
            t->text = kind == Tag("text") || kind == Tag("sbtl");
          } else if (m.type == Tag("minf")) {
            for (Boxes i(m.body, m.size); i.Next();) {
              if (i.type != Tag("stbl")) continue;
              for (Boxes s(i.body, i.size); s.Next();) {
                if (s.size < 8) continue;
                switch (s.type) {
                  case Tag("stsd"): stsd = s.body, stsd_n = s.size; break;
                  case Tag("stts"): tables.stts = s.body, tables.stts_n = s.size; break;
                  case Tag("ctts"): tables.ctts = s.body, tables.ctts_n = s.size; break;
                  case Tag("stsc"): tables.stsc = s.body, tables.stsc_n = s.size; break;
                  case Tag("stsz"): tables.stsz = s.body, tables.stsz_n = s.size; break;
                  case Tag("stz2"): tables.stsz = s.body, tables.stsz_n = s.size, tables.compact = true; break;
                  case Tag("stco"): tables.stco = s.body, tables.stco_n = s.size; break;
                  case Tag("co64"): tables.stco = s.body, tables.stco_n = s.size, tables.wide = true; break;
                  case Tag("stss"): tables.stss = s.body, tables.stss_n = s.size; break;
                  default: break;
                }
              }
            }
          }
        }
      }
    }
    if (!stsd || stsd_n < 16) return false;
    Boxes entry(stsd + 8, stsd_n - 8);
    if (!entry.Next()) return false;
    if (t->video) Pictures(entry.type, entry.body, entry.size, t, f);
    else if (t->audio) Sound(entry.type, entry.body, entry.size, t, f);
    else if (t->text && entry.type == Tag("tx3g")) f->mime = "text/3gpp-tt";
    if (f->mime.empty()) return false;
    Expand(tables, t);
    return true;
  }

  /// As Android takes them: an empty edit first, then where the track begins. (Films cut together out of more: as they are.)
  void Edits(const uint8_t* d, size_t n, Track* t) {
    const uint32_t count = n >= 8 ? Be32(d + 4) : 0;
    const size_t each = d[0] == 1 ? 20 : 12;
    if (count == 0 || count > 2 || 8 + count * each > n) return;
    for (uint32_t i = 0; i < count; i++) {
      const uint8_t* e = d + 8 + i * each;
      const int64_t length = d[0] == 1 ? int64_t(Be64(e)) : Be32(e);
      const int64_t from = d[0] == 1 ? int64_t(Be64(e + 8)) : int32_t(Be32(e + 4));
      if (from == -1) {
        if (i == 0) t->empty = length;
      } else {
        t->start = from;
        t->kept = length;
      }
    }
  }

  // ---- what the samples are

  void Pictures(uint32_t type, const uint8_t* d, size_t n, Track* t, TrackFormat* f) {
    if (n < 78) return;
    f->width = int(Be16(d + 24));
    f->height = int(Be16(d + 26));
    switch (type) {
      case Tag("avc1"): case Tag("avc3"): f->mime = "video/avc"; break;
      case Tag("hvc1"): case Tag("hev1"): f->mime = "video/hevc"; break;
      case Tag("dvh1"): case Tag("dvhe"): f->mime = "video/dolby-vision"; break;
      case Tag("av01"): f->mime = "video/av01"; break;
      case Tag("vp08"): f->mime = "video/x-vnd.on2.vp8"; break;
      case Tag("vp09"): f->mime = "video/x-vnd.on2.vp9"; break;
      case Tag("mp4v"): f->mime = "video/mp4v-es"; break;
      case Tag("s263"): case Tag("h263"): case Tag("H263"): f->mime = "video/3gpp"; break;
      default: return;
    }
    Bytes light(4);  // MaxCLL, MaxFALL (the low byte first)
    for (Boxes b(d + 78, n - 78); b.Next();) {
      switch (b.type) {
        case Tag("avcC"): t->nal_length = ReadAvcConfig(b.body, b.size, f); break;
        case Tag("hvcC"): t->nal_length = ReadHevcConfig(b.body, b.size, f); break;
        case Tag("av1C"): ReadAv1Config(b.body, b.size, f); break;
        case Tag("vpcC"):
          if (b.size > 4) ReadVp9Config(b.body + 4, b.size - 4, f);
          break;
        case Tag("esds"): Streams(b.body, b.size, f); break;
        case Tag("colr"):
          if (b.size >= 10 && (Be32(b.body) == Tag("nclx") || Be32(b.body) == Tag("nclc"))) {
            const int range = Be32(b.body) == Tag("nclx") && b.size >= 11 ? b.body[10] >> 7 : 0;
            SetColors(int(Be16(b.body + 4)), int(Be16(b.body + 6)), int(Be16(b.body + 8)), range, f);
          }
          break;
        case Tag("mdcv"):
          if (b.size >= 24) {  // green, blue, red, white; the brightest and the darkest
            f->hdr.assign(25, 0);
            static const int kFrom[] = {4, 5, 0, 1, 2, 3, 6, 7};
            for (int i = 0; i < 8; i++) {
              f->hdr[size_t(1 + i * 2)] = b.body[kFrom[i] * 2 + 1];
              f->hdr[size_t(2 + i * 2)] = b.body[kFrom[i] * 2];
            }
            const uint32_t most = Be32(b.body + 16) / 10000, least = Be32(b.body + 20);
            f->hdr[17] = uint8_t(most), f->hdr[18] = uint8_t(most >> 8);
            f->hdr[19] = uint8_t(least), f->hdr[20] = uint8_t(least >> 8);
          }
          break;
        case Tag("clli"):
          if (b.size >= 4) light = {b.body[1], b.body[0], b.body[3], b.body[2]};
          break;
        case Tag("pasp"):
          if (b.size < 8 || !Be32(b.body) || !Be32(b.body + 4)) break;
          f->sar_width = int(std::min<uint32_t>(Be32(b.body), INT32_MAX));
          f->sar_height = int(std::min<uint32_t>(Be32(b.body + 4), INT32_MAX));
          break;
        case Tag("btrt"): Bitrates(b.body, b.size, f); break;
        default: break;
      }
    }
    if (!f->hdr.empty()) std::copy(light.begin(), light.end(), f->hdr.begin() + 21);
  }

  void Sound(uint32_t type, const uint8_t* d, size_t n, Track* t, TrackFormat* f) {
    if (n < 28) return;
    const int version = int(Be16(d + 8));
    f->channels = int(Be16(d + 16));
    int bits = int(Be16(d + 18));
    f->rate = int(Be32(d + 24) >> 16);
    size_t head = 28;
    Pcm pcm;
    // QuickTime's versions have more fields. (An ISO file's version 1 has none; a box follows.)
    if (version == 1 && n >= 44 && !(d[32] >= ' ' && d[33] >= ' ' && d[34] >= ' ' && d[35] >= ' ')) head = 44;
    if (version == 2 && n >= 64) {
      double rate;
      const uint64_t v = Be64(d + 32);
      memcpy(&rate, &v, 8);
      f->rate = rate > 0 && rate < 1e7 ? int(rate) : 0;
      f->channels = int(std::min<uint32_t>(Be32(d + 40), 255));
      bits = int(Be32(d + 48));
      pcm.floats = d[55] & 1;
      pcm.high_first = d[55] & 2;
      head = 64;
    }
    auto telephone = [&](const char* mime, int rate) {
      f->mime = mime;
      f->rate = rate;
      f->channels = 1;
    };
    switch (type) {
      case Tag("mp4a"): f->mime = "audio/mp4a-latm"; break;
      case Tag("samr"): telephone("audio/3gpp", 8000); break;
      case Tag("sawb"): telephone("audio/amr-wb", 16000); break;
      case Tag("ac-3"): f->mime = "audio/ac3"; break;
      case Tag("ec-3"): f->mime = "audio/eac3"; break;
      case Tag("alac"): f->mime = "audio/alac"; break;
      case Tag("Opus"): f->mime = "audio/opus"; break;
      case Tag("fLaC"): f->mime = "audio/flac"; break;
      case Tag(".mp3"): f->mime = "audio/mpeg"; break;
      case Tag("alaw"): case Tag("ulaw"):
        f->mime = type == Tag("alaw") ? "audio/g711-alaw" : "audio/g711-mlaw";
        t->frame = uint32_t(std::max(1, f->channels));
        break;
      case Tag("raw "): pcm.bits = 8; break;
      case Tag("twos"): pcm = {bits == 8 ? 0 : 16, false, true}; break;
      case Tag("sowt"): pcm = {bits == 8 ? 0 : 16, false, false}; break;
      case Tag("in24"): pcm = {24, false, true}; break;
      case Tag("in32"): pcm = {32, false, true}; break;
      case Tag("fl32"): pcm = {32, true, true}; break;
      case Tag("lpcm"): pcm.bits = bits; break;
      case Tag("ipcm"): pcm = {bits, false, true}; break;
      case Tag("fpcm"): pcm = {bits, true, true}; break;
      default: return;
    }
    if (n > head) SoundBoxes(d + head, n - head, f, &pcm);
    if (!pcm.bits) return;
    // AudioFormat.ENCODING_PCM_8BIT, 16BIT, 24BIT_PACKED, 32BIT, FLOAT
    f->pcm_encoding = pcm.floats ? (pcm.bits == 32 ? 4 : 0)
                                 : pcm.bits == 8 ? 3 : pcm.bits == 16 ? 2 : pcm.bits == 24 ? 21 : pcm.bits == 32 ? 22 : 0;
    if (!f->pcm_encoding) return;
    f->mime = "audio/raw";
    t->frame = uint32_t(pcm.bits / 8 * std::max(1, f->channels));
    t->swap = pcm.high_first ? pcm.bits / 8 : 0;
  }

  struct Pcm {
    int bits = 0;
    bool floats = false, high_first = false;
  };

  void SoundBoxes(const uint8_t* d, size_t n, TrackFormat* f, Pcm* pcm) {
    for (Boxes b(d, n); b.Next();) {
      switch (b.type) {
        case Tag("wave"): SoundBoxes(b.body, b.size, f, pcm); break;  // (QuickTime puts them one level down)
        case Tag("btrt"): Bitrates(b.body, b.size, f); break;
        case Tag("esds"): Streams(b.body, b.size, f); break;
        case Tag("enda"):
          if (b.size >= 2 && b.body[1] == 1) pcm->high_first = false;
          break;
        case Tag("pcmC"):
          if (b.size >= 6) pcm->high_first = !(b.body[4] & 1), pcm->bits = b.body[5];
          break;
        case Tag("dOps"):
          if (b.size >= 11 && f->mime == "audio/opus") {
            const uint8_t* p = b.body;
            Bytes head = {'O', 'p', 'u', 's', 'H', 'e', 'a', 'd', 1, p[1], p[3], p[2], p[7], p[6], p[5], p[4], p[9], p[8]};
            head.insert(head.end(), p + 10, p + b.size);
            f->channels = p[1];
            f->rate = 48000;
            f->csd = {head, Nanoseconds(int64_t(Be16(p + 2)) * 1000000000 / 48000), Nanoseconds(80000000)};
          }
          break;
        case Tag("dfLa"):
          if (b.size >= 4 + 4 + 34) {
            Bytes c = {'f', 'L', 'a', 'C'};
            c.insert(c.end(), b.body + 4, b.body + b.size);
            f->csd = {c};
            const uint8_t* info = b.body + 8;
            f->rate = int(Be24(info + 10) >> 4);
            f->channels = (info[12] >> 1 & 7) + 1;
          }
          break;
        case Tag("alac"):
          if (b.size >= 28) {
            f->csd = {Bytes(b.body + 4, b.body + b.size)};
            f->channels = b.body[4 + 9];
            f->rate = int(Be32(b.body + 4 + 20));
          }
          break;
        case Tag("dac3"):
        case Tag("dec3"): {
          BitReader r(b.body, b.size);
          if (b.type == Tag("dec3")) r.Get(16);
          const int rate = int(r.Get(2));
          r.Get(b.type == Tag("dec3") ? 10 : 8);  // bsid, (asvc), bsmod
          static const int kChannels[] = {2, 1, 2, 3, 3, 4, 4, 5};
          const int channels = kChannels[r.Get(3)];
          const int low = r.Bit();
          if (!r.ok()) break;
          f->channels = channels + low;
          if (rate < 3) f->rate = rate == 0 ? 48000 : rate == 1 ? 44100 : 32000;
          break;
        }
        default: break;
      }
    }
  }

  static void Bitrates(const uint8_t* d, size_t n, TrackFormat* f) {
    if (n < 12) return;
    f->max_bitrate = int(std::min<uint32_t>(Be32(d + 4), INT32_MAX));
    f->bitrate = int(std::min<uint32_t>(Be32(d + 8), INT32_MAX));
  }

  /// An "esds": MPEG-4's descriptors.
  static void Streams(const uint8_t* d, size_t n, TrackFormat* f) {
    size_t at = 4;
    auto descriptor = [&](int want) {  // its contents begin at `at`
      if (at >= n || d[at] != want) return false;
      at++;
      for (int i = 0; i < 4 && at < n; i++) if (!(d[at++] & 0x80)) break;
      return at < n;
    };
    if (!descriptor(3) || n - at < 3) return;
    const int flags = d[at + 2];
    at += 3;
    if (flags & 0x80) at += 2;
    if (flags & 0x40 && at < n) at += 1 + size_t(d[at]);
    if (flags & 0x20) at += 2;
    if (!descriptor(4) || n - at < 13) return;
    const int kind = d[at];
    f->max_bitrate = int(std::min<uint32_t>(Be32(d + at + 5), INT32_MAX));
    f->bitrate = int(std::min<uint32_t>(Be32(d + at + 9), INT32_MAX));
    at += 13;
    if (kind == 0x69 || kind == 0x6b) f->mime = "audio/mpeg";
    if (kind == 0xa5) f->mime = "audio/ac3";
    if (kind == 0xa6) f->mime = "audio/eac3";
    if (kind == 0x6c) f->mime = "image/jpeg";
    if (at + 1 >= n || d[at] != 5) return;
    size_t size = 0;
    at++;
    for (int i = 0; i < 4 && at < n; i++) {
      size = size << 7 | (d[at] & 0x7f);
      if (!(d[at++] & 0x80)) break;
    }
    size = std::min(size, n - at);
    if (size == 0) return;
    f->csd = {Bytes(d + at, d + at + size)};
    if (f->mime == "audio/mp4a-latm") ReadAacConfig(d + at, size, f);
  }

  // ---- where and when they are

  void Expand(const Tables& b, Track* t) const {
    if (!b.stsz || !b.stco || !b.stsc || !b.stts || b.stsz_n < 12) return;
    const uint32_t fixed = b.compact ? 0 : Be32(b.stsz + 4);
    size_t count = Be32(b.stsz + 8);
    // (Whatever it says. PCM's are taken together: as many as they may be.)
    if (fixed && !t->frame) count = std::min(count, size_t(in_->size() < 0 ? 1 << 22 : in_->size() / fixed + 1));
    const int field = b.compact ? b.stsz[7] : 32;
    if (field != 4 && field != 8 && field != 16 && field != 32) return;
    if (!fixed) count = std::min(count, (b.stsz_n - 12) * 8 / size_t(field));
    auto size_of = [&](size_t i) -> uint32_t {
      if (fixed) return fixed;
      const uint8_t* p = b.stsz + 12;
      return field == 32 ? Be32(p + i * 4) : field == 16 ? Be16(p + i * 2) : field == 8 ? p[i] : i & 1 ? p[i / 2] & 15 : p[i / 2] >> 4;
    };
    const size_t chunks = std::min<size_t>(Be32(b.stco + 4), (b.stco_n - 8) / (b.wide ? 8 : 4));
    const size_t runs = std::min<size_t>(Be32(b.stsc + 4), (b.stsc_n - 8) / 12);
    const size_t times = std::min<size_t>(Be32(b.stts + 4), (b.stts_n - 8) / 8);
    auto chunk_at = [&](size_t c) { return b.wide ? int64_t(Be64(b.stco + 8 + c * 8)) : int64_t(Be32(b.stco + 8 + c * 4)); };
    auto delta = [&](size_t r) { return std::max<int32_t>(0, int32_t(Be32(b.stts + 8 + r * 8 + 4))); };
    if (t->frame) {  // PCM: thousands of samples a second; pieces of chunks instead
      int64_t dts = 0;
      const int64_t each = times ? std::max(1, delta(0)) : 1;
      size_t left = count;
      for (size_t c = 0, r = 0; c < chunks && left && runs; c++) {
        while (r + 1 < runs && Be32(b.stsc + 8 + (r + 1) * 12) <= c + 1) r++;
        size_t frames = std::min<size_t>(left, Be32(b.stsc + 8 + r * 12 + 4));
        left -= frames;
        for (int64_t at = chunk_at(c); frames;) {
          const size_t part = std::min<size_t>(frames, std::max<size_t>(1, 16384 / t->frame));
          t->samples.push_back({at, dts, uint32_t(part * t->frame), 1, 0});
          at += int64_t(part * t->frame);
          dts += int64_t(part) * each;
          frames -= part;
        }
      }
      t->next_dts = dts;
      return;
    }
    if (!fixed) t->samples.reserve(count);
    size_t i = 0, time_run = 0, time_left = times ? Be32(b.stts + 8) : 0;
    int64_t dts = 0;
    for (size_t c = 0, r = 0; c < chunks && i < count && runs; c++) {
      while (r + 1 < runs && Be32(b.stsc + 8 + (r + 1) * 12) <= c + 1) r++;
      int64_t at = chunk_at(c);
      for (uint32_t k = Be32(b.stsc + 8 + r * 12 + 4); k && i < count; k--, i++) {
        const uint32_t size = size_of(i) & 0x7fffffff;
        t->samples.push_back({at, dts, size, b.stss ? 0u : 1u, 0});
        at += size;
        while (!time_left && time_run + 1 < times) time_left = Be32(b.stts + 8 + ++time_run * 8);
        if (time_left) time_left--;
        dts += times ? delta(time_run) : 0;
      }
    }
    t->next_dts = dts;
    if (b.ctts) {
      const size_t n = std::min<size_t>(Be32(b.ctts + 4), (b.ctts_n - 8) / 8);
      size_t s = 0;
      for (size_t r = 0; r < n && s < t->samples.size(); r++) {
        const int32_t shown = int32_t(Be32(b.ctts + 8 + r * 8 + 4));
        for (uint32_t k = Be32(b.ctts + 8 + r * 8); k && s < t->samples.size(); k--) t->samples[s++].shown = shown;
      }
    }
    if (b.stss) {
      const size_t n = std::min<size_t>(Be32(b.stss + 4), (b.stss_n - 8) / 4);
      for (size_t k = 0; k < n; k++) {
        const uint32_t s = Be32(b.stss + 8 + k * 4);
        if (s >= 1 && s <= t->samples.size()) t->samples[s - 1].sync = 1;
      }
      // (Sound has key frames only, whatever a file says.)
      if (t->audio) for (Entry& e : t->samples) e.sync = 1;
    }
  }

  // ---- fragments

  void Index(const uint8_t* d, size_t n) {
    if (n < 24) return;
    const uint32_t scale = std::max<uint32_t>(1, Be32(d + 8));
    const size_t at = d[0] == 0 ? 20 : 28;
    if (n < at + 4) return;
    int64_t length = 0;
    const size_t count = std::min<size_t>(Be16(d + at + 2), (n - at - 4) / 12);
    for (size_t i = 0; i < count; i++) length += Be32(d + at + 4 + i * 12 + 4);
    index_us_ = Scale(length, 1000000, scale);
  }

  /// The next fragment's samples, too. False: there are no more.
  bool MoreFragments() {
    if (!fragmented_) return false;
    for (Box b; BoxAt(next_box_, in_->end(), &b);) {
      if (b.end <= next_box_) break;
      next_box_ = b.end;
      if (b.type != Tag("moof")) continue;
      in_fragments_ = true;
      const Bytes moof = in_->Get(b.body, b.size());
      Fragment(b.at, moof.data(), moof.size());
      return true;
    }
    fragmented_ = false;
    return false;
  }

  void Fragment(int64_t moof_at, const uint8_t* d, size_t n) {
    int64_t end = moof_at;  // of the last run of samples
    for (Boxes b(d, n); b.Next();) {
      if (b.type != Tag("traf")) continue;
      Track* t = nullptr;
      int64_t base = end;
      uint32_t duration = 0, size = 0, flags = 0;
      for (Boxes f(b.body, b.size); f.Next();) {
        if (f.type == Tag("tfhd") && f.size >= 8) {
          t = Find(Be32(f.body + 4));
          if (!t) break;
          const uint32_t has = Be24(f.body + 1);
          const uint8_t *p = f.body + 8, *stop = f.body + f.size;
          auto next = [&](uint32_t usual) {
            if (stop - p < 4) return usual;
            p += 4;
            return Be32(p - 4);
          };
          if (has & 1 && stop - p >= 8) {
            base = int64_t(Be64(p));
            p += 8;
          } else if (has & 0x20000) {
            base = moof_at;
          }
          if (has & 2) next(0);
          duration = has & 8 ? next(0) : t->usual_duration;
          size = has & 0x10 ? next(0) : t->usual_size;
          flags = has & 0x20 ? next(0) : t->usual_flags;
          end = base;
        } else if (f.type == Tag("tfdt") && t && f.size >= 8) {
          t->next_dts = f.body[0] == 1 && f.size >= 12 ? int64_t(Be64(f.body + 4)) : Be32(f.body + 4);
        } else if (f.type == Tag("trun") && t && f.size >= 8) {
          const uint32_t has = Be24(f.body + 1);
          uint32_t count = Be32(f.body + 4);
          const uint8_t *p = f.body + 8, *stop = f.body + f.size;
          if (has & 1 && stop - p >= 4) {
            end = base + int32_t(Be32(p));
            p += 4;
          }
          uint32_t first = flags;
          if (has & 4 && stop - p >= 4) {
            first = Be32(p);
            p += 4;
          }
          const size_t each = 4 * size_t(!!(has & 0x100) + !!(has & 0x200) + !!(has & 0x400) + !!(has & 0x800));
          if (each) count = uint32_t(std::min<size_t>(count, size_t(stop - p) / each));
          else count = std::min<uint32_t>(count, 1 << 20);
          for (uint32_t i = 0; i < count; i++) {
            uint32_t s_duration = duration, s_size = size, s_flags = i == 0 ? first : flags;
            int32_t shown = 0;
            if (has & 0x100) s_duration = Be32(p), p += 4;
            if (has & 0x200) s_size = Be32(p), p += 4;
            if (has & 0x400) s_flags = Be32(p), p += 4;
            if (has & 0x800) shown = int32_t(Be32(p)), p += 4;
            const bool sync = t->audio || !(s_flags & 0x10000);
            t->samples.push_back({end, t->next_dts, s_size & 0x7fffffff, sync ? 1u : 0u, shown});
            end += s_size;
            t->next_dts += s_duration;
          }
        }
      }
    }
  }

  // ---- what follows from all that

  void Finish(const Track& t, TrackFormat* f) {
    size_t most = 0;
    for (const Entry& e : t.samples) most = std::max<size_t>(most, e.size);
    // (Of what is in fragments the head may not know; the samples are all known if the file is near.)
    const int64_t seen = t.samples.empty() ? 0 : t.next_dts - t.samples[0].dts;
    if (t.duration > 0 && (t.duration >= seen || !in_fragments_)) {
      f->duration_us = Scale(t.duration, 1000000, t.timescale);
    } else if (seen > 0 && in_->local()) {
      f->duration_us = Scale(seen, 1000000, t.timescale);
    } else {
      f->duration_us = index_us_ ? index_us_ : movie_us_;
    }
    if (t.video) {
      if (!most) most = size_t(f->width) * size_t(f->height) * 3 / 2;
      if (seen > 0) f->frame_rate = float(double(t.samples.size()) * t.timescale / double(seen));
    } else if (t.audio && (t.start > 0 || t.kept > 0) && f->rate > 0 && f->mime != "audio/raw") {
      // The decoder's own delay, and what the last packet has too much.
      const int64_t delay = Scale(t.start, f->rate, t.timescale);
      const int64_t length = t.duration > 0 ? Scale(t.duration, f->rate, t.timescale) : 0;
      const int64_t kept = Scale(t.kept, f->rate, timescale_);
      f->delay = f->mime == "audio/opus" ? 0 : int(std::min<int64_t>(delay, 1 << 20));  // (Opus leaves it out itself: csd-1)
      f->padding = kept > 0 && length > kept + delay ? int(std::min<int64_t>(length - kept - delay, 1 << 20)) : 0;
    }
    f->max_size = most + 10 * 2 + (t.nal_length && t.nal_length < 4 ? 256 : 0);
  }

  std::shared_ptr<Reader> in_;
  std::vector<Track> tracks_;
  const char* container_ = "video/mp4";
  bool moov_ = false, fragmented_ = false /* there may be more */, in_fragments_ = false;
  int64_t timescale_ = 1000, movie_us_ = -1, index_us_ = 0, next_box_ = 0;
};

}  // namespace

std::unique_ptr<Demuxer> OpenMp4(std::shared_ptr<Reader> in) {
  auto x = std::make_unique<Mp4Demuxer>(std::move(in));
  if (!x->Open()) return nullptr;
  return x;
}

}  // namespace andropkg_media
