package dev.andropkg.system;

import android.media.MediaCodec;
import android.media.MediaFormat;
import android.os.Handler;
import android.os.HandlerThread;

/**
 * Carries MediaCodec's callbacks to the NDK's AMediaCodec, on a thread of the codec's own as there
 * (runtime/media/ndk_media.cc makes these and registers the natives).
 */
final class NdkCodec extends MediaCodec.Callback implements MediaCodec.OnFrameRenderedListener {
    private final Handler handler;
    private long codec;  // AMediaCodec*; 0 once it is deleted

    NdkCodec(long codec) {
        this.codec = codec;
        HandlerThread thread = new HandlerThread("NDK MediaCodec");
        thread.start();
        handler = new Handler(thread.getLooper());
    }

    void listen(MediaCodec c, boolean on) {
        c.setCallback(on ? this : null, on ? handler : null);
    }

    void listenRendered(MediaCodec c, boolean on) {
        c.setOnFrameRenderedListener(on ? this : null, on ? handler : null);
    }

    /** No callback runs or comes any more after this (unless it is called from one). */
    synchronized void close() {
        codec = 0;
        handler.getLooper().quit();
    }

    @Override
    public synchronized void onInputBufferAvailable(MediaCodec c, int index) {
        if (codec != 0) nativeInput(codec, index);
    }

    @Override
    public synchronized void onOutputBufferAvailable(MediaCodec c, int index, MediaCodec.BufferInfo i) {
        if (codec != 0) nativeOutput(codec, index, i.offset, i.size, i.presentationTimeUs, i.flags);
    }

    @Override
    public synchronized void onOutputFormatChanged(MediaCodec c, MediaFormat format) {
        if (codec != 0) nativeFormat(codec, format);
    }

    @Override
    public synchronized void onError(MediaCodec c, MediaCodec.CodecException e) {
        int action = e.isTransient() ? 1 : e.isRecoverable() ? 2 : 0;
        if (codec != 0) nativeError(codec, e.getErrorCode(), action, e.getDiagnosticInfo());
    }

    @Override
    public synchronized void onFrameRendered(MediaCodec c, long presentationTimeUs, long nanoTime) {
        if (codec != 0) nativeRendered(codec, presentationTimeUs, nanoTime);
    }

    private static native void nativeInput(long codec, int index);

    private static native void nativeOutput(long codec, int index, int offset, int size, long timeUs, int flags);

    private static native void nativeFormat(long codec, MediaFormat format);

    private static native void nativeError(long codec, int error, int action, String detail);

    private static native void nativeRendered(long codec, long timeUs, long nanoTime);
}
