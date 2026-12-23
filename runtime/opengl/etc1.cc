// andropkg: ETC1 texture compression for android.opengl.ETC1 (AOSP's libETC1 is not in our tree).
#include <ETC1/etc1.h>
#include <string.h>

#include <algorithm>

namespace {

constexpr int kModifiers[8][2] = {{2, 8}, {5, 17}, {9, 29}, {13, 42}, {18, 60}, {24, 80}, {33, 106}, {47, 183}};
int Modifier(int table, int index) {
  int m = kModifiers[table][index & 1];
  return index & 2 ? -m : m;
}
int Clamp(int v) { return std::min(255, std::max(0, v)); }

// Which half of a block a pixel is in: side by side, or (flipped) one above the other.
int Half(bool flip, int x, int y) { return (flip ? y : x) >= 2; }

// The best table and indices for a half around a base color; the squared error.
int FitHalf(const etc1_byte* rgb, etc1_uint32 mask, bool flip, int half, const int base[3], int* table, etc1_uint32* bits) {
  int best = -1;
  for (int t = 0; t < 8; t++) {
    int error = 0;
    etc1_uint32 b = 0;
    for (int y = 0; y < 4; y++) {
      for (int x = 0; x < 4; x++) {
        if (Half(flip, x, y) != half || !(mask >> (x + y * 4) & 1)) continue;
        const etc1_byte* p = rgb + 3 * (x + 4 * y);
        int pixelBest = -1, index = 0;
        for (int i = 0; i < 4; i++) {
          int e = 0;
          for (int c = 0; c < 3; c++) {
            int d = Clamp(base[c] + Modifier(t, i)) - p[c];
            e += d * d;
          }
          if (pixelBest < 0 || e < pixelBest) {
            pixelBest = e;
            index = i;
          }
        }
        error += pixelBest;
        int bit = x * 4 + y;
        b |= static_cast<etc1_uint32>(index >> 1) << (bit + 16) | static_cast<etc1_uint32>(index & 1) << bit;
      }
    }
    if (best < 0 || error < best) {
      best = error;
      *table = t;
      *bits = b;
    }
  }
  return best;
}

void PutBe16(etc1_byte* p, etc1_uint32 v) {
  p[0] = static_cast<etc1_byte>(v >> 8);
  p[1] = static_cast<etc1_byte>(v);
}
etc1_uint32 GetBe16(const etc1_byte* p) { return static_cast<etc1_uint32>(p[0] << 8 | p[1]); }

constexpr char kMagic[] = "PKM 10";

}  // namespace

void etc1_encode_block(const etc1_byte* in, etc1_uint32 mask, etc1_byte* out) {
  int best = -1;
  for (int flip = 0; flip < 2; flip++) {
    int average[2][3] = {};
    for (int half = 0; half < 2; half++) {
      int n = 0, sum[3] = {};
      for (int i = 0; i < 16; i++) {
        if (Half(flip, i % 4, i / 4) != half || !(mask >> i & 1)) continue;
        n++;
        for (int c = 0; c < 3; c++) sum[c] += in[i * 3 + c];
      }
      for (int c = 0; c < 3 && n; c++) average[half][c] = (sum[c] + n / 2) / n;
    }
    // Five bits a channel, and the difference to the second half if it fits; four bits otherwise.
    bool differential = true;
    int five[2][3], base[2][3];
    for (int c = 0; c < 3; c++) {
      for (int h = 0; h < 2; h++) five[h][c] = (average[h][c] * 31 + 127) / 255;
      int d = five[1][c] - five[0][c];
      if (d < -4 || d > 3) differential = false;
    }
    etc1_byte head[4];
    for (int c = 0; c < 3; c++) {
      if (differential) {
        head[c] = static_cast<etc1_byte>(five[0][c] << 3 | ((five[1][c] - five[0][c]) & 7));
        for (int h = 0; h < 2; h++) base[h][c] = five[h][c] << 3 | five[h][c] >> 2;
      } else {
        int four[2];
        for (int h = 0; h < 2; h++) {
          four[h] = (average[h][c] * 15 + 127) / 255;
          base[h][c] = four[h] * 17;
        }
        head[c] = static_cast<etc1_byte>(four[0] << 4 | four[1]);
      }
    }
    int table[2];
    etc1_uint32 bits[2];
    int error = FitHalf(in, mask, flip, 0, base[0], &table[0], &bits[0]) +
                FitHalf(in, mask, flip, 1, base[1], &table[1], &bits[1]);
    if (best >= 0 && error >= best) continue;
    best = error;
    head[3] = static_cast<etc1_byte>(table[0] << 5 | table[1] << 2 | (differential ? 2 : 0) | flip);
    memcpy(out, head, 4);
    PutBe16(out + 4, (bits[0] | bits[1]) >> 16);
    PutBe16(out + 6, (bits[0] | bits[1]) & 0xffff);
  }
}

void etc1_decode_block(const etc1_byte* in, etc1_byte* out) {
  bool differential = in[3] & 2, flip = in[3] & 1;
  int table[2] = {in[3] >> 5, in[3] >> 2 & 7}, base[2][3];
  for (int c = 0; c < 3; c++) {
    if (differential) {
      int first = in[c] >> 3, d = in[c] & 7;
      int second = (first + (d >= 4 ? d - 8 : d)) & 31;
      base[0][c] = first << 3 | first >> 2;
      base[1][c] = second << 3 | second >> 2;
    } else {
      base[0][c] = (in[c] >> 4) * 17;
      base[1][c] = (in[c] & 15) * 17;
    }
  }
  etc1_uint32 high = GetBe16(in + 4), low = GetBe16(in + 6);
  for (int y = 0; y < 4; y++) {
    for (int x = 0; x < 4; x++) {
      int bit = x * 4 + y, half = Half(flip, x, y);
      int m = Modifier(table[half], static_cast<int>((high >> bit & 1) << 1 | (low >> bit & 1)));
      for (int c = 0; c < 3; c++) *out++ = static_cast<etc1_byte>(Clamp(base[half][c] + m));
    }
  }
}

etc1_uint32 etc1_get_encoded_data_size(etc1_uint32 width, etc1_uint32 height) {
  return ((width + 3) & ~3u) * ((height + 3) & ~3u) / 2;
}

int etc1_encode_image(const etc1_byte* in, etc1_uint32 width, etc1_uint32 height, etc1_uint32 pixelSize,
                      etc1_uint32 stride, etc1_byte* out) {
  if (pixelSize < 2 || pixelSize > 3) return -1;
  for (etc1_uint32 by = 0; by < height; by += 4) {
    for (etc1_uint32 bx = 0; bx < width; bx += 4, out += ETC1_ENCODED_BLOCK_SIZE) {
      etc1_byte block[ETC1_DECODED_BLOCK_SIZE] = {};
      etc1_uint32 mask = 0;
      for (etc1_uint32 y = 0; y < 4 && by + y < height; y++) {
        for (etc1_uint32 x = 0; x < 4 && bx + x < width; x++) {
          const etc1_byte* p = in + (by + y) * stride + (bx + x) * pixelSize;
          etc1_byte* q = block + 3 * (x + 4 * y);
          if (pixelSize == 3) {
            memcpy(q, p, 3);
          } else {
            int v = p[1] << 8 | p[0], r = v >> 11, g = v >> 5 & 63, b = v & 31;
            q[0] = static_cast<etc1_byte>(r << 3 | r >> 2);
            q[1] = static_cast<etc1_byte>(g << 2 | g >> 4);
            q[2] = static_cast<etc1_byte>(b << 3 | b >> 2);
          }
          mask |= 1u << (x + 4 * y);
        }
      }
      etc1_encode_block(block, mask, out);
    }
  }
  return 0;
}

int etc1_decode_image(const etc1_byte* in, etc1_byte* out, etc1_uint32 width, etc1_uint32 height,
                      etc1_uint32 pixelSize, etc1_uint32 stride) {
  if (pixelSize < 2 || pixelSize > 3) return -1;
  for (etc1_uint32 by = 0; by < height; by += 4) {
    for (etc1_uint32 bx = 0; bx < width; bx += 4, in += ETC1_ENCODED_BLOCK_SIZE) {
      etc1_byte block[ETC1_DECODED_BLOCK_SIZE];
      etc1_decode_block(in, block);
      for (etc1_uint32 y = 0; y < 4 && by + y < height; y++) {
        for (etc1_uint32 x = 0; x < 4 && bx + x < width; x++) {
          const etc1_byte* q = block + 3 * (x + 4 * y);
          etc1_byte* p = out + (by + y) * stride + (bx + x) * pixelSize;
          if (pixelSize == 3) {
            memcpy(p, q, 3);
          } else {
            int v = (q[0] >> 3) << 11 | (q[1] >> 2) << 5 | q[2] >> 3;
            p[0] = static_cast<etc1_byte>(v);
            p[1] = static_cast<etc1_byte>(v >> 8);
          }
        }
      }
    }
  }
  return 0;
}

// PKM: "PKM 10", the format (0: ETC1), the size padded to whole blocks, the size.
void etc1_pkm_format_header(etc1_byte* header, etc1_uint32 width, etc1_uint32 height) {
  memcpy(header, kMagic, 6);
  PutBe16(header + 6, 0);
  PutBe16(header + 8, (width + 3) & ~3u);
  PutBe16(header + 10, (height + 3) & ~3u);
  PutBe16(header + 12, width);
  PutBe16(header + 14, height);
}

etc1_bool etc1_pkm_is_valid(const etc1_byte* header) {
  if (memcmp(header, kMagic, 6) != 0 || GetBe16(header + 6) != 0) return false;
  etc1_uint32 paddedWidth = GetBe16(header + 8), paddedHeight = GetBe16(header + 10);
  etc1_uint32 width = GetBe16(header + 12), height = GetBe16(header + 14);
  return paddedWidth >= width && paddedWidth - width < 4 && paddedHeight >= height && paddedHeight - height < 4;
}

etc1_uint32 etc1_pkm_get_width(const etc1_byte* header) { return GetBe16(header + 12); }
etc1_uint32 etc1_pkm_get_height(const etc1_byte* header) { return GetBe16(header + 14); }
