// See tags.h.
#include "tags.h"

#include <ctype.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>

#include <algorithm>

namespace andropkg_media {
namespace {

using Bytes = std::vector<uint8_t>;
constexpr size_t kMost = 32 << 20;  // (a cover may be large, but not that large)

uint32_t Little(const uint8_t* p) { return uint32_t(p[0]) | uint32_t(p[1]) << 8 | uint32_t(p[2]) << 16 | uint32_t(p[3]) << 24; }
uint32_t Big(const uint8_t* p) { return uint32_t(p[0]) << 24 | uint32_t(p[1]) << 16 | uint32_t(p[2]) << 8 | uint32_t(p[3]); }

/// The image in a FLAC "picture" block: kind, MIME type, description, four numbers, then its bytes.
Bytes Picture(const Bytes& b) {
  size_t at = 4;
  for (int i = 0; i < 2; i++) {
    if (at + 4 > b.size()) return {};
    const size_t n = Big(&b[at]);
    if (n > b.size() - at - 4) return {};
    at += 4 + n;
  }
  at += 16;
  if (at + 4 > b.size()) return {};
  const size_t n = Big(&b[at]);
  if (n > b.size() - at - 4) return {};
  return Bytes(b.begin() + long(at + 4), b.begin() + long(at + 4 + n));
}

Bytes FromBase64(const std::string& s) {
  Bytes out;
  uint32_t v = 0;
  int bits = 0;
  for (char ch : s) {
    const unsigned char c = static_cast<unsigned char>(ch);
    int d;
    if (c >= 'A' && c <= 'Z') d = c - 'A';
    else if (c >= 'a' && c <= 'z') d = c - 'a' + 26;
    else if (c >= '0' && c <= '9') d = c - '0' + 52;
    else if (c == '+') d = 62;
    else if (c == '/') d = 63;
    else continue;
    v = v << 6 | uint32_t(d);
    if ((bits += 6) >= 8) out.push_back(uint8_t(v >> (bits -= 8)));
  }
  return out;
}

/// The comments: who wrote the file, how many there are, each with its length before it.
void Comments(const uint8_t* p, size_t n, Tags* out) {
  if (n < 8) return;
  size_t at = 4 + size_t(Little(p));
  if (at + 4 > n) return;
  uint32_t count = Little(p + at);
  at += 4;
  for (; count > 0 && at + 4 <= n; count--) {
    const size_t len = Little(p + at);
    at += 4;
    if (len > n - at) return;
    const std::string line(reinterpret_cast<const char*>(p + at), len);
    at += len;
    const size_t eq = line.find('=');
    if (eq == std::string::npos) continue;
    std::string name = line.substr(0, eq), value = line.substr(eq + 1);
    std::transform(name.begin(), name.end(), name.begin(), [](unsigned char c) { return char(toupper(c)); });
    if (name == "METADATA_BLOCK_PICTURE") {
      if (out->picture.empty()) out->picture = Picture(FromBase64(value));
    } else if (name == "COVERART") {  // (an older way: the image itself)
      if (out->picture.empty()) out->picture = FromBase64(value);
    } else {
      out->values.emplace(std::move(name), std::move(value));
    }
  }
}

struct File {
  int fd;
  int64_t start, size;
  bool Read(int64_t at, void* to, size_t n) const {
    return at >= 0 && at + int64_t(n) <= size && pread(fd, to, n, start + at) == ssize_t(n);
  }
};

void Flac(const File& f, Tags* out) {
  int64_t at = 4;
  for (uint8_t head[4]; f.Read(at, head, 4);) {
    const int kind = head[0] & 0x7f;
    const size_t n = size_t(head[1]) << 16 | size_t(head[2]) << 8 | head[3];
    if (kind == 4 || (kind == 6 && out->picture.empty())) {
      Bytes b(n);
      if (!f.Read(at + 4, b.data(), n)) return;
      if (kind == 4) Comments(b.data(), n, out);
      else out->picture = Picture(b);
    }
    if (head[0] & 0x80) return;
    at += 4 + int64_t(n);
  }
}

void Ogg(const File& f, Tags* out) {
  Bytes packet;
  int done = 0;
  for (int64_t at = 0; packet.size() < kMost;) {
    uint8_t h[27], segments[255];
    if (!f.Read(at, h, 27) || memcmp(h, "OggS", 4) || !f.Read(at + 27, segments, h[26])) return;
    int64_t body = at + 27 + h[26];
    for (int i = 0; i < h[26]; i++) {
      const size_t had = packet.size();
      packet.resize(had + segments[i]);
      if (!f.Read(body, packet.data() + had, segments[i])) return;
      body += segments[i];
      if (segments[i] == 255) continue;  // (it goes on)
      if (done++ == 0) {                 // the first packet: which codec it is
        packet.clear();
        continue;
      }
      if (packet.size() > 7 && !memcmp(packet.data(), "\3vorbis", 7)) Comments(packet.data() + 7, packet.size() - 7, out);
      else if (packet.size() > 8 && !memcmp(packet.data(), "OpusTags", 8)) Comments(packet.data() + 8, packet.size() - 8, out);
      return;
    }
    at = body;
  }
}

}  // namespace

bool ReadTags(int fd, int64_t offset, int64_t length, Tags* out) {
  struct stat st;
  if (fstat(fd, &st) != 0) return false;
  File f{fd, offset, length < 0 ? st.st_size - offset : length};
  char magic[4];
  if (!f.Read(0, magic, 4)) return false;
  if (!memcmp(magic, "fLaC", 4)) Flac(f, out);
  else if (!memcmp(magic, "OggS", 4)) Ogg(f, out);
  else return false;
  return true;
}

}  // namespace andropkg_media
