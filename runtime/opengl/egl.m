// andropkg — EGL 1.4 and the GLES libraries (libEGL, libGLESv1_CM, libGLESv2/v3), for NDK code
// (libandropkg_ndk resolves libEGL/libGLES* imports here: andropkg_gl_symbol) and for the
// framework's GL JNI (gl_redirect.h).
//
// iOS: Apple's OpenGL ES (EAGL contexts; ES 1.1 and 3.0). The gl* entry points are Apple's
// own: GLES is a plain C API without variadics, so Android code calls them directly (resolved
// by name, ndk_gl_proc) except where the calling conventions differ (below). Who asks for ES 2.0
// gets ES 3.0, as from Android's drivers, with the extensions those have (external.mm).
// macOS (development loop): OpenGL 2.1 (legacy CGL profile) stands in for GLES 2.0 — GLSL ES
// 1.00 shaders are rewritten to GLSL 1.20, the few ES-only entry points are emulated.
// Both: external textures (GL_TEXTURE_EXTERNAL_OES) are emulated with 2D ones (external.mm).
//
// A window surface is an offscreen framebuffer (color + depth/stencil renderbuffers): the app's
// framebuffer 0 is mapped onto it (glBindFramebuffer). eglSwapBuffers copies it on the GPU into an
// IOSurface, which the window system draws from (iOS), or reads it back into the ANativeWindow
// (window_jni.cc), which posts the frame like any other window content.
#include <TargetConditionals.h>
#include <dispatch/dispatch.h>
#include <dlfcn.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

#define EGL_EGLEXT_PROTOTYPES 0
#include <EGL/egl.h>
#include <EGL/eglext.h>

#if TARGET_OS_IPHONE
#define GLES_SILENCE_DEPRECATION 1
#import <CoreVideo/CoreVideo.h>
#import <Foundation/Foundation.h>
#import <OpenGLES/EAGL.h>
#import <OpenGLES/EAGLIOSurface.h>
#include <OpenGLES/ES2/glext.h>
#include <OpenGLES/ES3/gl.h>
#define GL_FRAMEWORK "/System/Library/Frameworks/OpenGLES.framework/OpenGLES"
#else
#define GL_SILENCE_DEPRECATION 1
#include <OpenGL/OpenGL.h>
#include <OpenGL/gl.h>
#include <OpenGL/glext.h>
#define GL_FRAMEWORK "/System/Library/Frameworks/OpenGL.framework/OpenGL"
#endif

#include <android/log.h>

#include "../graphics/hardware_buffer.h"
#include "external.h"

#define NDK_EXPORT __attribute__((visibility("default")))
#define NDK_LOG_INFO ANDROID_LOG_INFO
#define NDK_LOG_WARN ANDROID_LOG_WARN
#define NDK_LOG_ERROR ANDROID_LOG_ERROR
#define ndk_log(prio, ...) __android_log_print(prio, "andropkg-gl", __VA_ARGS__)

#ifndef GL_RGBA8_OES
#define GL_RGBA8_OES 0x8058
#define GL_RGB8_OES 0x8051
#endif
#ifndef GL_DEPTH24_STENCIL8_OES
#define GL_DEPTH24_STENCIL8_OES 0x88F0
#endif

// ---- the ANativeWindow side (window_jni.cc, in libhwui) -------------------------------------
typedef struct {
    int32_t width, height, stride, format;
    void *bits;
    uint32_t reserved[6];
} NdkWindowBuffer;
static struct {
    int32_t (*getWidth)(void *), (*getHeight)(void *);
    int32_t (*lock)(void *, NdkWindowBuffer *, void *), (*unlockAndPost)(void *);
    int32_t (*setGeometry)(void *, int32_t, int32_t, int32_t);
    void (*setTimestamp)(void *, int64_t);
    bool (*isConsumer)(void *), (*keepsAlpha)(void *), (*takesFrames)(void *);
    void (*postFrame)(void *, void *);
    int64_t (*pace)(int64_t, int);  // the screen's clock (vsync.h)
} W;
static void *g_gl;
static pthread_once_t g_once = PTHREAD_ONCE_INIT;
static void init_once(void) {
    W.getWidth = dlsym(RTLD_DEFAULT, "ANativeWindow_getWidth");
    W.getHeight = dlsym(RTLD_DEFAULT, "ANativeWindow_getHeight");
    W.lock = dlsym(RTLD_DEFAULT, "ANativeWindow_lock");
    W.unlockAndPost = dlsym(RTLD_DEFAULT, "ANativeWindow_unlockAndPost");
    W.setGeometry = dlsym(RTLD_DEFAULT, "ANativeWindow_setBuffersGeometry");
    W.setTimestamp = dlsym(RTLD_DEFAULT, "andropkg_window_set_timestamp");
    W.isConsumer = dlsym(RTLD_DEFAULT, "andropkg_window_is_consumer");
    W.keepsAlpha = dlsym(RTLD_DEFAULT, "andropkg_window_keeps_alpha");
    W.takesFrames = dlsym(RTLD_DEFAULT, "andropkg_window_takes_gl_frames");
    W.postFrame = dlsym(RTLD_DEFAULT, "andropkg_window_post_gl_frame");
    W.pace = dlsym(RTLD_DEFAULT, "andropkg_vsync_pace");
    g_gl = dlopen(GL_FRAMEWORK, RTLD_NOW | RTLD_GLOBAL);
    if (!g_gl) ndk_log(NDK_LOG_ERROR, "GLES: %s", dlerror());
}

/// A GL entry point of the platform (by its GLES name), for symbols of libGLES*.
NDK_EXPORT void *ndk_gl_proc(const char *name) {
    pthread_once(&g_once, init_once);
    return g_gl ? dlsym(g_gl, name) : NULL;
}

/// This library's implementation of an NDK symbol: bionic_<name> (EGL, GL wrappers), or NULL.
static void *g_self;
static void find_self(void) {
    Dl_info d;
    // RTLD_FIRST: this image only (see ndk-libs/system.c find_self).
    if (dladdr((void *)&ndk_gl_proc, &d)) g_self = dlopen(d.dli_fname, RTLD_NOW | RTLD_NOLOAD | RTLD_FIRST);
}
NDK_EXPORT void *andropkg_gl_symbol(const char *name) {
    static pthread_once_t once = PTHREAD_ONCE_INIT;
    pthread_once(&once, find_self);
    char buf[256];
    if (!g_self || strlen(name) + 8 >= sizeof buf) return NULL;
    snprintf(buf, sizeof buf, "bionic_%s", name);
    return dlsym(g_self, buf);
}

// ---- objects ------------------------------------------------------------------------------------
typedef struct {
    EGLint id, r, g, b, a, depth, stencil, samples, renderable;
} Config;

#if TARGET_OS_IPHONE
#define RENDERABLE (EGL_OPENGL_ES_BIT | EGL_OPENGL_ES2_BIT | EGL_OPENGL_ES3_BIT_KHR)
#else
#define RENDERABLE EGL_OPENGL_ES2_BIT
#endif
static const Config kConfigs[] = {
    {1, 8, 8, 8, 8, 24, 8, 0, RENDERABLE}, {2, 8, 8, 8, 8, 0, 0, 0, RENDERABLE},
    {3, 8, 8, 8, 8, 16, 0, 0, RENDERABLE}, {4, 8, 8, 8, 0, 24, 8, 0, RENDERABLE},
    {5, 8, 8, 8, 0, 0, 0, 0, RENDERABLE},  {6, 5, 6, 5, 0, 24, 8, 0, RENDERABLE},
    {7, 5, 6, 5, 0, 16, 0, 0, RENDERABLE}, {8, 5, 6, 5, 0, 0, 0, 0, RENDERABLE},
    // Multisampled configs are offered (apps often insist) but render single-sampled.
    {9, 8, 8, 8, 8, 24, 8, 4, RENDERABLE}, {10, 5, 6, 5, 0, 24, 8, 4, RENDERABLE},
};
#define NCONFIGS ((EGLint)(sizeof kConfigs / sizeof *kConfigs))

typedef struct Context {
    const Config *cfg;
    int version;  // asked for
    int gl;       // got
#if TARGET_OS_IPHONE
    EAGLContext *eagl;
#else
    CGLContextObj cgl;
#endif
    bool viewport_set;
    External *external;
    struct Waiter *waiter;  // (fences)
} Context;
static void waiter_unref(struct Waiter *w);

#if TARGET_OS_IPHONE
// The frames of a window surface: pixel buffers from a pool, each with a texture on its memory.
typedef struct {
    IOSurfaceRef memory;
    GLuint texture, fbo;
} Slot;
enum { SLOTS = 8, AHEAD = 2 };
#endif

typedef struct Surface {
    const Config *cfg;
#if TARGET_OS_IPHONE
    CVPixelBufferPoolRef pool;
    Slot slots[SLOTS];
    int next_slot;
    GLsync ahead[AHEAD];  // the last frames given to the GPU: it is never further behind than this
    unsigned frame;
    bool no_frames;  // they can't be shared: read back
#endif
    void *window;  // ANativeWindow*, or NULL for a pbuffer
    int w, h;
    Context *fbo_ctx;  // the context the framebuffer objects belong to (FBOs aren't shared)
    GLuint fbo, color, depth;
    int interval;
    bool consumer;  // an ImageReader's or an encoder's: no display to wait for
    int64_t shown;  // the last frame, by the screen's clock
    uint8_t *readback;
    size_t readback_size;
} Surface;

static __thread EGLint t_error = EGL_SUCCESS;
static __thread Context *t_ctx;
static __thread Surface *t_draw, *t_read;
static __thread EGLenum t_api = EGL_OPENGL_ES_API;

#define DPY ((EGLDisplay)(uintptr_t)1)
static EGLBoolean fail(EGLint e) { t_error = e; return EGL_FALSE; }
static bool dpy_ok(EGLDisplay d) {
    if (d == DPY) return true;
    t_error = EGL_BAD_DISPLAY;
    return false;
}
static const Config *cfg_of(EGLConfig c) {
    intptr_t i = (intptr_t)c;
    return i >= 1 && i <= NCONFIGS ? &kConfigs[i - 1] : NULL;
}

// A GL error for the app's glGetError. (GL has no function to set one: something that fails with it.)
static void gl_error(GLenum error) {
    if (error == GL_INVALID_OPERATION) glUniform1i(0x7ffffff0, 0);
    else glEnable(0xffffffffu);
}

// ---- display, configs -----------------------------------------------------------------------------
NDK_EXPORT EGLint bionic_eglGetError(void) {
    EGLint e = t_error;
    t_error = EGL_SUCCESS;
    return e;
}
NDK_EXPORT EGLDisplay bionic_eglGetDisplay(EGLNativeDisplayType d) { return DPY; }
NDK_EXPORT EGLDisplay bionic_eglGetPlatformDisplay(EGLenum p, void *d, const EGLAttrib *a) { return DPY; }
NDK_EXPORT EGLBoolean bionic_eglInitialize(EGLDisplay d, EGLint *major, EGLint *minor) {
    if (!dpy_ok(d)) return EGL_FALSE;
    pthread_once(&g_once, init_once);
    if (!g_gl || !W.lock) return fail(EGL_NOT_INITIALIZED);
    if (major) *major = 1;
    if (minor) *minor = 4;
    return EGL_TRUE;
}
NDK_EXPORT EGLBoolean bionic_eglTerminate(EGLDisplay d) { return dpy_ok(d); }
NDK_EXPORT const char *bionic_eglQueryString(EGLDisplay d, EGLint name) {
    switch (name) {
    case EGL_VENDOR: return "andropkg";
    case EGL_VERSION: return "1.4 andropkg";
    case EGL_CLIENT_APIS: return "OpenGL_ES";
    case EGL_EXTENSIONS:
        return "EGL_KHR_create_context EGL_KHR_get_all_proc_addresses EGL_KHR_surfaceless_context "
               "EGL_ANDROID_presentation_time EGL_KHR_no_config_context EGL_KHR_fence_sync EGL_KHR_wait_sync "
               "EGL_KHR_swap_buffers_with_damage EGL_KHR_image EGL_KHR_image_base "
               "EGL_ANDROID_image_native_buffer EGL_ANDROID_get_native_client_buffer";
    }
    t_error = EGL_BAD_PARAMETER;
    return NULL;
}

static EGLint config_attr(const Config *c, EGLint attr) {
    switch (attr) {
    case EGL_CONFIG_ID: return c->id;
    case EGL_RED_SIZE: return c->r;
    case EGL_GREEN_SIZE: return c->g;
    case EGL_BLUE_SIZE: return c->b;
    case EGL_ALPHA_SIZE: return c->a;
    case EGL_BUFFER_SIZE: return c->r + c->g + c->b + c->a;
    case EGL_DEPTH_SIZE: return c->depth;
    case EGL_STENCIL_SIZE: return c->stencil;
    case EGL_SAMPLES: return c->samples;
    case EGL_SAMPLE_BUFFERS: return c->samples ? 1 : 0;
    case EGL_RENDERABLE_TYPE: case EGL_CONFORMANT: return c->renderable;
    case EGL_SURFACE_TYPE: return EGL_WINDOW_BIT | EGL_PBUFFER_BIT | EGL_SWAP_BEHAVIOR_PRESERVED_BIT;
    case EGL_COLOR_BUFFER_TYPE: return EGL_RGB_BUFFER;
    case EGL_CONFIG_CAVEAT: return EGL_NONE;
    case EGL_NATIVE_RENDERABLE: return EGL_TRUE;
    case EGL_NATIVE_VISUAL_ID: return c->a ? 1 : 2;  // WINDOW_FORMAT_RGBA_8888 / RGBX_8888
    case EGL_NATIVE_VISUAL_TYPE: return 0;
    case EGL_MAX_PBUFFER_WIDTH: case EGL_MAX_PBUFFER_HEIGHT: return 4096;
    case EGL_MAX_PBUFFER_PIXELS: return 4096 * 4096;
    case EGL_MIN_SWAP_INTERVAL: return 0;
    case EGL_MAX_SWAP_INTERVAL: return 4;
    case EGL_BIND_TO_TEXTURE_RGB: case EGL_BIND_TO_TEXTURE_RGBA: return EGL_FALSE;
    case EGL_LUMINANCE_SIZE: case EGL_ALPHA_MASK_SIZE: case EGL_LEVEL: return 0;
    case EGL_TRANSPARENT_TYPE: return EGL_NONE;
    case 0x3142 /* EGL_RECORDABLE_ANDROID */: case 0x3147 /* EGL_FRAMEBUFFER_TARGET_ANDROID */: return EGL_TRUE;
    }
    return -1;
}

NDK_EXPORT EGLBoolean bionic_eglGetConfigs(EGLDisplay d, EGLConfig *configs, EGLint size, EGLint *num) {
    if (!dpy_ok(d)) return EGL_FALSE;
    if (!num) return fail(EGL_BAD_PARAMETER);
    EGLint n = 0;
    for (EGLint i = 0; i < NCONFIGS && (!configs || n < size); i++) {
        if (configs) configs[n] = (EGLConfig)(intptr_t)kConfigs[i].id;
        n++;
    }
    *num = n;
    return EGL_TRUE;
}

NDK_EXPORT EGLBoolean bionic_eglGetConfigAttrib(EGLDisplay d, EGLConfig config, EGLint attr, EGLint *value) {
    if (!dpy_ok(d)) return EGL_FALSE;
    const Config *c = cfg_of(config);
    if (!c) return fail(EGL_BAD_CONFIG);
    EGLint v = config_attr(c, attr);
    if (v == -1) return fail(EGL_BAD_ATTRIBUTE);
    if (value) *value = v;
    return EGL_TRUE;
}

static const EGLint *g_sort_attrs;
static int requested_bits(const Config *c) {
    int sum = 0;
    for (const EGLint *a = g_sort_attrs; a && a[0] != EGL_NONE; a += 2) {
        if (a[1] == 0 || a[1] == EGL_DONT_CARE) continue;
        if (a[0] == EGL_RED_SIZE) sum += c->r;
        if (a[0] == EGL_GREEN_SIZE) sum += c->g;
        if (a[0] == EGL_BLUE_SIZE) sum += c->b;
        if (a[0] == EGL_ALPHA_SIZE) sum += c->a;
    }
    return sum;
}
static int cmp_configs(const void *pa, const void *pb) {  // EGL 1.4 §3.4.1.2, simplified
    const Config *a = cfg_of(*(EGLConfig *)pa), *b = cfg_of(*(EGLConfig *)pb);
    int d;
    if ((d = requested_bits(b) - requested_bits(a))) return d;
    if ((d = (a->r + a->g + a->b + a->a) - (b->r + b->g + b->b + b->a))) return d;
    if ((d = a->samples - b->samples)) return d;
    if ((d = a->depth - b->depth)) return d;
    if ((d = a->stencil - b->stencil)) return d;
    return a->id - b->id;
}

NDK_EXPORT EGLBoolean bionic_eglChooseConfig(EGLDisplay d, const EGLint *attrs, EGLConfig *configs, EGLint size,
                                             EGLint *num) {
    if (!dpy_ok(d)) return EGL_FALSE;
    if (!num) return fail(EGL_BAD_PARAMETER);
    EGLConfig found[NCONFIGS];
    EGLint n = 0;
    for (EGLint i = 0; i < NCONFIGS; i++) {
        const Config *c = &kConfigs[i];
        bool ok = true;  // (no EGL_RENDERABLE_TYPE: every config, whatever the ES 1.x default says)
        for (const EGLint *a = attrs; ok && a && a[0] != EGL_NONE; a += 2) {
            EGLint k = a[0], v = a[1];
            if (v == EGL_DONT_CARE) continue;
            switch (k) {
            case EGL_RED_SIZE: case EGL_GREEN_SIZE: case EGL_BLUE_SIZE: case EGL_ALPHA_SIZE: case EGL_BUFFER_SIZE:
            case EGL_DEPTH_SIZE: case EGL_STENCIL_SIZE: case EGL_SAMPLES: case EGL_SAMPLE_BUFFERS:
                ok = config_attr(c, k) >= v;
                break;
            case EGL_RENDERABLE_TYPE: case EGL_CONFORMANT: case EGL_SURFACE_TYPE:
                ok = (config_attr(c, k) & v) == v;
                break;
            case EGL_CONFIG_ID: ok = c->id == v; break;
            case EGL_COLOR_BUFFER_TYPE: ok = v == EGL_RGB_BUFFER; break;
            case EGL_CONFIG_CAVEAT: ok = v == EGL_NONE; break;
            case EGL_LUMINANCE_SIZE: case EGL_ALPHA_MASK_SIZE: ok = v == 0; break;
            case EGL_NATIVE_VISUAL_ID: ok = config_attr(c, k) == v; break;
            default: break;  // EGL_RECORDABLE_ANDROID, EGL_NATIVE_RENDERABLE, ... : every config
            }
        }
        if (ok) found[n++] = (EGLConfig)(intptr_t)c->id;
    }
    g_sort_attrs = attrs;
    qsort(found, (size_t)n, sizeof *found, cmp_configs);
    if (configs) {
        if (n > size) n = size;
        memcpy(configs, found, (size_t)n * sizeof *found);
    }
    *num = n;
    return EGL_TRUE;
}

// ---- contexts ---------------------------------------------------------------------------------
NDK_EXPORT EGLBoolean bionic_eglBindAPI(EGLenum api) {
    if (api != EGL_OPENGL_ES_API) return fail(EGL_BAD_PARAMETER);
    t_api = api;
    return EGL_TRUE;
}
NDK_EXPORT EGLenum bionic_eglQueryAPI(void) { return t_api; }

NDK_EXPORT EGLContext bionic_eglCreateContext(EGLDisplay d, EGLConfig config, EGLContext share, const EGLint *attrs) {
    if (!dpy_ok(d)) return EGL_NO_CONTEXT;
    const Config *c = cfg_of(config);
    if (!c && config != EGL_NO_CONFIG_KHR) {
        t_error = EGL_BAD_CONFIG;
        return EGL_NO_CONTEXT;
    }
    int version = 1;
    for (const EGLint *a = attrs; a && a[0] != EGL_NONE; a += 2)
        if (a[0] == EGL_CONTEXT_CLIENT_VERSION /* == EGL_CONTEXT_MAJOR_VERSION_KHR */) version = a[1];
    Context *sh = share == EGL_NO_CONTEXT ? NULL : (Context *)share;
    Context *ctx = calloc(1, sizeof *ctx);
    ctx->cfg = c;
    ctx->version = version;
#if TARGET_OS_IPHONE
    if (version < 1 || version > 3) {
        free(ctx);
        t_error = EGL_BAD_MATCH;
        return EGL_NO_CONTEXT;
    }
    static int plain = -1;  // ANDROPKG_GLES2=1: ES 2.0 as it is
    if (plain < 0) plain = getenv("ANDROPKG_GLES2") != NULL;
    EAGLContext *e = nil;
    ctx->gl = version == 2 && !plain ? 3 : version;
    for (;; ctx->gl--) {
        EAGLRenderingAPI api = (EAGLRenderingAPI)ctx->gl;
        e = sh ? [[EAGLContext alloc] initWithAPI:api sharegroup:sh->eagl.sharegroup] : [[EAGLContext alloc] initWithAPI:api];
        if (e || ctx->gl == version) break;
    }
    if (!e) {
        free(ctx);
        t_error = EGL_BAD_MATCH;
        return EGL_NO_CONTEXT;
    }
    ctx->eagl = e;  // (manual retain: this file is built without ARC)
#else
    if (version != 2) {  // the macOS stand-in is GLES 2.0 only
        free(ctx);
        t_error = EGL_BAD_MATCH;
        return EGL_NO_CONTEXT;
    }
    CGLPixelFormatAttribute pfa[] = {kCGLPFAAccelerated, kCGLPFAAllowOfflineRenderers, kCGLPFAOpenGLProfile,
                                     (CGLPixelFormatAttribute)kCGLOGLPVersion_Legacy, 0};
    CGLPixelFormatObj pf = NULL;
    GLint npf = 0;
    if (CGLChoosePixelFormat(pfa, &pf, &npf) != kCGLNoError || !pf ||
        CGLCreateContext(pf, sh ? sh->cgl : NULL, &ctx->cgl) != kCGLNoError) {
        if (pf) CGLDestroyPixelFormat(pf);
        free(ctx);
        t_error = EGL_BAD_ALLOC;
        return EGL_NO_CONTEXT;
    }
    CGLDestroyPixelFormat(pf);
    ctx->gl = version;
#endif
    ctx->external = external_new(sh ? sh->external : NULL, ctx->gl);
    ndk_log(NDK_LOG_INFO, "EGL: context GLES %d (config %d)", version, c ? c->id : 0);
    return (EGLContext)ctx;
}

NDK_EXPORT EGLBoolean bionic_eglDestroyContext(EGLDisplay d, EGLContext context) {
    if (!dpy_ok(d)) return EGL_FALSE;
    Context *ctx = (Context *)context;
    if (!ctx) return fail(EGL_BAD_CONTEXT);
    if (ctx == t_ctx) return EGL_TRUE;  // deleted when no longer current (leaked here: rare)
#if TARGET_OS_IPHONE
    [ctx->eagl release];
#else
    CGLDestroyContext(ctx->cgl);
#endif
    external_free(ctx->external);
    waiter_unref(ctx->waiter);
    free(ctx);
    return EGL_TRUE;
}

NDK_EXPORT EGLBoolean bionic_eglQueryContext(EGLDisplay d, EGLContext context, EGLint attr, EGLint *value) {
    Context *ctx = (Context *)context;
    if (!dpy_ok(d)) return EGL_FALSE;
    if (!ctx) return fail(EGL_BAD_CONTEXT);
    switch (attr) {
    case EGL_CONFIG_ID: *value = ctx->cfg ? ctx->cfg->id : 0; return EGL_TRUE;
    case EGL_CONTEXT_CLIENT_TYPE: *value = EGL_OPENGL_ES_API; return EGL_TRUE;
    case EGL_CONTEXT_CLIENT_VERSION: *value = ctx->version; return EGL_TRUE;
    case EGL_RENDER_BUFFER: *value = EGL_BACK_BUFFER; return EGL_TRUE;
    }
    return fail(EGL_BAD_ATTRIBUTE);
}

// ---- surfaces ---------------------------------------------------------------------------------
static Surface *new_surface(const Config *c, void *window, int w, int h) {
    Surface *s = calloc(1, sizeof *s);
    s->cfg = c;
    s->window = window;
    s->w = w;
    s->h = h;
    s->interval = 1;
    return s;
}

NDK_EXPORT EGLSurface bionic_eglCreateWindowSurface(EGLDisplay d, EGLConfig config, EGLNativeWindowType win,
                                                    const EGLint *attrs) {
    if (!dpy_ok(d)) return EGL_NO_SURFACE;
    const Config *c = cfg_of(config);
    if (!c) { t_error = EGL_BAD_CONFIG; return EGL_NO_SURFACE; }
    if (!win) { t_error = EGL_BAD_NATIVE_WINDOW; return EGL_NO_SURFACE; }
    // Frames go to the window as RGBA (the app's geometry kept; format per the config).
    W.setGeometry(win, W.getWidth(win), W.getHeight(win), c->a ? 1 : 2);
    Surface *s = new_surface(c, win, W.getWidth(win), W.getHeight(win));
    s->consumer = W.isConsumer && W.isConsumer(win);
    ndk_log(NDK_LOG_INFO, "EGL: window surface %dx%d (config %d)", s->w, s->h, c->id);
    return (EGLSurface)s;
}
NDK_EXPORT EGLSurface bionic_eglCreatePlatformWindowSurface(EGLDisplay d, EGLConfig config, void *win,
                                                            const EGLAttrib *attrs) {
    return bionic_eglCreateWindowSurface(d, config, win, NULL);
}

NDK_EXPORT EGLSurface bionic_eglCreatePbufferSurface(EGLDisplay d, EGLConfig config, const EGLint *attrs) {
    if (!dpy_ok(d)) return EGL_NO_SURFACE;
    const Config *c = cfg_of(config);
    if (!c) { t_error = EGL_BAD_CONFIG; return EGL_NO_SURFACE; }
    int w = 0, h = 0;
    for (const EGLint *a = attrs; a && a[0] != EGL_NONE; a += 2) {
        if (a[0] == EGL_WIDTH) w = a[1];
        if (a[0] == EGL_HEIGHT) h = a[1];
    }
    return (EGLSurface)new_surface(c, NULL, w, h);
}

#if TARGET_OS_IPHONE
static void free_frames(Surface *s) {
    bool mine = t_ctx && t_ctx == s->fbo_ctx;
    for (int i = 0; i < SLOTS; i++) {
        Slot *f = &s->slots[i];
        if (!f->memory) continue;
        if (mine) {
            glDeleteFramebuffers(1, &f->fbo);
            glDeleteTextures(1, &f->texture);
        }
        CFRelease(f->memory);
        *f = (Slot){0};
    }
    for (int i = 0; i < AHEAD; i++) {
        if (s->ahead[i] && mine) glDeleteSync(s->ahead[i]);
        s->ahead[i] = NULL;
    }
    if (s->pool) CVPixelBufferPoolRelease(s->pool);
    s->pool = NULL;
    s->no_frames = false;
}
#endif

static void free_fbo(Surface *s) {
#if TARGET_OS_IPHONE
    free_frames(s);
#endif
    if (!s->fbo) return;
    if (t_ctx == s->fbo_ctx) {
        glDeleteFramebuffers(1, &s->fbo);
        glDeleteRenderbuffers(1, &s->color);
        if (s->depth) glDeleteRenderbuffers(1, &s->depth);
    }
    s->fbo = s->color = s->depth = 0;
    s->fbo_ctx = NULL;
}

NDK_EXPORT EGLBoolean bionic_eglDestroySurface(EGLDisplay d, EGLSurface surface) {
    if (!dpy_ok(d)) return EGL_FALSE;
    Surface *s = (Surface *)surface;
    if (!s) return fail(EGL_BAD_SURFACE);
    if (s == t_draw || s == t_read) {  // still current: dropped from the window, freed later
        s->window = NULL;
        return EGL_TRUE;
    }
    free_fbo(s);
    free(s->readback);
    free(s);
    return EGL_TRUE;
}

NDK_EXPORT EGLBoolean bionic_eglQuerySurface(EGLDisplay d, EGLSurface surface, EGLint attr, EGLint *value) {
    if (!dpy_ok(d)) return EGL_FALSE;
    Surface *s = (Surface *)surface;
    if (!s) return fail(EGL_BAD_SURFACE);
    switch (attr) {
    case EGL_WIDTH: *value = s->w; return EGL_TRUE;
    case EGL_HEIGHT: *value = s->h; return EGL_TRUE;
    case EGL_CONFIG_ID: *value = s->cfg->id; return EGL_TRUE;
    case EGL_RENDER_BUFFER: *value = s->window ? EGL_BACK_BUFFER : EGL_SINGLE_BUFFER; return EGL_TRUE;
    case EGL_SWAP_BEHAVIOR: *value = EGL_BUFFER_PRESERVED; return EGL_TRUE;
    case EGL_HORIZONTAL_RESOLUTION: case EGL_VERTICAL_RESOLUTION: case EGL_PIXEL_ASPECT_RATIO:
        *value = EGL_UNKNOWN;
        return EGL_TRUE;
    case EGL_MULTISAMPLE_RESOLVE: *value = EGL_MULTISAMPLE_RESOLVE_DEFAULT; return EGL_TRUE;
    case EGL_TEXTURE_FORMAT: case EGL_TEXTURE_TARGET: *value = EGL_NO_TEXTURE; return EGL_TRUE;
    }
    return fail(EGL_BAD_ATTRIBUTE);
}
NDK_EXPORT EGLBoolean bionic_eglSurfaceAttrib(EGLDisplay d, EGLSurface s, EGLint attr, EGLint value) {
    return dpy_ok(d);
}

// The surface's framebuffer in the current context (created, or resized, on demand).
#if TARGET_OS_IPHONE
static void free_frames(Surface *s);
#endif
static void ensure_fbo(Surface *s) {
#if TARGET_OS_IPHONE
    free_frames(s);  // (another size, or another context)
#endif
    if (s->fbo && s->fbo_ctx != t_ctx) {  // made current with another context: FBOs aren't shared
        s->fbo = s->color = s->depth = 0;
    }
    if (s->w <= 0 || s->h <= 0) return;
    GLint prev_rb = 0;
    glGetIntegerv(GL_RENDERBUFFER_BINDING, &prev_rb);
    if (!s->fbo) {
        glGenFramebuffers(1, &s->fbo);
        glGenRenderbuffers(1, &s->color);
        if (s->cfg->depth || s->cfg->stencil) glGenRenderbuffers(1, &s->depth);
        s->fbo_ctx = t_ctx;
    }
    glBindRenderbuffer(GL_RENDERBUFFER, s->color);
    glRenderbufferStorage(GL_RENDERBUFFER, s->cfg->a ? GL_RGBA8_OES : GL_RGB8_OES, s->w, s->h);
    if (s->depth) {
        glBindRenderbuffer(GL_RENDERBUFFER, s->depth);
        glRenderbufferStorage(GL_RENDERBUFFER, s->cfg->stencil ? GL_DEPTH24_STENCIL8_OES : GL_DEPTH_COMPONENT16, s->w,
                              s->h);
    }
    glBindRenderbuffer(GL_RENDERBUFFER, (GLuint)prev_rb);
    glBindFramebuffer(GL_FRAMEBUFFER, s->fbo);
    glFramebufferRenderbuffer(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_RENDERBUFFER, s->color);
    if (s->depth) {
        glFramebufferRenderbuffer(GL_FRAMEBUFFER, GL_DEPTH_ATTACHMENT, GL_RENDERBUFFER, s->depth);
        if (s->cfg->stencil)
            glFramebufferRenderbuffer(GL_FRAMEBUFFER, GL_STENCIL_ATTACHMENT, GL_RENDERBUFFER, s->depth);
    }
    GLenum st = glCheckFramebufferStatus(GL_FRAMEBUFFER);
    if (st != GL_FRAMEBUFFER_COMPLETE) ndk_log(NDK_LOG_WARN, "EGL: surface framebuffer incomplete (0x%x)", st);
}

static bool make_platform_current(Context *ctx) {
#if TARGET_OS_IPHONE
    return [EAGLContext setCurrentContext:ctx ? ctx->eagl : nil];
#else
    return CGLSetCurrentContext(ctx ? ctx->cgl : NULL) == kCGLNoError;
#endif
}

NDK_EXPORT EGLBoolean bionic_eglMakeCurrent(EGLDisplay d, EGLSurface draw, EGLSurface read, EGLContext context) {
    if (!dpy_ok(d)) return EGL_FALSE;
    Context *ctx = (Context *)context;
    Surface *ds = (Surface *)draw, *rs = (Surface *)read;
    if (!ctx && (ds || rs)) return fail(EGL_BAD_MATCH);
    if (!make_platform_current(ctx)) return fail(EGL_BAD_ACCESS);
    t_ctx = ctx;
    t_draw = ds;
    t_read = rs;
    if (ctx && ds) {
        ensure_fbo(ds);
        glBindFramebuffer(GL_FRAMEBUFFER, ds->fbo);
        if (!ctx->viewport_set) {  // what binding a context to a surface does for the first time
            glViewport(0, 0, ds->w, ds->h);
            glScissor(0, 0, ds->w, ds->h);
            ctx->viewport_set = true;
        }
    }
    return EGL_TRUE;
}

External *external_current(void) { return t_ctx ? t_ctx->external : NULL; }
NDK_EXPORT void *andropkg_gl_current_context(void) { return t_ctx; }
NDK_EXPORT EGLContext bionic_eglGetCurrentContext(void) { return t_ctx ? (EGLContext)t_ctx : EGL_NO_CONTEXT; }
NDK_EXPORT EGLDisplay bionic_eglGetCurrentDisplay(void) { return t_ctx ? DPY : EGL_NO_DISPLAY; }
NDK_EXPORT EGLSurface bionic_eglGetCurrentSurface(EGLint which) {
    Surface *s = which == EGL_READ ? t_read : t_draw;
    return s ? (EGLSurface)s : EGL_NO_SURFACE;
}

// Reads the surface back into its window (bottom-up rows).
static void present(Surface *s) {
    size_t row = (size_t)s->w * 4, need = row * (size_t)s->h;
    if (s->readback_size < need) {
        free(s->readback);
        s->readback = malloc(need);
        s->readback_size = need;
    }
    GLint prev_fb = 0, prev_align = 4;
    glGetIntegerv(GL_FRAMEBUFFER_BINDING, &prev_fb);
    glGetIntegerv(GL_PACK_ALIGNMENT, &prev_align);
#if TARGET_OS_IPHONE
    GLint prev_pbo = 0, prev_row = 0, prev_skip_r = 0, prev_skip_p = 0;
    if (t_ctx->gl >= 3) {
        glGetIntegerv(GL_PIXEL_PACK_BUFFER_BINDING, &prev_pbo);
        glGetIntegerv(GL_PACK_ROW_LENGTH, &prev_row);
        glGetIntegerv(GL_PACK_SKIP_ROWS, &prev_skip_r);
        glGetIntegerv(GL_PACK_SKIP_PIXELS, &prev_skip_p);
        glBindBuffer(GL_PIXEL_PACK_BUFFER, 0);
        glPixelStorei(GL_PACK_ROW_LENGTH, 0);
        glPixelStorei(GL_PACK_SKIP_ROWS, 0);
        glPixelStorei(GL_PACK_SKIP_PIXELS, 0);
    }
#endif
    glBindFramebuffer(GL_FRAMEBUFFER, s->fbo);
    glPixelStorei(GL_PACK_ALIGNMENT, 4);
    glReadPixels(0, 0, s->w, s->h, GL_RGBA, GL_UNSIGNED_BYTE, s->readback);
    glPixelStorei(GL_PACK_ALIGNMENT, prev_align);
#if TARGET_OS_IPHONE
    if (t_ctx->gl >= 3) {
        glBindBuffer(GL_PIXEL_PACK_BUFFER, (GLuint)prev_pbo);
        glPixelStorei(GL_PACK_ROW_LENGTH, prev_row);
        glPixelStorei(GL_PACK_SKIP_ROWS, prev_skip_r);
        glPixelStorei(GL_PACK_SKIP_PIXELS, prev_skip_p);
    }
#endif
    glBindFramebuffer(GL_FRAMEBUFFER, (GLuint)prev_fb);

    NdkWindowBuffer buf;
    if (W.lock(s->window, &buf, NULL) != 0) return;
    int w = buf.width < s->w ? buf.width : s->w, h = buf.height < s->h ? buf.height : s->h;
    uint32_t opaque = s->cfg->a && W.keepsAlpha && W.keepsAlpha(s->window) ? 0 : 0xFF000000u;
    for (int y = 0; y < h; y++) {
        const uint32_t *src = (const uint32_t *)(s->readback + (size_t)(s->h - 1 - y) * row);
        uint32_t *dst = (uint32_t *)buf.bits + (size_t)y * (size_t)buf.stride;
        for (int x = 0; x < w; x++) dst[x] = src[x] | opaque;
    }
    W.unlockAndPost(s->window);
}

#if TARGET_OS_IPHONE
// The slot of a pixel buffer: its texture, made when the pool hands it out for the first time.
static Slot *slot_of(Surface *s, CVPixelBufferRef pb) {
    IOSurfaceRef memory = CVPixelBufferGetIOSurface(pb);
    for (int i = 0; i < SLOTS; i++) {
        if (s->slots[i].memory == memory) return &s->slots[i];
    }
    Slot *f = &s->slots[s->next_slot++ % SLOTS];
    if (f->memory) {
        glDeleteFramebuffers(1, &f->fbo);
        glDeleteTextures(1, &f->texture);
        CFRelease(f->memory);
        *f = (Slot){0};
    }
    GLint bound = 0;
    glGetIntegerv(GL_TEXTURE_BINDING_2D, &bound);
    glGenTextures(1, &f->texture);
    glBindTexture(GL_TEXTURE_2D, f->texture);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
    bool ok = [t_ctx->eagl texImageIOSurface:memory
                                      target:GL_TEXTURE_2D
                              internalFormat:GL_RGBA
                                       width:(uint32_t)s->w
                                      height:(uint32_t)s->h
                                      format:GL_BGRA
                                        type:GL_UNSIGNED_BYTE
                                       plane:0];
    glGenFramebuffers(1, &f->fbo);
    glBindFramebuffer(GL_DRAW_FRAMEBUFFER, f->fbo);
    glFramebufferTexture2D(GL_DRAW_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, f->texture, 0);
    ok = ok && glCheckFramebufferStatus(GL_DRAW_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE;
    glBindTexture(GL_TEXTURE_2D, (GLuint)bound);
    if (!ok) {
        glDeleteFramebuffers(1, &f->fbo);
        glDeleteTextures(1, &f->texture);
        *f = (Slot){0};
        return NULL;
    }
    f->memory = memory;
    CFRetain(memory);
    return f;
}

// The frame copied on the GPU, upright, into memory that Metal, Core Animation and the encoders
// read. False: it has to be read back.
static bool share(Surface *s) {
    static int readback = -1;  // ANDROPKG_GL_READBACK=1: for comparison
    if (readback < 0) readback = getenv("ANDROPKG_GL_READBACK") != NULL;
    if (readback || s->no_frames || t_ctx->gl < 3 || !W.postFrame || !W.takesFrames(s->window)) return false;
    @autoreleasepool {
        if (!s->pool) {
            NSDictionary *attrs = @{
                (id)kCVPixelBufferPixelFormatTypeKey : @(kCVPixelFormatType_32BGRA),
                (id)kCVPixelBufferWidthKey : @(s->w),
                (id)kCVPixelBufferHeightKey : @(s->h),
                (id)kCVPixelBufferIOSurfacePropertiesKey : @{},
                (id)kCVPixelBufferMetalCompatibilityKey : @YES,
                (id)kCVPixelBufferOpenGLESCompatibilityKey : @YES,
            };
            NSDictionary *pool = @{(id)kCVPixelBufferPoolMinimumBufferCountKey : @3};
            CVPixelBufferPoolCreate(NULL, (CFDictionaryRef)pool, (CFDictionaryRef)attrs, &s->pool);
        }
        GLsync *behind = &s->ahead[s->frame++ % AHEAD];
        if (*behind) {
            glClientWaitSync(*behind, GL_SYNC_FLUSH_COMMANDS_BIT, 1000000000ull);
            glDeleteSync(*behind);
            *behind = NULL;
        }
        CVPixelBufferRef pb = NULL;
        if (s->pool) CVPixelBufferPoolCreatePixelBuffer(NULL, s->pool, &pb);
        GLint draw = 0, read = 0;
        glGetIntegerv(GL_DRAW_FRAMEBUFFER_BINDING, &draw);
        glGetIntegerv(GL_READ_FRAMEBUFFER_BINDING, &read);
        Slot *f = pb ? slot_of(s, pb) : NULL;
        if (!f) {
            ndk_log(NDK_LOG_WARN, "EGL: frames of %dx%d are read back", s->w, s->h);
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, (GLuint)draw);
            if (pb) CVPixelBufferRelease(pb);
            s->no_frames = true;
            return false;
        }
        GLboolean scissor = glIsEnabled(GL_SCISSOR_TEST);
        GLint source = GL_COLOR_ATTACHMENT0;
        if (scissor) glDisable(GL_SCISSOR_TEST);
        glBindFramebuffer(GL_READ_FRAMEBUFFER, s->fbo);
        glGetIntegerv(GL_READ_BUFFER, &source);
        if (source != GL_COLOR_ATTACHMENT0) glReadBuffer(GL_COLOR_ATTACHMENT0);
        glBindFramebuffer(GL_DRAW_FRAMEBUFFER, f->fbo);
        glBlitFramebuffer(0, 0, s->w, s->h, 0, s->h, s->w, 0, GL_COLOR_BUFFER_BIT, GL_NEAREST);
        if (source != GL_COLOR_ATTACHMENT0) glReadBuffer((GLenum)source);
        glBindFramebuffer(GL_READ_FRAMEBUFFER, (GLuint)read);
        glBindFramebuffer(GL_DRAW_FRAMEBUFFER, (GLuint)draw);
        if (scissor) glEnable(GL_SCISSOR_TEST);
        *behind = glFenceSync(GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
        glFlush();
        W.postFrame(s->window, pb);
        CVPixelBufferRelease(pb);
    }
    return true;
}
#else
static bool share(Surface *s) { return false; }
#endif

// ANDROPKG_LOG_FRAMES: what a second's frames are spent on, on average and at most: the app's own work,
// handing the frame over, the wait for the screen.
static void log_swap(uint64_t begun, uint64_t shared) {
    static __thread uint64_t since, before, sum[3], most[3];
    static __thread int frames;
    uint64_t now = clock_gettime_nsec_np(CLOCK_UPTIME_RAW);
    uint64_t took[3] = {before ? begun - before : 0, shared - begun, now - shared};
    before = now;
    if (!since) since = now;
    for (int i = 0; i < 3; i++) {
        sum[i] += took[i];
        if (took[i] > most[i]) most[i] = took[i];
    }
    frames++;
    if (now - since < 1000000000ull) return;
    fprintf(stderr, "andropkg-gl: %d frames in %.2f s; app %.1f (%.1f) ms, swap %.1f (%.1f) ms, wait %.1f (%.1f) ms\n", frames,
            (now - since) / 1e9, sum[0] / 1e6 / frames, most[0] / 1e6, sum[1] / 1e6 / frames, most[1] / 1e6,
            sum[2] / 1e6 / frames, most[2] / 1e6);
    since = now;
    frames = 0;
    memset(sum, 0, sizeof sum);
    memset(most, 0, sizeof most);
}

NDK_EXPORT EGLBoolean bionic_eglSwapBuffers(EGLDisplay d, EGLSurface surface) {
    if (!dpy_ok(d)) return EGL_FALSE;
    Surface *s = (Surface *)surface;
    if (!s) return fail(EGL_BAD_SURFACE);
    if (!t_ctx || s != t_draw) return fail(EGL_BAD_SURFACE);
    if (!s->window) return EGL_TRUE;  // pbuffer, or a window already destroyed
    static int log_frames = -1;
    if (log_frames < 0) log_frames = getenv("ANDROPKG_LOG_FRAMES") != NULL;
    uint64_t begun = log_frames ? clock_gettime_nsec_np(CLOCK_UPTIME_RAW) : 0, shared = begun;
    if (s->fbo && !share(s)) present(s);
    if (log_frames) shared = clock_gettime_nsec_np(CLOCK_UPTIME_RAW);
    // The window may have been resized: the next frame is drawn at its new size.
    int nw = W.getWidth(s->window), nh = W.getHeight(s->window);
    if (nw != s->w || nh != s->h) {
        s->w = nw;
        s->h = nh;
        GLint prev_fb = 0;
        glGetIntegerv(GL_FRAMEBUFFER_BINDING, &prev_fb);
        ensure_fbo(s);
        glBindFramebuffer(GL_FRAMEBUFFER, (GLuint)prev_fb);
    }
    // Pace to the display like a real swap chain: games loop on eglSwapBuffers.
    if (s->interval > 0 && !s->consumer && W.pace) s->shown = W.pace(s->shown, s->interval);
    if (log_frames) log_swap(begun, shared);
    return EGL_TRUE;
}
NDK_EXPORT EGLBoolean bionic_eglSwapBuffersWithDamageKHR(EGLDisplay d, EGLSurface s, const EGLint *r, EGLint n) {
    return bionic_eglSwapBuffers(d, s);
}
NDK_EXPORT EGLBoolean bionic_eglSwapInterval(EGLDisplay d, EGLint interval) {
    if (!dpy_ok(d)) return EGL_FALSE;
    if (t_draw) t_draw->interval = interval < 0 ? 0 : interval;
    return EGL_TRUE;
}
NDK_EXPORT EGLBoolean bionic_eglPresentationTimeANDROID(EGLDisplay d, EGLSurface surface, EGLnsecsANDROID t) {
    if (!dpy_ok(d)) return EGL_FALSE;
    Surface *s = (Surface *)surface;
    if (!s) return fail(EGL_BAD_SURFACE);
    if (s->window && W.setTimestamp) W.setTimestamp(s->window, t);
    return EGL_TRUE;
}
NDK_EXPORT EGLBoolean bionic_eglWaitGL(void) { if (t_ctx) glFinish(); return EGL_TRUE; }
NDK_EXPORT EGLBoolean bionic_eglWaitClient(void) { return bionic_eglWaitGL(); }
NDK_EXPORT EGLBoolean bionic_eglWaitNative(EGLint engine) { return EGL_TRUE; }
NDK_EXPORT EGLBoolean bionic_eglReleaseThread(void) {
    make_platform_current(NULL);
    t_ctx = NULL;
    t_draw = t_read = NULL;
    return EGL_TRUE;
}
NDK_EXPORT EGLBoolean bionic_eglCopyBuffers(EGLDisplay d, EGLSurface s, EGLNativePixmapType p) {
    return fail(EGL_BAD_NATIVE_PIXMAP);
}
NDK_EXPORT EGLSurface bionic_eglCreatePbufferFromClientBuffer(EGLDisplay d, EGLenum type, EGLClientBuffer b,
                                                              EGLConfig c, const EGLint *a) {
    t_error = EGL_BAD_PARAMETER;
    return EGL_NO_SURFACE;
}
NDK_EXPORT EGLSurface bionic_eglCreatePixmapSurface(EGLDisplay d, EGLConfig c, EGLNativePixmapType p, const EGLint *a) {
    t_error = EGL_BAD_NATIVE_PIXMAP;
    return EGL_NO_SURFACE;
}
NDK_EXPORT EGLint bionic_eglDupNativeFenceFDANDROID(EGLDisplay d, EGLSyncKHR s) { return -1; }

// ---- fences (EGL_KHR_fence_sync, EGL 1.5): GL's own sync objects ---------------------------------
// They belong to a share group. A thread without a context of it may wait for one too (frame
// pacing libraries have a thread for that): it borrows a context made for waiting.
#define FENCE_COMPLETE 0x9117  // GL_SYNC_GPU_COMMANDS_COMPLETE
typedef struct {
    void *(*fence)(GLenum, GLbitfield);
    GLenum (*client_wait)(void *, GLbitfield, uint64_t);
    void (*wait)(void *, GLbitfield, uint64_t);
    void (*del)(void *);
} SyncGl;
static const SyncGl *sync_gl(int version) {
    static SyncGl core, apple;
    static dispatch_once_t once;
    dispatch_once(&once, ^{
        core = (SyncGl){ndk_gl_proc("glFenceSync"), ndk_gl_proc("glClientWaitSync"), ndk_gl_proc("glWaitSync"),
                        ndk_gl_proc("glDeleteSync")};
        apple = (SyncGl){ndk_gl_proc("glFenceSyncAPPLE"), ndk_gl_proc("glClientWaitSyncAPPLE"),
                         ndk_gl_proc("glWaitSyncAPPLE"), ndk_gl_proc("glDeleteSyncAPPLE")};
    });
    return version < 3 && apple.fence ? &apple : &core;  // (iOS: OpenGL ES 2 has them as an extension)
}

typedef struct Waiter {
#if TARGET_OS_IPHONE
    EAGLContext *gl;
#else
    CGLContextObj gl;
#endif
    pthread_mutex_t lock;  // one thread at a time has it
    _Atomic int refs;      // the context's and its fences'
} Waiter;
static void waiter_unref(Waiter *w) {
    if (!w || atomic_fetch_sub(&w->refs, 1) != 1) return;
#if TARGET_OS_IPHONE
    [w->gl release];
#else
    CGLDestroyContext(w->gl);
#endif
    pthread_mutex_destroy(&w->lock);
    free(w);
}

typedef struct {
    void *gl;
    const SyncGl *f;
    Waiter *waiter;
    _Atomic bool signaled;
} Fence;

static EGLSyncKHR fence_new(EGLDisplay d, EGLenum type) {
    if (!dpy_ok(d)) return EGL_NO_SYNC_KHR;
    if (type != EGL_SYNC_FENCE_KHR) { t_error = EGL_BAD_ATTRIBUTE; return EGL_NO_SYNC_KHR; }
    if (!t_ctx) { t_error = EGL_BAD_MATCH; return EGL_NO_SYNC_KHR; }
    if (!t_ctx->waiter) {
        Waiter *w = calloc(1, sizeof *w);
#if TARGET_OS_IPHONE
        w->gl = [[EAGLContext alloc] initWithAPI:t_ctx->eagl.API sharegroup:t_ctx->eagl.sharegroup];
#else
        CGLCreateContext(CGLGetPixelFormat(t_ctx->cgl), t_ctx->cgl, &w->gl);
#endif
        pthread_mutex_init(&w->lock, NULL);
        atomic_store(&w->refs, 1);
        t_ctx->waiter = w;
    }
    const SyncGl *f = sync_gl(t_ctx->gl);
    void *gl = f->fence ? f->fence(FENCE_COMPLETE, 0) : NULL;
    if (!gl) { t_error = EGL_BAD_ALLOC; return EGL_NO_SYNC_KHR; }
    glFlush();  // another thread's wait couldn't
    Fence *s = calloc(1, sizeof *s);
    s->gl = gl;
    s->f = f;
    s->waiter = t_ctx->waiter;
    atomic_fetch_add(&s->waiter->refs, 1);
    return (EGLSyncKHR)s;
}

// Runs with a context of the fence's group.
static void with_fence(Fence *s, void (^what)(void)) {
    Waiter *w = s->waiter;
#if TARGET_OS_IPHONE
    EAGLContext *mine = [EAGLContext currentContext];
    if (mine && mine.sharegroup == w->gl.sharegroup) return what();
    pthread_mutex_lock(&w->lock);
    [EAGLContext setCurrentContext:w->gl];
    what();
    [EAGLContext setCurrentContext:mine];
#else
    CGLContextObj mine = CGLGetCurrentContext();
    if (mine && CGLGetShareGroup(mine) == CGLGetShareGroup(w->gl)) return what();
    pthread_mutex_lock(&w->lock);
    CGLSetCurrentContext(w->gl);
    what();
    CGLSetCurrentContext(mine);
#endif
    pthread_mutex_unlock(&w->lock);
}

static EGLint fence_wait(Fence *s, uint64_t timeout) {
    __block GLenum r = 0x911A;  // GL_ALREADY_SIGNALED
    if (!s->signaled) with_fence(s, ^{ r = s->f->client_wait(s->gl, 1 /* flush */, timeout); });
    if (r == 0x911A || r == 0x911C /* GL_CONDITION_SATISFIED */) {
        s->signaled = true;
        return EGL_CONDITION_SATISFIED_KHR;
    }
    return r == 0x911B ? EGL_TIMEOUT_EXPIRED_KHR : EGL_FALSE;
}

NDK_EXPORT EGLSyncKHR bionic_eglCreateSyncKHR(EGLDisplay d, EGLenum type, const EGLint *a) { return fence_new(d, type); }
NDK_EXPORT EGLSync bionic_eglCreateSync(EGLDisplay d, EGLenum type, const EGLAttrib *a) { return fence_new(d, type); }
NDK_EXPORT EGLBoolean bionic_eglDestroySyncKHR(EGLDisplay d, EGLSyncKHR sync) {
    Fence *s = (Fence *)sync;
    if (!dpy_ok(d)) return EGL_FALSE;
    if (!s) return fail(EGL_BAD_PARAMETER);
    with_fence(s, ^{ s->f->del(s->gl); });
    waiter_unref(s->waiter);
    free(s);
    return EGL_TRUE;
}
NDK_EXPORT EGLBoolean bionic_eglDestroySync(EGLDisplay d, EGLSync s) { return bionic_eglDestroySyncKHR(d, s); }
NDK_EXPORT EGLint bionic_eglClientWaitSyncKHR(EGLDisplay d, EGLSyncKHR s, EGLint flags, EGLTimeKHR timeout) {
    if (!dpy_ok(d)) return EGL_FALSE;
    if (!s) return fail(EGL_BAD_PARAMETER);
    // (Apple's GL takes no endless wait: a long one, again and again.)
    if (timeout != EGL_FOREVER_KHR) return fence_wait((Fence *)s, timeout);
    EGLint r;
    while ((r = fence_wait((Fence *)s, 1000000000ull)) == EGL_TIMEOUT_EXPIRED_KHR) {}
    return r;
}
NDK_EXPORT EGLint bionic_eglClientWaitSync(EGLDisplay d, EGLSync s, EGLint flags, EGLTime timeout) {
    return bionic_eglClientWaitSyncKHR(d, s, flags, timeout);
}
NDK_EXPORT EGLint bionic_eglWaitSyncKHR(EGLDisplay d, EGLSyncKHR sync, EGLint flags) {
    Fence *s = (Fence *)sync;
    if (!dpy_ok(d)) return EGL_FALSE;
    if (!s) return fail(EGL_BAD_PARAMETER);
    if (!t_ctx) return fail(EGL_BAD_MATCH);
    if (!s->signaled) s->f->wait(s->gl, 0, ~0ull /* GL_TIMEOUT_IGNORED */);
    return EGL_TRUE;
}
NDK_EXPORT EGLBoolean bionic_eglWaitSync(EGLDisplay d, EGLSync s, EGLint flags) {
    return (EGLBoolean)bionic_eglWaitSyncKHR(d, s, flags);
}
static bool fence_attrib(EGLSyncKHR s, EGLint name, EGLAttrib *value) {
    switch (name) {
    case EGL_SYNC_TYPE_KHR: *value = EGL_SYNC_FENCE_KHR; return true;
    case EGL_SYNC_CONDITION_KHR: *value = EGL_SYNC_PRIOR_COMMANDS_COMPLETE_KHR; return true;
    case EGL_SYNC_STATUS_KHR:
        *value = fence_wait((Fence *)s, 0) == EGL_CONDITION_SATISFIED_KHR ? EGL_SIGNALED_KHR : EGL_UNSIGNALED_KHR;
        return true;
    }
    return false;
}
NDK_EXPORT EGLBoolean bionic_eglGetSyncAttribKHR(EGLDisplay d, EGLSyncKHR s, EGLint name, EGLint *value) {
    EGLAttrib v;
    if (!dpy_ok(d)) return EGL_FALSE;
    if (!s || !value) return fail(EGL_BAD_PARAMETER);
    if (!fence_attrib(s, name, &v)) return fail(EGL_BAD_ATTRIBUTE);
    *value = (EGLint)v;
    return EGL_TRUE;
}
NDK_EXPORT EGLBoolean bionic_eglGetSyncAttrib(EGLDisplay d, EGLSync s, EGLint name, EGLAttrib *value) {
    if (!dpy_ok(d)) return EGL_FALSE;
    if (!s || !value) return fail(EGL_BAD_PARAMETER);
    return fence_attrib(s, name, value) ? EGL_TRUE : fail(EGL_BAD_ATTRIBUTE);
}
NDK_EXPORT EGLBoolean bionic_eglBindTexImage(EGLDisplay d, EGLSurface s, EGLint b) { return fail(EGL_BAD_MATCH); }
NDK_EXPORT EGLBoolean bionic_eglReleaseTexImage(EGLDisplay d, EGLSurface s, EGLint b) { return fail(EGL_BAD_MATCH); }

// ---- images: AHardwareBuffers for textures (external.mm) ------------------------------------------
// (EGL_GL_TEXTURE_2D_KHR, another context's texture, would need textures to change their memory.)
typedef struct Image { AHardwareBuffer *buffer; } Image;
static EGLImageKHR image_new(EGLDisplay d, EGLenum target, EGLClientBuffer buffer) {
    if (!dpy_ok(d)) return EGL_NO_IMAGE_KHR;
    if (target != EGL_NATIVE_BUFFER_ANDROID || !buffer) {
        ndk_log(NDK_LOG_WARN, "EGL: no image of target 0x%x", target);
        t_error = EGL_BAD_PARAMETER;
        return EGL_NO_IMAGE_KHR;
    }
    Image *i = malloc(sizeof *i);
    i->buffer = (AHardwareBuffer *)buffer;
    AHardwareBuffer_acquire(i->buffer);
    return i;
}
NDK_EXPORT EGLImageKHR bionic_eglCreateImageKHR(EGLDisplay d, EGLContext c, EGLenum target, EGLClientBuffer buffer,
                                                const EGLint *attrs) {
    return image_new(d, target, buffer);
}
NDK_EXPORT EGLImage bionic_eglCreateImage(EGLDisplay d, EGLContext c, EGLenum target, EGLClientBuffer buffer,
                                          const EGLAttrib *attrs) {
    return image_new(d, target, buffer);
}
NDK_EXPORT EGLBoolean bionic_eglDestroyImageKHR(EGLDisplay d, EGLImageKHR image) {
    if (!dpy_ok(d)) return EGL_FALSE;
    if (!image) return fail(EGL_BAD_PARAMETER);
    external_images_flush();
    AHardwareBuffer_release(((Image *)image)->buffer);  // (textures made of it keep the buffer)
    free(image);
    return EGL_TRUE;
}
NDK_EXPORT EGLBoolean bionic_eglDestroyImage(EGLDisplay d, EGLImage image) { return bionic_eglDestroyImageKHR(d, image); }
NDK_EXPORT EGLClientBuffer bionic_eglGetNativeClientBufferANDROID(const AHardwareBuffer *b) {
    if (!b) t_error = EGL_BAD_PARAMETER;
    return (EGLClientBuffer)b;
}
NDK_EXPORT EGLClientBuffer bionic_eglCreateNativeClientBufferANDROID(const EGLint *attrs) {
    t_error = EGL_BAD_PARAMETER;
    return NULL;
}
NDK_EXPORT void bionic_glEGLImageTargetTexture2DOES(GLenum target, void *image) {
    if (!image || !external_image_target(target, ((Image *)image)->buffer)) gl_error(GL_INVALID_OPERATION);
}
NDK_EXPORT void bionic_glEGLImageTargetTexStorageEXT(GLenum target, void *image, const GLint *attrs) {
    bionic_glEGLImageTargetTexture2DOES(target, image);
}
NDK_EXPORT void bionic_glEGLImageTargetRenderbufferStorageOES(GLenum target, void *image) {
    ndk_log(NDK_LOG_WARN, "GLES: no renderbuffer in the memory of an EGL image (a texture works)");
    gl_error(GL_INVALID_OPERATION);
}
#if !TARGET_OS_IPHONE
NDK_EXPORT void bionic_glFlush(void) { external_images_flush(); glFlush(); }
NDK_EXPORT void bionic_glFinish(void) { glFinish(); external_images_flush(); }
#endif

NDK_EXPORT void *bionic_eglGetProcAddress(const char *name) {
    if (!name) return NULL;
    void *p = andropkg_gl_symbol(name);  // our wrappers (bionic_gl*, bionic_egl*) first
    if (!p && strncmp(name, "gl", 2) == 0) p = ndk_gl_proc(name);
#if TARGET_OS_IPHONE
    // The ES 2 extensions that became part of ES 3, by their old names.
    static const char *const kSuffixes[] = {"OES", "EXT", "ANGLE", "NV", "KHR", "ARM"};
    size_t n = strlen(name);
    for (size_t i = 0; !p && i < sizeof kSuffixes / sizeof *kSuffixes; i++) {
        size_t k = strlen(kSuffixes[i]);
        char core[96];
        if (strncmp(name, "gl", 2) != 0 || n <= k + 2 || n - k >= sizeof core || strcmp(name + n - k, kSuffixes[i]) != 0) continue;
        memcpy(core, name, n - k);
        core[n - k] = 0;
        p = andropkg_gl_symbol(core);
        if (!p) p = ndk_gl_proc(core);
    }
#endif
    return p;
}

// ---- framebuffer 0 is the current surface ------------------------------------------------------
NDK_EXPORT void bionic_glBindFramebuffer(GLenum target, GLuint fb) {
    if (fb == 0 && t_draw) {
        if (!t_draw->fbo || t_draw->fbo_ctx != t_ctx) ensure_fbo(t_draw);
        fb = t_draw->fbo;
    }
    glBindFramebuffer(target, fb);
}
NDK_EXPORT void bionic_glBindFramebufferOES(GLenum target, GLuint fb) { bionic_glBindFramebuffer(target, fb); }

#if TARGET_OS_IPHONE
// GL_COLOR/GL_DEPTH/GL_STENCIL name the default framebuffer's attachments.
static void map_default_attachments(GLsizei n, const GLenum *in, GLenum *out) {
    GLint fb = 0;
    glGetIntegerv(GL_FRAMEBUFFER_BINDING, &fb);
    bool ours = t_draw && (GLuint)fb == t_draw->fbo;
    for (GLsizei i = 0; i < n; i++) {
        GLenum a = in[i];
        if (ours && a == 0x1800) a = GL_COLOR_ATTACHMENT0;
        if (ours && a == 0x1801) a = GL_DEPTH_ATTACHMENT;
        if (ours && a == 0x1802) a = GL_STENCIL_ATTACHMENT;
        out[i] = a;
    }
}
NDK_EXPORT void bionic_glInvalidateFramebuffer(GLenum target, GLsizei n, const GLenum *att) {
    GLenum m[8];
    if (n > 8) return;
    map_default_attachments(n, att, m);
    if (t_ctx && t_ctx->gl >= 3) glInvalidateFramebuffer(target, n, m);
    else glDiscardFramebufferEXT(target, n, m);
}
NDK_EXPORT void bionic_glDiscardFramebufferEXT(GLenum target, GLsizei n, const GLenum *att) {
    GLenum m[8];
    if (n > 8) return;
    map_default_attachments(n, att, m);
    glDiscardFramebufferEXT(target, n, m);
}

NDK_EXPORT void bionic_glInvalidateSubFramebuffer(GLenum target, GLsizei n, const GLenum *att, GLint x, GLint y,
                                                  GLsizei w, GLsizei h) {
    GLenum m[8];
    if (n > 8) return;
    map_default_attachments(n, att, m);
    glInvalidateSubFramebuffer(target, n, m, x, y, w, h);
}
// GL_BACK: framebuffer 0's color buffer.
static GLenum map_back(GLenum buffer) {
    GLint fb = 0;
    if (buffer != GL_BACK) return buffer;
    glGetIntegerv(GL_FRAMEBUFFER_BINDING, &fb);
    return t_draw && (GLuint)fb == t_draw->fbo ? GL_COLOR_ATTACHMENT0 : buffer;
}
NDK_EXPORT void bionic_glDrawBuffers(GLsizei n, const GLenum *buffers) {
    GLenum one;
    if (n == 1 && buffers) {
        one = map_back(buffers[0]);
        buffers = &one;
    }
    glDrawBuffers(n, buffers);
}
NDK_EXPORT void bionic_glReadBuffer(GLenum buffer) {
    GLint fb = 0;
    glGetIntegerv(GL_READ_FRAMEBUFFER_BINDING, &fb);
    if (buffer == GL_BACK && t_draw && (GLuint)fb == t_draw->fbo) buffer = GL_COLOR_ATTACHMENT0;
    glReadBuffer(buffer);
}

// AAPCS64 gives every stack argument an 8-byte slot; Darwin packs them by size. Entry points
// with 4-byte arguments past the eighth one take them as 64-bit slots here.
NDK_EXPORT void bionic_glBlitFramebuffer(GLint sx0, GLint sy0, GLint sx1, GLint sy1, GLint dx0, GLint dy0, GLint dx1,
                                         GLint dy1, uint64_t mask, uint64_t filter) {
    glBlitFramebuffer(sx0, sy0, sx1, sy1, dx0, dy0, dx1, dy1, (GLbitfield)mask, (GLenum)filter);
}
NDK_EXPORT void bionic_glTexSubImage3D(GLenum target, GLint level, GLint x, GLint y, GLint z, GLsizei w, GLsizei h,
                                       GLsizei d, uint64_t format, uint64_t type, const void *pixels) {
    glTexSubImage3D(target, level, x, y, z, w, h, d, (GLenum)format, (GLenum)type, pixels);
}
NDK_EXPORT void bionic_glCompressedTexSubImage3D(GLenum target, GLint level, GLint x, GLint y, GLint z, GLsizei w,
                                                 GLsizei h, GLsizei d, uint64_t format, uint64_t size,
                                                 const void *data) {
    glCompressedTexSubImage3D(target, level, x, y, z, w, h, d, (GLenum)format, (GLsizei)size, data);
}
#else
// ---- macOS: GLES 2.0 on OpenGL 2.1 -------------------------------------------------------------
NDK_EXPORT const GLubyte *bionic_glGetString(GLenum name) {
    switch (name) {
    case GL_VERSION: return (const GLubyte *)"OpenGL ES 2.0 (andropkg on OpenGL 2.1)";
    case GL_SHADING_LANGUAGE_VERSION: return (const GLubyte *)"OpenGL ES GLSL ES 1.00";
    case GL_EXTENSIONS:
        return (const GLubyte *)"GL_OES_vertex_array_object GL_OES_standard_derivatives GL_OES_texture_npot "
                                "GL_OES_depth24 GL_OES_packed_depth_stencil GL_OES_rgb8_rgba8 "
                                "GL_OES_element_index_uint GL_EXT_texture_format_BGRA8888 "
                                "GL_OES_EGL_image_external GL_OES_EGL_image_external_essl3 GL_OES_EGL_image";
    }
    return glGetString(name);
}
NDK_EXPORT void bionic_glGetIntegerv(GLenum name, GLint *v) {
    if (external_get_integer(name, v)) return;
    switch (name) {
    case 0x8DFB: glGetIntegerv(GL_MAX_VERTEX_UNIFORM_COMPONENTS, v); *v /= 4; return;   // MAX_VERTEX_UNIFORM_VECTORS
    case 0x8DFD: glGetIntegerv(GL_MAX_FRAGMENT_UNIFORM_COMPONENTS, v); *v /= 4; return; // MAX_FRAGMENT_UNIFORM_VECTORS
    case 0x8DFC: glGetIntegerv(GL_MAX_VARYING_FLOATS, v); *v /= 4; return;              // MAX_VARYING_VECTORS
    case 0x8DFA: *v = 1; return;                                                        // SHADER_COMPILER
    case 0x8DF9: *v = 0; return;                                                        // NUM_SHADER_BINARY_FORMATS
    case 0x8B9A: *v = GL_UNSIGNED_BYTE; return;  // IMPLEMENTATION_COLOR_READ_TYPE
    case 0x8B9B: *v = GL_RGBA; return;           // IMPLEMENTATION_COLOR_READ_FORMAT
    }
    glGetIntegerv(name, v);
}
NDK_EXPORT void bionic_glClearDepthf(GLfloat d) { glClearDepth(d); }
NDK_EXPORT void bionic_glDepthRangef(GLfloat n, GLfloat f) { glDepthRange(n, f); }
NDK_EXPORT void bionic_glReleaseShaderCompiler(void) {}
NDK_EXPORT void bionic_glShaderBinary(GLsizei n, const GLuint *s, GLenum fmt, const void *b, GLsizei len) {}
NDK_EXPORT void bionic_glGetShaderPrecisionFormat(GLenum shader, GLenum type, GLint *range, GLint *precision) {
    bool is_float = type <= 0x8DF5;  // LOW_FLOAT..HIGH_FLOAT
    range[0] = range[1] = is_float ? 127 : 31;
    *precision = is_float ? 23 : 0;
}
NDK_EXPORT void bionic_glGenVertexArraysOES(GLsizei n, GLuint *a) { glGenVertexArraysAPPLE(n, a); }
NDK_EXPORT void bionic_glBindVertexArrayOES(GLuint a) { glBindVertexArrayAPPLE(a); }
NDK_EXPORT void bionic_glDeleteVertexArraysOES(GLsizei n, const GLuint *a) { glDeleteVertexArraysAPPLE(n, a); }
NDK_EXPORT GLboolean bionic_glIsVertexArrayOES(GLuint a) { return glIsVertexArrayAPPLE(a); }
NDK_EXPORT void bionic_glTexImage2D(GLenum t, GLint l, GLint ifmt, GLsizei w, GLsizei h, GLint b, GLenum fmt,
                                    GLenum type, const void *p) {
    if (ifmt == GL_BGRA) ifmt = GL_RGBA;  // EXT_texture_format_BGRA8888: BGRA internal format
    glTexImage2D(t, l, ifmt, w, h, b, fmt, type, p);
}

// GLSL ES 1.00 -> GLSL 1.20: the version line, precision statements and the ES-only
// extension directives go; precision qualifiers become empty macros.
static bool is_ident(char c) { return c == '_' || (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9'); }
NDK_EXPORT void bionic_glShaderSource(GLuint shader, GLsizei count, const GLchar *const *strings, const GLint *lengths) {
    size_t total = 0;
    for (GLsizei i = 0; i < count; i++) total += lengths && lengths[i] >= 0 ? (size_t)lengths[i] : strlen(strings[i]);
    char *src = malloc(total + 1), *p = src;
    for (GLsizei i = 0; i < count; i++) {
        size_t n = lengths && lengths[i] >= 0 ? (size_t)lengths[i] : strlen(strings[i]);
        memcpy(p, strings[i], n);
        p += n;
    }
    *p = 0;
    external_shader_source(shader, src);
    if (strstr(src, "#version 300") || strstr(src, "#version 310") || strstr(src, "#version 320"))
        ndk_log(NDK_LOG_WARN, "GLES: GLSL ES 3.x shader on the macOS GLES 2.0 stand-in");
    static const char kHeader[] = "#version 120\n#define lowp\n#define mediump\n#define highp\n";
    char *out = malloc(sizeof kHeader + total + 1), *o = out;
    memcpy(o, kHeader, sizeof kHeader - 1);
    o += sizeof kHeader - 1;
    for (char *line = src; *line;) {
        char *end = strchr(line, '\n');
        size_t len = end ? (size_t)(end - line + 1) : strlen(line);
        const char *t = line;
        while (*t == ' ' || *t == '\t') t++;
        bool drop = strncmp(t, "#version", 8) == 0 ||
                    (strncmp(t, "#extension", 10) == 0 && strstr(t, "GL_OES_standard_derivatives") &&
                     (!end || strstr(t, "GL_OES_standard_derivatives") < end));
        if (!drop) {
            // "precision <qualifier> <type>;" statements (anywhere in the line)
            for (size_t i = 0; i < len; i++) {
                if (strncmp(line + i, "precision", 9) == 0 && (i == 0 || !is_ident(line[i - 1])) &&
                    !is_ident(line[i + 9])) {
                    char *semi = memchr(line + i, ';', len - i);
                    if (semi) {
                        memset(line + i, ' ', (size_t)(semi - (line + i)) + 1);
                        i = (size_t)(semi - line);
                    }
                }
            }
            memcpy(o, line, len);
            o += len;
        }
        line += len;
    }
    *o = 0;
    const GLchar *one = out;
    glShaderSource(shader, 1, &one, NULL);
    free(src);
    free(out);
}
#endif
