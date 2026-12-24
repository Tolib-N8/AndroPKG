package dev.andropkg.system;

import android.os.Binder;
import android.os.IBinder;
import android.os.IInterface;
import android.view.Surface;

import java.lang.reflect.Array;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * The NDK's cameras (libcamera2ndk: runtime/android_runtime/ndk_camera.cc has the natives, and
 * keeps the account of sessions and requests) on the service that Camera2 uses. An object is one
 * open camera, and stands where that has an ICameraDeviceCallbacks: methods are found by name.
 *
 * Callbacks to native code run on CameraHal.callbackHandler(), under the object's lock: once
 * close() returns there are no more.
 */
final class NdkCamera {
    private long device;  // ACameraDevice*; 0 once closed
    private CameraDeviceUserImpl user;
    private int[] streams = {};

    private NdkCamera(long device) {
        this.device = device;
    }

    static int count() { return CameraHal.list().length; }

    /** A CameraMetadataNative. */
    static Object characteristics(String id) {
        return CameraServiceImpl.INSTANCE.getCameraCharacteristics(id, android.os.Build.VERSION.SDK_INT, false);
    }

    static NdkCamera open(long device, String id) {
        NdkCamera c = new NdkCamera(device);
        c.user = CameraServiceImpl.INSTANCE.connect(c, id);
        return c;
    }

    void close() {
        synchronized (this) {
            device = 0;
        }
        user.disconnect();
    }

    /** A CameraMetadataNative. */
    Object template(int template) { return user.defaultRequest(template).object; }

    /**
     * What the next requests may draw to: outputs[i] are the surfaces that share a stream of
     * sizes[2 * i] x sizes[2 * i + 1]. The streams' ids.
     */
    int[] configure(Surface[][] outputs, int[] sizes) {
        user.waitUntilIdle();
        for (int s : streams) user.deleteStream(s);
        streams = new int[outputs.length];
        for (int i = 0; i < outputs.length; i++) {
            streams[i] = user.createStream(new ArrayList<>(Arrays.asList(outputs[i])), sizes[2 * i], sizes[2 * i + 1]);
        }
        return streams;
    }

    /** ACaptureRequest*s, each with streamIds[i] and the surfaces' numbers in them. {id, last frame} */
    long[] submit(long[] requests, int[][] streamIds, int[][] surfaceIds, boolean repeating) {
        List<CameraDeviceUserImpl.Request> list = new ArrayList<>(requests.length);
        for (int i = 0; i < requests.length; i++) {
            CameraMeta m = new CameraMeta();
            nativeSettings(requests[i], m.object);
            list.add(user.request(m, streamIds[i], surfaceIds[i], i));
        }
        return user.submit(list, repeating);
    }

    /** The last frame of the repeating request `id`; -1: there was none. */
    long stopRepeating(int id) { return user.cancelRequest(id); }

    /** Likewise, of the one that was repeating. */
    long flush() { return user.flush(); }

    /** Runs a function (std::function<void()>*) in turn with the callbacks. */
    void post(long function) {
        CameraHal.callbackHandler().post(() -> {
            synchronized (this) {
                nativeRun(function, device != 0);
            }
        });
    }

    // ---- ICameraDeviceCallbacks ----------------------------------------------------------------

    public synchronized void onDeviceError(int error, Object extras) {
        if (device == 0) return;
        nativeError(device, error, (Integer) Hidden.call(extras, "getRequestId"),
                (Integer) Hidden.call(extras, "getSubsequenceId"), (Long) Hidden.call(extras, "getFrameNumber"),
                (Integer) Hidden.call(extras, "getErrorStreamId"));
    }

    public synchronized void onDeviceIdle() {
        if (device != 0) nativeIdle(device);
    }

    public synchronized void onCaptureStarted(Object extras, long timestampNs) {
        if (device == 0) return;
        nativeStarted(device, (Integer) Hidden.call(extras, "getRequestId"),
                (Integer) Hidden.call(extras, "getSubsequenceId"), (Long) Hidden.call(extras, "getFrameNumber"),
                timestampNs);
    }

    public synchronized void onResultReceived(Object metadata, Object extras, Object physical) {
        if (device == 0) return;
        nativeResult(device, (Integer) Hidden.call(extras, "getRequestId"),
                (Integer) Hidden.call(extras, "getSubsequenceId"), (Long) Hidden.call(extras, "getFrameNumber"),
                metadata);
    }

    public void onPrepared(int streamId) {}

    public void onRequestQueueEmpty() {}

    public void onRepeatingRequestError(long lastFrame, int requestId) {}

    // ---- ACameraManager_registerAvailabilityCallback -------------------------------------------

    /** Stands where the service has an ICameraServiceListener. */
    static final class Listener implements IInterface {
        private final IBinder token = new Binder();
        private long callbacks;  // 0 once unregistered

        @Override
        public IBinder asBinder() { return token; }

        static Listener register(long callbacks) {
            Listener l = new Listener();
            l.callbacks = callbacks;
            Object statuses = CameraServiceImpl.INSTANCE.addListener(l);
            CameraHal.callbackHandler().post(() -> {
                for (int i = 0; i < Array.getLength(statuses); i++) {
                    Object s = Array.get(statuses, i);
                    l.onStatusChanged((Integer) Hidden.getField(s, "status"), (String) Hidden.getField(s, "cameraId"));
                }
            });
            return l;
        }

        void unregister() {
            synchronized (this) {
                callbacks = 0;
            }
            CameraServiceImpl.INSTANCE.removeListener(this);
        }

        public synchronized void onStatusChanged(int status, String cameraId) {
            if (callbacks != 0) nativeAvailable(callbacks, cameraId, status == CameraServiceImpl.STATUS_PRESENT);
        }

        public void onTorchStatusChanged(int status, String cameraId) {}
    }

    private static native void nativeSettings(long request, Object metadata);

    private static native void nativeRun(long function, boolean open);

    private static native void nativeError(long device, int error, int request, int index, long frame, int stream);

    private static native void nativeIdle(long device);

    private static native void nativeStarted(long device, int request, int index, long frame, long timestampNs);

    private static native void nativeResult(long device, int request, int index, long frame, Object metadata);

    private static native void nativeAvailable(long callbacks, String cameraId, boolean available);
}
