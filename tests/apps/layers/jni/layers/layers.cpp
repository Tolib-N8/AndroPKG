// ASurfaceControl as media players, drawing apps and engines use it.
#include <android/hardware_buffer_jni.h>
#include <android/native_window_jni.h>
#include <android/surface_control.h>
#include <android/surface_control_jni.h>
#include <jni.h>
#include <stdio.h>
#include <string.h>
#include <time.h>
#include <unistd.h>

#include <atomic>

static char g_out[1024];
#define SAY(...) snprintf(g_out + strlen(g_out), sizeof g_out - strlen(g_out), __VA_ARGS__)
#define END return env->NewStringUTF(g_out)
#define F(name) JNICALL Java_dev_andropkg_test_layers_MainActivity_##name
#define UNTIL(what) for (int i_ = 0; i_ < 300 && !(what); i_++) usleep(10000)

static int64_t now(void) {
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return t.tv_sec * 1000000000LL + t.tv_nsec;
}

// 0xaarrggbb, the way Java writes them.
static uint32_t rgba(uint32_t c) { return (c & 0xff00ff00) | (c >> 16 & 0xff) | (c & 0xff) << 16; }
static void fill(AHardwareBuffer* b, uint32_t top, uint32_t bottom) {
    AHardwareBuffer_Desc d;
    AHardwareBuffer_describe(b, &d);
    void* p = NULL;
    if (AHardwareBuffer_lock(b, AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN, -1, NULL, &p)) return;
    for (uint32_t y = 0; y < d.height; y++) {
        for (uint32_t x = 0; x < d.width; x++) ((uint32_t*)p)[y * d.stride + x] = rgba(y < d.height / 2 ? top : bottom);
    }
    AHardwareBuffer_unlock(b, NULL);
}
static AHardwareBuffer* make(uint32_t w, uint32_t h, uint32_t top, uint32_t bottom) {
    AHardwareBuffer_Desc d = {w, h, 1, AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM,
                              AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN | AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE, 0, 0, 0};
    AHardwareBuffer* b = NULL;
    AHardwareBuffer_allocate(&d, &b);
    fill(b, top, bottom);
    return b;
}

extern "C" JNIEXPORT void F(halves)(JNIEnv* env, jclass c, jobject buffer, jint top, jint bottom) {
    fill(AHardwareBuffer_fromHardwareBuffer(env, buffer), (uint32_t)top, (uint32_t)bottom);
}

struct Told {
    std::atomic<int> committed, completed, controls, known;
    std::atomic<int64_t> latch;
    ASurfaceControl* control;
};
static void on_commit(void* ctx, ASurfaceTransactionStats* s) { static_cast<Told*>(ctx)->committed++; }
static void on_complete(void* ctx, ASurfaceTransactionStats* s) {
    auto* t = static_cast<Told*>(ctx);
    ASurfaceControl** controls = NULL;
    size_t n = 0;
    ASurfaceTransactionStats_getASurfaceControls(s, &controls, &n);
    t->controls = (int)n;
    for (size_t i = 0; i < n; i++) t->known += controls[i] == t->control;
    ASurfaceTransactionStats_releaseASurfaceControls(controls);
    int fence = ASurfaceTransactionStats_getPresentFenceFd(s), before = ASurfaceTransactionStats_getPreviousReleaseFenceFd(s, t->control);
    if (fence >= 0) close(fence);
    if (before >= 0) close(before);
    t->latch = ASurfaceTransactionStats_getLatchTime(s);
    t->completed++;
}

// Two cells: what buffers, colors and transforms look like, and a layer in a layer.
extern "C" JNIEXPORT jstring F(nativeLayers)(JNIEnv* env, jclass c, jobject surface, jint x, jint y) {
    g_out[0] = 0;
    ANativeWindow* window = ANativeWindow_fromSurface(env, surface);
    ASurfaceControl* group = ASurfaceControl_createFromWindow(window, "group");
    ASurfaceControl* turned = ASurfaceControl_create(group, "turned");
    ASurfaceControl* flipped = ASurfaceControl_create(group, "flipped");
    ASurfaceControl* color = ASurfaceControl_create(group, "color");
    ASurfaceControl* opaque = ASurfaceControl_create(group, "opaque");
    ASurfaceControl_acquire(turned);
    ASurfaceControl_release(turned);
    AHardwareBuffer* halves = make(80, 80, 0xffff0000, 0xff00ff00);  // red over green
    AHardwareBuffer* clear = make(80, 80, 0x000000ff, 0x000000ff);   // blue, but with no alpha
    Told told{};
    told.control = turned;
    ASurfaceTransaction* t = ASurfaceTransaction_create();
    ASurfaceTransaction_setPosition(t, group, x, y);
    ASurfaceTransaction_setZOrder(t, group, 3);
    // Turned by 90 degrees clockwise: red is on the right.
    ASurfaceTransaction_setBuffer(t, turned, halves, -1);
    ASurfaceTransaction_setBufferTransform(t, turned, ANATIVEWINDOW_TRANSFORM_ROTATE_90);
    ASurfaceTransaction_setPosition(t, turned, 20, 20);
    // Flipped: red is below.
    ASurfaceTransaction_setBuffer(t, flipped, halves, -1);
    ASurfaceTransaction_setGeometry(t, flipped, ARect{0, 0, 80, 80}, ARect{100, 20, 180, 100},
                                    ANATIVEWINDOW_TRANSFORM_MIRROR_VERTICAL);
    // A color, as large as the crop.
    ASurfaceTransaction_setColor(t, color, 1, 1, 0, 1, ADATASPACE_UNKNOWN);
    ASurfaceTransaction_setCrop(t, color, ARect{0, 0, 160, 60});
    ASurfaceTransaction_setPosition(t, color, 20, 120);
    // (The other cell.) Told to be opaque, it is.
    ASurfaceTransaction_setBuffer(t, opaque, clear, -1);
    ASurfaceTransaction_setBufferTransparency(t, opaque, ASURFACE_TRANSACTION_TRANSPARENCY_OPAQUE);
    ASurfaceTransaction_setScale(t, opaque, 2, 2);
    ASurfaceTransaction_setPosition(t, opaque, 220, 20);
    ASurfaceTransaction_setOnCommit(t, &told, on_commit);
    ASurfaceTransaction_setOnComplete(t, &told, on_complete);
    int64_t before = now();
    ASurfaceTransaction_apply(t);
    UNTIL(told.completed);
    SAY("committed=%d completed=%d controls=%d known=%d latched=%d", told.committed.load(), told.completed.load(), told.controls.load(),
        told.known.load(), told.latch >= before && told.latch <= now());
    // Applied, it is empty: nothing is said twice.
    ASurfaceTransaction_apply(t);
    usleep(50000);
    SAY(" again=%d", told.completed.load());
    ASurfaceTransaction_delete(t);
    AHardwareBuffer_release(halves);
    AHardwareBuffer_release(clear);
    // (They stay in the view.)
    ASurfaceControl_release(opaque);
    ASurfaceControl_release(color);
    ASurfaceControl_release(flipped);
    ASurfaceControl_release(turned);
    ASurfaceControl_release(group);
    ANativeWindow_release(window);
    END;
}

// For a time to come: red, then green, though that is applied at once.
extern "C" JNIEXPORT jstring F(later)(JNIEnv* env, jclass c, jobject surface, jint x, jint y) {
    g_out[0] = 0;
    ANativeWindow* window = ANativeWindow_fromSurface(env, surface);
    ASurfaceControl* control = ASurfaceControl_createFromWindow(window, "later");
    AHardwareBuffer *red = make(160, 160, 0xffff0000, 0xffff0000), *green = make(160, 160, 0xff00ff00, 0xff00ff00);
    Told first{}, second{};
    first.control = second.control = control;
    int64_t when = now() + 150000000;
    ASurfaceTransaction* t = ASurfaceTransaction_create();
    ASurfaceTransaction_setBuffer(t, control, red, -1);
    ASurfaceTransaction_setPosition(t, control, x + 20, y + 20);
    ASurfaceTransaction_setDesiredPresentTime(t, when);
    ASurfaceTransaction_setOnComplete(t, &first, on_complete);
    ASurfaceTransaction_apply(t);
    int64_t took = now() - (when - 150000000);
    // A fence: it is not shown before this can be read.
    int fds[2];
    pipe(fds);
    ASurfaceTransaction_setBuffer(t, control, green, fds[0]);
    ASurfaceTransaction_setOnComplete(t, &second, on_complete);
    ASurfaceTransaction_apply(t);
    ASurfaceTransaction_delete(t);
    UNTIL(first.completed);
    usleep(50000);
    int early = second.completed;
    write(fds[1], "x", 1);
    UNTIL(second.completed);
    int64_t late = first.latch - when;
    SAY("waits=%d in time=%d early=%d both=%d in turn=%d", took < 50000000, late > -20000000 && late < 60000000, early,
        first.completed + second.completed, second.latch > first.latch);
    close(fds[1]);
    AHardwareBuffer_release(red);
    AHardwareBuffer_release(green);
    ASurfaceControl_release(control);
    ANativeWindow_release(window);
    END;
}

extern "C" JNIEXPORT jstring F(fromJava)(JNIEnv* env, jclass c, jobject control, jobject transaction, jint x, jint y) {
    g_out[0] = 0;
    ASurfaceControl* sc = ASurfaceControl_fromJava(env, control);
    ASurfaceTransaction* t = ASurfaceTransaction_fromJava(env, transaction);
    AHardwareBuffer* b = make(160, 160, 0xff00ffff, 0xff00ffff);
    ASurfaceTransaction_setBuffer(t, sc, b, -1);
    ASurfaceTransaction_setPosition(t, sc, x + 20, y + 20);
    SAY("%d", sc != NULL && t != NULL);
    AHardwareBuffer_release(b);
    ASurfaceControl_release(sc);
    END;
}
