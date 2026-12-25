// andropkg: what VP9 and AV1 streams say about themselves, for VideoToolbox: it decodes both on newer iPhones, but
// makes no format description of a stream, as it does for H.264 and HEVC.
#pragma once
#import <CoreMedia/CoreMedia.h>
#import <CoreVideo/CoreVideo.h>
#import <Foundation/Foundation.h>
#include <stdint.h>

#include <vector>

#include "bits.h"

namespace andropkg_media {

struct VideoHeader {
  int width = 0, height = 0, profile = 0, level = 0, bits = 8;
  bool tier = false, mono = false, full_range = false;
  int subsampling_x = 1, subsampling_y = 1, chroma_position = 0;
  int primaries = 2, transfer = 2, matrix = 2;  // (ITU-T H.273's numbers; 2: it doesn't say)
  std::vector<uint8_t> sequence;                // AV1: the sequence header, as an OBU
};

/// What a VP9 frame says. Only key frames say something (the others: false).
inline bool ReadVp9Header(const uint8_t* d, size_t n, VideoHeader* h) {
  BitReader b(d, n);
  if (b.Get(2) != 2) return false;  // frame_marker
  int profile = int(b.Get(1));
  profile |= int(b.Get(1)) << 1;
  if (profile == 3) b.Bit();
  if (b.Bit()) return false;  // show_existing_frame
  if (b.Bit()) return false;  // frame_type
  b.Get(2);                   // show_frame, error_resilient_mode
  if (b.Get(24) != 0x498342) return false;
  h->profile = profile;
  h->bits = profile >= 2 ? (b.Bit() ? 12 : 10) : 8;
  const int space = int(b.Get(3));
  if (space != 7) {
    h->full_range = b.Bit();
    if (profile & 1) {
      h->subsampling_x = b.Bit();
      h->subsampling_y = b.Bit();
      b.Bit();
    }
  } else {  // RGB
    h->full_range = true;
    if (!(profile & 1)) return false;
    h->subsampling_x = h->subsampling_y = 0;
    b.Bit();
  }
  static const struct { int primaries, transfer, matrix; } kSpaces[] = {
      {2, 2, 2}, {5, 6, 5}, {1, 1, 1}, {6, 6, 6}, {7, 7, 7}, {9, 14, 9}, {2, 2, 2}, {1, 13, 0}};
  h->primaries = kSpaces[space].primaries;
  h->transfer = kSpaces[space].transfer;
  h->matrix = kSpaces[space].matrix;
  h->width = int(b.Get(16)) + 1;
  h->height = int(b.Get(16)) + 1;
  static const struct { int64_t pixels; int level; } kLevels[] = {
      {36864, 10}, {73728, 11}, {122880, 20}, {245760, 21}, {552960, 30}, {983040, 31}, {2228224, 40}, {8912896, 51}};
  h->level = 60;
  for (auto& l : kLevels) {
    if (int64_t(h->width) * h->height <= l.pixels) {
      h->level = l.level;
      break;
    }
  }
  return b.ok();
}

/// An AV1 sequence header (the OBU's contents).
inline bool ReadAv1Sequence(const uint8_t* d, size_t n, VideoHeader* h) {
  BitReader b(d, n);
  h->profile = int(b.Get(3));
  b.Bit();  // still_picture
  const bool reduced = b.Bit();
  if (reduced) {
    h->level = int(b.Get(5));
  } else {
    int delay_bits = 0;
    if (b.Bit()) {  // timing_info
      b.Get(32);
      b.Get(32);
      if (b.Bit()) {  // num_ticks_per_picture, uvlc()
        int zeros = 0;
        while (b.ok() && !b.Bit()) zeros++;
        if (zeros < 32) b.Get(zeros);
      }
      if (b.Bit()) {  // decoder_model_info
        delay_bits = int(b.Get(5)) + 1;
        b.Get(32);
        b.Get(10);
      }
    }
    const bool delays = b.Bit();
    const int points = int(b.Get(5)) + 1;
    for (int i = 0; i < points; i++) {
      b.Get(12);
      const int level = int(b.Get(5));
      const bool tier = level > 7 && b.Bit();
      if (i == 0) h->level = level, h->tier = tier;
      if (delay_bits && b.Bit()) {
        b.Get(delay_bits);
        b.Get(delay_bits);
        b.Bit();
      }
      if (delays && b.Bit()) b.Get(4);
    }
  }
  const int w = int(b.Get(4)) + 1, t = int(b.Get(4)) + 1;
  h->width = int(b.Get(w)) + 1;
  h->height = int(b.Get(t)) + 1;
  if (!reduced && b.Bit()) b.Get(7);  // frame ids
  b.Get(3);                           // 128x128 superblocks, filter intra, intra edge filter
  if (!reduced) {
    b.Get(4);  // interintra, masked compound, warped motion, dual filter
    const bool order = b.Bit();
    if (order) b.Get(2);
    const int screen = b.Bit() ? 2 : int(b.Get(1));
    if (screen > 0 && !b.Bit()) b.Bit();
    if (order) b.Get(3);
  }
  b.Get(3);  // superres, cdef, restoration
  const bool high = b.Bit();
  h->bits = high ? 10 : 8;
  if (h->profile == 2 && high && b.Bit()) h->bits = 12;
  h->mono = h->profile != 1 && b.Bit();
  if (b.Bit()) {
    h->primaries = int(b.Get(8));
    h->transfer = int(b.Get(8));
    h->matrix = int(b.Get(8));
  }
  if (h->mono) {
    h->full_range = b.Bit();
  } else if (h->primaries == 1 && h->transfer == 13 && h->matrix == 0) {
    h->full_range = true;
    h->subsampling_x = h->subsampling_y = 0;
  } else {
    h->full_range = b.Bit();
    if (h->profile == 1) {
      h->subsampling_x = h->subsampling_y = 0;
    } else if (h->profile == 2) {
      h->subsampling_x = h->bits != 12 || b.Bit();
      h->subsampling_y = h->bits == 12 && h->subsampling_x && b.Bit();
    }
    if (h->subsampling_x && h->subsampling_y) h->chroma_position = int(b.Get(2));
  }
  return b.ok() && h->width > 0 && h->height > 0;
}

/// An AV1 temporal unit as it is in an MP4: without delimiters and padding, each OBU with its size. Fills in `h` if there
/// is a sequence header among them.
inline std::vector<uint8_t> ReadAv1Unit(const uint8_t* d, size_t n, VideoHeader* h) {
  std::vector<uint8_t> out;
  out.reserve(n + 8);
  for (size_t at = 0; at < n;) {
    const uint8_t head = d[at];
    const int type = head >> 3 & 15;
    const size_t start = at;
    size_t p = at + (head & 4 ? 2 : 1), size = 0;
    if (head & 2) {  // has_size: leb128
      int shift = 0;
      while (p < n && shift < 56) {
        const uint8_t c = d[p++];
        size |= size_t(c & 0x7f) << shift;
        shift += 7;
        if (!(c & 0x80)) break;
      }
    } else {
      size = p <= n ? n - p : 0;
    }
    if (p > n || size > n - p) break;
    at = p + size;
    if (type == 2 || type == 15) continue;  // temporal delimiter, padding
    std::vector<uint8_t> obu;
    obu.push_back(head | 2);
    if (head & 4) obu.push_back(d[start + 1]);
    size_t left = size;
    do {
      obu.push_back(uint8_t(left & 0x7f) | (left > 0x7f ? 0x80 : 0));
      left >>= 7;
    } while (left);
    obu.insert(obu.end(), d + p, d + p + size);
    if (type == 1 && h && h->sequence.empty() && ReadAv1Sequence(d + p, size, h)) h->sequence = obu;
    out.insert(out.end(), obu.begin(), obu.end());
  }
  return out;
}

/// The contents of an MP4's "vpcC" or "av1C" box for a stream.
inline std::vector<uint8_t> CodecConfiguration(const VideoHeader& h, bool av1) {
  if (av1) {
    std::vector<uint8_t> c = {0x81, uint8_t(h.profile << 5 | h.level),
                              uint8_t(h.tier << 7 | (h.bits > 8) << 6 | (h.bits == 12) << 5 | h.mono << 4 |
                                      h.subsampling_x << 3 | h.subsampling_y << 2 | h.chroma_position),
                              0};
    c.insert(c.end(), h.sequence.begin(), h.sequence.end());
    return c;
  }
  const int sampling = h.subsampling_x ? (h.subsampling_y ? 1 : 2) : 3;
  return {1, 0, 0, 0, uint8_t(h.profile), uint8_t(h.level), uint8_t(h.bits << 4 | sampling << 1 | h.full_range),
          uint8_t(h.primaries), uint8_t(h.transfer), uint8_t(h.matrix), 0, 0};
}

inline OSStatus MakeVideoFormat(const VideoHeader& h, bool av1, CMVideoFormatDescriptionRef* out) {
  const std::vector<uint8_t> config = CodecConfiguration(h, av1);
  NSMutableDictionary* e = [NSMutableDictionary dictionary];
  e[(id)kCMFormatDescriptionExtension_SampleDescriptionExtensionAtoms] =
      @{av1 ? @"av1C" : @"vpcC" : [NSData dataWithBytes:config.data() length:config.size()]};
  e[(id)kCMFormatDescriptionExtension_FullRangeVideo] = @(h.full_range);
  e[(id)kCMFormatDescriptionExtension_BitsPerComponent] = @(h.bits);
  // (What is not said is taken for what it mostly is: HD video for BT.709, smaller ones for BT.601.)
  const bool hd = h.height >= 720 || h.width >= 1280;
  const int primaries = h.primaries == 2 ? (hd ? 1 : 6) : h.primaries, transfer = h.transfer == 2 ? 1 : h.transfer,
            matrix = h.matrix == 2 ? (hd ? 1 : 6) : h.matrix;
  if (CFStringRef s = CVColorPrimariesGetStringForIntegerCodePoint(primaries)) e[(id)kCMFormatDescriptionExtension_ColorPrimaries] = (__bridge id)s;
  if (CFStringRef s = CVTransferFunctionGetStringForIntegerCodePoint(transfer)) e[(id)kCMFormatDescriptionExtension_TransferFunction] = (__bridge id)s;
  if (CFStringRef s = CVYCbCrMatrixGetStringForIntegerCodePoint(matrix)) e[(id)kCMFormatDescriptionExtension_YCbCrMatrix] = (__bridge id)s;
  return CMVideoFormatDescriptionCreate(nullptr, av1 ? kCMVideoCodecType_AV1 : kCMVideoCodecType_VP9, h.width, h.height,
                                        (__bridge CFDictionaryRef)e, out);
}

}  // namespace andropkg_media
