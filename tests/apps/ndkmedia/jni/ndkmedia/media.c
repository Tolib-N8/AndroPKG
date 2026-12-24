// libmediandk as games, video editors and players use it: a film encoded, written, read and decoded
// again, with buffers, surfaces and callbacks. Each function returns one line for the log.
#define _GNU_SOURCE 1
#include <android/hardware_buffer.h>
#include <android/native_window_jni.h>
#include <fcntl.h>
#include <jni.h>
#include <math.h>
#include <media/NdkImageReader.h>
#include <media/NdkMediaCodec.h>
#include <media/NdkMediaDrm.h>
#include <media/NdkMediaExtractor.h>
#include <media/NdkMediaMuxer.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdbool.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>

static char g_out[2048];
#define SAY(...) snprintf(g_out + strlen(g_out), sizeof g_out - strlen(g_out), __VA_ARGS__)
#define BEGIN g_out[0] = 0
#define END return (*env)->NewStringUTF(env, g_out)
#define F(name) JNICALL Java_dev_andropkg_test_ndkmedia_MainActivity_##name

enum { W = 320, H = 240, FRAMES = 30, RATE = 44100 };
static char g_file[512];

// The film: every frame of one color, its Y growing; U and V fixed. The top quarter is white.
static int luma(int i) { return 50 + 5 * i; }

static AMediaFormat* video_format(int color) {
    AMediaFormat* f = AMediaFormat_new();
    AMediaFormat_setString(f, AMEDIAFORMAT_KEY_MIME, "video/avc");
    AMediaFormat_setInt32(f, AMEDIAFORMAT_KEY_WIDTH, W);
    AMediaFormat_setInt32(f, AMEDIAFORMAT_KEY_HEIGHT, H);
    AMediaFormat_setInt32(f, AMEDIAFORMAT_KEY_BIT_RATE, 1000000);
    AMediaFormat_setInt32(f, AMEDIAFORMAT_KEY_FRAME_RATE, 30);
    AMediaFormat_setInt32(f, AMEDIAFORMAT_KEY_I_FRAME_INTERVAL, 1);
    AMediaFormat_setInt32(f, AMEDIAFORMAT_KEY_COLOR_FORMAT, color);
    return f;
}

JNIEXPORT jstring F(formats)(JNIEnv* env, jclass c) {
    BEGIN;
    AMediaFormat* f = AMediaFormat_new();
    AMediaFormat_setInt32(f, "int", -5);
    AMediaFormat_setInt64(f, "long", 1LL << 40);
    AMediaFormat_setFloat(f, "float", 1.5f);
    AMediaFormat_setDouble(f, "double", 2.25);
    AMediaFormat_setSize(f, "size", 7);
    AMediaFormat_setString(f, "text", "hello");
    AMediaFormat_setBuffer(f, "data", "abc", 3);
    AMediaFormat_setRect(f, "rect", 1, 2, 3, 4);
    SAY("%s;", AMediaFormat_toString(f));
    AMediaFormat* g = AMediaFormat_new();
    AMediaFormat_copy(g, f);
    AMediaFormat_clear(f);
    int32_t i = 0, l, t, r, b;
    int64_t j = 0;
    float x = 0;
    double y = 0;
    size_t n = 0, size = 0;
    const char* s = NULL;
    void* data = NULL;
    bool all = AMediaFormat_getInt32(g, "int", &i) && AMediaFormat_getInt64(g, "long", &j) &&
               AMediaFormat_getFloat(g, "float", &x) && AMediaFormat_getDouble(g, "double", &y) &&
               AMediaFormat_getSize(g, "size", &n) && AMediaFormat_getString(g, "text", &s) &&
               AMediaFormat_getBuffer(g, "data", &data, &size) && AMediaFormat_getRect(g, "rect", &l, &t, &r, &b);
    SAY(" all=%d %d %lld %.1f %.2f %zu %s %.*s %d,%d,%d,%d", all, i, (long long)j, (double)x, y, n, s, (int)size,
        (char*)data, l, t, r, b);
    SAY(" wrong type=%d missing=%d cleared=[%s] keys=%s,%s,%s", AMediaFormat_getInt64(g, "int", &j),
        AMediaFormat_getInt32(g, "none", &i), AMediaFormat_toString(f), AMEDIAFORMAT_KEY_MIME,
        AMEDIAFORMAT_KEY_DURATION, AMEDIACODEC_KEY_REQUEST_SYNC_FRAME);
    AMediaFormat_delete(f);
    AMediaFormat_delete(g);
    END;
}

// Moves the encoder's output into the muxer. True at the end of the stream.
static bool drain(AMediaCodec* codec, AMediaMuxer* muxer, ssize_t* track, int64_t timeout, int* samples) {
    for (;;) {
        AMediaCodecBufferInfo info;
        ssize_t i = AMediaCodec_dequeueOutputBuffer(codec, &info, timeout);
        if (i == AMEDIACODEC_INFO_TRY_AGAIN_LATER) return false;
        if (i == AMEDIACODEC_INFO_OUTPUT_FORMAT_CHANGED) {
            AMediaFormat* f = AMediaCodec_getOutputFormat(codec);
            *track = AMediaMuxer_addTrack(muxer, f);
            AMediaFormat_delete(f);
            AMediaMuxer_start(muxer);
            continue;
        }
        if (i < 0) {
            if (i != AMEDIACODEC_INFO_OUTPUT_BUFFERS_CHANGED) return true;
            continue;
        }
        size_t size = 0;
        uint8_t* data = AMediaCodec_getOutputBuffer(codec, (size_t)i, &size);
        if (info.size > 0 && !(info.flags & AMEDIACODEC_BUFFER_FLAG_CODEC_CONFIG)) {
            if (AMediaMuxer_writeSampleData(muxer, (size_t)*track, data, &info) == AMEDIA_OK) ++*samples;
        }
        AMediaCodec_releaseOutputBuffer(codec, (size_t)i, false);
        if (info.flags & AMEDIACODEC_BUFFER_FLAG_END_OF_STREAM) return true;
    }
}

JNIEXPORT jstring F(encode)(JNIEnv* env, jclass c, jstring path) {
    BEGIN;
    const char* p = (*env)->GetStringUTFChars(env, path, NULL);
    snprintf(g_file, sizeof g_file, "%s", p);
    (*env)->ReleaseStringUTFChars(env, path, p);
    int fd = open(g_file, O_CREAT | O_RDWR | O_TRUNC, 0600);
    AMediaMuxer* muxer = AMediaMuxer_new(fd, AMEDIAMUXER_OUTPUT_FORMAT_MPEG_4);
    AMediaMuxer_setOrientationHint(muxer, 90);
    AMediaCodec* codec = AMediaCodec_createEncoderByType("video/avc");
    char* name = NULL;
    AMediaCodec_getName(codec, &name);
    SAY("named=%d", name != NULL && strlen(name) > 0);
    AMediaCodec_releaseName(codec, name);
    AMediaFormat* f = video_format(21);
    SAY(" configure=%d", AMediaCodec_configure(codec, f, NULL, NULL, AMEDIACODEC_CONFIGURE_FLAG_ENCODE));
    AMediaFormat_delete(f);
    f = AMediaCodec_getInputFormat(codec);
    int32_t stride = 0, slice = 0, color = 0;
    AMediaFormat_getInt32(f, AMEDIAFORMAT_KEY_COLOR_FORMAT, &color);
    if (!AMediaFormat_getInt32(f, AMEDIAFORMAT_KEY_STRIDE, &stride)) stride = W;
    if (!AMediaFormat_getInt32(f, AMEDIAFORMAT_KEY_SLICE_HEIGHT, &slice)) slice = H;
    AMediaFormat_delete(f);
    SAY(" input=%d:%dx%d start=%d", color, stride, slice, AMediaCodec_start(codec));
    ssize_t track = -1;
    int samples = 0;
    bool end = false;
    for (int i = 0; i <= FRAMES;) {
        ssize_t at = AMediaCodec_dequeueInputBuffer(codec, 10000);
        if (at >= 0) {
            size_t size = 0;
            uint8_t* b = AMediaCodec_getInputBuffer(codec, (size_t)at, &size);
            size_t n = (size_t)(stride * slice * 3 / 2);
            if (i == FRAMES) {
                AMediaCodec_queueInputBuffer(codec, (size_t)at, 0, 0, 0, AMEDIACODEC_BUFFER_FLAG_END_OF_STREAM);
            } else if (b && size >= n) {
                memset(b, luma(i), (size_t)(stride * slice));
                memset(b, 235, (size_t)(stride * slice / 4));
                for (int k = stride * slice; k < (int)n; k += 2) b[k] = 100, b[k + 1] = 180;
                memset(b + stride * slice, 128, (size_t)(stride * slice / 8));
                AMediaCodec_queueInputBuffer(codec, (size_t)at, 0, n, (uint64_t)i * 1000000 / 30, 0);
            }
            i++;
        }
        end = drain(codec, muxer, &track, 0, &samples);
    }
    for (int k = 0; k < 100 && !end; k++) end = drain(codec, muxer, &track, 50000, &samples);
    AMediaFormat* t = AMediaMuxer_getTrackFormat(muxer, 0);
    const char* mime = "";
    if (t) AMediaFormat_getString(t, AMEDIAFORMAT_KEY_MIME, &mime);
    SAY(" samples=%d end=%d track=%zd of %zd %s", samples, end, track, AMediaMuxer_getTrackCount(muxer), mime);
    AMediaFormat_delete(t);
    SAY(" stop=%d,%d", AMediaCodec_stop(codec), AMediaMuxer_stop(muxer));
    SAY(" delete=%d,%d", AMediaCodec_delete(codec), AMediaMuxer_delete(muxer));
    struct stat st;
    fstat(fd, &st);
    SAY(" written=%d", st.st_size > 1000);
    close(fd);
    END;
}

static ssize_t read_at(void* data, off64_t offset, void* buffer, size_t size) {
    ssize_t n = pread(*(int*)data, buffer, size, offset);
    return n > 0 ? n : -1;
}
static ssize_t get_size(void* data) {
    struct stat st;
    fstat(*(int*)data, &st);
    return st.st_size;
}
static void on_close(void* data) { *(int*)data = -1; }

static int count_samples(AMediaExtractor* x) {
    int n = 0;
    static uint8_t buffer[1 << 20];
    while (AMediaExtractor_readSampleData(x, buffer, sizeof buffer) >= 0) {
        n++;
        if (!AMediaExtractor_advance(x)) break;
    }
    return n;
}

JNIEXPORT jstring F(extract)(JNIEnv* env, jclass c) {
    BEGIN;
    AMediaExtractor* x = AMediaExtractor_new();
    int fd = open(g_file, O_RDONLY);
    SAY("fd=%d", AMediaExtractor_setDataSourceFd(x, fd, 0, get_size(&fd)));
    size_t tracks = AMediaExtractor_getTrackCount(x);
    AMediaFormat* f = AMediaExtractor_getTrackFormat(x, 0);
    const char* mime = "";
    int32_t w = 0, h = 0, rotation = 0;
    int64_t duration = 0;
    void* csd = NULL;
    size_t size = 0;
    AMediaFormat_getString(f, AMEDIAFORMAT_KEY_MIME, &mime);
    AMediaFormat_getInt32(f, AMEDIAFORMAT_KEY_WIDTH, &w);
    AMediaFormat_getInt32(f, AMEDIAFORMAT_KEY_HEIGHT, &h);
    AMediaFormat_getInt32(f, AMEDIAFORMAT_KEY_ROTATION, &rotation);
    AMediaFormat_getInt64(f, AMEDIAFORMAT_KEY_DURATION, &duration);
    bool has = AMediaFormat_getBuffer(f, AMEDIAFORMAT_KEY_CSD_0, &csd, &size) && size > 4 && ((uint8_t*)csd)[3] == 1;
    SAY(" tracks=%zu %s %dx%d rotation=%d duration=%lld csd=%d", tracks, mime, w, h, rotation,
        (long long)(duration / 100000), has);
    AMediaFormat_delete(f);
    f = AMediaExtractor_getFileFormat(x);
    mime = "";
    AMediaFormat_getString(f, AMEDIAFORMAT_KEY_MIME, &mime);
    SAY(" file=%s none=%d", mime, AMediaExtractor_getTrackFormat(x, 5) == NULL);
    AMediaFormat_delete(f);
    SAY(" select=%d first=%lld:%u:%d size=%d", AMediaExtractor_selectTrack(x, 0),
        (long long)AMediaExtractor_getSampleTime(x), AMediaExtractor_getSampleFlags(x),
        AMediaExtractor_getSampleTrackIndex(x), AMediaExtractor_getSampleSize(x) > 0);
    f = AMediaFormat_new();
    int32_t sync = 0;
    AMediaExtractor_getSampleFormat(x, f);
    AMediaFormat_getInt32(f, AMEDIAFORMAT_KEY_IS_SYNC_FRAME, &sync);
    AMediaFormat_delete(f);
    SAY(" sync=%d samples=%d after=%lld,%d", sync, count_samples(x), (long long)AMediaExtractor_getSampleTime(x),
        AMediaExtractor_getSampleTrackIndex(x));
    SAY(" seek=%d", AMediaExtractor_seekTo(x, 0, AMEDIAEXTRACTOR_SEEK_CLOSEST_SYNC));
    SAY(" again=%d delete=%d", count_samples(x), AMediaExtractor_delete(x));

    x = AMediaExtractor_new();
    AMediaDataSource* s = AMediaDataSource_new();
    int source = fd;
    AMediaDataSource_setUserdata(s, &source);
    AMediaDataSource_setReadAt(s, read_at);
    AMediaDataSource_setGetSize(s, get_size);
    AMediaDataSource_setClose(s, on_close);
    SAY(" custom=%d", AMediaExtractor_setDataSourceCustom(x, s));
    AMediaExtractor_selectTrack(x, 0);
    SAY(":%d", count_samples(x));
    AMediaExtractor_delete(x);
    AMediaDataSource_close(s);
    AMediaDataSource_delete(s);
    SAY(" closed=%d", source == -1);
    close(fd);

    x = AMediaExtractor_new();
    SAY(" path=%d", AMediaExtractor_setDataSource(x, g_file));
    AMediaExtractor_delete(x);
    x = AMediaExtractor_new();
    SAY(" missing=%d", AMediaExtractor_setDataSource(x, "/data/none.mp4"));
    AMediaExtractor_delete(x);
    END;
}

// The images of a reader: how many came (to the listener's thread), and what they look like.
typedef struct {
    atomic_int calls, images, right;
    int last_y, last_u, last_v, planes, row, pixel, hardware;
    int64_t time;
    pthread_t thread;
    AImageReader* reader;
} Images;

static void on_image(void* data, AImageReader* r) {
    Images* im = data;
    im->calls++;
    im->thread = pthread_self();
    AImage* i = NULL;
    while (AImageReader_acquireNextImage(r, &i) == AMEDIA_OK) {
        uint8_t *y, *u, *v;
        int n;
        AImage_getPlaneData(i, 0, &y, &n);
        AImage_getPlaneData(i, 1, &u, &n);
        AImage_getPlaneData(i, 2, &v, &n);
        AImage_getPlaneRowStride(i, 0, &im->row);
        AImage_getPlanePixelStride(i, 1, &im->pixel);
        AImage_getNumberOfPlanes(i, &im->planes);
        im->last_y = y[W * H / 2 + W / 2];
        im->last_u = u[H / 4 * W + W / 2];
        im->last_v = v[H / 4 * W + W / 2];
        AImage_getTimestamp(i, &im->time);
        AHardwareBuffer* b = NULL;
        im->hardware = AImage_getHardwareBuffer(i, &b) == AMEDIA_OK && b != NULL;
        if (abs(im->last_y - luma(im->images)) < 6) im->right++;
        im->images++;
        AImage_delete(i);
    }
}

static atomic_int g_rendered;
static void on_rendered(AMediaCodec* codec, void* data, int64_t time, int64_t nano) { g_rendered++; }

// Decodes the film into `window`, or into buffers; how many frames.
static int decode(ANativeWindow* window, int* right) {
    AMediaExtractor* x = AMediaExtractor_new();
    AMediaExtractor_setDataSource(x, g_file);
    AMediaFormat* f = AMediaExtractor_getTrackFormat(x, 0);
    AMediaExtractor_selectTrack(x, 0);
    AMediaCodec* codec = AMediaCodec_createDecoderByType("video/avc");
    if (!window) AMediaFormat_setInt32(f, AMEDIAFORMAT_KEY_COLOR_FORMAT, 21);
    media_status_t status = AMediaCodec_configure(codec, f, window, NULL, 0);
    AMediaFormat_delete(f);
    if (window) AMediaCodec_setOnFrameRenderedCallback(codec, on_rendered, NULL);
    status |= AMediaCodec_start(codec);
    int frames = 0;
    bool sent = false;
    for (int k = 0; status == AMEDIA_OK && k < 2000; k++) {
        ssize_t at = sent ? -1 : AMediaCodec_dequeueInputBuffer(codec, 0);
        if (at >= 0) {
            size_t size;
            uint8_t* b = AMediaCodec_getInputBuffer(codec, (size_t)at, &size);
            ssize_t n = AMediaExtractor_readSampleData(x, b, size);
            sent = n < 0;
            AMediaCodec_queueInputBuffer(codec, (size_t)at, 0, sent ? 0 : (size_t)n,
                                         sent ? 0 : (uint64_t)AMediaExtractor_getSampleTime(x),
                                         sent ? AMEDIACODEC_BUFFER_FLAG_END_OF_STREAM : 0);
            AMediaExtractor_advance(x);
        }
        AMediaCodecBufferInfo info;
        at = AMediaCodec_dequeueOutputBuffer(codec, &info, 5000);
        if (at < 0) continue;
        if (info.size > 0) {
            if (!window) {
                size_t size;
                uint8_t* b = AMediaCodec_getOutputBuffer(codec, (size_t)at, &size);
                if (b && abs(b[info.offset + W * H / 2] - luma(frames)) < 6) ++*right;
            }
            frames++;
        }
        AMediaCodec_releaseOutputBuffer(codec, (size_t)at, window != NULL && info.size > 0);
        if (window) usleep(3000);  // (the reader keeps only a few frames)
        if (info.flags & AMEDIACODEC_BUFFER_FLAG_END_OF_STREAM) break;
    }
    AMediaCodec_stop(codec);
    AMediaCodec_delete(codec);
    AMediaExtractor_delete(x);
    return frames;
}

JNIEXPORT jstring F(decodeToImages)(JNIEnv* env, jclass c) {
    BEGIN;
    int right = 0, frames = decode(NULL, &right);
    SAY("buffers=%d right=%d", frames, right);
    Images im = {0};
    SAY(" reader=%d", AImageReader_new(W, H, AIMAGE_FORMAT_YUV_420_888, 4, &im.reader));
    AImageReader_ImageListener l = {.context = &im, .onImageAvailable = on_image};
    AImageReader_setImageListener(im.reader, &l);
    ANativeWindow* window = NULL;
    AImageReader_getWindow(im.reader, &window);
    frames = decode(window, &right);
    for (int k = 0; k < 100 && im.images < frames; k++) usleep(10000);
    SAY(" surface=%d images=%d right=%d planes=%d row=%d pixel=%d uv=%d,%d time=%lld hardware=%d", frames, im.images,
        im.right, im.planes, im.row, im.pixel, abs(im.last_u - 100) < 6, abs(im.last_v - 180) < 6,
        (long long)(im.time / 1000000), im.hardware);
    SAY(" thread=%d rendered=%d", !pthread_equal(im.thread, pthread_self()), g_rendered > 0);
    AImageReader_delete(im.reader);
    END;
}

// Into a view: turned as the file says (90 degrees clockwise: its top is on the right).
JNIEXPORT jstring F(play)(JNIEnv* env, jclass c, jobject surface) {
    BEGIN;
    ANativeWindow* window = ANativeWindow_fromSurface(env, surface);
    int before = g_rendered, frames = decode(window, NULL);
    usleep(200000);
    SAY("frames=%d rendered=%d", frames, g_rendered - before);
    ANativeWindow_release(window);
    END;
}

// Drawn by the CPU into a reader's window.
static void draw(ANativeWindow* w, uint32_t rgba) {
    ANativeWindow_Buffer b;
    if (ANativeWindow_lock(w, &b, NULL) != 0) return;
    for (int y = 0; y < b.height; y++)
        for (int x = 0; x < b.width; x++) ((uint32_t*)b.bits)[y * b.stride + x] = rgba;
    ANativeWindow_unlockAndPost(w);
}

JNIEXPORT jstring F(images)(JNIEnv* env, jclass c) {
    BEGIN;
    AImageReader* r = NULL;
    AImage *a = NULL, *b = NULL, *d = NULL;
    SAY("bad=%d", AImageReader_new(0, 10, AIMAGE_FORMAT_RGBA_8888, 2, &r));
    AImageReader_newWithUsage(32, 24, AIMAGE_FORMAT_RGBA_8888, AHARDWAREBUFFER_USAGE_CPU_READ_OFTEN, 2, &r);
    int32_t w, h, f, m;
    AImageReader_getWidth(r, &w);
    AImageReader_getHeight(r, &h);
    AImageReader_getFormat(r, &f);
    AImageReader_getMaxImages(r, &m);
    SAY(" %dx%d format=%d max=%d empty=%d", w, h, f, m, AImageReader_acquireNextImage(r, &a));
    ANativeWindow* window;
    AImageReader_getWindow(r, &window);
    draw(window, 0xff0000ff);
    draw(window, 0xff00ff00);
    int fence = 5;
    SAY(" next=%d", AImageReader_acquireNextImageAsync(r, &a, &fence));
    SAY(" fence=%d second=%d", fence, AImageReader_acquireNextImage(r, &b));
    draw(window, 0xffff0000);
    SAY(" third=%d", AImageReader_acquireNextImage(r, &d));
    uint8_t *pa = NULL, *pb = NULL;
    int na = 0, nb = 0, row = 0;
    AImage_getPlaneData(a, 0, &pa, &na);
    AImage_getPlaneData(b, 0, &pb, &nb);
    AImage_getPlaneRowStride(a, 0, &row);
    SAY(" pixels=%08x,%08x row=%d bytes=%d", *(uint32_t*)pa, *(uint32_t*)pb, row, na >= row * 23 + 32 * 4);
    AImageCropRect crop;
    AImage_getCropRect(a, &crop);
    SAY(" crop=%d,%d,%d,%d plane1=%d", crop.left, crop.top, crop.right, crop.bottom,
        AImage_getPlaneData(a, 1, &pb, &nb));
    AImage_delete(a);
    AImage_deleteAsync(b, -1);
    draw(window, 0xff112233);
    draw(window, 0xff445566);
    SAY(" latest=%d", AImageReader_acquireLatestImage(r, &a));
    AImage_getPlaneData(a, 0, &pa, &na);
    SAY(":%08x", *(uint32_t*)pa);
    AHardwareBuffer* buffer = NULL;
    AHardwareBuffer_Desc desc = {0};
    AImage_getHardwareBuffer(a, &buffer);
    if (buffer) AHardwareBuffer_describe(buffer, &desc);
    SAY(" buffer=%ux%u:%u", desc.width, desc.height, desc.format);
    AImage_delete(a);
    AImageReader_delete(r);
    AImageReader_newWithUsage(32, 24, AIMAGE_FORMAT_PRIVATE, AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE, 2, &r);
    AImageReader_getWindow(r, &window);
    draw(window, 0xff0000ff);
    a = NULL;
    AImageReader_acquireNextImage(r, &a);
    SAY(" private=%d", a ? AImage_getPlaneData(a, 0, &pa, &na) : 1);
    AImage_delete(a);
    AImageReader_delete(r);
    END;
}

// A tone through the AAC encoder and, with callbacks, back through the decoder.
typedef struct {
    pthread_mutex_t lock;
    pthread_cond_t cond;
    uint8_t* packets[400];
    int sizes[400], n, next, formats, errors;
    int64_t frames, energy;
    int channels, rate;
    bool done;
} Audio;

static void on_input(AMediaCodec* codec, void* data, int32_t index) {
    Audio* a = data;
    pthread_mutex_lock(&a->lock);
    size_t size;
    uint8_t* b = AMediaCodec_getInputBuffer(codec, (size_t)index, &size);
    if (a->next < a->n) {
        memcpy(b, a->packets[a->next], (size_t)a->sizes[a->next]);
        AMediaCodec_queueInputBuffer(codec, (size_t)index, 0, (size_t)a->sizes[a->next],
                                     (uint64_t)a->next * 1024 * 1000000 / RATE, 0);
        a->next++;
    } else if (a->next == a->n) {
        AMediaCodec_queueInputBuffer(codec, (size_t)index, 0, 0, 0, AMEDIACODEC_BUFFER_FLAG_END_OF_STREAM);
        a->next++;
    }
    pthread_mutex_unlock(&a->lock);
}
static void on_output(AMediaCodec* codec, void* data, int32_t index, AMediaCodecBufferInfo* info) {
    Audio* a = data;
    pthread_mutex_lock(&a->lock);
    size_t size;
    int16_t* s = (int16_t*)(AMediaCodec_getOutputBuffer(codec, (size_t)index, &size) + info->offset);
    for (int i = 0; i < info->size / 2; i++) a->energy += abs(s[i]);
    a->frames += info->size / 2 / (a->channels ? a->channels : 1);
    AMediaCodec_releaseOutputBuffer(codec, (size_t)index, false);
    if (info->flags & AMEDIACODEC_BUFFER_FLAG_END_OF_STREAM) {
        a->done = true;
        pthread_cond_signal(&a->cond);
    }
    pthread_mutex_unlock(&a->lock);
}
static void on_format(AMediaCodec* codec, void* data, AMediaFormat* f) {
    Audio* a = data;
    pthread_mutex_lock(&a->lock);
    a->formats++;
    AMediaFormat_getInt32(f, AMEDIAFORMAT_KEY_CHANNEL_COUNT, &a->channels);
    AMediaFormat_getInt32(f, AMEDIAFORMAT_KEY_SAMPLE_RATE, &a->rate);
    AMediaFormat_delete(f);
    pthread_mutex_unlock(&a->lock);
}
static void on_error(AMediaCodec* codec, void* data, media_status_t e, int32_t action, const char* detail) {
    ((Audio*)data)->errors++;
}

JNIEXPORT jstring F(audio)(JNIEnv* env, jclass c) {
    BEGIN;
    static Audio a;
    memset(&a, 0, sizeof a);
    pthread_mutex_init(&a.lock, NULL);
    pthread_cond_init(&a.cond, NULL);
    AMediaCodec* codec = AMediaCodec_createEncoderByType("audio/mp4a-latm");
    AMediaFormat* f = AMediaFormat_new();
    AMediaFormat_setString(f, AMEDIAFORMAT_KEY_MIME, "audio/mp4a-latm");
    AMediaFormat_setInt32(f, AMEDIAFORMAT_KEY_SAMPLE_RATE, RATE);
    AMediaFormat_setInt32(f, AMEDIAFORMAT_KEY_CHANNEL_COUNT, 1);
    AMediaFormat_setInt32(f, AMEDIAFORMAT_KEY_BIT_RATE, 96000);
    AMediaFormat_setInt32(f, AMEDIAFORMAT_KEY_AAC_PROFILE, 2);
    SAY("encoder=%d", AMediaCodec_configure(codec, f, NULL, NULL, AMEDIACODEC_CONFIGURE_FLAG_ENCODE));
    AMediaCodec_start(codec);
    AMediaFormat* out = NULL;
    int sent = 0;
    for (int k = 0; k < 2000; k++) {
        ssize_t at = sent > RATE ? -1 : AMediaCodec_dequeueInputBuffer(codec, 0);
        if (at >= 0) {
            size_t size;
            int16_t* b = (int16_t*)AMediaCodec_getInputBuffer(codec, (size_t)at, &size);
            int n = size / 2 > 1024 ? 1024 : (int)(size / 2);
            bool last = sent + n > RATE;
            for (int i = 0; i < n; i++) b[i] = (int16_t)(8000 * sin((sent + i) * 2 * M_PI * 440 / RATE));
            AMediaCodec_queueInputBuffer(codec, (size_t)at, 0, (size_t)n * 2, (uint64_t)sent * 1000000 / RATE,
                                         last ? AMEDIACODEC_BUFFER_FLAG_END_OF_STREAM : 0);
            sent += n;
        }
        AMediaCodecBufferInfo info;
        at = AMediaCodec_dequeueOutputBuffer(codec, &info, 5000);
        if (at == AMEDIACODEC_INFO_OUTPUT_FORMAT_CHANGED) out = AMediaCodec_getOutputFormat(codec);
        if (at < 0) continue;
        if (info.size > 0 && !(info.flags & AMEDIACODEC_BUFFER_FLAG_CODEC_CONFIG) && a.n < 400) {
            size_t size;
            uint8_t* b = AMediaCodec_getOutputBuffer(codec, (size_t)at, &size);
            a.packets[a.n] = malloc((size_t)info.size);
            memcpy(a.packets[a.n], b + info.offset, (size_t)info.size);
            a.sizes[a.n++] = info.size;
        }
        AMediaCodec_releaseOutputBuffer(codec, (size_t)at, false);
        if (info.flags & AMEDIACODEC_BUFFER_FLAG_END_OF_STREAM) break;
    }
    AMediaCodec_delete(codec);
    SAY(" packets=%d format=%d", a.n > 40 && a.n < 50, out != NULL);
    codec = AMediaCodec_createDecoderByType("audio/mp4a-latm");
    AMediaCodecOnAsyncNotifyCallback cb = {on_input, on_output, on_format, on_error};
    SAY(" callback=%d", AMediaCodec_setAsyncNotifyCallback(codec, cb, &a));
    SAY(" configure=%d", AMediaCodec_configure(codec, out, NULL, NULL, 0));
    SAY(" start=%d", AMediaCodec_start(codec));
    struct timespec until;
    clock_gettime(CLOCK_REALTIME, &until);
    until.tv_sec += 5;
    pthread_mutex_lock(&a.lock);
    while (!a.done && pthread_cond_timedwait(&a.cond, &a.lock, &until) == 0) {}
    pthread_mutex_unlock(&a.lock);
    SAY(" done=%d all=%d loud=%d %d:%d formats=%d errors=%d", a.done, llabs(a.frames - a.n * 1024) <= 2112,
        a.frames && llabs(a.energy / a.frames / a.channels - 5093) < 400, a.channels, a.rate, a.formats > 0, a.errors);
    SAY(" delete=%d", AMediaCodec_delete(codec));
    for (int i = 0; i < a.n; i++) free(a.packets[i]);
    AMediaFormat_delete(out);
    AMediaFormat_delete(f);
    END;
}

// Frames drawn into an encoder's surface, its own and a persistent one, from a thread Java never saw.
static void* surfaces_thread(void* arg) {
    for (int persistent = 0; persistent < 2; persistent++) {
        AMediaCodec* codec = AMediaCodec_createEncoderByType("video/avc");
        AMediaFormat* f = video_format(0x7F000789);
        ANativeWindow* window = NULL;
        media_status_t s = AMediaCodec_configure(codec, f, NULL, NULL, AMEDIACODEC_CONFIGURE_FLAG_ENCODE);
        if (persistent) {
            s |= AMediaCodec_createPersistentInputSurface(&window);
            s |= AMediaCodec_setInputSurface(codec, window);
        } else {
            s |= AMediaCodec_createInputSurface(codec, &window);
        }
        s |= AMediaCodec_start(codec);
        AMediaFormat_delete(f);
        AMediaFormat* p = AMediaFormat_new();
        AMediaFormat_setInt32(p, AMEDIACODEC_KEY_VIDEO_BITRATE, 500000);
        AMediaFormat_setInt32(p, AMEDIACODEC_KEY_REQUEST_SYNC_FRAME, 0);
        SAY("%s=%d window=%dx%d parameters=%d", persistent ? " persistent" : "own", s, ANativeWindow_getWidth(window),
            ANativeWindow_getHeight(window), AMediaCodec_setParameters(codec, p));
        AMediaFormat_delete(p);
        int samples = 0, config = 0;
        bool end = false;
        for (int i = 0; i < 400 && !end; i++) {
            if (i < 5) draw(window, 0xff000000u | (uint32_t)(i * 40));
            if (i < 5) usleep(20000);
            if (i == 5) s = AMediaCodec_signalEndOfInputStream(codec);
            AMediaCodecBufferInfo info;
            ssize_t at = AMediaCodec_dequeueOutputBuffer(codec, &info, 10000);
            if (at < 0) continue;
            if (info.flags & AMEDIACODEC_BUFFER_FLAG_CODEC_CONFIG) config++;
            else if (info.size > 0) samples++;
            end = info.flags & AMEDIACODEC_BUFFER_FLAG_END_OF_STREAM;
            AMediaCodec_releaseOutputBuffer(codec, (size_t)at, false);
        }
        SAY(" signal=%d samples=%d config=%d end=%d", s, samples, config, end);
        AMediaCodec_delete(codec);
    }
    return NULL;
}
JNIEXPORT jstring F(surfaces)(JNIEnv* env, jclass c) {
    BEGIN;
    pthread_t t;
    pthread_create(&t, NULL, surfaces_thread, NULL);
    pthread_join(t, NULL);
    END;
}

JNIEXPORT jstring F(wrong)(JNIEnv* env, jclass c) {
    BEGIN;
    SAY("codec=%d", AMediaCodec_createCodecByName("none.such") == NULL);
    SAY(" type=%d", AMediaCodec_createDecoderByType("video/none") == NULL);
    AMediaCodec* codec = AMediaCodec_createDecoderByType("video/avc");
    AMediaCodecBufferInfo info;
    SAY(" early=%d,%d", AMediaCodec_start(codec) != AMEDIA_OK, AMediaCodec_dequeueOutputBuffer(codec, &info, 0) < -100);
    AMediaCodec_delete(codec);
    const AMediaUUID widevine = {0xed, 0xef, 0x8b, 0xa9, 0x79, 0xd6, 0x4a, 0xce,
                                 0xa3, 0xc8, 0x27, 0xdc, 0xd5, 0x1d, 0x21, 0xed};
    SAY(" drm=%d,%d", AMediaDrm_isCryptoSchemeSupported(widevine, NULL), AMediaDrm_createByUUID(widevine) != NULL);
    uint8_t key[16] = {1}, iv[16] = {2}, got[16];
    size_t clear[2] = {10, 20}, secret[2] = {30, 40}, sizes[2];
    AMediaCodecCryptoInfo* i = AMediaCodecCryptoInfo_new(2, key, iv, AMEDIACODECRYPTOINFO_MODE_AES_CTR, clear, secret);
    AMediaCodecCryptoInfo_getKey(i, got);
    AMediaCodecCryptoInfo_getEncryptedBytes(i, sizes);
    SAY(" crypto=%zu:%d:%d:%zu", AMediaCodecCryptoInfo_getNumSubSamples(i), AMediaCodecCryptoInfo_getMode(i), got[0],
        sizes[1]);
    AMediaCodecCryptoInfo_delete(i);
    SAY(" muxer=%d", AMediaMuxer_new(-1, AMEDIAMUXER_OUTPUT_FORMAT_MPEG_4) == NULL);
    END;
}
