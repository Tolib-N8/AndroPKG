// andropkg: see kernels.h. The loops are written for the compiler to vectorize (whole rows of
// components), and larger pictures are shared out among the cores.
#include "kernels.h"

#include <dispatch/dispatch.h>
#include <math.h>
#include <string.h>
#include <sys/sysctl.h>

#include <algorithm>
#include <functional>
#include <vector>

namespace andropkg_rs {
namespace {

typedef float float4 __attribute__((ext_vector_type(4)));

/// fn(first row, end) for all rows; `work`: roughly how many component operations a row costs.
void ForRows(int y0, int y1, size_t work, const std::function<void(int, int)>& fn) {
  static const int cores = [] {
    int n = 1;
    size_t size = sizeof n;
    sysctlbyname("hw.activecpu", &n, &size, nullptr, 0);
    return std::max(1, n);
  }();
  int rows = y1 - y0;
  if (rows <= 0) return;
  size_t parts = std::min<size_t>({static_cast<size_t>(rows), static_cast<size_t>(cores * 2), rows * work / 200000 + 1});
  if (parts < 2) return fn(y0, y1);
  struct Job {
    const std::function<void(int, int)>* fn;
    int y0, rows;
    size_t parts;
  } job = {&fn, y0, rows, parts};
  dispatch_apply_f(parts, dispatch_get_global_queue(QOS_CLASS_USER_INITIATED, 0), &job, [](void* p, size_t i) {
    const Job& j = *static_cast<Job*>(p);
    (*j.fn)(j.y0 + static_cast<int>(j.rows * i / j.parts), j.y0 + static_cast<int>(j.rows * (i + 1) / j.parts));
  });
}

template <class T>
T Clamp(T v, T low, T high) {
  return v < low ? low : v > high ? high : v;
}

float4 Load(const Image& m, const uint8_t* row, int x) {
  float4 v = 0.f;
  const uint8_t* p = row + x * m.bytes();
  if (m.floats) {
    float f[4] = {0, 0, 0, 0};
    memcpy(f, p, 4 * static_cast<size_t>(m.n));
    v = {f[0], f[1], f[2], f[3]};
  } else {
    switch (m.n) {
      case 4: v.w = p[3]; [[fallthrough]];
      case 3: v.z = p[2]; [[fallthrough]];
      case 2: v.y = p[1]; [[fallthrough]];
      default: v.x = p[0];
    }
  }
  return v;
}

void Store(const Image& m, uint8_t* row, int x, float4 v) {
  uint8_t* p = row + x * m.bytes();
  if (m.floats) {
    float f[4] = {v.x, v.y, v.z, v.w};
    memcpy(p, f, 4 * static_cast<size_t>(m.n));
    return;
  }
  v = __builtin_elementwise_min(__builtin_elementwise_max(v, (float4)0.f), (float4)255.f) + 0.5f;
  switch (m.n) {
    case 4: p[3] = static_cast<uint8_t>(v.w); [[fallthrough]];
    case 3: p[2] = static_cast<uint8_t>(v.z); [[fallthrough]];
    case 2: p[1] = static_cast<uint8_t>(v.y); [[fallthrough]];
    default: p[0] = static_cast<uint8_t>(v.x);
  }
}

// ---- rows as components ----

void AddRow(float* sum, const uint8_t* row, bool floats, size_t n, float weight) {
  if (floats) {
    const float* f = reinterpret_cast<const float*>(row);
    for (size_t i = 0; i < n; i++) sum[i] += f[i] * weight;
  } else {
    for (size_t i = 0; i < n; i++) sum[i] += row[i] * weight;
  }
}

/// `n` floats as pixels' components from `x0` on.
void PutRow(const Image& out, uint8_t* row, int x0, const float* from, size_t n) {
  if (out.floats) {
    memcpy(row + x0 * out.bytes(), from, n * 4);
    return;
  }
  uint8_t* to = row + x0 * out.bytes();
  for (size_t i = 0; i < n; i++) to[i] = static_cast<uint8_t>(Clamp(from[i], 0.f, 255.f) + 0.5f);
}

/// Pixels `x` rows wide with `around` more on each side, which repeat the first and the last.
struct WideRow {
  WideRow(int x, int around, int room) : room(room), x(x), around(around), all((x + 2 * around) * room) {}
  float* begin() { return all.data() + around * room; }
  void clear() { std::fill(all.begin(), all.end(), 0.f); }
  void edges() {
    float* p = begin();
    for (int i = 1; i <= around; i++) {
      for (int c = 0; c < room; c++) {
        p[-i * room + c] = p[c];
        p[(x - 1 + i) * room + c] = p[(x - 1) * room + c];
      }
    }
  }
  int room, x, around;
  std::vector<float> all;
};

uint8_t Div255(int v) { return static_cast<uint8_t>((v + 128 + ((v + 128) >> 8)) >> 8); }

}  // namespace

void Convolve(const Image& in, const Image& out, const Range& r, const float* coefficients, int size) {
  const int around = size / 2, room = in.room();
  const size_t n = static_cast<size_t>(r.x1 - r.x0) * room;
  ForRows(r.y0, r.y1, n * size * size, [&](int from, int to) {
    WideRow line(in.x, around, room);
    std::vector<float> sum(n);
    for (int y = from; y < to; y++) {
      std::fill(sum.begin(), sum.end(), 0.f);
      for (int j = 0; j < size; j++) {
        line.clear();
        AddRow(line.begin(), in.row(Clamp(y + j - around, 0, in.y - 1)), in.floats, static_cast<size_t>(in.x) * room, 1.f);
        line.edges();
        for (int i = 0; i < size; i++) {
          const float* p = line.begin() + (r.x0 + i - around) * room;
          float c = coefficients[j * size + i];
          for (size_t k = 0; k < n; k++) sum[k] += p[k] * c;
        }
      }
      PutRow(out, out.row(y), r.x0, sum.data(), n);
    }
  });
}

void Blur(const Image& in, const Image& out, const Range& r, float radius) {
  // As Android has it: the bell's width from the radius, cut off at the radius.
  const int around = static_cast<int>(ceilf(radius)), room = in.room();
  const float sigma = 0.4f * radius + 0.6f;
  std::vector<float> bell(around + 1);
  float all = 0;
  for (int i = 0; i <= around; i++) {
    bell[i] = expf(-i * i / (2 * sigma * sigma));
    all += i == 0 ? bell[i] : 2 * bell[i];
  }
  for (float& b : bell) b /= all;
  const size_t width = static_cast<size_t>(in.x) * room, n = static_cast<size_t>(r.x1 - r.x0) * room;
  ForRows(r.y0, r.y1, (width + n) * (around + 1), [&](int from, int to) {
    WideRow line(in.x, around, room);
    std::vector<float> sum(n);
    for (int y = from; y < to; y++) {
      line.clear();
      float* down = line.begin();
      AddRow(down, in.row(y), in.floats, width, bell[0]);
      for (int i = 1; i <= around; i++) {
        const uint8_t* above = in.row(std::max(y - i, 0));
        const uint8_t* below = in.row(std::min(y + i, in.y - 1));
        const float b = bell[i];
        if (in.floats) {
          AddRow(down, above, true, width, b);
          AddRow(down, below, true, width, b);
        } else {
          for (size_t k = 0; k < width; k++) down[k] += static_cast<uint16_t>(above[k] + below[k]) * b;
        }
      }
      line.edges();
      const float* p = down + r.x0 * room;
      for (size_t k = 0; k < n; k++) sum[k] = p[k] * bell[0];
      for (int i = 1; i <= around; i++) {
        const float *left = p - i * room, *right = p + i * room;
        const float b = bell[i];
        for (size_t k = 0; k < n; k++) sum[k] += (left[k] + right[k]) * b;
      }
      PutRow(out, out.row(y), r.x0, sum.data(), n);
    }
  });
}

void ColorMatrix(const Image& in, const Image& out, const Range& r, const float* matrix, const float* add) {
  const float scale = in.floats == out.floats ? 1.f : in.floats ? 255.f : 1 / 255.f;
  const float offset = out.floats ? 1.f : 255.f;
  float4 column[4], last;
  for (int i = 0; i < 4; i++) {
    column[i] = float4{matrix[i * 4], matrix[i * 4 + 1], matrix[i * 4 + 2], matrix[i * 4 + 3]} * scale;
  }
  last = float4{add[0], add[1], add[2], add[3]} * offset;
  for (int z = r.z0; z < r.z1; z++) {
    ForRows(r.y0, r.y1, static_cast<size_t>(r.x1 - r.x0) * 16, [&](int from, int to) {
      for (int y = from; y < to; y++) {
        const uint8_t* i = in.row(y, z);
        uint8_t* o = out.row(y, z);
        for (int x = r.x0; x < r.x1; x++) {
          float4 v = Load(in, i, x);
          Store(out, o, x, v.xxxx * column[0] + v.yyyy * column[1] + v.zzzz * column[2] + v.wwww * column[3] + last);
        }
      }
    });
  }
}

void Lut(const Image& in, const Image& out, const Range& r, const uint8_t* tables) {
  for (int z = r.z0; z < r.z1; z++) {
    ForRows(r.y0, r.y1, static_cast<size_t>(r.x1 - r.x0) * 4, [&](int from, int to) {
      for (int y = from; y < to; y++) {
        const uint8_t* i = in.row(y, z) + r.x0 * 4;
        uint8_t* o = out.row(y, z) + r.x0 * 4;
        for (int x = r.x0; x < r.x1; x++, i += 4, o += 4) {
          for (int c = 0; c < 4; c++) o[c] = tables[c * 256 + i[c]];
        }
      }
    });
  }
}

void Lut3d(const Image& in, const Image& out, const Range& r, const Image& cube) {
  const float4 scale = float4{cube.x - 1.f, cube.y - 1.f, cube.z - 1.f, 0} / 255.f;
  for (int z = r.z0; z < r.z1; z++) {
    ForRows(r.y0, r.y1, static_cast<size_t>(r.x1 - r.x0) * 40, [&](int from, int to) {
      for (int y = from; y < to; y++) {
        const uint8_t* i = in.row(y, z);
        uint8_t* o = out.row(y, z);
        for (int x = r.x0; x < r.x1; x++) {
          float4 at = Load(in, i, x) * scale;
          int cx = static_cast<int>(at.x), cy = static_cast<int>(at.y), cz = static_cast<int>(at.z);
          float fx = at.x - cx, fy = at.y - cy, fz = at.z - cz;
          int nx = std::min(cx + 1, cube.x - 1), ny = std::min(cy + 1, cube.y - 1), nz = std::min(cz + 1, cube.z - 1);
          auto between = [](float4 a, float4 b, float f) { return a + (b - a) * f; };
          auto line = [&](int ly, int lz) { return between(Load(cube, cube.row(ly, lz), cx), Load(cube, cube.row(ly, lz), nx), fx); };
          float4 v = between(between(line(cy, cz), line(ny, cz), fy), between(line(cy, nz), line(ny, nz), fy), fz);
          v.w = i[x * 4 + 3];
          Store(out, o, x, v);
        }
      }
    });
  }
}

bool Blend(const Image& in, const Image& out, const Range& r, int mode) {
  // s: what comes, d: what is there; premultiplied, as bitmaps are.
  using Fn = void (*)(const uint8_t* s, uint8_t* d);
  static const auto kFns = [] {
    std::vector<Fn> f(36, nullptr);
    f[0] = [](const uint8_t*, uint8_t* d) { memset(d, 0, 4); };              // clear
    f[1] = [](const uint8_t* s, uint8_t* d) { memcpy(d, s, 4); };            // source
    f[2] = [](const uint8_t*, uint8_t*) {};                                  // destination
    f[3] = [](const uint8_t* s, uint8_t* d) {                                // source over
      int a = 255 - s[3];
      for (int c = 0; c < 4; c++) d[c] = static_cast<uint8_t>(std::min(255, s[c] + Div255(d[c] * a)));
    };
    f[4] = [](const uint8_t* s, uint8_t* d) {                                // destination over
      int a = 255 - d[3];
      for (int c = 0; c < 4; c++) d[c] = static_cast<uint8_t>(std::min(255, d[c] + Div255(s[c] * a)));
    };
    f[5] = [](const uint8_t* s, uint8_t* d) {                                // source in
      int a = d[3];
      for (int c = 0; c < 4; c++) d[c] = Div255(s[c] * a);
    };
    f[6] = [](const uint8_t* s, uint8_t* d) {                                // destination in
      for (int c = 0; c < 4; c++) d[c] = Div255(d[c] * s[3]);
    };
    f[7] = [](const uint8_t* s, uint8_t* d) {                                // source out
      int a = 255 - d[3];
      for (int c = 0; c < 4; c++) d[c] = Div255(s[c] * a);
    };
    f[8] = [](const uint8_t* s, uint8_t* d) {                                // destination out
      for (int c = 0; c < 4; c++) d[c] = Div255(d[c] * (255 - s[3]));
    };
    f[9] = [](const uint8_t* s, uint8_t* d) {                                // source atop
      for (int c = 0; c < 3; c++) d[c] = Div255(std::min(65025, s[c] * d[3] + d[c] * (255 - s[3])));
    };
    f[10] = [](const uint8_t* s, uint8_t* d) {                               // destination atop
      int a = d[3];
      for (int c = 0; c < 3; c++) d[c] = Div255(std::min(65025, d[c] * s[3] + s[c] * (255 - a)));
      d[3] = s[3];
    };
    f[11] = [](const uint8_t* s, uint8_t* d) { for (int c = 0; c < 4; c++) d[c] ^= s[c]; };
    f[14] = [](const uint8_t* s, uint8_t* d) { for (int c = 0; c < 4; c++) d[c] = Div255(s[c] * d[c]); };
    f[34] = [](const uint8_t* s, uint8_t* d) { for (int c = 0; c < 4; c++) d[c] = static_cast<uint8_t>(std::min(255, s[c] + d[c])); };
    f[35] = [](const uint8_t* s, uint8_t* d) { for (int c = 0; c < 4; c++) d[c] = static_cast<uint8_t>(std::max(0, d[c] - s[c])); };
    return f;
  }();
  if (mode < 0 || mode >= static_cast<int>(kFns.size()) || kFns[mode] == nullptr) return false;
  Fn fn = kFns[mode];
  for (int z = r.z0; z < r.z1; z++) {
    ForRows(r.y0, r.y1, static_cast<size_t>(r.x1 - r.x0) * 8, [&](int from, int to) {
      for (int y = from; y < to; y++) {
        const uint8_t* s = in.row(y, z) + r.x0 * 4;
        uint8_t* d = out.row(y, z) + r.x0 * 4;
        for (int x = r.x0; x < r.x1; x++, s += 4, d += 4) fn(s, d);
      }
    });
  }
  return true;
}

void YuvToRgb(const uint8_t* luma, size_t luma_stride, const uint8_t* u, const uint8_t* v, size_t chroma_stride,
              int step, const Image& out, const Range& r) {
  ForRows(r.y0, r.y1, static_cast<size_t>(r.x1 - r.x0) * 8, [&](int from, int to) {
    for (int y = from; y < to; y++) {
      const uint8_t* l = luma + y * luma_stride;
      const size_t row = (y >> 1) * chroma_stride;
      uint8_t* o = out.row(y) + r.x0 * 4;
      for (int x = r.x0; x < r.x1; x++, o += 4) {
        const size_t at = row + (x >> 1) * step;
        const int Y = (l[x] - 16) * 298 + 128, U = u[at] - 128, V = v[at] - 128;
        o[0] = static_cast<uint8_t>(Clamp((Y + V * 409) >> 8, 0, 255));
        o[1] = static_cast<uint8_t>(Clamp((Y - U * 100 - V * 208) >> 8, 0, 255));
        o[2] = static_cast<uint8_t>(Clamp((Y + U * 516) >> 8, 0, 255));
        o[3] = 255;
      }
    }
  });
}

void Histogram(const Image& in, const Range& r, uint32_t* counts, int columns, const float* dot) {
  const int room = columns == 3 ? 4 : columns;
  memset(counts, 0, 256 * 4 * static_cast<size_t>(room));
  const int b = static_cast<int>(in.bytes());
  for (int z = r.z0; z < r.z1; z++) {
    for (int y = r.y0; y < r.y1; y++) {
      const uint8_t* p = in.row(y, z) + r.x0 * b;
      for (int x = r.x0; x < r.x1; x++, p += b) {
        if (dot) {
          float sum = 0;
          for (int c = 0; c < in.n; c++) sum += p[c] * dot[c];
          counts[static_cast<int>(Clamp(sum, 0.f, 255.f) + 0.5f)]++;
        } else {
          for (int c = 0; c < columns; c++) counts[p[c] * room + c]++;
        }
      }
    }
  }
}

void Resize(const Image& in, const Image& out, const Range& r) {
  struct Taps {
    int first;
    float weight[4];
  };
  auto taps = [](int from, int to) {
    const float scale = static_cast<float>(from) / to;
    std::vector<Taps> all(to);
    for (int i = 0; i < to; i++) {
      const float at = (i + 0.5f) * scale - 0.5f, f = at - floorf(at);
      all[i] = {static_cast<int>(floorf(at)) - 1,
                {((-0.5f * f + 1) * f - 0.5f) * f, (1.5f * f - 2.5f) * f * f + 1, ((-1.5f * f + 2) * f + 0.5f) * f,
                 (0.5f * f - 0.5f) * f * f}};
    }
    return all;
  };
  const std::vector<Taps> across = taps(in.x, out.x), down = taps(in.y, out.y);
  const int room = in.room();
  const size_t width = static_cast<size_t>(in.x) * room;
  ForRows(r.y0, r.y1, (width + static_cast<size_t>(out.x) * room) * 4, [&](int from, int to) {
    std::vector<float> line(width), sum(static_cast<size_t>(out.x) * room);
    for (int y = from; y < to; y++) {
      std::fill(line.begin(), line.end(), 0.f);
      for (int j = 0; j < 4; j++) {
        AddRow(line.data(), in.row(Clamp(down[y].first + j, 0, in.y - 1)), in.floats, width, down[y].weight[j]);
      }
      for (int x = r.x0; x < r.x1; x++) {
        for (int c = 0; c < room; c++) {
          float s = 0;
          for (int i = 0; i < 4; i++) {
            s += line[Clamp(across[x].first + i, 0, in.x - 1) * room + c] * across[x].weight[i];
          }
          sum[x * room + c] = s;
        }
      }
      PutRow(out, out.row(y), r.x0, sum.data() + r.x0 * room, static_cast<size_t>(r.x1 - r.x0) * room);
    }
  });
}

}  // namespace andropkg_rs
