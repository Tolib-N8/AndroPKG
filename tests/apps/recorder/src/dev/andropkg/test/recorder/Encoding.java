package dev.andropkg.test.recorder;

import android.graphics.Canvas;
import android.media.Image;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.opengl.EGLSurface;
import android.opengl.GLES20;
import android.os.Handler;
import android.os.HandlerThread;
import android.view.Surface;
import java.io.File;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** MediaCodec's encoders and MediaMuxer: every way of giving frames and sound. */
final class Encoding {
    private static final int FRAMES = 30;
    private final File dir;

    Encoding(File dir) { this.dir = dir; }

    private static void log(String s) { MainActivity.log(s); }

    void list() throws Exception {
        MediaCodecList all = new MediaCodecList(MediaCodecList.REGULAR_CODECS);
        StringBuilder s = new StringBuilder();
        for (String mime : new String[] {"video/avc", "video/hevc", "audio/mp4a-latm", "audio/opus", "video/x-vnd.on2.vp9"}) {
            MediaFormat f = mime.startsWith("video") ? MediaFormat.createVideoFormat(mime, 1280, 720)
                    : MediaFormat.createAudioFormat(mime, 48000, 2);
            s.append(' ').append(all.findEncoderForFormat(f));
        }
        MediaCodec c = MediaCodec.createEncoderByType("video/avc");
        MediaCodecInfo.CodecCapabilities caps = c.getCodecInfo().getCapabilitiesForType("video/avc");
        boolean surface = false, flexible = false;
        for (int f : caps.colorFormats) {
            surface |= f == MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface;
            flexible |= f == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible;
        }
        log("encoders" + s + " encoder=" + c.getCodecInfo().isEncoder() + " surface=" + surface + " flexible=" + flexible
                + " 1080p=" + caps.getVideoCapabilities().areSizeAndRateSupported(1920, 1080, 30));
        c.release();
    }

    /** Takes what an encoder gives until its end; starts the muxer when all tracks are there. */
    private static final class Drain {
        final MediaMuxer muxer;
        final int tracks;
        int added, packets, keys, configs;

        Drain(MediaMuxer m, int tracks) {
            muxer = m;
            this.tracks = tracks;
        }

        /** True at the end of the stream. */
        boolean run(MediaCodec c, int[] track, long timeoutUs) {
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            while (true) {
                int i = c.dequeueOutputBuffer(info, timeoutUs);
                if (i == MediaCodec.INFO_TRY_AGAIN_LATER) return false;
                if (i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    track[0] = muxer.addTrack(c.getOutputFormat());
                    if (++added < tracks) return false;  // (packets come when the other track is there, too)
                    muxer.start();
                    continue;
                }
                if (i < 0) continue;
                if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) configs++;
                else if (info.size > 0) {
                    packets++;
                    if ((info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0) keys++;
                    muxer.writeSampleData(track[0], c.getOutputBuffer(i), info);
                }
                c.releaseOutputBuffer(i, false);
                if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) return true;
            }
        }
    }

    private static MediaFormat video(String mime, int w, int h, int color) {
        MediaFormat f = MediaFormat.createVideoFormat(mime, w, h);
        f.setInteger(MediaFormat.KEY_COLOR_FORMAT, color);
        f.setInteger(MediaFormat.KEY_BIT_RATE, 2000000);
        f.setInteger(MediaFormat.KEY_FRAME_RATE, 30);
        f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
        return f;
    }

    /** H.264 from an Image and from NV12 in a buffer; the left half red, the right half blue. */
    void buffers() throws Exception {
        final int w = 320, h = 240;
        File out = new File(dir, "avc.mp4");
        MediaCodec c = MediaCodec.createEncoderByType("video/avc");
        c.configure(video("video/avc", w, h, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible), null, null,
                MediaCodec.CONFIGURE_FLAG_ENCODE);
        c.start();
        MediaMuxer m = new MediaMuxer(out.getPath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        m.setOrientationHint(90);
        Drain d = new Drain(m, 1);
        int[] track = {-1};
        int sent = 0;
        boolean end = false;
        for (int spins = 0; !end && spins < 2000; spins++) {
            int in = sent <= FRAMES ? c.dequeueInputBuffer(1000) : -1;
            if (in >= 0 && sent == FRAMES) {
                c.queueInputBuffer(in, 0, 0, sent * 1000000L / 30, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                sent++;
            } else if (in >= 0) {
                Image image = c.getInputImage(in);
                for (int p = 0; p < 3; p++) {
                    Image.Plane plane = image.getPlanes()[p];
                    ByteBuffer b = plane.getBuffer();
                    int pw = p == 0 ? w : w / 2, ph = p == 0 ? h : h / 2;
                    byte left = (byte) (p == 0 ? 63 : p == 1 ? 102 : 240), right = (byte) (p == 0 ? 32 : p == 1 ? 240 : 118);
                    for (int y = 0; y < ph; y++) {
                        for (int x = 0; x < pw; x++) {
                            b.put(y * plane.getRowStride() + x * plane.getPixelStride(), x < pw / 2 ? left : right);
                        }
                    }
                }
                c.queueInputBuffer(in, 0, w * h * 3 / 2, sent * 1000000L / 30, 0);
                sent++;
            }
            end = d.run(c, track, 1000);
        }
        c.stop();
        c.release();
        m.stop();
        m.release();
        log("avc buffers end=" + end + " packets=" + d.packets + " keys=" + (d.keys >= 1 && d.keys < 5) + " config=" + d.configs
                + " " + Check.video(out) + " seconds=" + Check.near(Check.durationMs(out), 1000, 40) + " top="
                + Check.pixel(out, 500, .5f, .25f) + " bottom=" + Check.pixel(out, 500, .5f, .75f));
    }

    /** H.265 with callbacks, from a Canvas on the input surface: green, then blue. */
    void canvasAsync() throws Exception {
        File out = new File(dir, "hevc.mp4");
        HandlerThread t = new HandlerThread("encoder");
        t.start();
        CountDownLatch done = new CountDownLatch(1);
        MediaMuxer m = new MediaMuxer(out.getPath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        MediaCodec c = MediaCodec.createEncoderByType("video/hevc");
        String[] problem = {"none"};
        c.setCallback(new MediaCodec.Callback() {
            int track;
            @Override public void onInputBufferAvailable(MediaCodec x, int i) { problem[0] = "an input buffer with a surface"; }
            @Override public void onOutputFormatChanged(MediaCodec x, MediaFormat f) {
                track = m.addTrack(f);
                m.start();
            }
            @Override public void onOutputBufferAvailable(MediaCodec x, int i, MediaCodec.BufferInfo info) {
                if (info.size > 0) m.writeSampleData(track, x.getOutputBuffer(i), info);
                x.releaseOutputBuffer(i, false);
                if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) done.countDown();
            }
            @Override public void onError(MediaCodec x, MediaCodec.CodecException e) { problem[0] = e.toString(); }
        }, new Handler(t.getLooper()));
        c.configure(video("video/hevc", 640, 480, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface), null, null,
                MediaCodec.CONFIGURE_FLAG_ENCODE);
        Surface s = c.createInputSurface();
        c.start();
        for (int i = 0; i < FRAMES; i++) {
            Canvas canvas = s.lockHardwareCanvas();
            canvas.drawColor(i < FRAMES / 2 ? 0xff00ff00 : 0xff0000ff);
            s.unlockCanvasAndPost(canvas);
            Thread.sleep(33);
        }
        c.signalEndOfInputStream();
        boolean end = done.await(3, TimeUnit.SECONDS);
        c.stop();
        c.release();
        s.release();
        t.quitSafely();
        m.stop();
        m.release();
        log("hevc canvas end=" + end + " problem=" + problem[0] + " " + Check.video(out) + " start=" + Check.pixel(out, 200, .5f, .5f)
                + " later=" + Check.pixel(out, 900, .5f, .5f));
    }

    /** H.264 from OpenGL with its own frame times, and AAC, in one file: a transcoder. */
    void gl() throws Exception {
        final int w = 640, h = 480, frames = 60, rate = 44100;
        File out = new File(dir, "gl.mp4");
        MediaCodec v = MediaCodec.createEncoderByType("video/avc");
        v.configure(video("video/avc", w, h, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface), null, null,
                MediaCodec.CONFIGURE_FLAG_ENCODE);
        Surface s = v.createInputSurface();
        v.start();
        MediaCodec a = MediaCodec.createEncoderByType("audio/mp4a-latm");
        MediaFormat af = MediaFormat.createAudioFormat("audio/mp4a-latm", rate, 2);
        af.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
        af.setInteger(MediaFormat.KEY_BIT_RATE, 128000);
        a.configure(af, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        a.start();

        EGLDisplay display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        int[] version = new int[2], n = new int[1];
        EGL14.eglInitialize(display, version, 0, version, 1);
        EGLConfig[] configs = new EGLConfig[1];
        EGL14.eglChooseConfig(display, new int[] {EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGLExt.EGL_RECORDABLE_ANDROID, 1, EGL14.EGL_NONE}, 0, configs, 0, 1, n, 0);
        EGLContext context = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT,
                new int[] {EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE}, 0);
        EGLSurface es = EGL14.eglCreateWindowSurface(display, configs[0], s, new int[] {EGL14.EGL_NONE}, 0);
        EGL14.eglMakeCurrent(display, es, es, context);

        MediaMuxer m = new MediaMuxer(out.getPath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        // The muxer starts with both formats, so what comes before is kept in the encoders.
        long t0 = System.nanoTime();
        int[] vt = {-1}, at = {-1};
        Drain d = new Drain(m, 2);
        int sample = 0;
        boolean fed = false, vEnd = false, aEnd = false;
        for (int i = 0, spins = 0; (!vEnd || !aEnd) && spins < 4000; spins++) {
            if (i < frames) {
                GLES20.glViewport(0, 0, w, h);
                GLES20.glClearColor(1, 0, 0, 1);
                GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
                GLES20.glEnable(GLES20.GL_SCISSOR_TEST);
                GLES20.glScissor(0, 0, w, h / 2);  // (the lower half)
                GLES20.glClearColor(1, 1, 1, 1);
                GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
                GLES20.glDisable(GLES20.GL_SCISSOR_TEST);
                EGLExt.eglPresentationTimeANDROID(display, es, i * 1000000000L / 30);
                EGL14.eglSwapBuffers(display, es);
                if (++i == frames) v.signalEndOfInputStream();
            }
            int in = fed ? -1 : a.dequeueInputBuffer(0);
            if (in >= 0) {
                ByteBuffer b = a.getInputBuffer(in).order(ByteOrder.nativeOrder());
                b.clear();
                int start = sample, count = Math.min(b.remaining() / 4, rate * 2 - sample);
                for (int k = 0; k < count; k++, sample++) {
                    short x = (short) (Math.sin(2 * Math.PI * 1000 * sample / rate) * 16384);
                    b.putShort(x).putShort(x);
                }
                fed = sample >= rate * 2;
                a.queueInputBuffer(in, 0, count * 4, start * 1000000L / rate, fed ? MediaCodec.BUFFER_FLAG_END_OF_STREAM : 0);
            }
            if (!vEnd && (vt[0] < 0 || d.added == 2)) vEnd = d.run(v, vt, 0);
            if (!aEnd && (at[0] < 0 || d.added == 2)) aEnd = d.run(a, at, 0);
        }
        long ms = (System.nanoTime() - t0) / 1000000;
        EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
        EGL14.eglDestroySurface(display, es);
        EGL14.eglDestroyContext(display, context);
        v.release();
        a.release();
        s.release();
        m.stop();
        m.release();
        log("gl transcode end=" + (vEnd && aEnd) + " faster than real time=" + (ms < 1500) + " " + Check.sound(out) + " seconds="
                + Check.near(Check.durationMs(out), 2000, 60) + " top=" + Check.pixel(out, 1000, .5f, .25f) + " bottom="
                + Check.pixel(out, 1000, .5f, .75f));
        log("gl transcode took " + ms + " ms");
    }

    void opus() throws Exception {
        final int rate = 48000;
        File out = new File(dir, "opus.ogg");
        MediaCodec c = MediaCodec.createEncoderByType("audio/opus");
        MediaFormat f = MediaFormat.createAudioFormat("audio/opus", rate, 1);
        f.setInteger(MediaFormat.KEY_BIT_RATE, 64000);
        c.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        c.start();
        MediaMuxer m = new MediaMuxer(out.getPath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_OGG);
        Drain d = new Drain(m, 1);
        int[] track = {-1};
        int sample = 0;
        boolean fed = false, end = false;
        for (int spins = 0; !end && spins < 2000; spins++) {
            int in = fed ? -1 : c.dequeueInputBuffer(1000);
            if (in >= 0) {
                ByteBuffer b = c.getInputBuffer(in).order(ByteOrder.nativeOrder());
                b.clear();
                int start = sample, count = Math.min(b.remaining() / 2, rate - sample);
                for (int k = 0; k < count; k++, sample++) b.putShort((short) (Math.sin(2 * Math.PI * 1000 * sample / rate) * 16384));
                fed = sample >= rate;
                c.queueInputBuffer(in, 0, count * 2, start * 1000000L / rate, fed ? MediaCodec.BUFFER_FLAG_END_OF_STREAM : 0);
            }
            end = d.run(c, track, 1000);
        }
        c.release();
        m.stop();
        m.release();
        log("opus end=" + end + " " + Check.sound(out));
    }

    /** The tracks of a file in a new one, as video trimmers do. */
    void remux() throws Exception {
        File from = new File(dir, "gl.mp4"), out = new File(dir, "remux.mp4");
        MediaExtractor x = new MediaExtractor();
        x.setDataSource(from.getPath());
        MediaMuxer m = new MediaMuxer(out.getPath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        int[] track = new int[x.getTrackCount()];
        for (int i = 0; i < track.length; i++) {
            track[i] = m.addTrack(x.getTrackFormat(i));
            x.selectTrack(i);
        }
        m.start();
        ByteBuffer b = ByteBuffer.allocate(1 << 20);  // (an array's)
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        for (int n; (n = x.readSampleData(b, 0)) >= 0; x.advance()) {
            info.set(0, n, x.getSampleTime(), x.getSampleFlags());
            m.writeSampleData(track[x.getSampleTrackIndex()], b, info);
        }
        m.stop();
        m.release();
        x.release();
        log("remux tracks=" + track.length + " " + Check.sound(out) + " seconds=" + Check.near(Check.durationMs(out), 2000, 80)
                + " top=" + Check.pixel(out, 1000, .5f, .25f));
    }
}
