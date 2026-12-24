// andropkg — GL_TEXTURE_EXTERNAL_OES: camera and video frames in textures (SurfaceTexture).
//
// Neither Apple's OpenGL ES nor the macOS stand-in has OES_EGL_image_external, so an external
// texture is an ordinary 2D one here: samplerExternalOES becomes sampler2D in the shaders. But the
// external target is a binding point of its own, next to GL_TEXTURE_2D's in the same unit, and apps
// (and Skia) count on the two not disturbing each other. So the external bindings are kept here;
// the GL's own GL_TEXTURE_2D bindings always are the app's, except while a program that has
// external samplers draws.
#define GL_SILENCE_DEPRECATION 1
#define GLES_SILENCE_DEPRECATION 1
#include <TargetConditionals.h>

#import <CoreVideo/CoreVideo.h>
#import <Foundation/Foundation.h>
#include <string.h>

#include <map>
#include <mutex>
#include <set>
#include <string>
#include <vector>

#if TARGET_OS_IPHONE
#import <OpenGLES/EAGL.h>
#import <OpenGLES/EAGLIOSurface.h>
#include <OpenGLES/ES2/glext.h>
#include <OpenGLES/ES3/gl.h>
#else
#include <OpenGL/OpenGL.h>
#include <OpenGL/gl.h>
#include <OpenGL/glext.h>
#endif

#include <android/log.h>

#include "../graphics/hardware_buffer.h"
#include "external.h"

#define EXPORT extern "C" __attribute__((visibility("default")))
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, "andropkg-gl", __VA_ARGS__)

namespace {

constexpr GLenum kTextureExternal = 0x8D65, kSamplerExternal = 0x8D66, kTextureBindingExternal = 0x8D67;
constexpr int kUnits = 32;

struct Shared {  // by a share group's contexts
  std::mutex lock;
  int refs = 1;
  std::map<GLuint, std::vector<std::string>> shaders;  // external samplers by name ("name[]": an array)
  std::map<GLuint, std::vector<GLint>> programs;       // and by location
  std::set<GLuint> textures;                           // external ones
  std::map<GLuint, AHardwareBuffer*> images;           // (references) textures made of EGL images
  void DropImage(GLuint texture) {
    auto it = images.find(texture);
    if (it == images.end()) return;
    AHardwareBuffer_release(it->second);
    images.erase(it);
  }
  ~Shared() {
    while (!images.empty()) DropImage(images.begin()->first);
  }
};

}  // namespace

struct External {
  Shared* shared;
  int version;
  GLuint bound[kUnits] = {};
  int count = 0;  // units with an external texture
};

namespace {

int ActiveUnit() {
  GLint unit = GL_TEXTURE0;
  glGetIntegerv(GL_ACTIVE_TEXTURE, &unit);
  return unit - GL_TEXTURE0;
}

struct Bound2D {  // a texture bound to the active unit's GL_TEXTURE_2D for the scope
  GLint previous = 0;
  explicit Bound2D(GLuint texture) {
    glGetIntegerv(GL_TEXTURE_BINDING_2D, &previous);
    glBindTexture(GL_TEXTURE_2D, texture);
  }
  ~Bound2D() { glBindTexture(GL_TEXTURE_2D, static_cast<GLuint>(previous)); }
};

void BindExternal(External* e, GLuint texture) {
  int unit = ActiveUnit();
  if (unit < 0 || unit >= kUnits) return;
  e->count += (texture != 0) - (e->bound[unit] != 0);
  e->bound[unit] = texture;
  if (texture == 0) return;
  {
    std::lock_guard<std::mutex> g(e->shared->lock);
    if (!e->shared->textures.insert(texture).second) return;
  }
  // A new external texture's state differs from a 2D one's (which would need mipmaps).
  Bound2D b(texture);
  glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
  glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
  glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
  glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
}

GLuint BoundExternal(External* e) {
  int unit = ActiveUnit();
  return unit >= 0 && unit < kUnits ? e->bound[unit] : 0;
}

// While a program draws: its external samplers' units have their external textures.
class DrawScope {
 public:
  DrawScope() {
    External* e = external_current();
    if (!e || e->count == 0 || e->version < 2) return;
    GLint program = 0;
    glGetIntegerv(GL_CURRENT_PROGRAM, &program);
    if (program == 0) return;
    GLint locations[kMax];
    size_t n = 0;
    {
      std::lock_guard<std::mutex> g(e->shared->lock);
      auto it = e->shared->programs.find(static_cast<GLuint>(program));
      if (it == e->shared->programs.end()) return;
      for (GLint l : it->second) {
        if (n < kMax) locations[n++] = l;
      }
    }
    glGetIntegerv(GL_ACTIVE_TEXTURE, &active_);
    for (size_t i = 0; i < n; i++) {
      GLint unit = -1;
      glGetUniformiv(static_cast<GLuint>(program), locations[i], &unit);
      bool seen = unit < 0 || unit >= kUnits;
      for (int k = 0; k < count_ && !seen; k++) seen = units_[k] == unit;
      if (seen) continue;
      glActiveTexture(GL_TEXTURE0 + static_cast<GLenum>(unit));
      glGetIntegerv(GL_TEXTURE_BINDING_2D, &previous_[count_]);
      glBindTexture(GL_TEXTURE_2D, e->bound[unit]);
      units_[count_++] = unit;
    }
    if (count_) glActiveTexture(static_cast<GLenum>(active_));
  }
  ~DrawScope() {
    if (count_ == 0) return;
    for (int k = 0; k < count_; k++) {
      glActiveTexture(GL_TEXTURE0 + static_cast<GLenum>(units_[k]));
      glBindTexture(GL_TEXTURE_2D, static_cast<GLuint>(previous_[k]));
    }
    glActiveTexture(static_cast<GLenum>(active_));
  }

 private:
  static constexpr size_t kMax = 8;
  GLint units_[kMax], previous_[kMax], active_ = GL_TEXTURE0;
  int count_ = 0;
};

// ---- shaders ------------------------------------------------------------------------------------

bool IsIdent(char c) { return isalnum(static_cast<unsigned char>(c)) || c == '_'; }

// The names declared from `p` (after "uniform ... samplerExternalOES") up to the semicolon.
void AddNames(const char* p, std::vector<std::string>* names) {
  while (*p && *p != ';') {
    while (*p && *p != ';' && !IsIdent(*p)) p++;
    const char* start = p;
    while (IsIdent(*p)) p++;
    if (p == start) break;
    std::string name(start, p);
    while (isspace(static_cast<unsigned char>(*p))) p++;
    if (*p == '[') {
      name += "[]";
      while (*p && *p != ']' && *p != ';') p++;
    }
    names->push_back(name);
    while (*p && *p != ',' && *p != ';') p++;
  }
}

// Whether the declaration a type name at `at` belongs to is a uniform's: "uniform [precision]".
bool IsUniform(const char* source, const char* at) {
  const char* p = at;
  for (int word = 0; word < 3; word++) {
    while (p > source && isspace(static_cast<unsigned char>(p[-1]))) p--;
    const char* end = p;
    while (p > source && IsIdent(p[-1])) p--;
    if (p == end) return false;
    std::string w(p, end);
    if (w == "uniform") return true;
    if (w != "lowp" && w != "mediump" && w != "highp") return false;
  }
  return false;
}

// ---- pixels -------------------------------------------------------------------------------------

// glTexImage2D with the client's unpack state out of the way.
void Upload(const External* e, const void* pixels, int width, int height, size_t stride, GLenum format) {
#if TARGET_OS_IPHONE
  bool sub = e->version >= 3;
#else
  bool sub = true;
#endif
  GLint alignment = 4, buffer = 0, row = 0, skipRows = 0, skipPixels = 0;
  glGetIntegerv(GL_UNPACK_ALIGNMENT, &alignment);
  glPixelStorei(GL_UNPACK_ALIGNMENT, 4);
  if (sub) {
    glGetIntegerv(GL_PIXEL_UNPACK_BUFFER_BINDING, &buffer);
    glGetIntegerv(GL_UNPACK_ROW_LENGTH, &row);
    glGetIntegerv(GL_UNPACK_SKIP_ROWS, &skipRows);
    glGetIntegerv(GL_UNPACK_SKIP_PIXELS, &skipPixels);
    if (buffer) glBindBuffer(GL_PIXEL_UNPACK_BUFFER, 0);
    glPixelStorei(GL_UNPACK_ROW_LENGTH, static_cast<GLint>(stride / 4));
    glPixelStorei(GL_UNPACK_SKIP_ROWS, 0);
    glPixelStorei(GL_UNPACK_SKIP_PIXELS, 0);
  }
  std::vector<uint32_t> tight;
  if (!sub && stride != static_cast<size_t>(width) * 4) {
    tight.resize(static_cast<size_t>(width) * height);
    for (int y = 0; y < height; y++) {
      memcpy(&tight[static_cast<size_t>(y) * width], static_cast<const uint8_t*>(pixels) + y * stride,
             static_cast<size_t>(width) * 4);
    }
    pixels = tight.data();
  }
  glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA, width, height, 0, format, GL_UNSIGNED_BYTE, pixels);
  glPixelStorei(GL_UNPACK_ALIGNMENT, alignment);
  if (sub) {
    if (buffer) glBindBuffer(GL_PIXEL_UNPACK_BUFFER, static_cast<GLuint>(buffer));
    glPixelStorei(GL_UNPACK_ROW_LENGTH, row);
    glPixelStorei(GL_UNPACK_SKIP_ROWS, skipRows);
    glPixelStorei(GL_UNPACK_SKIP_PIXELS, skipPixels);
  }
}

}  // namespace

External* external_new(External* share, int gl_version) {
  auto* e = new External;
  e->version = gl_version;
  if (share) {
    e->shared = share->shared;
    std::lock_guard<std::mutex> g(e->shared->lock);
    e->shared->refs++;
  } else {
    e->shared = new Shared;
  }
  return e;
}

void external_free(External* e) {
  if (!e) return;
  bool last;
  {
    std::lock_guard<std::mutex> g(e->shared->lock);
    last = --e->shared->refs == 0;
  }
  if (last) delete e->shared;
  delete e;
}

void external_shader_source(uint32_t shader, char* source) {
  External* e = external_current();
  if (!e) return;
  std::vector<std::string> names;
  if (strstr(source, "GL_OES_EGL_image_external") || strstr(source, "samplerExternalOES")) {
    // "#extension GL_OES_EGL_image_external[_essl3] : require" would not compile.
    for (char* p = source; (p = strstr(p, "#extension"));) {
      char* end = p + strcspn(p, "\r\n");
      char* name = strstr(p, "GL_OES_EGL_image_external");
      if (name && name < end) memset(p, ' ', static_cast<size_t>(end - p));
      p = end;
    }
    static const char kType[] = "samplerExternalOES";
    constexpr size_t kLength = sizeof kType - 1;
    for (char* p = source; (p = strstr(p, kType)); p += kLength) {
      if (IsIdent(p[kLength]) || (p > source && IsIdent(p[-1]))) continue;
      if (IsUniform(source, p)) AddNames(p + kLength, &names);
      memset(p, ' ', kLength);
      memcpy(p, "sampler2D", 9);
    }
  }
  std::lock_guard<std::mutex> g(e->shared->lock);
  if (names.empty()) e->shared->shaders.erase(shader);
  else e->shared->shaders[shader] = names;
}

bool external_get_integer(uint32_t name, int32_t* value) {
  if (name != kTextureBindingExternal) return false;
  External* e = external_current();
  *value = e ? static_cast<int32_t>(BoundExternal(e)) : 0;
  return true;
}

// ---- GL entry points --------------------------------------------------------------------------

EXPORT void bionic_glBindTexture(GLenum target, GLuint texture) {
  External* e;
  if (target == kTextureExternal && (e = external_current())) BindExternal(e, texture);
  else glBindTexture(target, texture);
}

EXPORT void bionic_glDeleteTextures(GLsizei n, const GLuint* textures) {
  if (External* e = external_current(); e && textures) {
    std::lock_guard<std::mutex> g(e->shared->lock);
    for (GLsizei i = 0; i < n; i++) {
      e->shared->DropImage(textures[i]);
      if (textures[i] == 0 || e->shared->textures.erase(textures[i]) == 0) continue;
      for (GLuint& b : e->bound) {
        if (b == textures[i]) {
          b = 0;
          e->count--;
        }
      }
    }
  }
  glDeleteTextures(n, textures);
}

#define TEX_PARAMETER(name, type)                                     \
  EXPORT void bionic_##name(GLenum target, GLenum pname, type value) { \
    External* e;                                                      \
    if (target != kTextureExternal || !(e = external_current())) {    \
      name(target, pname, value);                                     \
    } else if (GLuint texture = BoundExternal(e)) {                   \
      Bound2D b(texture);                                             \
      name(GL_TEXTURE_2D, pname, value);                              \
    }                                                                 \
  }
TEX_PARAMETER(glTexParameteri, GLint)
TEX_PARAMETER(glTexParameterf, GLfloat)
TEX_PARAMETER(glTexParameteriv, const GLint*)
TEX_PARAMETER(glTexParameterfv, const GLfloat*)
TEX_PARAMETER(glGetTexParameteriv, GLint*)
TEX_PARAMETER(glGetTexParameterfv, GLfloat*)
#undef TEX_PARAMETER

EXPORT void bionic_glLinkProgram(GLuint program) {
  glLinkProgram(program);
  External* e = external_current();
  if (!e) return;
  GLuint attached[8];
  GLsizei n = 0;
  glGetAttachedShaders(program, 8, &n, attached);
  std::set<std::string> names;
  {
    std::lock_guard<std::mutex> g(e->shared->lock);
    e->shared->programs.erase(program);
    for (GLsizei i = 0; i < n; i++) {
      auto it = e->shared->shaders.find(attached[i]);
      if (it != e->shared->shaders.end()) names.insert(it->second.begin(), it->second.end());
    }
  }
  if (names.empty()) return;
  GLint linked = 0;
  glGetProgramiv(program, GL_LINK_STATUS, &linked);
  if (!linked) return;
  std::vector<GLint> locations;  // of the samplers in use
  for (const std::string& name : names) {
    if (name.back() != ']') {
      if (GLint l = glGetUniformLocation(program, name.c_str()); l >= 0) locations.push_back(l);
      continue;
    }
    std::string base = name.substr(0, name.size() - 1);
    for (int i = 0; i < kUnits; i++) {
      GLint l = glGetUniformLocation(program, (base + std::to_string(i) + "]").c_str());
      if (l < 0) break;
      locations.push_back(l);
    }
  }
  std::lock_guard<std::mutex> g(e->shared->lock);
  e->shared->programs[program] = locations;
}

EXPORT void bionic_glGetActiveUniform(GLuint program, GLuint index, GLsizei size, GLsizei* length, GLint* count,
                                      GLenum* type, GLchar* name) {
  glGetActiveUniform(program, index, size, length, count, type, name);
  External* e = external_current();
  if (!e || !type || *type != GL_SAMPLER_2D) return;
  std::lock_guard<std::mutex> g(e->shared->lock);
  auto it = e->shared->programs.find(program);
  if (it == e->shared->programs.end()) return;
  GLchar full[256] = {};  // (the caller's buffer may be short)
  GLsizei l;
  GLint c;
  GLenum t;
  glGetActiveUniform(program, index, sizeof full, &l, &c, &t, full);
  GLint location = glGetUniformLocation(program, full);
  for (GLint known : it->second) {
    if (known == location) *type = kSamplerExternal;
  }
}

EXPORT void bionic_glDrawArrays(GLenum mode, GLint first, GLsizei count) {
  DrawScope s;
  glDrawArrays(mode, first, count);
}
EXPORT void bionic_glDrawElements(GLenum mode, GLsizei count, GLenum type, const void* indices) {
  DrawScope s;
  glDrawElements(mode, count, type, indices);
}

#if TARGET_OS_IPHONE
EXPORT void bionic_glDrawRangeElements(GLenum mode, GLuint start, GLuint end, GLsizei count, GLenum type,
                                       const void* indices) {
  DrawScope s;
  glDrawRangeElements(mode, start, end, count, type, indices);
}
EXPORT void bionic_glDrawArraysInstanced(GLenum mode, GLint first, GLsizei count, GLsizei instances) {
  DrawScope s;
  glDrawArraysInstanced(mode, first, count, instances);
}
EXPORT void bionic_glDrawElementsInstanced(GLenum mode, GLsizei count, GLenum type, const void* indices,
                                           GLsizei instances) {
  DrawScope s;
  glDrawElementsInstanced(mode, count, type, indices, instances);
}

EXPORT void bionic_glShaderSource(GLuint shader, GLsizei count, const GLchar* const* strings, const GLint* lengths) {
  std::string source;
  for (GLsizei i = 0; i < count; i++) {
    if (lengths && lengths[i] >= 0) source.append(strings[i], static_cast<size_t>(lengths[i]));
    else source.append(strings[i]);
  }
  external_shader_source(shader, source.data());
  const GLchar* one = source.c_str();
  glShaderSource(shader, 1, &one, nullptr);
}

// ---- ES 2.0 on ES 3.0 ------------------------------------------------------------------------------
// ES 3 contexts still take what ES 2 apps do, but not what ES 2's extensions added under names of
// their own: those become ES 3's here (as in Android's drivers, which offer both).

constexpr GLenum kHalfFloatOes = 0x8D61, kEtc1 = 0x8D64, kEtc2 = GL_COMPRESSED_RGB8_ETC2, kSrgb = 0x8C40, kSrgbAlpha = 0x8C42;

bool OnEs3() {
  External* e = external_current();
  return e && e->version >= 3;
}

void ModernFormat(GLint* internal, GLenum* format, GLenum* type) {
  if (*internal == GL_BGRA) *internal = GL_RGBA;  // (EXT_texture_format_BGRA8888; Apple's is asked for like this)
  if (!OnEs3()) return;
  if (*type == kHalfFloatOes) *type = GL_HALF_FLOAT;
  if (*format == kSrgb) *format = GL_RGB;
  if (*format == kSrgbAlpha) *format = GL_RGBA;
  struct {
    GLenum internal, type, sized;
  } static const kSized[] = {
      {GL_RGBA, GL_HALF_FLOAT, GL_RGBA16F},
      {GL_RGB, GL_HALF_FLOAT, GL_RGB16F},
      {GL_RG, GL_HALF_FLOAT, GL_RG16F},
      {GL_RED, GL_HALF_FLOAT, GL_R16F},
      {GL_RGBA, GL_FLOAT, GL_RGBA32F},
      {GL_RGB, GL_FLOAT, GL_RGB32F},
      {GL_RG, GL_FLOAT, GL_RG32F},
      {GL_RED, GL_FLOAT, GL_R32F},
      {GL_RG, GL_UNSIGNED_BYTE, GL_RG8},
      {GL_RED, GL_UNSIGNED_BYTE, GL_R8},
      {kSrgb, GL_UNSIGNED_BYTE, GL_SRGB8},
      {kSrgbAlpha, GL_UNSIGNED_BYTE, GL_SRGB8_ALPHA8},
      {GL_DEPTH_COMPONENT, GL_UNSIGNED_SHORT, GL_DEPTH_COMPONENT16},
      {GL_DEPTH_COMPONENT, GL_UNSIGNED_INT, GL_DEPTH_COMPONENT24},
      {GL_DEPTH_COMPONENT, GL_FLOAT, GL_DEPTH_COMPONENT32F},
      {GL_DEPTH_STENCIL, GL_UNSIGNED_INT_24_8, GL_DEPTH24_STENCIL8},
  };
  for (const auto& s : kSized) {
    if (s.internal == static_cast<GLenum>(*internal) && s.type == *type) {
      *internal = static_cast<GLint>(s.sized);
      return;
    }
  }
}

EXPORT void bionic_glTexImage2D(GLenum target, GLint level, GLint internal, GLsizei w, GLsizei h, GLint border,
                                GLenum format, GLenum type, const void* pixels) {
  ModernFormat(&internal, &format, &type);
  glTexImage2D(target, level, internal, w, h, border, format, type, pixels);
}
EXPORT void bionic_glTexSubImage2D(GLenum target, GLint level, GLint x, GLint y, GLsizei w, GLsizei h, GLenum format,
                                   GLenum type, const void* pixels) {
  GLint internal = GL_RGBA;
  ModernFormat(&internal, &format, &type);
  glTexSubImage2D(target, level, x, y, w, h, format, type, pixels);
}
// ETC1 is a part of ETC2.
EXPORT void bionic_glCompressedTexImage2D(GLenum target, GLint level, GLenum internal, GLsizei w, GLsizei h, GLint border,
                                          GLsizei size, const void* data) {
  glCompressedTexImage2D(target, level, internal == kEtc1 && OnEs3() ? kEtc2 : internal, w, h, border, size, data);
}
EXPORT void bionic_glCompressedTexSubImage2D(GLenum target, GLint level, GLint x, GLint y, GLsizei w, GLsizei h,
                                             GLenum format, GLsizei size, const void* data) {
  glCompressedTexSubImage2D(target, level, x, y, w, h, format == kEtc1 && OnEs3() ? kEtc2 : format, size, data);
}
EXPORT void bionic_glVertexAttribPointer(GLuint index, GLint size, GLenum type, GLboolean normalized, GLsizei stride,
                                         const void* pointer) {
  glVertexAttribPointer(index, size, type == kHalfFloatOes && OnEs3() ? GL_HALF_FLOAT : type, normalized, stride, pointer);
}
EXPORT void bionic_glReadPixels(GLint x, GLint y, GLsizei w, GLsizei h, GLenum format, GLenum type, void* pixels) {
  glReadPixels(x, y, w, h, format, type == kHalfFloatOes && OnEs3() ? GL_HALF_FLOAT : type, pixels);
}

EXPORT void bionic_glGenVertexArraysOES(GLsizei n, GLuint* a) {
  if (OnEs3()) glGenVertexArrays(n, a);
  else glGenVertexArraysOES(n, a);
}
EXPORT void bionic_glBindVertexArrayOES(GLuint a) {
  if (OnEs3()) glBindVertexArray(a);
  else glBindVertexArrayOES(a);
}
EXPORT void bionic_glDeleteVertexArraysOES(GLsizei n, const GLuint* a) {
  if (OnEs3()) glDeleteVertexArrays(n, a);
  else glDeleteVertexArraysOES(n, a);
}
EXPORT GLboolean bionic_glIsVertexArrayOES(GLuint a) { return OnEs3() ? glIsVertexArray(a) : glIsVertexArrayOES(a); }
EXPORT void* bionic_glMapBufferOES(GLenum target, GLenum access) {
  if (!OnEs3()) return glMapBufferOES(target, access);
  GLint size = 0;
  glGetBufferParameteriv(target, GL_BUFFER_SIZE, &size);
  return glMapBufferRange(target, 0, size, GL_MAP_WRITE_BIT);
}
EXPORT GLboolean bionic_glUnmapBufferOES(GLenum target) { return OnEs3() ? glUnmapBuffer(target) : glUnmapBufferOES(target); }
EXPORT void bionic_glVertexAttribDivisorEXT(GLuint index, GLuint divisor) {
  if (OnEs3()) glVertexAttribDivisor(index, divisor);
  else glVertexAttribDivisorEXT(index, divisor);
}
EXPORT void bionic_glDrawArraysInstancedEXT(GLenum mode, GLint first, GLsizei count, GLsizei instances) {
  DrawScope s;
  if (OnEs3()) glDrawArraysInstanced(mode, first, count, instances);
  else glDrawArraysInstancedEXT(mode, first, count, instances);
}
EXPORT void bionic_glDrawElementsInstancedEXT(GLenum mode, GLsizei count, GLenum type, const void* indices,
                                              GLsizei instances) {
  DrawScope s;
  if (OnEs3()) glDrawElementsInstanced(mode, count, type, indices, instances);
  else glDrawElementsInstancedEXT(mode, count, type, indices, instances);
}

// The extensions, with ours, and with those of ES 2 that Apple's ES 3 has but doesn't list.
constexpr const char* kOurs[] = {"GL_OES_EGL_image_external", "GL_OES_EGL_image_external_essl3", "GL_OES_EGL_image"};
constexpr const char* kModern[] = {
    "GL_OES_texture_npot", "GL_OES_compressed_ETC1_RGB8_texture", "GL_OES_vertex_array_object",
    "GL_OES_standard_derivatives", "GL_OES_element_index_uint", "GL_OES_rgb8_rgba8", "GL_OES_depth24",
    "GL_OES_packed_depth_stencil", "GL_OES_depth_texture", "GL_OES_texture_half_float",
    "GL_OES_texture_half_float_linear", "GL_OES_texture_float", "GL_OES_vertex_half_float", "GL_OES_mapbuffer",
    "GL_OES_texture_3D", "GL_OES_fbo_render_mipmap", "GL_EXT_texture_format_BGRA8888", "GL_EXT_texture_rg",
    "GL_EXT_blend_minmax", "GL_EXT_sRGB", "GL_EXT_texture_storage", "GL_EXT_instanced_arrays", "GL_EXT_draw_instanced",
    "GL_EXT_occlusion_query_boolean", "GL_EXT_map_buffer_range",
};
// Those to add to the current context's.
const std::vector<const char*>& Added() {
  static std::mutex lock;
  static std::map<std::string, std::vector<const char*>> all;
  const auto* own = reinterpret_cast<const char*>(glGetString(GL_EXTENSIONS));
  std::lock_guard<std::mutex> g(lock);
  std::vector<const char*>& added = all[own ? own : ""];
  if (added.empty()) {
    std::string padded = std::string(" ") + (own ? own : "") + " ";
    auto add = [&](const char* name) {
      if (padded.find(std::string(" ") + name + " ") == std::string::npos) added.push_back(name);
    };
    for (const char* name : kOurs) add(name);
    if (OnEs3()) for (const char* name : kModern) add(name);
  }
  return added;
}

EXPORT void bionic_glGetIntegerv(GLenum name, GLint* value) {
  if (external_get_integer(name, value)) return;
  glGetIntegerv(name, value);
  if (name == GL_NUM_EXTENSIONS) *value += static_cast<GLint>(Added().size());
  if ((name == GL_NUM_COMPRESSED_TEXTURE_FORMATS || name == GL_COMPRESSED_TEXTURE_FORMATS) && OnEs3()) {
    GLint own = 0;
    glGetIntegerv(GL_NUM_COMPRESSED_TEXTURE_FORMATS, &own);
    if (name == GL_NUM_COMPRESSED_TEXTURE_FORMATS) *value = own + 1;
    else value[own] = kEtc1;
  }
}
EXPORT const GLubyte* bionic_glGetString(GLenum name) {
  const GLubyte* s = glGetString(name);
  if (name != GL_EXTENSIONS || !s) return s;
  static std::mutex lock;
  static std::map<std::string, std::string> all;  // (the strings returned stay)
  const std::vector<const char*>& added = Added();
  std::lock_guard<std::mutex> g(lock);
  std::string own = reinterpret_cast<const char*>(s);
  std::string& with = all[own];
  if (with.empty()) {
    with = own;
    for (const char* a : added) {
      if (!with.empty() && with.back() != ' ') with += ' ';
      with += a;
    }
  }
  return reinterpret_cast<const GLubyte*>(with.c_str());
}
EXPORT const GLubyte* bionic_glGetStringi(GLenum name, GLuint index) {
  if (name == GL_EXTENSIONS) {
    GLint own = 0;
    glGetIntegerv(GL_NUM_EXTENSIONS, &own);
    const std::vector<const char*>& added = Added();
    if (index >= static_cast<GLuint>(own) && index - static_cast<GLuint>(own) < added.size()) {
      return reinterpret_cast<const GLubyte*>(added[index - static_cast<GLuint>(own)]);
    }
  }
  return glGetStringi(name, index);
}
#endif

// ---- EGL images (egl.m): HardwareBuffers as textures ---------------------------------------------

bool external_image_target(uint32_t target, AHardwareBuffer* buffer) {
  External* e = external_current();
  if (!e || !buffer) return false;
  GLint bound = 0;
  if (target == GL_TEXTURE_2D) glGetIntegerv(GL_TEXTURE_BINDING_2D, &bound);
  GLuint texture = target == kTextureExternal ? BoundExternal(e) : static_cast<GLuint>(bound);
  if (texture == 0) return false;
  AHardwareBuffer_Desc d;
  AHardwareBuffer_describe(buffer, &d);
  Bound2D b(texture);
  bool done = false;
#if TARGET_OS_IPHONE
  struct {
    OSType layout;
    GLenum format, type;
  } static const kFormats[] = {
      {kCVPixelFormatType_32BGRA, GL_BGRA, GL_UNSIGNED_BYTE},
      {kCVPixelFormatType_32RGBA, GL_RGBA, GL_UNSIGNED_BYTE},
      {kCVPixelFormatType_16LE565, GL_RGB, GL_UNSIGNED_SHORT_5_6_5},
      {kCVPixelFormatType_64RGBAHalf, GL_RGBA, GL_HALF_FLOAT},
      {kCVPixelFormatType_OneComponent8, GL_RED, GL_UNSIGNED_BYTE},
  };
  IOSurfaceRef surface = andropkg_hardware_buffer_surface(buffer);
  OSType layout = andropkg_hardware_buffer_layout(buffer);
  for (const auto& f : kFormats) {
    if (!surface || f.layout != layout) continue;
    GLenum internal = f.format == GL_BGRA ? GL_RGBA : f.format;
    GLenum type = f.type == GL_HALF_FLOAT && e->version < 3 ? GL_HALF_FLOAT_OES : f.type;
    done = [[EAGLContext currentContext] texImageIOSurface:surface
                                                    target:GL_TEXTURE_2D
                                            internalFormat:internal
                                                     width:d.width
                                                    height:d.height
                                                    format:f.format
                                                      type:type
                                                     plane:0];
    if (!done) LOGW("EGLImage: no texture on a buffer of format 0x%x", d.format);
  }
  if (!done && surface) {  // YUV: a copy in RGB
    AHardwareBuffer_Desc rgb = {d.width, d.height, 1, AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM,
                                AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN | AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE, 0, 0, 0};
    AHardwareBuffer* copy = nullptr;
    void* pixels = nullptr;
    if (AHardwareBuffer_allocate(&rgb, &copy) == 0) {
      AHardwareBuffer_describe(copy, &rgb);
      if (AHardwareBuffer_lock(copy, AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN, -1, nullptr, &pixels) == 0) {
        done = andropkg_hardware_buffer_read_rgba(buffer, pixels, static_cast<size_t>(rgb.stride) * 4);
        AHardwareBuffer_unlock(copy, nullptr);
      }
      done = done && external_image_target(target, copy);
      AHardwareBuffer_release(copy);  // (the texture has it)
      if (done) return true;
    }
  }
#endif
  if (!done) {  // a copy (YUV; all of them on macOS)
    std::vector<uint32_t> pixels(static_cast<size_t>(d.width) * d.height);
    if (!andropkg_hardware_buffer_read_rgba(buffer, pixels.data(), static_cast<size_t>(d.width) * 4)) return false;
    Upload(e, pixels.data(), static_cast<int>(d.width), static_cast<int>(d.height), static_cast<size_t>(d.width) * 4, GL_RGBA);
  }
  // A texture without mipmaps: to be of use with the default filter, as on Android.
  GLint filter = 0;
  glGetTexParameteriv(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, &filter);
  if (filter != GL_NEAREST && filter != GL_LINEAR) glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
  AHardwareBuffer_acquire(buffer);
  std::lock_guard<std::mutex> g(e->shared->lock);
  e->shared->DropImage(texture);
  e->shared->images[texture] = buffer;
  return true;
}

void external_images_flush() {
#if !TARGET_OS_IPHONE
  External* e = external_current();
  if (!e) return;
  std::map<GLuint, AHardwareBuffer*> images;
  {
    std::lock_guard<std::mutex> g(e->shared->lock);
    images = e->shared->images;
  }
  for (const auto& [texture, buffer] : images) {
    AHardwareBuffer_Desc d;
    AHardwareBuffer_describe(buffer, &d);
    IOSurfaceRef surface = andropkg_hardware_buffer_surface(buffer);
    if (!(d.usage & AHARDWAREBUFFER_USAGE_GPU_FRAMEBUFFER) || !surface ||
        andropkg_hardware_buffer_layout(buffer) != kCVPixelFormatType_32RGBA) {
      continue;
    }
    Bound2D b(texture);
    GLint w = 0, h = 0, pack = 0;
    glGetTexLevelParameteriv(GL_TEXTURE_2D, 0, GL_TEXTURE_WIDTH, &w);
    glGetTexLevelParameteriv(GL_TEXTURE_2D, 0, GL_TEXTURE_HEIGHT, &h);
    if (w != static_cast<GLint>(d.width) || h != static_cast<GLint>(d.height)) continue;  // (it has another image now)
    glGetIntegerv(GL_PIXEL_PACK_BUFFER_BINDING, &pack);
    glBindBuffer(GL_PIXEL_PACK_BUFFER, 0);
    glPushClientAttrib(GL_CLIENT_PIXEL_STORE_BIT);
    glPixelStorei(GL_PACK_ROW_LENGTH, static_cast<GLint>(d.stride));
    IOSurfaceLock(surface, 0, nullptr);
    glGetTexImage(GL_TEXTURE_2D, 0, GL_RGBA, GL_UNSIGNED_BYTE, IOSurfaceGetBaseAddress(surface));
    IOSurfaceUnlock(surface, 0, nullptr);
    glPopClientAttrib();
    glBindBuffer(GL_PIXEL_PACK_BUFFER, static_cast<GLuint>(pack));
  }
#endif
}

// ---- SurfaceTexture ---------------------------------------------------------------------------

EXPORT bool andropkg_gl_external_image(uint32_t texture, void* pixel_buffer, const void* rgba, int width, int height) {
  External* e = external_current();
  if (!e) return false;
  BindExternal(e, texture);
  if ((!pixel_buffer && !rgba) || texture == 0) return true;
  Bound2D b(texture);
  if (rgba) {
    Upload(e, rgba, width, height, static_cast<size_t>(width) * 4, GL_RGBA);
    return true;
  }
  auto* pb = static_cast<CVPixelBufferRef>(pixel_buffer);
  width = static_cast<int>(CVPixelBufferGetWidth(pb));
  height = static_cast<int>(CVPixelBufferGetHeight(pb));
#if TARGET_OS_IPHONE
  @autoreleasepool {
    IOSurfaceRef surface = CVPixelBufferGetIOSurface(pb);
    if (surface && [[EAGLContext currentContext] texImageIOSurface:surface
                                                            target:GL_TEXTURE_2D
                                                    internalFormat:GL_RGBA
                                                             width:static_cast<uint32_t>(width)
                                                            height:static_cast<uint32_t>(height)
                                                            format:GL_BGRA
                                                              type:GL_UNSIGNED_BYTE
                                                             plane:0]) {
      return true;
    }
    static std::once_flag once;
    std::call_once(once, [] { LOGW("SurfaceTexture: frames are copied into textures (no IOSurface texture)"); });
  }
#endif
  if (CVPixelBufferLockBaseAddress(pb, kCVPixelBufferLock_ReadOnly) != kCVReturnSuccess) return true;
  Upload(e, CVPixelBufferGetBaseAddress(pb), width, height, CVPixelBufferGetBytesPerRow(pb), GL_BGRA);
  CVPixelBufferUnlockBaseAddress(pb, kCVPixelBufferLock_ReadOnly);
  return true;
}

EXPORT void andropkg_gl_delete_texture(uint32_t texture) {
  if (texture && external_current()) bionic_glDeleteTextures(1, &texture);
}
