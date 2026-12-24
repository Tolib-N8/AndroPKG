// AHardwareBuffers from native code, and as the textures of OpenGL (EGL images): what camera
// effects, video editors and Flutter's plugins do. Each function returns one line for the log.
#define _GNU_SOURCE 1
#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES2/gl2.h>
#include <GLES2/gl2ext.h>
#include <android/bitmap.h>
#include <android/hardware_buffer.h>
#include <android/hardware_buffer_jni.h>
#include <android/native_window_jni.h>
#include <jni.h>
#include <stdbool.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <time.h>
#include <unistd.h>

static char g_out[2048];
#define SAY(...) snprintf(g_out + strlen(g_out), sizeof g_out - strlen(g_out), __VA_ARGS__)
#define BEGIN g_out[0] = 0
#define END return (*env)->NewStringUTF(env, g_out)
#define F(name) JNICALL Java_dev_andropkg_test_frames_MainActivity_##name

#define CPU (AHARDWAREBUFFER_USAGE_CPU_READ_OFTEN | AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN)
#define GPU (AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE | AHARDWAREBUFFER_USAGE_GPU_FRAMEBUFFER)

static AHardwareBuffer* make(uint32_t w, uint32_t h, uint32_t format, uint64_t usage, uint32_t* stride) {
    AHardwareBuffer_Desc d = {.width = w, .height = h, .layers = 1, .format = format, .usage = usage};
    AHardwareBuffer* b = NULL;
    if (AHardwareBuffer_allocate(&d, &b) != 0) return NULL;
    AHardwareBuffer_describe(b, &d);
    if (stride) *stride = d.stride;
    return b;
}

// Every pixel `rgba` (as it lies in memory: R first).
static int fill(AHardwareBuffer* b, uint32_t rgba) {
    AHardwareBuffer_Desc d;
    AHardwareBuffer_describe(b, &d);
    uint32_t* p = NULL;
    if (AHardwareBuffer_lock(b, AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN, -1, NULL, (void**)&p) != 0) return -1;
    for (uint32_t y = 0; y < d.height; y++)
        for (uint32_t x = 0; x < d.width; x++) p[y * d.stride + x] = rgba;
    return AHardwareBuffer_unlock(b, NULL);
}

static uint32_t pixel(AHardwareBuffer* b, uint32_t x, uint32_t y) {
    AHardwareBuffer_Desc d;
    AHardwareBuffer_describe(b, &d);
    uint32_t* p = NULL;
    if (AHardwareBuffer_lock(b, AHARDWAREBUFFER_USAGE_CPU_READ_OFTEN, -1, NULL, (void**)&p) != 0) return 0xdeadbeef;
    uint32_t v = p[y * d.stride + x];
    AHardwareBuffer_unlock(b, NULL);
    return __builtin_bswap32(v);  // (printed as RRGGBBAA)
}

JNIEXPORT jstring F(buffers)(JNIEnv* env, jclass c) {
    BEGIN;
    uint32_t stride = 0;
    AHardwareBuffer* b = make(33, 20, AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM, CPU | GPU, &stride);
    uint64_t id = 0, id2 = 0;
    AHardwareBuffer_getId(b, &id);
    SAY("allocated=%d stride=%d fill=%d pixel=%08x", b != NULL, stride >= 33, fill(b, 0xff102030), pixel(b, 32, 19));
    int32_t bpp = 0, bps = 0;
    void* p = NULL;
    int r = AHardwareBuffer_lockAndGetInfo(b, AHARDWAREBUFFER_USAGE_CPU_READ_OFTEN, -1, NULL, &p, &bpp, &bps);
    SAY(" info=%d:%d:%d", r, bpp, bps == (int)stride * 4);
    AHardwareBuffer_unlock(b, NULL);

    int pair[2];
    socketpair(AF_UNIX, SOCK_SEQPACKET, 0, pair);
    AHardwareBuffer* got = NULL;
    int sent = AHardwareBuffer_sendHandleToUnixSocket(b, pair[0]);
    int received = AHardwareBuffer_recvHandleFromUnixSocket(pair[1], &got);
    if (got) AHardwareBuffer_getId(got, &id2);
    SAY(" socket=%d:%d same=%d pixel=%08x", sent, received, id == id2, got ? pixel(got, 1, 1) : 0);
    close(pair[0]);
    close(pair[1]);
    AHardwareBuffer_release(b);
    SAY(" kept=%08x", got ? pixel(got, 2, 2) : 0);

    // Packets, a descriptor in one of them, and the end.
    int fds[2], other = -1;
    char text[16] = "", control[CMSG_SPACE(sizeof(int))] = {0};
    socketpair(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0, pair);
    pipe(fds);
    struct iovec io = {"hello", 5};
    struct msghdr m = {.msg_iov = &io, .msg_iovlen = 1, .msg_control = control, .msg_controllen = sizeof control};
    struct cmsghdr* cm = CMSG_FIRSTHDR(&m);
    cm->cmsg_len = CMSG_LEN(sizeof(int));
    cm->cmsg_level = SOL_SOCKET;
    cm->cmsg_type = SCM_RIGHTS;
    memcpy(CMSG_DATA(cm), &fds[1], sizeof(int));
    int out = (int)sendmsg(pair[0], &m, 0);
    send(pair[0], "again", 5, 0);
    memset(control, 0, sizeof control);
    io = (struct iovec){text, sizeof text - 1};
    m = (struct msghdr){.msg_iov = &io, .msg_iovlen = 1, .msg_control = control, .msg_controllen = sizeof control};
    int in = (int)recvmsg(pair[1], &m, 0);
    if ((cm = CMSG_FIRSTHDR(&m)) && cm->cmsg_type == SCM_RIGHTS) memcpy(&other, CMSG_DATA(cm), sizeof(int));
    close(fds[1]);
    write(other, "x", 1);
    char x = 0;
    read(fds[0], &x, 1);
    int second = (int)recv(pair[1], text + 8, 7, 0);
    close(pair[0]);
    int end = (int)recv(pair[1], text + 8, 7, 0);
    SAY(" packets=%d:%d:%s:%d:%d descriptor=%c", out, in, text, second, end, x);
    close(pair[1]);
    close(fds[0]);
    close(other);
    if (got) AHardwareBuffer_release(got);

    AHardwareBuffer* y = make(16, 16, AHARDWAREBUFFER_FORMAT_Y8Cb8Cr8_420, CPU, NULL);
    AHardwareBuffer_Planes planes;
    memset(&planes, 0, sizeof planes);
    if (y && AHardwareBuffer_lockPlanes(y, CPU, -1, NULL, &planes) == 0) {
        SAY(" yuv=%u strides=%d:%u:%u chroma=%d", planes.planeCount, planes.planes[0].rowStride >= 16,
            planes.planes[0].pixelStride, planes.planes[1].pixelStride,
            (int)((char*)planes.planes[2].data - (char*)planes.planes[1].data));
        AHardwareBuffer_unlock(y, NULL);
    }
    if (y) AHardwareBuffer_release(y);

    AHardwareBuffer* blob = make(1000, 1, AHARDWAREBUFFER_FORMAT_BLOB, CPU, NULL);
    char* bytes = NULL;
    if (blob && AHardwareBuffer_lock(blob, CPU, -1, NULL, (void**)&bytes) == 0) {
        memset(bytes, 7, 1000);
        AHardwareBuffer_unlock(blob, NULL);
        SAY(" blob=ok");
    }
    if (blob) AHardwareBuffer_release(blob);
    AHardwareBuffer_Desc none = {.width = 0, .height = 1, .layers = 1, .format = 1, .usage = CPU};
    AHardwareBuffer* bad = NULL;
    AHardwareBuffer_Desc fine = {.width = 8, .height = 8, .layers = 1, .format = 1, .usage = CPU | GPU};
    SAY(" empty=%d supported=%d", AHardwareBuffer_allocate(&none, &bad) != 0, AHardwareBuffer_isSupported(&fine));
    END;
}

JNIEXPORT void F(paint)(JNIEnv* env, jclass c, jobject buffer, jint argb) {
    uint32_t a = (uint32_t)argb;
    fill(AHardwareBuffer_fromHardwareBuffer(env, buffer),
         (a & 0xff00ff00) | ((a >> 16) & 0xff) | ((a & 0xff) << 16));
}

JNIEXPORT jint F(pixel)(JNIEnv* env, jclass c, jobject buffer, jint x, jint y) {
    uint32_t v = pixel(AHardwareBuffer_fromHardwareBuffer(env, buffer), (uint32_t)x, (uint32_t)y);  // RRGGBBAA
    return (jint)((v >> 8) | (v << 24));
}

JNIEXPORT jobject F(make)(JNIEnv* env, jclass c, jint argb) {
    AHardwareBuffer* b = make(40, 30, AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM, CPU | GPU, NULL);
    jobject o = AHardwareBuffer_toHardwareBuffer(env, b);
    Java_dev_andropkg_test_frames_MainActivity_paint(env, c, o, argb);
    AHardwareBuffer_release(b);
    return o;
}

JNIEXPORT jstring F(bitmap)(JNIEnv* env, jclass c, jobject bitmap) {
    BEGIN;
    AHardwareBuffer* b = NULL;
    int r = AndroidBitmap_getHardwareBuffer(env, bitmap, &b);
    SAY("%d", r);
    if (b) {
        SAY(" %08x", pixel(b, 3, 3));
        AHardwareBuffer_release(b);
    }
    END;
}

// ---- EGL images ---------------------------------------------------------------------------------

static const char kVertex[] =
    "attribute vec2 p; varying vec2 t; void main() { t = p * 0.5 + 0.5; gl_Position = vec4(p, 0.0, 1.0); }";
static const char kFragment[] =
    "precision mediump float; varying vec2 t; uniform sampler2D s; void main() { gl_FragColor = texture2D(s, t); }";
static const char kExternal[] =
    "#extension GL_OES_EGL_image_external : require\n"
    "precision mediump float; varying vec2 t; uniform samplerExternalOES s;\n"
    "void main() { gl_FragColor = texture2D(s, t); }";

static GLuint shader(GLenum type, const char* text) {
    GLuint s = glCreateShader(type);
    glShaderSource(s, 1, &text, NULL);
    glCompileShader(s);
    GLint ok = 0;
    glGetShaderiv(s, GL_COMPILE_STATUS, &ok);
    if (!ok) {
        char log[256] = "";
        glGetShaderInfoLog(s, sizeof log, NULL, log);
        SAY(" shader: %s", log);
    }
    return s;
}

static GLuint program(const char* fragment) {
    GLuint p = glCreateProgram();
    glAttachShader(p, shader(GL_VERTEX_SHADER, kVertex));
    glAttachShader(p, shader(GL_FRAGMENT_SHADER, fragment));
    glBindAttribLocation(p, 0, "p");
    glLinkProgram(p);
    return p;
}

static void quad(GLuint prog) {
    static const GLfloat kQuad[] = {-1, -1, 1, -1, -1, 1, 1, 1};
    glUseProgram(prog);
    glUniform1i(glGetUniformLocation(prog, "s"), 0);
    glBindBuffer(GL_ARRAY_BUFFER, 0);
    glEnableVertexAttribArray(0);
    glVertexAttribPointer(0, 2, GL_FLOAT, GL_FALSE, 0, kQuad);
    glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
}

// ---- OpenGL ES 2 as games for Android use it: textures of any size, compressed as ETC1, with
// half floats; the extensions of ES 2 under their own names ------------------------------------------

static EGLDisplay g_display;
static EGLContext g_context;
static EGLSurface g_surface;
static void begin_gl(int version) {
    g_display = eglGetDisplay(EGL_DEFAULT_DISPLAY);
    eglInitialize(g_display, NULL, NULL);
    const EGLint cfg[] = {EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8, EGL_ALPHA_SIZE, 8,
                          EGL_RENDERABLE_TYPE, EGL_OPENGL_ES2_BIT, EGL_SURFACE_TYPE, EGL_PBUFFER_BIT, EGL_NONE};
    EGLConfig config;
    EGLint n = 0;
    eglChooseConfig(g_display, cfg, &config, 1, &n);
    const EGLint ver[] = {EGL_CONTEXT_CLIENT_VERSION, version, EGL_NONE};
    g_context = eglCreateContext(g_display, config, EGL_NO_CONTEXT, ver);
    const EGLint size[] = {EGL_WIDTH, 16, EGL_HEIGHT, 16, EGL_NONE};
    g_surface = eglCreatePbufferSurface(g_display, config, size);
    if (!eglMakeCurrent(g_display, g_surface, g_surface, g_context)) SAY(" makeCurrent failed");
}
static void end_gl(void) {
    eglMakeCurrent(g_display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
    eglDestroyContext(g_display, g_context);
    eglDestroySurface(g_display, g_surface);
}
static uint32_t shown(void) {  // the middle of framebuffer 0, as RRGGBBAA
    uint32_t v = 0;
    glReadPixels(8, 8, 1, 1, GL_RGBA, GL_UNSIGNED_BYTE, &v);
    return __builtin_bswap32(v);
}
static bool has(const char* name) {
    const char* all = (const char*)glGetString(GL_EXTENSIONS);
    size_t n = strlen(name);
    for (const char* p = all; (p = strstr(p, name)); p += n)
        if ((p == all || p[-1] == ' ') && (p[n] == ' ' || p[n] == 0)) return true;
    return false;
}

JNIEXPORT jstring F(es2)(JNIEnv* env, jclass c) {
    BEGIN;
    begin_gl(2);
    const char* version = (const char*)glGetString(GL_VERSION);
    EGLint asked = 0;
    eglQueryContext(g_display, g_context, EGL_CONTEXT_CLIENT_VERSION, &asked);
    SAY("es=%d asked=%d", strncmp(version, "OpenGL ES ", 10) == 0 ? version[10] - '0' : 0, asked);
    GLuint plain = program(kFragment), tex;
    glClearColor(0, 0, 0, 1);

    uint32_t* pixels = malloc(30 * 21 * 4);  // no powers of two, repeated, with mipmaps
    for (int i = 0; i < 30 * 21; i++) pixels[i] = 0xff3366ccu;
    glGenTextures(1, &tex);
    glBindTexture(GL_TEXTURE_2D, tex);
    glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA, 30, 21, 0, GL_RGBA, GL_UNSIGNED_BYTE, pixels);
    glGenerateMipmap(GL_TEXTURE_2D);
    free(pixels);
    glClear(GL_COLOR_BUFFER_BIT);
    quad(plain);
    SAY(" npot=%d:%08x", has("GL_OES_texture_npot"), shown());

    if (has("GL_OES_compressed_ETC1_RGB8_texture")) {
        const uint8_t block[8] = {0xaa, 0x55, 0x11, 0, 0, 0, 0, 0};  // (each a little lighter: +2)
        GLint formats[256], n = 0;
        glGetIntegerv(GL_NUM_COMPRESSED_TEXTURE_FORMATS, &n);
        if (n <= 256) glGetIntegerv(GL_COMPRESSED_TEXTURE_FORMATS, formats);
        int listed = 0;
        for (int i = 0; i < n && n <= 256; i++) listed |= formats[i] == GL_ETC1_RGB8_OES;
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
        glCompressedTexImage2D(GL_TEXTURE_2D, 0, GL_ETC1_RGB8_OES, 4, 4, 0, 8, block);
        glClear(GL_COLOR_BUFFER_BIT);
        quad(plain);
        SAY(" etc1=%d:%08x", listed, shown());
    }
    if (has("GL_OES_texture_half_float")) {
        const uint16_t half[4] = {0x3800, 0x3c00, 0, 0x3c00};  // 0.5, 1, 0, 1
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
        glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA, 1, 1, 0, GL_RGBA, GL_HALF_FLOAT_OES, half);
        glClear(GL_COLOR_BUFFER_BIT);
        quad(plain);
        SAY(" half=%08x", shown());
    }
    const uint8_t gray = 0x80;
    glTexImage2D(GL_TEXTURE_2D, 0, GL_LUMINANCE, 1, 1, 0, GL_LUMINANCE, GL_UNSIGNED_BYTE, &gray);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
    glClear(GL_COLOR_BUFFER_BIT);
    quad(plain);
    SAY(" gray=%08x", shown());
    const uint32_t bgra = 0xffcc6633u;  // B, G, R, A
    glTexImage2D(GL_TEXTURE_2D, 0, GL_BGRA_EXT, 1, 1, 0, GL_BGRA_EXT, GL_UNSIGNED_BYTE, &bgra);
    glClear(GL_COLOR_BUFFER_BIT);
    quad(plain);
    SAY(" bgra=%d:%08x", has("GL_EXT_texture_format_BGRA8888"), shown());

    PFNGLGENVERTEXARRAYSOESPROC gen = (PFNGLGENVERTEXARRAYSOESPROC)eglGetProcAddress("glGenVertexArraysOES");
    PFNGLBINDVERTEXARRAYOESPROC bind = (PFNGLBINDVERTEXARRAYOESPROC)eglGetProcAddress("glBindVertexArrayOES");
    GLuint vao = 0;
    if (has("GL_OES_vertex_array_object") && gen && bind) {
        gen(1, &vao);
        bind(vao);
        bind(0);
    }
    GLuint derivatives = program(
        "#extension GL_OES_standard_derivatives : enable\n"
        "precision mediump float; varying vec2 t;\n"
        "void main() { gl_FragColor = vec4(dFdx(t.x) * 8.0, fwidth(t.x) * 8.0, 0.0, 1.0); }");
    glClear(GL_COLOR_BUFFER_BIT);
    quad(derivatives);
    uint32_t v = shown();  // (t.x goes up by 1/16 a pixel)
    SAY(" vao=%d derivatives=%d error=%x", vao != 0, (v >> 24) >= 0x7e && (v >> 24) <= 0x82, glGetError());
    end_gl();
    END;
}

// Frames drawn into a surface: red above, blue below and half transparent.
JNIEXPORT jstring F(draw)(JNIEnv* env, jclass c, jobject jsurface, jint frames) {
    BEGIN;
    ANativeWindow* window = ANativeWindow_fromSurface(env, jsurface);
    begin_gl(2);
    eglMakeCurrent(g_display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
    const EGLint cfg[] = {EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8, EGL_ALPHA_SIZE, 8,
                          EGL_RENDERABLE_TYPE, EGL_OPENGL_ES2_BIT, EGL_SURFACE_TYPE, EGL_WINDOW_BIT, EGL_NONE};
    EGLConfig config;
    EGLint n = 0, w = 0, h = 0;
    eglChooseConfig(g_display, cfg, &config, 1, &n);
    EGLSurface surface = eglCreateWindowSurface(g_display, config, window, NULL);
    if (!eglMakeCurrent(g_display, surface, surface, g_context)) SAY("makeCurrent failed %x ", eglGetError());
    eglQuerySurface(g_display, surface, EGL_WIDTH, &w);
    eglQuerySurface(g_display, surface, EGL_HEIGHT, &h);
    eglSwapInterval(g_display, 0);
    struct timespec from, to;
    clock_gettime(CLOCK_MONOTONIC, &from);
    bool swapped = true;
    for (int i = 0; i < frames; i++) {
        glDisable(GL_SCISSOR_TEST);
        glClearColor(1, 0, 0, 1);
        glClear(GL_COLOR_BUFFER_BIT);
        glEnable(GL_SCISSOR_TEST);
        glScissor(0, 0, w, h / 2);  // (from the bottom)
        glClearColor(0, 0, 0.5f, 0.5f);
        glClear(GL_COLOR_BUFFER_BIT);
        swapped &= eglSwapBuffers(g_display, surface) == EGL_TRUE;
    }
    glFinish();
    clock_gettime(CLOCK_MONOTONIC, &to);
    double s = (double)(to.tv_sec - from.tv_sec) + (double)(to.tv_nsec - from.tv_nsec) * 1e-9;
    SAY("%dx%d swapped=%d error=%x", w, h, swapped, glGetError());
    if (frames > 50) SAY(" fps=%.0f", frames / s);
    eglMakeCurrent(g_display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
    eglDestroySurface(g_display, surface);
    end_gl();
    ANativeWindow_release(window);
    END;
}

JNIEXPORT jstring F(images)(JNIEnv* env, jclass c, jobject jsource, jint version) {
    BEGIN;
    begin_gl(version);
    EGLDisplay d = g_display;
    const char* ext = eglQueryString(d, EGL_EXTENSIONS);
    SAY("egl=%d%d%d", strstr(ext, "EGL_KHR_image_base") != NULL, strstr(ext, "EGL_ANDROID_image_native_buffer") != NULL,
        strstr(ext, "EGL_ANDROID_get_native_client_buffer") != NULL);
    PFNEGLGETNATIVECLIENTBUFFERANDROIDPROC client =
        (PFNEGLGETNATIVECLIENTBUFFERANDROIDPROC)eglGetProcAddress("eglGetNativeClientBufferANDROID");
    PFNEGLCREATEIMAGEKHRPROC create = (PFNEGLCREATEIMAGEKHRPROC)eglGetProcAddress("eglCreateImageKHR");
    PFNEGLDESTROYIMAGEKHRPROC destroy = (PFNEGLDESTROYIMAGEKHRPROC)eglGetProcAddress("eglDestroyImageKHR");
    PFNGLEGLIMAGETARGETTEXTURE2DOESPROC target =
        (PFNGLEGLIMAGETARGETTEXTURE2DOESPROC)eglGetProcAddress("glEGLImageTargetTexture2DOES");
    SAY(" gl=%d", has("GL_OES_EGL_image"));
    if (!client || !create || !destroy || !target) {
        SAY(" functions missing");
        END;
    }

    // Read a buffer through a texture, draw into another through a framebuffer.
    AHardwareBuffer* source = AHardwareBuffer_fromHardwareBuffer(env, jsource);
    AHardwareBuffer* sink = make(50, 50, AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM, CPU | GPU, NULL);
    const EGLint keep[] = {EGL_IMAGE_PRESERVED_KHR, EGL_TRUE, EGL_NONE};
    EGLImageKHR in = create(d, EGL_NO_CONTEXT, EGL_NATIVE_BUFFER_ANDROID, client(source), keep);
    EGLImageKHR out = create(d, EGL_NO_CONTEXT, EGL_NATIVE_BUFFER_ANDROID, client(sink), keep);
    GLuint tex[3], fbo;
    glGenTextures(3, tex);
    glGenFramebuffers(1, &fbo);
    glBindTexture(GL_TEXTURE_2D, tex[1]);
    target(GL_TEXTURE_2D, (GLeglImageOES)out);
    glBindFramebuffer(GL_FRAMEBUFFER, fbo);
    glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, tex[1], 0);
    SAY(" fbo=%d", glCheckFramebufferStatus(GL_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE);
    glViewport(0, 0, 50, 50);
    glClearColor(0, 0, 1, 1);
    glClear(GL_COLOR_BUFFER_BIT);
    glFinish();
    SAY(" cleared=%08x", pixel(sink, 25, 25));

    glActiveTexture(GL_TEXTURE0);
    glBindTexture(GL_TEXTURE_2D, tex[0]);
    target(GL_TEXTURE_2D, (GLeglImageOES)in);
    GLuint plain = program(kFragment);
    quad(plain);
    glFinish();
    SAY(" sampled=%08x", pixel(sink, 25, 25));

    // The same as an external texture (its sampler converts YUV).
    GLuint external = program(kExternal);
    glClear(GL_COLOR_BUFFER_BIT);
    glBindTexture(GL_TEXTURE_EXTERNAL_OES, tex[2]);
    target(GL_TEXTURE_EXTERNAL_OES, (GLeglImageOES)in);
    quad(external);
    glFinish();
    SAY(" external=%08x", pixel(sink, 10, 40));

    AHardwareBuffer* yuv = make(32, 32, AHARDWAREBUFFER_FORMAT_Y8Cb8Cr8_420, CPU | GPU, NULL);
    AHardwareBuffer_Planes planes;
    if (yuv && AHardwareBuffer_lockPlanes(yuv, CPU, -1, NULL, &planes) == 0) {  // red
        for (int i = 0; i < 32; i++) memset((char*)planes.planes[0].data + i * planes.planes[0].rowStride, 76, 32);
        for (int i = 0; i < 16; i++)
            for (int k = 0; k < 16; k++) {
                ((uint8_t*)planes.planes[1].data)[i * planes.planes[1].rowStride + k * planes.planes[1].pixelStride] = 85;
                ((uint8_t*)planes.planes[2].data)[i * planes.planes[2].rowStride + k * planes.planes[2].pixelStride] = 255;
            }
        AHardwareBuffer_unlock(yuv, NULL);
        EGLImageKHR y = create(d, EGL_NO_CONTEXT, EGL_NATIVE_BUFFER_ANDROID, client(yuv), keep);
        target(GL_TEXTURE_EXTERNAL_OES, (GLeglImageOES)y);
        destroy(d, y);  // (the texture keeps it)
        quad(external);
        glFinish();
        uint32_t v = pixel(sink, 25, 25);
        SAY(" yuv=%d", (v >> 24) > 230 && ((v >> 16) & 0xff) < 30 && ((v >> 8) & 0xff) < 30);
        if ((v >> 24) <= 230) SAY(" (%08x)", v);
    }
    if (yuv) AHardwareBuffer_release(yuv);

    SAY(" error=%x", glGetError());
    glBindTexture(GL_TEXTURE_2D, 0);
    target(GL_TEXTURE_2D, (GLeglImageOES)in);  // no texture to be the target
    SAY(" unbound=%x", glGetError());
    SAY(" destroyed=%d%d", destroy(d, in), destroy(d, out));
    glDeleteTextures(3, tex);
    glDeleteFramebuffers(1, &fbo);
    end_gl();
    AHardwareBuffer_release(sink);
    END;
}
