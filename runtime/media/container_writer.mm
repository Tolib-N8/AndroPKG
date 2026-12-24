// andropkg: MP4 / 3GP, Ogg and ADTS writers (container_writer.h).
#include "container_writer.h"

#import <CoreMedia/CoreMedia.h>
#import <Foundation/Foundation.h>
#include <errno.h>
#include <math.h>
#include <time.h>
#include <unistd.h>

#include <algorithm>
#include <numeric>

namespace andropkg_media {

// ---- the file ---------------------------------------------------------------------------------------

ContainerWriter::~ContainerWriter() {
  if (fd_ >= 0) close(fd_);
}

bool ContainerWriter::WriteAt(int64_t offset, const void* data, size_t size) {
  const auto* p = static_cast<const uint8_t*>(data);
  while (size > 0 && ok_) {
    ssize_t n = pwrite(fd_, p, size, offset);
    if (n < 0 && errno == EINTR) continue;
    if (n <= 0) {
      fprintf(stderr, "andropkg-media W writing a media file: %s\n", strerror(errno));
      ok_ = false;
      break;
    }
    p += n;
    offset += n;
    size -= size_t(n);
  }
  return ok_;
}

bool ContainerWriter::Append(const void* data, size_t size) {
  const auto* p = static_cast<const uint8_t*>(data);
  buffer_.insert(buffer_.end(), p, p + size);
  written_ += int64_t(size);
  return buffer_.size() < 256 * 1024 ? ok_ : FlushBuffer();
}

bool ContainerWriter::FlushBuffer() {
  WriteAt(flushed_, buffer_.data(), buffer_.size());
  flushed_ += int64_t(buffer_.size());
  buffer_.clear();
  return ok_;
}

void ContainerWriter::Truncate() {
  FlushBuffer();
  ftruncate(fd_, written_);
}

namespace {

std::vector<std::pair<const uint8_t*, size_t>> SplitAnnexB(const uint8_t* d, size_t n) {
  std::vector<std::pair<const uint8_t*, size_t>> out;
  size_t start = SIZE_MAX;
  for (size_t i = 0; i + 3 <= n;) {
    if (d[i] != 0 || d[i + 1] != 0 || d[i + 2] != 1) {
      i++;
      continue;
    }
    if (start != SIZE_MAX) {
      size_t end = i;
      while (end > start && d[end - 1] == 0) end--;  // (a 4-byte start code's first zero)
      if (end > start) out.push_back({d + start, end - start});
    }
    i += 3;
    start = i;
  }
  if (start != SIZE_MAX && start < n) out.push_back({d + start, n - start});
  return out;
}

// ---- MP4 --------------------------------------------------------------------------------------------------

// A box under construction; nested boxes are appended to their parent.
class Box {
 public:
  explicit Box(const char* type) {
    U32(0);
    b_.insert(b_.end(), type, type + 4);
  }
  Box(const char* type, int version, uint32_t flags) : Box(type) { U32(uint32_t(version) << 24 | flags); }
  Box& U8(uint32_t v) { b_.push_back(uint8_t(v)); return *this; }
  Box& U16(uint32_t v) { return U8(v >> 8).U8(v); }
  Box& U32(uint32_t v) { return U16(v >> 16).U16(v); }
  Box& U64(uint64_t v) { return U32(uint32_t(v >> 32)).U32(uint32_t(v)); }
  Box& Zeros(size_t n) { b_.insert(b_.end(), n, 0); return *this; }
  Box& Data(const Bytes& d) { b_.insert(b_.end(), d.begin(), d.end()); return *this; }
  Box& Text(const char* s) { b_.insert(b_.end(), s, s + strlen(s)); return *this; }
  Box& Add(const Box& inner) { return Data(inner.Done()); }
  size_t size() const { return b_.size(); }
  Bytes Done() const {
    Bytes r = b_;
    for (int i = 0; i < 4; i++) r[size_t(i)] = uint8_t(b_.size() >> (24 - 8 * i));
    return r;
  }

 private:
  Bytes b_;
};

class Mp4Writer : public ContainerWriter {
 public:
  Mp4Writer(int fd, bool threegp) : ContainerWriter(fd), threegp_(threegp) {}

  int AddTrack(const TrackInfo& info) override {
    Track t;
    t.info = info;
    if (info.mime == "video/avc") t.codec = kAvc;
    else if (info.mime == "video/hevc") t.codec = kHevc;
    else if (info.mime == "audio/mp4a-latm") t.codec = kAac;
    else if (info.mime == "audio/opus") t.codec = kOpus;
    else return -1;
    if (t.video() ? info.width <= 0 || info.height <= 0 : info.rate <= 0 || info.channels <= 0) return -1;
    if (!t.info.packetFrames) t.info.packetFrames = t.codec == kOpus ? 960 : 1024;
    if (t.codec == kOpus) t.info.packetFrames = t.info.packetFrames * (48000 / std::max(info.rate, 1));
    t.timescale = t.video() ? 90000 : t.codec == kOpus ? 48000 : uint32_t(info.rate);
    tracks_.push_back(std::move(t));
    return int(tracks_.size()) - 1;
  }
  void SetOrientation(int degrees) override { orientation_ = ((degrees % 360) + 360) % 360; }
  void SetLocation(double lat, double lon) override {
    latitude_ = lat;
    longitude_ = lon;
    located_ = true;
  }

  bool Start() override {
    Box ftyp("ftyp");
    if (threegp_) ftyp.Text("3gp4").U32(0).Text("isom3gp4");
    else ftyp.Text("mp42").U32(0).Text("isommp42");
    Bytes f = ftyp.Done();
    Append(f.data(), f.size());
    mdat_ = written();
    const uint8_t head[16] = {0, 0, 0, 1, 'm', 'd', 'a', 't'};  // a 64-bit size, set by Finish
    return Append(head, sizeof head);
  }

  bool Write(int track, const uint8_t* data, size_t size, int64_t ptsUs, bool key) override {
    if (track < 0 || track >= int(tracks_.size())) return false;
    Track& t = tracks_[size_t(track)];
    Bytes converted;
    if (t.video()) {
      auto nals = SplitAnnexB(data, size);
      if (nals.empty()) {
        converted.assign(data, data + size);  // (length-prefixed already)
      } else {
        converted.reserve(size + 16);
        for (auto& [p, n] : nals) {
          int type = t.codec == kHevc ? (p[0] >> 1) & 0x3f : p[0] & 0x1f;
          if (type == (t.codec == kHevc ? 35 : 9)) continue;  // access unit delimiter
          for (int s = 24; s >= 0; s -= 8) converted.push_back(uint8_t(n >> s));
          converted.insert(converted.end(), p, p + n);
        }
      }
      data = converted.data();
      size = converted.size();
      if (t.info.csd.empty() && key) FindHeaders(&t, nals);
    }
    if (size == 0) return ok_;
    // A chunk: consecutive packets of one track.
    if (lastTrack_ != track || t.chunks.empty() || t.chunks.back().count >= 64) {
      t.chunks.push_back({written(), 0});
      lastTrack_ = track;
    }
    t.chunks.back().count++;
    t.samples.push_back({uint32_t(size), key, ptsUs});
    return Append(data, size);
  }

  void EndTrack(int track, int64_t ptsUs) override {
    if (track >= 0 && track < int(tracks_.size())) tracks_[size_t(track)].endUs = ptsUs;
  }

  bool Finish() override {
    int64_t end = written(), first = INT64_MAX;
    for (Track& t : tracks_) {
      Timing(&t);
      if (!t.samples.empty()) first = std::min(first, t.startUs);
    }
    Box moov("moov");
    uint64_t duration = 0;  // ms
    std::vector<Box> traks;
    uint32_t id = 1;
    for (Track& t : tracks_) {
      if (t.samples.empty()) continue;
      Bytes entry = SampleEntry(t);
      if (entry.empty()) {
        fprintf(stderr, "andropkg-media W a %s track without its configuration is left out\n", t.info.mime.c_str());
        continue;
      }
      uint64_t ms = 0;
      traks.push_back(Trak(t, id++, first, entry, &ms));
      duration = std::max(duration, ms);
    }
    const uint64_t now = uint64_t(time(nullptr)) + 2082844800;  // since 1904
    Box mvhd("mvhd", 1, 0);
    mvhd.U64(now).U64(now).U32(1000).U64(duration).U32(0x10000).U16(0x100).Zeros(10);
    Matrix(&mvhd, 0, 0, 0);
    mvhd.Zeros(24).U32(id);
    moov.Add(mvhd);
    if (located_) {
      char where[64];
      snprintf(where, sizeof where, "%+08.4f%+09.4f/", latitude_, longitude_);
      Box xyz("\xa9xyz");
      xyz.U16(uint32_t(strlen(where))).U16(0x15c7).Text(where);
      Box udta("udta");
      moov.Add(udta.Add(xyz));
    }
    for (const Box& t : traks) moov.Add(t);
    Bytes m = moov.Done();
    Append(m.data(), m.size());
    Truncate();
    uint8_t size[8];
    for (int i = 0; i < 8; i++) size[i] = uint8_t(uint64_t(end - mdat_) >> (56 - 8 * i));
    WriteAt(mdat_ + 8, size, 8);
    return ok_ && !traks.empty();
  }

 private:
  enum Codec { kAvc, kHevc, kAac, kOpus };
  struct Sample {
    uint32_t size;
    bool key;
    int64_t ptsUs;
    int64_t dts = 0, pts = 0;  // in the timescale, from the track's first
  };
  struct Chunk {
    int64_t offset;
    uint32_t count;
  };
  struct Track {
    TrackInfo info;
    Codec codec;
    uint32_t timescale = 0;
    std::vector<Sample> samples;
    std::vector<Chunk> chunks;
    int64_t endUs = INT64_MIN;
    int64_t startUs = 0, shift = 0;  // the first presentation time; how far composition is behind decoding
    int64_t duration = 0;            // of the media
    std::vector<int64_t> deltas;
    bool video() const { return codec == kAvc || codec == kHevc; }
  };

  static bool IsHeader(const Track& t, uint8_t first) {
    int type = t.codec == kHevc ? (first >> 1) & 0x3f : first & 0x1f;
    return t.codec == kHevc ? type >= 32 && type <= 34 : type == 7 || type == 8;
  }

  // An app that gave no csd with the format: the key frames may have the parameter sets.
  static void FindHeaders(Track* t, const std::vector<std::pair<const uint8_t*, size_t>>& nals) {
    Bytes b;
    for (auto& [p, n] : nals) {
      if (!IsHeader(*t, p[0])) continue;
      const uint8_t code[] = {0, 0, 0, 1};
      b.insert(b.end(), code, code + 4);
      b.insert(b.end(), p, p + n);
    }
    if (!b.empty()) t->info.csd = {b};
  }

  // Presentation times in the order of decoding -> decoding times: the same times, sorted.
  static void Timing(Track* t) {
    if (t->samples.empty()) return;
    auto& s = t->samples;
    int64_t first = INT64_MAX;
    for (const Sample& x : s) first = std::min(first, x.ptsUs);
    t->startUs = first;
    auto scale = [&](int64_t us) { return int64_t(llround(double(us) * t->timescale / 1e6)); };
    if (!t->video()) {
      // Packets follow each other without gaps, but for real ones (the times of recorded sound
      // tremble): a jump of a packet or more.
      const int64_t frames = t->info.packetFrames;
      int64_t expected = 0;
      for (Sample& x : s) {
        int64_t at = scale(x.ptsUs - first);
        if (std::llabs(at - expected) < frames) at = expected;
        x.dts = x.pts = std::max(at, expected);
        expected = x.dts + frames;
      }
    } else {
      std::vector<int64_t> sorted(s.size());
      for (size_t i = 0; i < s.size(); i++) sorted[i] = s[i].pts = scale(s[i].ptsUs - first);
      std::sort(sorted.begin(), sorted.end());
      for (size_t i = 0; i < s.size(); i++) {
        s[i].dts = sorted[i];
        t->shift = std::max(t->shift, s[i].dts - s[i].pts);
      }
    }
    int64_t last = t->video() ? (s.size() > 1 ? std::max<int64_t>(1, (s.back().dts - s[0].dts) / int64_t(s.size() - 1)) : 3000)
                              : t->info.packetFrames;
    if (t->endUs != INT64_MIN && scale(t->endUs - first) > s.back().dts) last = scale(t->endUs - first) - s.back().dts;
    t->deltas.resize(s.size());
    for (size_t i = 0; i < s.size(); i++) t->deltas[i] = i + 1 < s.size() ? s[i + 1].dts - s[i].dts : last;
    t->duration = s.back().dts + last;
  }

  static void Matrix(Box* b, int rotation, int w, int h) {
    auto fixed = [](int v) { return uint32_t(v * 0x10000); };
    int a = 1, c = 0, x = 0, y = 0;  // {a b; c d} with d = a, c = -b
    int bb = 0;
    if (rotation == 90) a = 0, bb = 1, c = -1, x = h;
    else if (rotation == 180) a = -1, x = w, y = h;
    else if (rotation == 270) a = 0, bb = -1, c = 1, y = w;
    b->U32(fixed(a)).U32(fixed(bb)).U32(0).U32(fixed(c)).U32(fixed(a)).U32(0).U32(fixed(x)).U32(fixed(y)).U32(0x40000000);
  }

  // The avcC / hvcC box, from Core Media.
  static Bytes VideoConfig(const Track& t) {
    std::vector<std::pair<const uint8_t*, size_t>> sets;
    for (const Bytes& b : t.info.csd) {
      for (auto& n : SplitAnnexB(b.data(), b.size())) if (IsHeader(t, n.first[0])) sets.push_back(n);
    }
    std::vector<const uint8_t*> pointers;
    std::vector<size_t> sizes;
    for (auto& [p, n] : sets) pointers.push_back(p), sizes.push_back(n);
    CMFormatDescriptionRef f = nullptr;
    OSStatus st = pointers.empty() ? -1
        : t.codec == kHevc ? CMVideoFormatDescriptionCreateFromHEVCParameterSets(nullptr, pointers.size(), pointers.data(),
                                                                                sizes.data(), 4, nullptr, &f)
                           : CMVideoFormatDescriptionCreateFromH264ParameterSets(nullptr, pointers.size(), pointers.data(),
                                                                                sizes.data(), 4, &f);
    if (st != noErr) return {};
    NSDictionary* atoms = (__bridge NSDictionary*)CMFormatDescriptionGetExtension(
        f, kCMFormatDescriptionExtension_SampleDescriptionExtensionAtoms);
    const char* name = t.codec == kHevc ? "hvcC" : "avcC";
    id config = atoms[@(name)];
    if ([config isKindOfClass:NSArray.class]) config = [config firstObject];
    Bytes r;
    if ([config isKindOfClass:NSData.class]) {
      const auto* p = static_cast<const uint8_t*>([config bytes]);
      r = Box(name).Data(Bytes(p, p + [config length])).Done();
    }
    CFRelease(f);
    return r;
  }

  static Bytes Esds(const Track& t) {
    auto descriptor = [](uint8_t tag, const Bytes& body) {
      Bytes d = {tag, 0x80, 0x80, uint8_t(0x80 | body.size() >> 7), uint8_t(body.size() & 0x7f)};
      d.insert(d.end(), body.begin(), body.end());
      return d;
    };
    auto join = [](Bytes a, const Bytes& b) {
      a.insert(a.end(), b.begin(), b.end());
      return a;
    };
    auto rate = uint32_t(t.info.bitrate);
    Bytes config = {0x40, 0x15, 0, 0x18, 0};  // AAC, an audio stream, a decoder buffer of 6 KB
    for (int k = 0; k < 2; k++) for (int s = 24; s >= 0; s -= 8) config.push_back(uint8_t(rate >> s));  // the highest, the average
    Bytes es = join(join(Bytes{0, 0, 0}, descriptor(4, join(config, descriptor(5, t.info.csd[0])))), descriptor(6, {2}));
    return Box("esds", 0, 0).Data(descriptor(3, es)).Done();
  }

  static Bytes SampleEntry(const Track& t) {
    if (t.video()) {
      Bytes config = VideoConfig(t);
      if (config.empty()) return {};
      Box e(t.codec == kHevc ? "hvc1" : "avc1");
      e.Zeros(6).U16(1).Zeros(16).U16(uint32_t(t.info.width)).U16(uint32_t(t.info.height)).U32(0x480000).U32(0x480000);
      return e.U32(0).U16(1).Zeros(32).U16(0x18).U16(0xffff).Data(config).Done();
    }
    if (t.info.csd.empty() || t.info.csd[0].empty()) return {};
    Box e(t.codec == kOpus ? "Opus" : "mp4a");
    e.Zeros(6).U16(1).Zeros(8).U16(uint32_t(t.info.channels)).U16(16).U32(0);
    e.U32(t.timescale < 0x10000 ? t.timescale << 16 : 0);
    if (t.codec == kAac) return e.Data(Esds(t)).Done();
    const Bytes& h = t.info.csd[0];  // OpusHead, whose numbers are little endian
    if (h.size() < 19) return {};
    Box dops("dOps");
    dops.U8(0).U8(h[9]).U8(h[11]).U8(h[10]);
    for (int i = 15; i >= 12; i--) dops.U8(h[size_t(i)]);
    dops.U8(h[17]).U8(h[16]).U8(h[18]);
    return e.Add(dops).Done();
  }

  Box Trak(const Track& t, uint32_t id, int64_t firstUs, const Bytes& entry, uint64_t* movieMs) {
    const uint64_t now = uint64_t(time(nullptr)) + 2082844800;
    const int64_t late = (t.startUs - firstUs + 500) / 1000;  // ms after the movie's start
    int64_t skip = t.video() ? t.shift : t.codec == kOpus ? t.info.delay * (48000 / std::max(t.info.rate, 1)) : t.info.delay;
    if (skip >= t.duration) skip = 0;
    const uint64_t ms = uint64_t((t.duration - (t.video() ? 0 : skip)) * 1000 / t.timescale);
    *movieMs = uint64_t(late) + ms;

    Box trak("trak");
    Box tkhd("tkhd", 1, 7);
    tkhd.U64(now).U64(now).U32(id).U32(0).U64(*movieMs).Zeros(8).U16(0).U16(0).U16(t.video() ? 0 : 0x100).U16(0);
    Matrix(&tkhd, t.video() ? orientation_ : 0, t.info.width, t.info.height);
    tkhd.U32(uint32_t(t.video() ? t.info.width : 0) << 16).U32(uint32_t(t.video() ? t.info.height : 0) << 16);
    trak.Add(tkhd);
    if (late > 0 || skip > 0) {
      Box elst("elst", 1, 0);
      elst.U32(late > 0 ? 2 : 1);
      if (late > 0) elst.U64(uint64_t(late)).U64(uint64_t(-1)).U32(0x10000);
      elst.U64(ms).U64(uint64_t(skip)).U32(0x10000);
      trak.Add(Box("edts").Add(elst));
    }

    Box stbl("stbl");
    stbl.Add(Box("stsd", 0, 0).U32(1).Data(entry));
    // stts: runs of equal durations
    std::vector<std::pair<uint32_t, uint32_t>> runs;
    for (int64_t d : t.deltas) {
      if (!runs.empty() && runs.back().second == uint32_t(d)) runs.back().first++;
      else runs.push_back({1, uint32_t(d)});
    }
    Box stts("stts", 0, 0);
    stts.U32(uint32_t(runs.size()));
    for (auto& [n, d] : runs) stts.U32(n).U32(d);
    stbl.Add(stts);
    if (t.shift > 0) {
      runs.clear();
      for (const Sample& s : t.samples) {
        auto c = uint32_t(s.pts - s.dts + t.shift);
        if (!runs.empty() && runs.back().second == c) runs.back().first++;
        else runs.push_back({1, c});
      }
      Box ctts("ctts", 0, 0);
      ctts.U32(uint32_t(runs.size()));
      for (auto& [n, c] : runs) ctts.U32(n).U32(c);
      stbl.Add(ctts);
    }
    if (t.video()) {
      uint32_t keys = 0;
      for (const Sample& s : t.samples) keys += s.key;
      if (keys < t.samples.size()) {
        Box stss("stss", 0, 0);
        stss.U32(keys);
        for (size_t i = 0; i < t.samples.size(); i++) if (t.samples[i].key) stss.U32(uint32_t(i + 1));
        stbl.Add(stss);
      }
    }
    Box stsz("stsz", 0, 0);
    stsz.U32(0).U32(uint32_t(t.samples.size()));
    for (const Sample& s : t.samples) stsz.U32(s.size);
    stbl.Add(stsz);
    // stsc: runs of chunks with as many packets
    std::vector<std::pair<uint32_t, uint32_t>> firsts;
    for (size_t i = 0; i < t.chunks.size(); i++) {
      if (firsts.empty() || firsts.back().second != t.chunks[i].count) firsts.push_back({uint32_t(i + 1), t.chunks[i].count});
    }
    Box stsc("stsc", 0, 0);
    stsc.U32(uint32_t(firsts.size()));
    for (auto& [chunk, count] : firsts) stsc.U32(chunk).U32(count).U32(1);
    stbl.Add(stsc);
    const bool wide = !t.chunks.empty() && t.chunks.back().offset > INT32_MAX;
    Box stco(wide ? "co64" : "stco", 0, 0);
    stco.U32(uint32_t(t.chunks.size()));
    for (const Chunk& c : t.chunks) wide ? stco.U64(uint64_t(c.offset)) : stco.U32(uint32_t(c.offset));
    stbl.Add(stco);

    Box mdhd("mdhd", 1, 0);
    mdhd.U64(now).U64(now).U32(t.timescale).U64(uint64_t(t.duration)).U16(0x55c4 /* und */).U16(0);
    Box hdlr("hdlr", 0, 0);
    hdlr.U32(0).Text(t.video() ? "vide" : "soun").Zeros(12).Text(t.video() ? "VideoHandle" : "SoundHandle").U8(0);
    Box minf("minf");
    if (t.video()) minf.Add(Box("vmhd", 0, 1).Zeros(8));
    else minf.Add(Box("smhd", 0, 0).Zeros(4));
    minf.Add(Box("dinf").Add(Box("dref", 0, 0).U32(1).Add(Box("url ", 0, 1)))).Add(stbl);
    trak.Add(Box("mdia").Add(mdhd).Add(hdlr).Add(minf));
    return trak;
  }

  const bool threegp_;
  std::vector<Track> tracks_;
  int orientation_ = 0, lastTrack_ = -1;
  bool located_ = false;
  double latitude_ = 0, longitude_ = 0;
  int64_t mdat_ = 0;
};

// ---- Ogg (Opus) ----------------------------------------------------------------------------------------------

class OggWriter : public ContainerWriter {
 public:
  explicit OggWriter(int fd) : ContainerWriter(fd) {}

  int AddTrack(const TrackInfo& t) override {
    if (added_ || t.mime != "audio/opus" || t.csd.empty() || t.csd[0].size() < 19) return -1;
    info_ = t;
    added_ = true;
    return 0;
  }
  bool Start() override {
    if (!added_) return false;
    Page({info_.csd[0]}, 0, 2);
    Bytes tags = {'O', 'p', 'u', 's', 'T', 'a', 'g', 's', 8, 0, 0, 0, 'a', 'n', 'd', 'r', 'o', 'p', 'k', 'g', 0, 0, 0, 0};
    granule_ = info_.csd[0][10] | info_.csd[0][11] << 8;
    return Page({tags}, 0, 0);
  }
  bool Write(int, const uint8_t* data, size_t size, int64_t, bool) override {
    if (size == 0) return ok_;
    granule_ += info_.packetFrames ? info_.packetFrames * (48000 / std::max(info_.rate, 1)) : 960;
    packets_.push_back(Bytes(data, data + size));
    segments_ += size / 255 + 1;
    if (segments_ > 200 || packets_.size() >= 50) FlushPage(0);
    return ok_;
  }
  bool Finish() override {
    FlushPage(4);
    Truncate();
    return ok_;
  }

 private:
  void FlushPage(int flags) {
    Page(packets_, granule_, flags);
    packets_.clear();
    segments_ = 0;
  }
  bool Page(const std::vector<Bytes>& packets, int64_t granule, int flags) {
    Bytes p = {'O', 'g', 'g', 'S', 0, uint8_t(flags)};
    auto le = [&p](uint64_t v, int n) { for (int i = 0; i < n; i++) p.push_back(uint8_t(v >> (8 * i))); };
    le(uint64_t(granule), 8);
    le(0x616e6472, 4);  // the stream's serial number
    le(sequence_++, 4);
    le(0, 4);           // the checksum
    Bytes lacing;
    for (const Bytes& b : packets) {
      for (size_t n = b.size();; n -= 255) {
        lacing.push_back(uint8_t(std::min<size_t>(n, 255)));
        if (n < 255) break;
      }
    }
    p.push_back(uint8_t(lacing.size()));
    p.insert(p.end(), lacing.begin(), lacing.end());
    for (const Bytes& b : packets) p.insert(p.end(), b.begin(), b.end());
    uint32_t crc = 0;
    for (uint8_t v : p) {
      crc ^= uint32_t(v) << 24;
      for (int k = 0; k < 8; k++) crc = crc & 0x80000000u ? crc << 1 ^ 0x04c11db7u : crc << 1;
    }
    for (int i = 0; i < 4; i++) p[size_t(22 + i)] = uint8_t(crc >> (8 * i));
    return Append(p.data(), p.size());
  }

  TrackInfo info_;
  bool added_ = false;
  std::vector<Bytes> packets_;
  size_t segments_ = 0;
  int64_t granule_ = 0;
  uint32_t sequence_ = 0;
};

// ---- ADTS (AAC) ------------------------------------------------------------------------------------------------

class AdtsWriter : public ContainerWriter {
 public:
  explicit AdtsWriter(int fd) : ContainerWriter(fd) {}

  int AddTrack(const TrackInfo& t) override {
    if (t.mime != "audio/mp4a-latm" || t.csd.empty() || t.csd[0].size() < 2) return -1;
    config_ = t.csd[0];
    return 0;
  }
  bool Start() override { return ok_; }
  bool Write(int, const uint8_t* data, size_t size, int64_t, bool) override {
    if (size == 0) return ok_;
    int object = config_[0] >> 3, rate = (config_[0] & 7) << 1 | config_[1] >> 7, channels = config_[1] >> 3 & 15;
    size_t n = size + 7;
    const uint8_t h[7] = {0xff, 0xf1, uint8_t((object - 1) << 6 | rate << 2 | channels >> 2), uint8_t((channels & 3) << 6 | n >> 11),
                          uint8_t(n >> 3), uint8_t((n & 7) << 5 | 0x1f), 0xfc};
    Append(h, 7);
    return Append(data, size);
  }
  bool Finish() override {
    Truncate();
    return ok_;
  }

 private:
  Bytes config_;
};

}  // namespace

std::unique_ptr<ContainerWriter> ContainerWriter::Create(Kind kind, int fd) {
  switch (kind) {
    case kMp4: return std::make_unique<Mp4Writer>(fd, false);
    case k3gp: return std::make_unique<Mp4Writer>(fd, true);
    case kOgg: return std::make_unique<OggWriter>(fd);
    case kAdts: return std::make_unique<AdtsWriter>(fd);
  }
  return nullptr;
}

}  // namespace andropkg_media
