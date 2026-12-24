// libcamera2ndk as camera apps, scanners and AR engines use it. Each function returns one line for the
// log.
#include <android/native_window_jni.h>
#include <camera/NdkCameraManager.h>
#include <jni.h>
#include <media/NdkImageReader.h>
#include <stdatomic.h>
#include <stdbool.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

static char g_out[2048];
#define SAY(...) snprintf(g_out + strlen(g_out), sizeof g_out - strlen(g_out), __VA_ARGS__)
#define BEGIN g_out[0] = 0
#define END return (*env)->NewStringUTF(env, g_out)
#define F(name) JNICALL Java_dev_andropkg_test_ndkcamera_MainActivity_##name
#define UNTIL(what) for (int i_ = 0; i_ < 500 && !(what); i_++) usleep(10000)

static ACameraManager* g_manager;
static ACameraDevice* g_device;
static ACameraCaptureSession* g_session;
static ACaptureSessionOutputContainer* g_outputs;
static ANativeWindow* g_window;   // the view's
static AImageReader *g_yuv, *g_jpeg;
static ANativeWindow *g_yuv_window, *g_jpeg_window;  // (the readers')

static atomic_int g_available, g_unavailable, g_disconnected, g_device_errors;
static void on_available(void* ctx, const char* id) { atomic_fetch_add((atomic_int*)ctx, strlen(id) == 1); }
static void on_unavailable(void* ctx, const char* id) { if (!strcmp(id, "0")) g_unavailable++; }
static ACameraManager_AvailabilityCallbacks g_availability = {&g_available, on_available, on_unavailable};

static void on_disconnected(void* ctx, ACameraDevice* d) { if (ctx == &g_device) g_disconnected++; }
static void on_error(void* ctx, ACameraDevice* d, int error) { g_device_errors++; }
static ACameraDevice_StateCallbacks g_state = {&g_device, on_disconnected, on_error};

static atomic_int g_ready, g_active, g_closed;
static void on_ready(void* ctx, ACameraCaptureSession* s) { g_ready++; }
static void on_active(void* ctx, ACameraCaptureSession* s) { g_active++; }
static void on_closed(void* ctx, ACameraCaptureSession* s) { g_closed++; }
static ACameraCaptureSession_stateCallbacks g_session_state = {NULL, on_closed, on_ready, on_active};

// What the capture callbacks saw.
static struct Seen {
    atomic_int started, completed, failed, ended, aborted, lost, wrong;
    _Atomic int64_t last_frame, timestamp;
    atomic_int sequence, af, focal;
    void* _Atomic context;
} g_seen;
static void started(void* ctx, ACameraCaptureSession* s, const ACaptureRequest* r, int64_t t) {
    struct Seen* seen = ctx;
    if (s != g_session || t <= seen->timestamp) seen->wrong++;
    seen->timestamp = t;
    seen->started++;
}
static void completed(void* ctx, ACameraCaptureSession* s, ACaptureRequest* r, const ACameraMetadata* m) {
    struct Seen* seen = ctx;
    ACameraMetadata_const_entry e;
    if (ACameraMetadata_getConstEntry(m, ACAMERA_SENSOR_TIMESTAMP, &e) != ACAMERA_OK || e.type != ACAMERA_TYPE_INT64 ||
        e.count != 1 || e.data.i64[0] != seen->timestamp) {
        seen->wrong++;
    }
    if (ACameraMetadata_getConstEntry(m, ACAMERA_CONTROL_AF_MODE, &e) == ACAMERA_OK) seen->af = e.data.u8[0];
    if (ACameraMetadata_getConstEntry(m, ACAMERA_LENS_FOCAL_LENGTH, &e) == ACAMERA_OK) seen->focal = e.data.f[0] > 1;
    void* context = NULL;
    ACaptureRequest_getUserContext(r, &context);
    seen->context = context;
    seen->completed++;
}
static void failed(void* ctx, ACameraCaptureSession* s, ACaptureRequest* r, ACameraCaptureFailure* f) {
    struct Seen* seen = ctx;
    if (f->reason != CAPTURE_FAILURE_REASON_FLUSHED || f->wasImageCaptured) seen->wrong++;
    seen->failed++;
}
static void ended(void* ctx, ACameraCaptureSession* s, int sequence, int64_t frame) {
    struct Seen* seen = ctx;
    seen->sequence = sequence;
    seen->last_frame = frame;
    seen->ended++;
}
static void aborted(void* ctx, ACameraCaptureSession* s, int sequence) { ((struct Seen*)ctx)->aborted++; }
static void lost(void* ctx, ACameraCaptureSession* s, ACaptureRequest* r, ANativeWindow* w, int64_t f) {
    ((struct Seen*)ctx)->lost++;
}
static ACameraCaptureSession_captureCallbacks g_capture = {&g_seen, started, NULL,    completed,
                                                           failed,  ended,   aborted, lost};

static int32_t int_of(const ACameraMetadata* m, uint32_t tag) {
    ACameraMetadata_const_entry e = {0};
    if (ACameraMetadata_getConstEntry(m, tag, &e) != ACAMERA_OK) return -99;
    return e.type == ACAMERA_TYPE_BYTE ? e.data.u8[0] : e.data.i32[0];
}
// Sizes in a format that the camera draws.
static int sizes(const ACameraMetadata* m, int format, int* width, int* height) {
    ACameraMetadata_const_entry e = {0};
    ACameraMetadata_getConstEntry(m, ACAMERA_SCALER_AVAILABLE_STREAM_CONFIGURATIONS, &e);
    int n = 0;
    *width = *height = 0;
    for (uint32_t i = 0; i + 4 <= e.count; i += 4) {
        const int32_t* c = e.data.i32 + i;
        if (c[0] != format || c[3] != ACAMERA_SCALER_AVAILABLE_STREAM_CONFIGURATIONS_OUTPUT) continue;
        if (c[1] * c[2] > *width * *height) *width = c[1], *height = c[2];
        n++;
    }
    return n;
}

JNIEXPORT jstring F(list)(JNIEnv* env, jclass c) {
    BEGIN;
    g_manager = ACameraManager_create();
    ACameraIdList* ids = NULL;
    camera_status_t status = ACameraManager_getCameraIdList(g_manager, &ids);
    SAY("%d n=%d", status, ids->numCameras);
    for (int i = 0; i < ids->numCameras; i++) {
        ACameraMetadata* m = NULL;
        status = ACameraManager_getCameraCharacteristics(g_manager, ids->cameraIds[i], &m);
        int jw, jh, yw, yh;
        int jpegs = sizes(m, AIMAGE_FORMAT_JPEG, &jw, &jh), yuvs = sizes(m, AIMAGE_FORMAT_YUV_420_888, &yw, &yh);
        SAY(" [%s: %d facing=%d orientation=%d jpeg=%d,%dx%d yuv=%d,%dx%d]", ids->cameraIds[i], status,
            int_of(m, ACAMERA_LENS_FACING), int_of(m, ACAMERA_SENSOR_ORIENTATION), jpegs > 5, jw, jh, yuvs, yw, yh);
        if (i == 0) {
            int32_t n = 0;
            const uint32_t* tags = NULL;
            ACameraMetadata_getAllTags(m, &n, &tags);
            bool sorted = true;
            for (int k = 1; k < n; k++) sorted &= tags[k] > tags[k - 1];
            ACameraMetadata_const_entry e;
            size_t physical = 7;
            const char* const* names;
            ACameraMetadata* copy = ACameraMetadata_copy(m);
            SAY(" tags=%d,%d missing=%d copy=%d logical=%d,%zu", n > 50, sorted,
                ACameraMetadata_getConstEntry(m, ACAMERA_SENSOR_TIMESTAMP, &e),
                int_of(copy, ACAMERA_SENSOR_ORIENTATION), ACameraMetadata_isLogicalMultiCamera(m, &physical, &names),
                physical);
            ACameraMetadata_free(copy);
        }
        ACameraMetadata_free(m);
    }
    ACameraManager_deleteCameraIdList(ids);
    ACameraMetadata* none = (ACameraMetadata*)1;
    status = ACameraManager_getCameraCharacteristics(g_manager, "77", &none);
    SAY(" unknown=%d,%d", status, none == NULL);
    ACameraManager_registerAvailabilityCallback(g_manager, &g_availability);
    UNTIL(g_available == 2);
    SAY(" available=%d", g_available);
    END;
}

JNIEXPORT jstring F(fromJava)(JNIEnv* env, jclass c, jobject characteristics) {
    BEGIN;
    ACameraMetadata* m = ACameraMetadata_fromCameraMetadata(env, characteristics);
    int w = 0, h = 0;
    if (!m) SAY("null");
    else SAY("orientation=%d jpeg=%d", int_of(m, ACAMERA_SENSOR_ORIENTATION), sizes(m, AIMAGE_FORMAT_JPEG, &w, &h) > 5);
    ACameraMetadata_free(m);
    END;
}

JNIEXPORT jstring F(denied)(JNIEnv* env, jclass c) {
    BEGIN;
    ACameraDevice* d = (ACameraDevice*)1;
    camera_status_t status = ACameraManager_openCamera(g_manager, "0", &g_state, &d);
    SAY("%d null=%d", status, d == NULL);
    END;
}

JNIEXPORT jstring F(open)(JNIEnv* env, jclass c) {
    BEGIN;
    camera_status_t status = ACameraManager_openCamera(g_manager, "0", &g_state, &g_device);
    UNTIL(g_unavailable == 1);
    SAY("%d id=%s unavailable=%d", status, ACameraDevice_getId(g_device), g_unavailable);
    ACameraDevice* other = NULL;
    SAY(" unknown=%d second=%d", ACameraManager_openCamera(g_manager, "x", &g_state, &other),
        ACameraManager_openCamera(g_manager, "1", &g_state, &other));
    END;
}

JNIEXPORT jstring F(requests)(JNIEnv* env, jclass c) {
    BEGIN;
    ACaptureRequest *r = NULL, *manual = NULL;
    camera_status_t status = ACameraDevice_createCaptureRequest(g_device, TEMPLATE_STILL_CAPTURE, &r);
    ACameraMetadata_const_entry e = {0};
    ACaptureRequest_getConstEntry(r, ACAMERA_CONTROL_CAPTURE_INTENT, &e);
    SAY("%d intent=%d manual=%d", status, e.data.u8[0], ACameraDevice_createCaptureRequest(g_device, TEMPLATE_MANUAL, &manual));
    int32_t degrees = 90;
    uint8_t quality = 80;
    float zoom = 2;
    SAY(" set=%d,%d,%d", ACaptureRequest_setEntry_i32(r, ACAMERA_JPEG_ORIENTATION, 1, &degrees),
        ACaptureRequest_setEntry_u8(r, ACAMERA_JPEG_QUALITY, 1, &quality),
        ACaptureRequest_setEntry_float(r, ACAMERA_CONTROL_ZOOM_RATIO, 1, &zoom));
    SAY(" type=%d tag=%d", ACaptureRequest_setEntry_i32(r, ACAMERA_JPEG_QUALITY, 1, &degrees),
        ACaptureRequest_setEntry_u8(r, 0xfffff, 1, &quality));
    ACaptureRequest_setUserContext(r, &g_manager);
    ACaptureRequest* copy = ACaptureRequest_copy(r);
    ACaptureRequest_free(r);
    ACaptureRequest_getConstEntry(copy, ACAMERA_JPEG_ORIENTATION, &e);
    int got = e.data.i32[0];
    ACaptureRequest_getConstEntry(copy, ACAMERA_CONTROL_ZOOM_RATIO, &e);
    void* context = NULL;
    ACaptureRequest_getUserContext(copy, &context);
    int32_t n = 0;
    const uint32_t* tags;
    ACaptureRequest_getAllTags(copy, &n, &tags);
    SAY(" copy=%d,%.1f,%d tags=%d", got, e.data.f[0], context == &g_manager, n > 30);
    ACaptureRequest_setEntry_i32(copy, ACAMERA_JPEG_ORIENTATION, 0, NULL);
    SAY(" removed=%d", ACaptureRequest_getConstEntry(copy, ACAMERA_JPEG_ORIENTATION, &e));
    ACaptureRequest_free(copy);
    END;
}

// ---- Pictures

static atomic_int g_yuv_images;
static char g_yuv_quarters[5];
static char quarter(int y, int u, int v) {
    return v > 180 && u < 128 ? 'R' : u > 180 && v < 128 ? 'B' : u < 100 && v < 100 ? 'G' : y > 200 ? 'W' : '?';
}
static void on_yuv(void* ctx, AImageReader* reader) {
    AImage* image = NULL;
    if (AImageReader_acquireLatestImage(reader, &image) != AMEDIA_OK || !image) return;
    if (g_yuv_images++ == 0) {
        int32_t w, h;
        AImage_getWidth(image, &w);
        AImage_getHeight(image, &h);
        for (int q = 0; q < 4; q++) {  // clockwise from the top left
            int x = (q == 1 || q == 2 ? 3 : 1) * w / 4, y = (q >= 2 ? 3 : 1) * h / 4, value[3];
            for (int p = 0; p < 3; p++) {
                uint8_t* data;
                int length;
                int32_t row, pixel;
                AImage_getPlaneData(image, p, &data, &length);
                AImage_getPlaneRowStride(image, p, &row);
                AImage_getPlanePixelStride(image, p, &pixel);
                value[p] = data[(p ? y / 2 : y) * row + (p ? x / 2 : x) * pixel];
            }
            g_yuv_quarters[q] = quarter(value[0], value[1], value[2]);
        }
    }
    AImage_delete(image);
}

static ACaptureSessionOutput* add_output(ACaptureSessionOutputContainer* to, ANativeWindow* w) {
    ACaptureSessionOutput* o = NULL;
    ACaptureSessionOutput_create(w, &o);
    ACaptureSessionOutputContainer_add(to, o);
    return o;
}
static ACaptureRequest* request_for(int kind, ANativeWindow* a, ANativeWindow* b) {
    ACaptureRequest* r = NULL;
    ACameraDevice_createCaptureRequest(g_device, kind, &r);
    ANativeWindow* windows[] = {a, b};
    for (int i = 0; i < 2; i++) {
        if (!windows[i]) continue;
        ACameraOutputTarget* t = NULL;
        ACameraOutputTarget_create(windows[i], &t);
        ACaptureRequest_addTarget(r, t);
        ACameraOutputTarget_free(t);
    }
    return r;
}

JNIEXPORT jstring F(preview)(JNIEnv* env, jclass c, jobject surface) {
    BEGIN;
    g_window = ANativeWindow_fromSurface(env, surface);
    AImageReader_new(640, 480, AIMAGE_FORMAT_YUV_420_888, 3, &g_yuv);
    AImageReader_ImageListener listener = {NULL, on_yuv};
    AImageReader_setImageListener(g_yuv, &listener);
    AImageReader_getWindow(g_yuv, &g_yuv_window);
    AImageReader_new(1920, 1440, AIMAGE_FORMAT_JPEG, 1, &g_jpeg);
    AImageReader_getWindow(g_jpeg, &g_jpeg_window);
    ACaptureSessionOutputContainer_create(&g_outputs);
    ACaptureSessionOutput* o[3] = {add_output(g_outputs, g_window), add_output(g_outputs, g_yuv_window),
                                   add_output(g_outputs, g_jpeg_window)};
    camera_status_t status = ACameraDevice_createCaptureSession(g_device, g_outputs, &g_session_state, &g_session);
    ACameraDevice* device = NULL;
    ACameraCaptureSession_getDevice(g_session, &device);
    UNTIL(g_ready);
    SAY("%d supported=%d device=%d ready=%d", status, ACameraDevice_isSessionConfigurationSupported(g_device, g_outputs),
        device == g_device, g_ready);
    ACaptureRequest* r = request_for(TEMPLATE_PREVIEW, g_window, g_yuv_window);
    ACaptureRequest_setUserContext(r, &g_window);
    int sequence = -1;
    status = ACameraCaptureSession_setRepeatingRequest(g_session, &g_capture, 1, &r, &sequence);
    ACaptureRequest_free(r);  // (the session has its own)
    UNTIL(g_seen.completed >= 30 && g_yuv_images >= 10);
    SAY(" repeating=%d,%d started=%d completed=%d wrong=%d af=%d focal=%d context=%d active=%d", status, sequence,
        g_seen.started >= 30, g_seen.completed >= 30, g_seen.wrong, g_seen.af, g_seen.focal, g_seen.context == &g_window,
        g_active);
    SAY(" yuv=%d,%s", g_yuv_images >= 10, g_yuv_quarters);
    for (int i = 0; i < 3; i++) ACaptureSessionOutput_free(o[i]);
    END;
}

JNIEXPORT jstring F(photo)(JNIEnv* env, jclass c, jstring path) {
    BEGIN;
    ACaptureRequest* r = request_for(TEMPLATE_STILL_CAPTURE, g_jpeg_window, NULL);
    struct Seen seen = {0};
    ACameraCaptureSession_captureCallbacks capture = g_capture;
    capture.context = &seen;
    int sequence = -1;
    camera_status_t status = ACameraCaptureSession_capture(g_session, &capture, 1, &r, &sequence);
    AImage* image = NULL;
    UNTIL(AImageReader_acquireNextImage(g_jpeg, &image) == AMEDIA_OK && seen.ended);
    ACaptureRequest_free(r);
    SAY("%d completed=%d ended=%d same=%d frame=%d", status, seen.completed, seen.ended, seen.sequence == sequence,
        seen.last_frame > 0);
    if (image) {
        uint8_t* data = NULL;
        int length = 0;
        int32_t format = 0, planes = 0;
        AImage_getFormat(image, &format);
        AImage_getNumberOfPlanes(image, &planes);
        AImage_getPlaneData(image, 0, &data, &length);
        SAY(" format=%x planes=%d jpeg=%d", format, planes, length > 1000 && data[0] == 0xff && data[1] == 0xd8);
        const char* p = (*env)->GetStringUTFChars(env, path, NULL);
        FILE* f = fopen(p, "wb");
        fwrite(data, 1, (size_t)length, f);
        fclose(f);
        (*env)->ReleaseStringUTFChars(env, path, p);
        AImage_delete(image);
    }
    // The preview has gone on; it ends with its last frame.
    int before = g_seen.completed;
    UNTIL(g_seen.completed > before + 5);
    int ready = g_ready;
    status = ACameraCaptureSession_stopRepeating(g_session);
    UNTIL(g_seen.ended && g_ready > ready);
    int after = g_seen.completed;
    usleep(200000);
    SAY(" goes on=%d stop=%d ended=%d ready=%d quiet=%d", after > before, status, g_seen.ended, g_ready - ready,
        g_seen.completed == after);
    END;
}

static atomic_int g_prepared;
static void on_prepared(void* ctx, ANativeWindow* w, ACameraCaptureSession* s) { g_prepared += ctx == &g_window && w == g_window; }

JNIEXPORT jstring F(sessions)(JNIEnv* env, jclass c) {
    BEGIN;
    ACameraCaptureSession_setWindowPreparedCallback(g_session, &g_window, on_prepared);
    camera_status_t status = ACameraCaptureSession_prepareWindow(g_session, g_window);
    UNTIL(g_prepared);
    SAY("prepared=%d,%d", status, g_prepared);

    // A burst with callbacks of the second kind (NULL is none at all), then what is dropped.
    struct Seen seen = {0};
    ACameraCaptureSession_captureCallbacks capture = g_capture;
    capture.context = &seen;
    ACaptureRequest* r = request_for(TEMPLATE_PREVIEW, g_window, NULL);
    ACaptureRequest* many[60];
    for (int i = 0; i < 60; i++) many[i] = r;
    int first = -1, second = -1;
    status = ACameraCaptureSession_capture(g_session, &capture, 3, many, &first);
    UNTIL(seen.ended);
    SAY(" burst=%d,%d ended=%d", status, seen.completed, seen.ended);
    memset(&seen, 0, sizeof seen);
    ACameraCaptureSession_capture(g_session, &capture, 60, many, &second);
    UNTIL(seen.completed >= 2);
    status = ACameraCaptureSession_abortCaptures(g_session);
    UNTIL(seen.ended);
    SAY(" abort=%d all=%d failed=%d ended=%d wrong=%d next=%d", status, seen.completed + seen.failed, seen.failed > 0,
        seen.ended, seen.wrong, second > first);

    // Wrong ones.
    ACaptureRequest* none = request_for(TEMPLATE_PREVIEW, NULL, NULL);
    AImageReader* reader = NULL;
    ANativeWindow* stranger = NULL;
    AImageReader_new(640, 480, AIMAGE_FORMAT_YUV_420_888, 1, &reader);
    AImageReader_getWindow(reader, &stranger);
    ACaptureRequest* other = request_for(TEMPLATE_PREVIEW, stranger, NULL);
    SAY(" untargeted=%d", ACameraCaptureSession_capture(g_session, NULL, 1, &none, NULL));
    SAY(" stranger=%d", ACameraCaptureSession_capture(g_session, NULL, 1, &other, NULL));

    // Another session closes the one before.
    ACaptureSessionOutputContainer* outputs = NULL;
    ACaptureSessionOutputContainer_create(&outputs);
    ACaptureSessionOutput* o = add_output(outputs, stranger);
    ACameraCaptureSession *old = g_session, *made = NULL;
    int closed = g_closed;
    ACameraCaptureSession_setRepeatingRequest(old, NULL, 1, &r, NULL);
    status = ACameraDevice_createCaptureSession(g_device, outputs, &g_session_state, &made);
    UNTIL(g_closed > closed);
    SAY(" new=%d closed=%d old=%d", status, g_closed - closed, ACameraCaptureSession_capture(old, NULL, 1, &r, NULL));
    ACameraCaptureSession_close(old);
    g_session = made;
    memset(&seen, 0, sizeof seen);
    status = ACameraCaptureSession_setRepeatingRequest(made, &capture, 1, &other, NULL);
    AImage* image = NULL;
    UNTIL(AImageReader_acquireNextImage(reader, &image) == AMEDIA_OK && seen.completed);
    SAY(" draws=%d,%d,%d", status, image != NULL, seen.wrong);
    AImage_delete(image);
    ACameraCaptureSession_close(made);
    UNTIL(g_closed > closed + 1 && seen.ended);
    SAY(" ended=%d closed=%d", seen.ended, g_closed - closed);
    g_session = NULL;
    ACaptureRequest_free(none);
    ACaptureRequest_free(other);
    ACaptureRequest_free(r);
    ACaptureSessionOutput_free(o);
    ACaptureSessionOutputContainer_free(outputs);
    AImageReader_delete(reader);
    END;
}

// The camera opened again: the first one loses it.
JNIEXPORT jstring F(taken)(JNIEnv* env, jclass c) {
    BEGIN;
    ACameraDevice_StateCallbacks state = g_state;
    state.context = NULL;
    ACameraDevice* again = NULL;
    camera_status_t status = ACameraManager_openCamera(g_manager, "0", &state, &again);
    UNTIL(g_disconnected);
    ACameraCaptureSession* s = NULL;
    SAY("%d disconnected=%d errors=%d", status, g_disconnected, g_device_errors);
    SAY(" session=%d close=%d", ACameraDevice_createCaptureSession(g_device, g_outputs, &g_session_state, &s),
        ACameraDevice_close(g_device));
    // Closed in the middle of its work.
    g_device = again;
    status = ACameraDevice_createCaptureSession(g_device, g_outputs, &g_session_state, &g_session);
    ACaptureRequest* r = request_for(TEMPLATE_RECORD, g_window, NULL);
    struct Seen seen = {0};
    ACameraCaptureSession_captureCallbacks capture = g_capture;
    capture.context = &seen;
    ACameraCaptureSession_setRepeatingRequest(g_session, &capture, 1, &r, NULL);
    UNTIL(seen.completed > 3);
    camera_status_t closed = ACameraDevice_close(g_device);
    int n = seen.completed;
    usleep(200000);
    SAY(" again=%d runs=%d closed=%d quiet=%d", status, n > 3, closed, seen.completed == n);
    SAY(" after=%d", ACameraCaptureSession_capture(g_session, NULL, 1, &r, NULL));
    ACameraCaptureSession_close(g_session);
    ACaptureRequest_free(r);
    END;
}

JNIEXPORT jstring F(close)(JNIEnv* env, jclass c) {
    BEGIN;
    UNTIL(g_available >= 3);
    ACameraManager_unregisterAvailabilityCallback(g_manager, &g_availability);
    int unavailable = g_unavailable;
    ACameraDevice* d = NULL;
    camera_status_t status = ACameraManager_openCamera(g_manager, "0", &g_state, &d);
    usleep(100000);
    SAY("available=%d open=%d unregistered=%d", g_available >= 3, status, g_unavailable == unavailable);
    ACameraDevice_close(d);
    ACaptureSessionOutputContainer_free(g_outputs);
    AImageReader_delete(g_yuv);
    AImageReader_delete(g_jpeg);
    ANativeWindow_release(g_window);
    ACameraManager_delete(g_manager);
    END;
}
