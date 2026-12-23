// andropkg: GL_TEXTURE_EXTERNAL_OES (OES_EGL_image_external) on a GL without it. See external.mm.
#pragma once

#include <stdbool.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

// A context's external texture bindings, and what its share group knows of external textures.
typedef struct External External;
External *external_new(External *share, int gl_version);
void external_free(External *e);
// The current context's (egl.m).
External *external_current(void);

// Replaces samplerExternalOES by sampler2D in GLSL source (in place, the length kept) and notes
// the shader's external samplers.
void external_shader_source(uint32_t shader, char *source);
// glGetIntegerv for the external target's binding. False: not that.
bool external_get_integer(uint32_t name, int32_t *value);
extern const char kExternalExtensions[];

// SurfaceTexture.updateTexImage (window_jni.cc finds it with dlsym): `texture` shows a frame from
// now on, and is bound to the external target of the active unit. The frame is a 32BGRA
// CVPixelBufferRef (used without copying if possible: retained by the caller while it shows) or
// RGBA8888 pixels (copied); neither: only binds. False: no context is current.
bool andropkg_gl_external_image(uint32_t texture, void *pixel_buffer, const void *rgba, int width, int height);
// The current EGLContext, or null.
void *andropkg_gl_current_context(void);
void andropkg_gl_delete_texture(uint32_t texture);

#ifdef __cplusplus
}
#endif
