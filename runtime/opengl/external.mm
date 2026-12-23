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

const char kExternalExtensions[] = "GL_OES_EGL_image_external GL_OES_EGL_image_external_essl3";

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
EXPORT void bionic_glDrawArraysInstancedEXT(GLenum mode, GLint first, GLsizei count, GLsizei instances) {
  DrawScope s;
  glDrawArraysInstancedEXT(mode, first, count, instances);
}
EXPORT void bionic_glDrawElementsInstancedEXT(GLenum mode, GLsizei count, GLenum type, const void* indices,
                                              GLsizei instances) {
  DrawScope s;
  glDrawElementsInstancedEXT(mode, count, type, indices, instances);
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

// The extensions, with ours.
constexpr int kOurExtensions = 2;
EXPORT void bionic_glGetIntegerv(GLenum name, GLint* value) {
  if (external_get_integer(name, value)) return;
  glGetIntegerv(name, value);
  if (name == GL_NUM_EXTENSIONS) *value += kOurExtensions;
}
EXPORT const GLubyte* bionic_glGetString(GLenum name) {
  const GLubyte* s = glGetString(name);
  if (name != GL_EXTENSIONS || !s) return s;
  static std::mutex lock;
  static std::map<std::string, std::string> all;  // (the strings returned stay)
  std::lock_guard<std::mutex> g(lock);
  std::string own = reinterpret_cast<const char*>(s);
  std::string& with = all[own];
  if (with.empty()) with = own + (own.empty() || own.back() == ' ' ? "" : " ") + kExternalExtensions;
  return reinterpret_cast<const GLubyte*>(with.c_str());
}
EXPORT const GLubyte* bionic_glGetStringi(GLenum name, GLuint index) {
  if (name == GL_EXTENSIONS) {
    GLint own = 0;
    glGetIntegerv(GL_NUM_EXTENSIONS, &own);
    static const char* const kOurs[kOurExtensions] = {"GL_OES_EGL_image_external", "GL_OES_EGL_image_external_essl3"};
    if (index >= static_cast<GLuint>(own) && index < static_cast<GLuint>(own + kOurExtensions)) {
      return reinterpret_cast<const GLubyte*>(kOurs[index - static_cast<GLuint>(own)]);
    }
  }
  return glGetStringi(name, index);
}
#endif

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
