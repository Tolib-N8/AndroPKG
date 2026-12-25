// andropkg: bit fields of codecs' headers, first bit first.
#pragma once
#include <stddef.h>
#include <stdint.h>

namespace andropkg_media {

class BitReader {
 public:
  BitReader(const uint8_t* d, size_t n) : d_(d), end_(n * 8) {}
  bool Bit() {
    if (at_ >= end_) {
      short_ = true;
      return false;
    }
    bool b = d_[at_ / 8] >> (7 - at_ % 8) & 1;
    at_++;
    return b;
  }
  uint32_t Get(int n) {
    uint32_t v = 0;
    while (n-- > 0) v = v << 1 | uint32_t(Bit());
    return v;
  }
  bool ok() const { return !short_; }

 private:
  const uint8_t* d_;
  size_t at_ = 0, end_;
  bool short_ = false;
};

}  // namespace andropkg_media
