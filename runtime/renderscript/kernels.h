// andropkg: RenderScript's built-in kernels ("intrinsics") on plain memory.
#pragma once
#include <stddef.h>
#include <stdint.h>

namespace andropkg_rs {

/// Pixels in rows: bytes or floats, `n` to the pixel (3 take the room of 4).
struct Image {
  uint8_t* data = nullptr;
  size_t stride = 0, plane = 0;  // bytes from one row, and one layer, to the next
  int x = 0, y = 0, z = 0;       // (y, z: 1 where the dimension is not there)
  bool floats = false;
  int n = 4;

  int room() const { return n == 3 ? 4 : n; }  // components from one pixel to the next
  size_t bytes() const { return room() * (floats ? 4 : 1); }
  uint8_t* row(int at_y, int at_z = 0) const { return data + at_z * plane + at_y * stride; }
};

/// The part of the output that is asked for.
struct Range {
  int x0, x1, y0, y1, z0, z1;
};

/// The numbers are Script.IntrinsicID's.
enum Intrinsic {
  kConvolve3x3 = 1,
  kColorMatrix = 2,
  kLut = 3,
  kConvolve5x5 = 4,
  kBlur = 5,
  kYuvToRgb = 6,
  kBlend = 7,
  k3dLut = 8,
  kHistogram = 9,
  kResize = 12,
};

/// The pixels around each, summed up by a square of coefficients (row by row; what is outside is as at the edge).
void Convolve(const Image& in, const Image& out, const Range& r, const float* coefficients, int size);
/// A Gaussian; radius up to 25 pixels.
void Blur(const Image& in, const Image& out, const Range& r, float radius);
/// out = matrix * in + add; the matrix is column by column, bytes count as 0..1.
void ColorMatrix(const Image& in, const Image& out, const Range& r, const float* matrix, const float* add);
/// A table of 256 for each of red, green, blue, alpha.
void Lut(const Image& in, const Image& out, const Range& r, const uint8_t* tables);
/// A cube of colors (red along x, green along y, blue along z), interpolated.
void Lut3d(const Image& in, const Image& out, const Range& r, const Image& cube);
/// `mode`: ScriptIntrinsicBlend's kernels; the destination is the output itself. False: no such mode.
bool Blend(const Image& in, const Image& out, const Range& r, int mode);
/// One u and v for each 2x2 pixels, `step` bytes from one to the next.
void YuvToRgb(const uint8_t* luma, size_t luma_stride, const uint8_t* u, const uint8_t* v, size_t chroma_stride,
              int step, const Image& out, const Range& r);
/// How many pixels have each value; one column for each component, or, with `dot`, for the weighted sum of them.
void Histogram(const Image& in, const Range& r, uint32_t* counts, int columns, const float* dot);
/// Catmull and Rom's cubic through the four nearest pixels each way.
void Resize(const Image& in, const Image& out, const Range& r);

}  // namespace andropkg_rs
