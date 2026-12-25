// andropkg: what the readers of media files share. See demuxer.h.
#include "demuxer.h"

#include "bits.h"

namespace andropkg_media {

size_t Reader::Some(int64_t at, void* to, size_t n) {
  if (at < 0 || n == 0 || at >= end()) return 0;
  auto* out = static_cast<uint8_t*>(to);
  if (local() && n >= block_) {  // (no detour)
    const ssize_t got = source_->ReadAt(at, out, n, n);
    return got > 0 ? size_t(got) : 0;
  }
  size_t done = 0;
  while (done < n) {
    const int64_t index = (at + int64_t(done)) / int64_t(block_);
    const size_t from = size_t((at + int64_t(done)) % int64_t(block_));
    Block* b = &blocks_[0];
    for (Block& k : blocks_) {
      if (k.index == index) {
        b = &k;
        break;
      }
      if (k.used < b->used) b = &k;
    }
    if (b->index != index) {
      b->index = index;
      b->have = 0;
      b->data.resize(block_);
    }
    b->used = ++clock_;
    const int64_t start = index * int64_t(block_);
    const size_t most = size_t(std::min<int64_t>(int64_t(block_), end() - start)), need = std::min(from + n - done, most);
    if (b->have < need) {
      const int64_t next = start + int64_t(b->have);
      if (b->have > 0 && next != place_) returns_++;
      const ssize_t got = source_->ReadAt(next, b->data.data() + b->have, most - b->have, (returns_ > 4 ? most : need) - b->have);
      if (got > 0) b->have += size_t(got);
      place_ = start + int64_t(b->have);
      if (got >= 0 && b->have < need && size() < 0 && !source_->failed()) end_ = std::min(end_, place_);
    }
    if (b->have <= from) return done;
    const size_t part = std::min(n - done, b->have - from);
    memcpy(out + done, b->data.data() + from, part);
    done += part;
    if (b->have < need) return done;  // the end; or something went wrong, and the next try may do better
    if (start + int64_t(b->have) >= end()) return done;
  }
  return done;
}

Bytes Reader::Get(int64_t at, size_t n) {
  if (at < 0 || at >= end()) return {};
  if (size() >= 0) n = size_t(std::min<int64_t>(int64_t(n), size() - at));
  // (A broken file may say anything of its sizes: nothing is allocated that isn't there.)
  Bytes b;
  while (b.size() < n) {
    const size_t had = b.size(), part = size() < 0 ? std::min<size_t>(n - had, 1 << 20) : n - had;
    b.resize(had + part);
    const size_t got = Some(at + int64_t(had), b.data() + had, part);
    b.resize(had + got);
    if (got < part) break;
  }
  return b;
}

namespace {

void Append(Bytes* to, const uint8_t* d, size_t n) {
  static const uint8_t kStart[] = {0, 0, 0, 1};
  to->insert(to->end(), kStart, kStart + 4);
  to->insert(to->end(), d, d + n);
}

/// The constant for one of a few numbers; 0 if there is none.
struct Constant {
  int from, to;
};
template <size_t N>
int Lookup(const Constant (&table)[N], int v) {
  for (const Constant& c : table) if (c.from == v) return c.to;
  return 0;
}

}  // namespace

int ReadAvcConfig(const uint8_t* d, size_t n, TrackFormat* t) {
  if (n < 7 || d[0] != 1) return 0;
  const int constraints = d[2];
  static const Constant kProfiles[] = {{66, 1}, {77, 2}, {88, 4}, {100, 8}, {110, 16}, {122, 32}, {244, 64}};
  t->profile = Lookup(kProfiles, d[1]);
  if (d[1] == 66 && constraints & 0x40) t->profile = 0x10000;                       // constrained baseline
  if (d[1] == 100 && (constraints & 0x0c) == 0x0c) t->profile = 0x80000;            // constrained high
  static const Constant kLevels[] = {{9, 2},       {10, 1},      {11, 4},      {12, 8},      {13, 0x10},    {20, 0x20},   {21, 0x40},
                                     {22, 0x80},   {30, 0x100},  {31, 0x200},  {32, 0x400},  {40, 0x800},   {41, 0x1000}, {42, 0x2000},
                                     {50, 0x4000}, {51, 0x8000}, {52, 0x10000}, {60, 0x20000}, {61, 0x40000}, {62, 0x80000}};
  t->level = d[3] == 11 && constraints & 0x10 && d[1] <= 88 ? 2 : Lookup(kLevels, d[3]);
  size_t at = 5;
  Bytes sets[2];  // sequence, picture
  for (int k = 0; k < 2; k++) {
    if (at >= n) break;
    const int count = k == 0 ? d[at] & 31 : d[at];
    at++;
    for (int i = 0; i < count && at + 2 <= n; i++) {
      const size_t size = Be16(d + at);
      at += 2;
      if (size > n - at) return 0;
      Append(&sets[k], d + at, size);
      at += size;
    }
  }
  t->csd.clear();
  if (!sets[0].empty()) t->csd.push_back(sets[0]);
  if (!sets[0].empty() && !sets[1].empty()) t->csd.push_back(sets[1]);
  return (d[4] & 3) + 1;
}

int ReadHevcConfig(const uint8_t* d, size_t n, TrackFormat* t) {
  if (n < 23) return 0;
  const int profile = d[1] & 31;
  const bool high = d[1] & 0x20;
  t->profile = profile == 1 ? 1 : profile == 2 ? 2 : profile == 3 ? 4 : 0;
  static const int kLevels[] = {30, 60, 63, 90, 93, 120, 123, 150, 153, 156, 180, 183, 186};
  for (size_t i = 0; i < std::size(kLevels); i++) if (d[12] == kLevels[i]) t->level = 1 << (2 * i + high);
  Bytes sets;
  size_t at = 23;
  for (int k = 0; k < d[22] && at + 3 <= n; k++) {
    const int count = int(Be16(d + at + 1));
    at += 3;
    for (int i = 0; i < count && at + 2 <= n; i++) {
      const size_t size = Be16(d + at);
      at += 2;
      if (size > n - at) return 0;
      Append(&sets, d + at, size);
      at += size;
    }
  }
  t->csd.clear();
  if (!sets.empty()) t->csd.push_back(sets);
  return (d[21] & 3) + 1;
}

void ReadAv1Config(const uint8_t* d, size_t n, TrackFormat* t) {
  if (n < 4) return;
  t->csd = {Bytes(d, d + n)};
  if (d[1] >> 5 == 0) t->profile = d[2] & 0x40 ? 2 : 1;  // AV1ProfileMain10, Main8
  t->level = 1 << std::min(d[1] & 31, 23);
}

void ReadVp9Config(const uint8_t* d, size_t n, TrackFormat* t) {
  if (n < 6) return;
  t->profile = 1 << (d[0] & 3);
  static const int kLevels[] = {10, 11, 20, 21, 30, 31, 40, 41, 50, 51, 52, 60, 61, 62};
  for (size_t i = 0; i < std::size(kLevels); i++) if (d[1] == kLevels[i]) t->level = 1 << i;
  SetColors(d[3], d[4], d[5], d[2] & 1, t);
}

bool ToStartCodes(int length_size, Bytes* sample) {
  const size_t n = sample->size();
  if (length_size == 4) {  // as many bytes: in place
    for (size_t at = 0; at < n;) {
      if (n - at < 4) return false;
      const size_t size = Be32(sample->data() + at);
      if (size > n - at - 4) return false;
      (*sample)[at] = (*sample)[at + 1] = (*sample)[at + 2] = 0;
      (*sample)[at + 3] = 1;
      at += 4 + size;
    }
    return true;
  }
  Bytes out;
  out.reserve(n + 64);
  for (size_t at = 0; at < n;) {
    if (n - at < size_t(length_size)) return false;
    size_t size = 0;
    for (int i = 0; i < length_size; i++) size = size << 8 | (*sample)[at + size_t(i)];
    at += size_t(length_size);
    if (size > n - at) return false;
    Append(&out, sample->data() + at, size);
    at += size;
  }
  sample->swap(out);
  return true;
}

void ReadAacConfig(const uint8_t* d, size_t n, TrackFormat* t) {
  static const int kRates[16] = {96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350};
  BitReader b(d, n);
  int type = int(b.Get(5));
  if (type == 31) type = 32 + int(b.Get(6));
  const int index = int(b.Get(4));
  const int rate = index == 15 ? int(b.Get(24)) : kRates[index];
  const int channels = int(b.Get(4));
  if (!b.ok()) return;
  t->profile = type;
  if (rate > 0) t->rate = rate;
  if (channels > 0 && channels < 8) t->channels = channels == 7 ? 8 : channels;
}

void SetColors(int primaries, int transfer, int matrix, int full_range, TrackFormat* t) {
  static const Constant kStandards[] = {{1, 1}, {5, 2}, {6, 4}, {7, 4}, {9, 6}};
  static const Constant kTransfers[] = {{1, 3}, {6, 3}, {14, 3}, {15, 3}, {8, 1}, {16, 6}, {18, 7}};
  t->color_standard = Lookup(kStandards, primaries);
  if (!t->color_standard) t->color_standard = Lookup(kStandards, matrix);  // (its numbers are the same)
  t->color_transfer = Lookup(kTransfers, transfer);
  if (full_range >= 0 && (t->color_standard || t->color_transfer)) t->color_range = full_range ? 1 : 2;
}

Bytes Nanoseconds(int64_t ns) {
  Bytes b(8);
  memcpy(b.data(), &ns, 8);
  return b;
}

std::unique_ptr<Demuxer> OpenDemuxer(std::shared_ptr<Reader> in) {
  uint8_t h[16] = {};
  if (in->Some(0, h, sizeof h) < 8) return nullptr;
  if (Be32(h) == 0x1a45dfa3) return OpenMatroska(in);
  if (!memcmp(h, "OggS", 4)) return OpenOgg(in);
  if (!memcmp(h, "#!AMR", 5)) return OpenAmr(in);
  for (const char* box : {"ftyp", "moov", "mdat", "wide", "free", "skip", "pnot", "styp", "moof", "sidx"}) {
    if (!memcmp(h + 4, box, 4)) return OpenMp4(in);
  }
  if (!memcmp(h, "RIFF", 4) || !memcmp(h, "fLaC", 4) || !memcmp(h, "FORM", 4)) return nullptr;
  if (auto x = OpenAdts(in)) return x;
  return OpenMp3(in);
}

}  // namespace andropkg_media
