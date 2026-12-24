// What native code asks the platform itself: sensors, frame callbacks, EGL fences, pictures,
// fonts, the state of the phone. Each function returns one line for MainActivity's log.
#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES2/gl2.h>
#include <android/bitmap.h>
#include <android/choreographer.h>
#include <android/data_space.h>
#include <android/font_matcher.h>
#include <android/imagedecoder.h>
#include <android/looper.h>
#include <android/multinetwork.h>
#include <android/obb.h>
#include <android/performance_hint.h>
#include <android/permission_manager.h>
#include <android/sensor.h>
#include <android/storage_manager.h>
#include <android/system_fonts.h>
typedef enum AThermalStatus AThermalStatus;  // (this header is for C++)
typedef struct AThermalHeadroomThreshold AThermalHeadroomThreshold;
#include <android/thermal.h>
#include <arpa/nameser.h>
#include <fcntl.h>
#include <jni.h>
#include <math.h>
#include <netdb.h>
#include <poll.h>
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <unistd.h>

static char g_out[2048];
#define SAY(...) snprintf(g_out + strlen(g_out), sizeof g_out - strlen(g_out), __VA_ARGS__)
#define BEGIN g_out[0] = 0
#define END return (*env)->NewStringUTF(env, g_out)

static int64_t now_ns(void) {
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return t.tv_sec * 1000000000LL + t.tv_nsec;
}

// ---- sensors: a thread with a Looper of its own, as game engines read them ------------------------

JNIEXPORT jstring JNICALL Java_dev_andropkg_test_natives_MainActivity_sensorList(JNIEnv* env, jclass c) {
    BEGIN;
    ASensorManager* m = ASensorManager_getInstanceForPackage("dev.andropkg.test.natives");
    ASensorList list;
    int n = ASensorManager_getSensorList(m, &list);
    SAY("%d:", n);
    for (int i = 0; i < n; i++) SAY(" %d", ASensor_getType(list[i]));
    const ASensor* a = ASensorManager_getDefaultSensor(m, ASENSOR_TYPE_ACCELEROMETER);
    if (a) SAY(" | %s %s %s delay=%d mode=%d", ASensor_getName(a), ASensor_getVendor(a), ASensor_getStringType(a),
               ASensor_getMinDelay(a), ASensor_getReportingMode(a));
    const ASensor* p = ASensorManager_getDefaultSensor(m, ASENSOR_TYPE_PROXIMITY);
    SAY(" | proximity wakes=%d light=%d", p && ASensor_isWakeUpSensor(p),
        ASensorManager_getDefaultSensor(m, ASENSOR_TYPE_LIGHT) != NULL);
    END;
}

static struct {
    pthread_t thread;
    int types[4], n, looper_events, callback;
    ASensorEvent last[4];
    int counts[4];
    volatile int stop;
} S;

static int on_events(int fd, int events, void* data) {
    ASensorEventQueue* q = *(ASensorEventQueue**)data;
    ASensorEvent e;
    while (ASensorEventQueue_getEvents(q, &e, 1) > 0)
        for (int i = 0; i < S.n; i++) if (S.types[i] == e.type) { S.last[i] = e; S.counts[i]++; }
    return 1;
}
static void* sensor_thread(void* arg) {
    ALooper* l = ALooper_prepare(ALOOPER_PREPARE_ALLOW_NON_CALLBACKS);
    ASensorManager* m = ASensorManager_getInstance();
    static ASensorEventQueue* q;
    q = ASensorManager_createEventQueue(m, l, 3, S.callback ? on_events : NULL, &q);
    for (int i = 0; i < S.n; i++) {
        const ASensor* s = ASensorManager_getDefaultSensor(m, S.types[i]);
        if (!s) continue;
        ASensorEventQueue_enableSensor(q, s);
        ASensorEventQueue_setEventRate(q, s, 20000);
    }
    while (!S.stop) {
        int events;
        if (ALooper_pollOnce(100, NULL, &events, NULL) == 3) {
            S.looper_events++;
            on_events(0, events, &q);
        }
    }
    for (int i = 0; i < S.n; i++) {
        const ASensor* s = ASensorManager_getDefaultSensor(m, S.types[i]);
        if (s) ASensorEventQueue_disableSensor(q, s);
    }
    ASensorManager_destroyEventQueue(m, q);
    return NULL;
}
JNIEXPORT void JNICALL Java_dev_andropkg_test_natives_MainActivity_listen(JNIEnv* env, jclass c, jintArray types,
                                                                         jboolean callback) {
    memset(&S, 0, sizeof S);
    S.n = (*env)->GetArrayLength(env, types);
    (*env)->GetIntArrayRegion(env, types, 0, S.n, S.types);
    S.callback = callback;
    pthread_create(&S.thread, NULL, sensor_thread, NULL);
}
JNIEXPORT jstring JNICALL Java_dev_andropkg_test_natives_MainActivity_heard(JNIEnv* env, jclass c) {
    BEGIN;
    S.stop = 1;
    pthread_join(S.thread, NULL);
    SAY("polled=%d", S.looper_events > 0);
    for (int i = 0; i < S.n; i++) {
        ASensorEvent* e = &S.last[i];
        SAY(" | %d n=%d", S.types[i], S.counts[i]);
        if (S.types[i] == ASENSOR_TYPE_STEP_COUNTER) SAY(" steps=%llu", (unsigned long long)e->u64.step_counter);
        else SAY(" %.2f,%.2f,%.2f,%.2f", e->data[0], e->data[1], e->data[2],
                 S.types[i] == ASENSOR_TYPE_ROTATION_VECTOR ? e->data[3] : (float)e->vector.status);
        SAY(" version=%d", e->version == sizeof(ASensorEvent));
    }
    END;
}

// ---- frames -------------------------------------------------------------------------------------------

static struct { AChoreographer* c; int frames, bad, delayed, vsync, rate; int64_t last, first, posted, late, period; } F;
static void on_frame(int64_t t, void* data) {
    if (F.frames == 0) F.first = t;
    if (t <= F.last || llabs(t - now_ns()) > 50000000) F.bad++;
    F.last = t;
    if (++F.frames < 31) AChoreographer_postFrameCallback64(F.c, on_frame, data);
}
static void on_delayed(long t, void* data) { F.late = now_ns() - F.posted; F.delayed = *(int*)data; }
static void on_vsync(const AChoreographerFrameCallbackData* d, void* data) {
    size_t n = AChoreographerFrameCallbackData_getFrameTimelinesLength(d);
    size_t i = AChoreographerFrameCallbackData_getPreferredFrameTimelineIndex(d);
    int64_t t = AChoreographerFrameCallbackData_getFrameTimeNanos(d);
    F.vsync = n > i && AChoreographerFrameCallbackData_getFrameTimelineExpectedPresentationTimeNanos(d, i) > t &&
              AChoreographerFrameCallbackData_getFrameTimelineDeadlineNanos(d, i) > t &&
              AChoreographerFrameCallbackData_getFrameTimelineVsyncId(d, i) > 0;
}
static void on_rate(int64_t period, void* data) { F.rate++; F.period = period; }
static void* frame_thread(void* arg) {
    F.bad = AChoreographer_getInstance() != NULL;  // no Looper yet
    ALooper_prepare(0);
    F.c = AChoreographer_getInstance();
    F.bad += AChoreographer_getInstance() != F.c;
    AChoreographer_registerRefreshRateCallback(F.c, on_rate, NULL);
    AChoreographer_postVsyncCallback(F.c, on_vsync, NULL);
    AChoreographer_postFrameCallback64(F.c, on_frame, NULL);
    int seven = 7;
    F.posted = now_ns();
    AChoreographer_postFrameCallbackDelayed(F.c, on_delayed, &seven, 200);
    for (int64_t end = now_ns() + 3000000000LL; now_ns() < end && (F.frames < 31 || !F.delayed);)
        ALooper_pollOnce(100, NULL, NULL, NULL);
    AChoreographer_unregisterRefreshRateCallback(F.c, on_rate, NULL);
    return NULL;
}
JNIEXPORT jstring JNICALL Java_dev_andropkg_test_natives_MainActivity_frames(JNIEnv* env, jclass c) {
    BEGIN;
    memset(&F, 0, sizeof F);
    pthread_t t;
    pthread_create(&t, NULL, frame_thread, NULL);
    pthread_join(t, NULL);
    double period = (F.last - F.first) / 1e6 / 30;
    SAY("frames=%d wrong=%d period ok=%d delayed=%d after 200ms=%d vsync=%d rate told=%d hz=%.0f", F.frames, F.bad,
        period > 12 && period < 25, F.delayed, F.late > 195000000 && F.late < 300000000, F.vsync, F.rate, 1e9 / F.period);
    END;
}

// ---- EGL fences: waited for with the context, on a thread without one -------------------------------------

static EGLDisplay g_dpy;
static PFNEGLCLIENTWAITSYNCKHRPROC p_wait;
static PFNEGLGETSYNCATTRIBKHRPROC p_attrib;
static void* fence_thread(void* fence) {
    EGLint r = p_wait(g_dpy, fence, EGL_SYNC_FLUSH_COMMANDS_BIT_KHR, EGL_FOREVER_KHR), status = 0;
    p_attrib(g_dpy, fence, EGL_SYNC_STATUS_KHR, &status);
    return (void*)(long)(r == EGL_CONDITION_SATISFIED_KHR && status == EGL_SIGNALED_KHR &&
                         eglGetCurrentContext() == EGL_NO_CONTEXT);
}
JNIEXPORT jstring JNICALL Java_dev_andropkg_test_natives_MainActivity_fences(JNIEnv* env, jclass c) {
    BEGIN;
    g_dpy = eglGetDisplay(EGL_DEFAULT_DISPLAY);
    eglInitialize(g_dpy, NULL, NULL);
    const char* ext = eglQueryString(g_dpy, EGL_EXTENSIONS);
    PFNEGLCREATESYNCKHRPROC create = (PFNEGLCREATESYNCKHRPROC)eglGetProcAddress("eglCreateSyncKHR");
    PFNEGLDESTROYSYNCKHRPROC destroy = (PFNEGLDESTROYSYNCKHRPROC)eglGetProcAddress("eglDestroySyncKHR");
    PFNEGLWAITSYNCKHRPROC gpu_wait = (PFNEGLWAITSYNCKHRPROC)eglGetProcAddress("eglWaitSyncKHR");
    p_wait = (PFNEGLCLIENTWAITSYNCKHRPROC)eglGetProcAddress("eglClientWaitSyncKHR");
    p_attrib = (PFNEGLGETSYNCATTRIBKHRPROC)eglGetProcAddress("eglGetSyncAttribKHR");
    if (!create || !destroy || !gpu_wait || !p_wait || !p_attrib) { SAY("missing"); END; }
    void* none = create(g_dpy, EGL_SYNC_FENCE_KHR, NULL);
    SAY("extension=%d without context=%d", strstr(ext, "EGL_KHR_fence_sync") != NULL,
        none == EGL_NO_SYNC_KHR && eglGetError() == EGL_BAD_MATCH);
    EGLint ca[] = {EGL_RENDERABLE_TYPE, EGL_OPENGL_ES2_BIT, EGL_NONE}, n;
    EGLConfig cfg;
    eglChooseConfig(g_dpy, ca, &cfg, 1, &n);
    EGLint xa[] = {EGL_CONTEXT_CLIENT_VERSION, 2, EGL_NONE}, pa[] = {EGL_WIDTH, 64, EGL_HEIGHT, 64, EGL_NONE};
    EGLContext ctx = eglCreateContext(g_dpy, cfg, EGL_NO_CONTEXT, xa);
    EGLSurface pb = eglCreatePbufferSurface(g_dpy, cfg, pa);
    eglMakeCurrent(g_dpy, pb, pb, ctx);
    int mine = 0, other = 0;
    for (int i = 0; i < 20; i++) {
        glClearColor(i / 20.f, 0, 0, 1);
        glClear(GL_COLOR_BUFFER_BIT);
        EGLSyncKHR s = create(g_dpy, EGL_SYNC_FENCE_KHR, NULL);
        if (gpu_wait(g_dpy, s, 0) != EGL_TRUE) SAY(" gpu wait!");
        if (i % 2) {
            mine += p_wait(g_dpy, s, EGL_SYNC_FLUSH_COMMANDS_BIT_KHR, 1000000000ull) == EGL_CONDITION_SATISFIED_KHR;
        } else {
            pthread_t t;
            void* r;
            pthread_create(&t, NULL, fence_thread, s);
            pthread_join(t, &r);
            other += r != NULL;
        }
        destroy(g_dpy, s);
    }
    unsigned char px[4];
    glReadPixels(1, 1, 1, 1, GL_RGBA, GL_UNSIGNED_BYTE, px);
    SAY(" waited here=%d elsewhere=%d red=%d gl=%#x egl=%#x", mine, other, px[0] > 230, glGetError(), eglGetError());
    eglMakeCurrent(g_dpy, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
    eglDestroySurface(g_dpy, pb);
    eglDestroyContext(g_dpy, ctx);
    END;
}

// ---- pictures ------------------------------------------------------------------------------------------------

typedef struct { unsigned char* p; size_t n; } Bytes;
static bool take(void* user, const void* data, size_t size) {
    Bytes* b = user;
    b->p = realloc(b->p, b->n + size);
    memcpy(b->p + b->n, data, size);
    b->n += size;
    return true;
}
JNIEXPORT jstring JNICALL Java_dev_andropkg_test_natives_MainActivity_pictures(JNIEnv* env, jclass c, jstring jdir,
                                                                              jbyteArray jgif) {
    BEGIN;
    uint32_t px[8 * 4];
    for (int i = 0; i < 32; i++) px[i] = i % 8 < 4 ? 0xFF0000FF : 0xFFFF0000;  // red | blue (ABGR)
    AndroidBitmapInfo info = {8, 4, 32, ANDROID_BITMAP_FORMAT_RGBA_8888, 0};
    Bytes png = {0};
    int r = AndroidBitmap_compress(&info, ADATASPACE_SRGB, px, ANDROID_BITMAP_COMPRESS_FORMAT_PNG, 100, &png, take);
    SAY("compress=%d png=%d", r, png.n > 8 && memcmp(png.p + 1, "PNG", 3) == 0);
    AImageDecoder* d = NULL;
    r = AImageDecoder_createFromBuffer(png.p, png.n, &d);
    const AImageDecoderHeaderInfo* h = AImageDecoder_getHeaderInfo(d);
    SAY(" buffer=%d %dx%d %s fmt=%d srgb=%d animated=%d", r, AImageDecoderHeaderInfo_getWidth(h),
        AImageDecoderHeaderInfo_getHeight(h), AImageDecoderHeaderInfo_getMimeType(h),
        AImageDecoderHeaderInfo_getAndroidBitmapFormat(h), AImageDecoderHeaderInfo_getDataSpace(h) == ADATASPACE_SRGB,
        AImageDecoder_isAnimated(d));
    AImageDecoder_setTargetSize(d, 4, 2);
    ARect right = {2, 0, 4, 2};
    int crop = AImageDecoder_setCrop(d, right);
    uint32_t small[4] = {0};
    size_t stride = AImageDecoder_getMinimumStride(d);
    int little = AImageDecoder_decodeImage(d, small, stride, 8);
    r = AImageDecoder_decodeImage(d, small, stride, sizeof small);
    SAY(" crop=%d stride=%zu too small=%s decode=%d pixel=%08x", crop, stride, AImageDecoder_resultToString(little), r,
        small[3]);
    AImageDecoder_delete(d);

    char path[512];
    const char* dir = (*env)->GetStringUTFChars(env, jdir, NULL);
    snprintf(path, sizeof path, "%s/a.gif", dir);
    (*env)->ReleaseStringUTFChars(env, jdir, dir);
    jsize n = (*env)->GetArrayLength(env, jgif);
    jbyte* gif = (*env)->GetByteArrayElements(env, jgif, NULL);
    int fd = open(path, O_CREAT | O_TRUNC | O_RDWR, 0600);
    write(fd, "skip", 4);
    write(fd, gif, (size_t)n);
    (*env)->ReleaseByteArrayElements(env, jgif, gif, JNI_ABORT);
    lseek(fd, 4, SEEK_SET);
    d = NULL;
    r = AImageDecoder_createFromFd(fd, &d);
    close(fd);
    SAY(" | gif=%d", r);
    if (d) {
        AImageDecoderFrameInfo* f = AImageDecoderFrameInfo_create();
        SAY(" animated=%d repeat=%d", AImageDecoder_isAnimated(d),
            AImageDecoder_getRepeatCount(d) == ANDROID_IMAGE_DECODER_INFINITE);
        int frames = 0;
        do {
            uint32_t one = 0;
            AImageDecoder_getFrameInfo(d, f);
            r = AImageDecoder_decodeImage(d, &one, 4, 4);
            SAY(" [%d %08x %lldms]", r, one, (long long)AImageDecoderFrameInfo_getDuration(f) / 1000000);
            frames++;
        } while (AImageDecoder_advanceFrame(d) == ANDROID_IMAGE_DECODER_SUCCESS && frames < 9);
        SAY(" end=%s", AImageDecoder_resultToString(AImageDecoder_decodeImage(d, &frames, 4, 4)));
        AImageDecoderFrameInfo_delete(f);
        AImageDecoder_delete(d);
    }
    r = AImageDecoder_createFromBuffer("not a picture", 13, &d);
    SAY(" junk=%s", AImageDecoder_resultToString(r));
    free(png.p);
    END;
}

// ---- fonts ------------------------------------------------------------------------------------------------------

JNIEXPORT jstring JNICALL Java_dev_andropkg_test_natives_MainActivity_fonts(JNIEnv* env, jclass c) {
    BEGIN;
    int n = 0, readable = 0, locales = 0;
    ASystemFontIterator* i = ASystemFontIterator_open();
    for (AFont* f; (f = ASystemFontIterator_next(i)) != NULL; n++) {
        readable += access(AFont_getFontFilePath(f), R_OK) == 0;
        locales += AFont_getLocale(f) != NULL;
        AFont_close(f);
    }
    ASystemFontIterator_close(i);
    SAY("some=%d all readable=%d", n > 0, readable == n);
    AFontMatcher* m = AFontMatcher_create();
    AFontMatcher_setStyle(m, AFONT_WEIGHT_BOLD, false);
    AFontMatcher_setLocales(m, "ru-RU");
    const uint16_t text[] = {0x41, 0x411, 0x431};
    uint32_t run = 0;
    AFont* f = AFontMatcher_match(m, "sans-serif", text, 3, &run);
    const char* name = strrchr(AFont_getFontFilePath(f), '/');
    SAY(" bold: %s weight=%d italic=%d run=%u axes>=0=%d", name ? name + 1 : "?", AFont_getWeight(f), AFont_isItalic(f),
        run, AFont_getAxisCount(f) < 100);
    AFont_close(f);
    AFontMatcher_destroy(m);
    END;
}

// ---- the phone ------------------------------------------------------------------------------------------------------

static volatile int g_thermal = -9, g_obb;
static void on_thermal(void* data, AThermalStatus s) { g_thermal = s; }
static void on_obb(const char* name, const int32_t state, void* data) { g_obb = state; }
JNIEXPORT jstring JNICALL Java_dev_andropkg_test_natives_MainActivity_phone(JNIEnv* env, jclass c) {
    BEGIN;
    AThermalManager* t = AThermal_acquireManager();
    int added = AThermal_registerThermalStatusListener(t, on_thermal, NULL);
    int again = AThermal_registerThermalStatusListener(t, on_thermal, NULL);
    for (int i = 0; i < 100 && g_thermal == -9; i++) usleep(10000);
    SAY("thermal=%d told=%d listeners=%d,%d,%d headroom=%f", AThermal_getCurrentThermalStatus(t) >= 0,
        g_thermal == AThermal_getCurrentThermalStatus(t), added, again,
        AThermal_unregisterThermalStatusListener(t, on_thermal, NULL), AThermal_getThermalHeadroom(t, 10));
    AThermal_releaseManager(t);
    int32_t net = -9, cam = -9;
    int a = APermissionManager_checkPermission("android.permission.INTERNET", getpid(), getuid(), &net);
    int b = APermissionManager_checkPermission("android.permission.READ_CONTACTS", getpid(), getuid(), &cam);
    SAY(" | permissions %d,%d internet=%d contacts=%d", a, b, net, cam);
    int32_t tid = gettid();
    APerformanceHintManager* p = APerformanceHint_getManager();
    SAY(" | hints rate=%lld session=%d", (long long)APerformanceHint_getPreferredUpdateRateNanos(p),
        APerformanceHint_createSession(p, &tid, 1, 16000000) != NULL);
    AStorageManager* s = AStorageManager_new();
    AStorageManager_mountObb(s, "/sdcard/none.obb", NULL, on_obb, NULL);
    for (int i = 0; i < 100 && !g_obb; i++) usleep(10000);
    SAY(" | obb state=%d mounted=%d info=%d", g_obb, AStorageManager_isObbMounted(s, "/sdcard/none.obb"),
        AObbScanner_getObbInfo("/sdcard/none.obb") != NULL);
    AStorageManager_delete(s);
    END;
}

// ---- networks (no question leaves the machine: localhost) ----------------------------------------------------------------

JNIEXPORT jstring JNICALL Java_dev_andropkg_test_natives_MainActivity_networks(JNIEnv* env, jclass c, jlong handle) {
    BEGIN;
    net_handle_t got = 0;
    int set = android_setprocnetwork((net_handle_t)handle);
    android_getprocnetwork(&got);
    android_setprocnetwork(NETWORK_UNSPECIFIED);
    struct addrinfo hints = {.ai_family = AF_INET, .ai_socktype = SOCK_STREAM}, *r = NULL;
    int e = android_getaddrinfofornetwork((net_handle_t)handle, "127.0.0.1", "80", &hints, &r);
    int fd = socket(AF_INET, SOCK_STREAM, 0);
    SAY("handle=%d set=%d same=%d gai=%d family=%d socket=%d tag=%d,%d bad question=%d", handle != 0, set,
        got == (net_handle_t)handle, e, r ? r->ai_family : -1, android_setsocknetwork((net_handle_t)handle, fd),
        android_tag_socket(fd, 7), android_untag_socket(fd),
        android_res_nsend((net_handle_t)handle, (const uint8_t*)"x", 1, 0));
    if (r) freeaddrinfo(r);
    close(fd);
    END;
}
