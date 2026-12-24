package dev.andropkg.system;

import android.graphics.SurfaceTexture;
import android.hardware.Camera;
import android.os.SystemClock;
import android.util.Log;
import android.view.Surface;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The old android.hardware.Camera over the host's cameras: its natives (runtime/media/
 * legacy_camera.cc) call the static methods here. Preview frames go to a Surface or a
 * SurfaceTexture, and to the preview callback as NV21 or YV12; photos come back as JPEGs.
 * Everything the app hears goes through Camera.postEventFromNative to its handler.
 */
@SuppressWarnings("deprecation")
final class LegacyCamera implements CameraHal.Client, CameraServiceImpl.Holder {
    private static final String TAG = "andropkg-camera";

    // Camera.CAMERA_MSG_*
    private static final int MSG_ERROR = 0x1, MSG_SHUTTER = 0x2, MSG_FOCUS = 0x4, MSG_PREVIEW_FRAME = 0x10,
            MSG_POSTVIEW = 0x40, MSG_RAW = 0x80, MSG_JPEG = 0x100, MSG_FOCUS_MOVE = 0x800;
    private static final int ERROR_UNKNOWN = 1, ERROR_EVICTED = 2, ERROR_DISABLED = 3;
    private static final int EACCES = 13, ENODEV = 19, EBUSY = 16;

    /**
     * What the camera captures, whatever the app's preview: the sensor's whole width, 4:3. A 16:9
     * preview is its middle, as on phones, and photos show more than the preview.
     */
    private static final int CAPTURE_WIDTH = 1920, CAPTURE_HEIGHT = 1440;
    private static final int[][] PREVIEW_SIZES = Arrays.copyOfRange(CameraServiceImpl.SIZES, 1,
            CameraServiceImpl.SIZES.length);  // (up to 1080p)

    private static final Map<Long, LegacyCamera> cameras = new HashMap<>();  // by Camera.mNativeContext
    private static long nextContext = 1;

    private final int id;
    private final CameraHal.Info info;
    private final Object weakCamera;  // the WeakReference<Camera> that postEventFromNative takes
    private final CameraHal hal;

    // Guarded by `this`.
    private final Map<String, String> params = new LinkedHashMap<>();
    private Surface surface;
    private boolean surfaceOwned;  // (made here, of a SurfaceTexture)
    private int displayOrientation;
    private Surface recorder;  // (a MediaRecorder's) the frames as the sensor sees them
    private int recorderWidth, recorderHeight;
    private boolean previewing, closed;
    private boolean callback, manualBuffers;  // setHasPreviewCallback: one frame, or one per buffer
    private final ArrayDeque<byte[]> buffers = new ArrayDeque<>();
    private int focusFrames = -1;  // since autoFocus(); -1: no scan
    private boolean focusMoveCallback, wasFocusing;
    private final Map<Integer, Integer> pictures = new HashMap<>();  // id -> the messages wanted
    private int nextPicture;

    private LegacyCamera(int id, Object weakCamera) {
        this.id = id;
        this.weakCamera = weakCamera;
        info = CameraHal.list()[id];
        hal = new CameraHal(id, this);
        setDefaults();
    }

    // ---- the natives ---------------------------------------------------------------------------

    static int getNumberOfCameras() { return CameraHal.list().length; }

    static void getCameraInfo(int id, boolean overrideToPortrait, Camera.CameraInfo out) {
        CameraHal.Info[] all = CameraHal.list();
        if (id < 0 || id >= all.length) throw new RuntimeException("Fail to get camera info");
        out.facing = all[id].front ? Camera.CameraInfo.CAMERA_FACING_FRONT : Camera.CameraInfo.CAMERA_FACING_BACK;
        out.orientation = all[id].orientation;
        out.canDisableShutterSound = true;
    }

    static int setup(Camera camera, Object weakCamera, int id, String opPackage, boolean overrideToPortrait,
            boolean slowJpeg) {
        if (id < 0 || id >= CameraHal.list().length) return -ENODEV;
        if (HostPermissions.check(HostPermissions.CAMERA) != 0) {
            Log.w(TAG, "camera " + id + ": the app does not have the CAMERA permission");
            return -EACCES;
        }
        CameraServiceImpl service = CameraServiceImpl.INSTANCE;
        LegacyCamera c;
        synchronized (service) {
            if (!service.makeRoom(id)) return -EBUSY;
            c = new LegacyCamera(id, weakCamera);
            service.opened(c);
        }
        synchronized (cameras) {
            long context = nextContext++;
            cameras.put(context, c);
            Hidden.setField(camera, "mNativeContext", context);
        }
        return 0;
    }

    static void release(Camera camera) {
        LegacyCamera c;
        synchronized (cameras) {
            c = cameras.remove((Long) Hidden.getField(camera, "mNativeContext"));
            Hidden.setField(camera, "mNativeContext", 0L);
        }
        if (c == null) return;
        c.shutDown();
        CameraServiceImpl.INSTANCE.closed(c);
    }

    private static LegacyCamera of(Camera camera) {
        synchronized (cameras) {
            LegacyCamera c = cameras.get((Long) Hidden.getField(camera, "mNativeContext"));
            if (c == null) throw new RuntimeException("Camera is being used after Camera.release() was called");
            return c;
        }
    }

    static void setPreviewSurface(Camera camera, Surface surface) { of(camera).setSurface(surface, false); }

    static void setPreviewTexture(Camera camera, SurfaceTexture texture) {
        of(camera).setSurface(texture == null ? null : new Surface(texture), true);
    }

    static void setPreviewCallbackSurface(Camera camera, Surface surface) {
        if (surface != null) Log.w(TAG, "preview callbacks to a Surface (Allocation) are not supported");
    }

    private static Camera recorderCamera;  // opened by record() for a MediaRecorder without one

    /** MediaRecorder with VideoSource.CAMERA (media_recorder.mm): `to` gets the frames, too; null: no longer. */
    static void record(Camera camera, Surface preview, Surface to, int width, int height) {
        if (camera == null && to != null) {
            recorderCamera = camera = Camera.open();
            if (camera == null) throw new RuntimeException("no camera to record");
            setPreviewSurface(camera, preview);
        }
        if (camera == null) {
            if (recorderCamera != null) recorderCamera.release();
            recorderCamera = null;
            return;
        }
        LegacyCamera c;
        synchronized (cameras) {
            c = cameras.get((Long) Hidden.getField(camera, "mNativeContext"));
        }
        if (c == null) return;  // (released before the recorder)
        synchronized (c) {
            c.recorder = to;
            c.recorderWidth = width;
            c.recorderHeight = height;
        }
        if (to != null) startPreview(camera);
    }

    static void startPreview(Camera camera) {
        LegacyCamera c = of(camera);
        synchronized (c) {
            if (c.closed) throw new RuntimeException("startPreview failed");
            if (c.previewing) return;
            c.previewing = true;
        }
        c.hal.start(CAPTURE_WIDTH, CAPTURE_HEIGHT);
    }

    static void stopPreview(Camera camera) {
        LegacyCamera c = of(camera);
        synchronized (c) {
            c.previewing = false;
            c.focusFrames = -1;
        }
        c.hal.stop();
    }

    static boolean previewEnabled(Camera camera) {
        LegacyCamera c = of(camera);
        synchronized (c) {
            return c.previewing;
        }
    }

    static void setHasPreviewCallback(Camera camera, boolean installed, boolean manualBuffers) {
        LegacyCamera c = of(camera);
        synchronized (c) {
            c.callback = installed;
            c.manualBuffers = manualBuffers;
            if (!installed || !manualBuffers) c.buffers.clear();
        }
    }

    static void addCallbackBuffer(Camera camera, byte[] buffer, int message) {
        LegacyCamera c = of(camera);
        if (buffer == null || message != MSG_PREVIEW_FRAME) return;  // (raw images come without data)
        synchronized (c) {
            c.buffers.add(buffer);
        }
    }

    static void autoFocus(Camera camera) {
        LegacyCamera c = of(camera);
        synchronized (c) {
            if (!c.previewing) throw new RuntimeException("autoFocus failed");
            String mode = c.params.get("focus-mode");
            if (Camera.Parameters.FOCUS_MODE_AUTO.equals(mode)) c.focus(false);
            c.focusFrames = 0;
        }
    }

    static void cancelAutoFocus(Camera camera) {
        LegacyCamera c = of(camera);
        synchronized (c) {
            c.focusFrames = -1;
            c.focus(true);
        }
    }

    static void takePicture(Camera camera, int messages) { of(camera).takePicture(messages); }

    static void setParameters(Camera camera, String flat) {
        LegacyCamera c = of(camera);
        Map<String, String> changed = new LinkedHashMap<>();
        for (String entry : flat.split(";")) {
            int eq = entry.indexOf('=');
            if (eq > 0) changed.put(entry.substring(0, eq), entry.substring(eq + 1));
        }
        synchronized (c) {
            String bad = c.firstInvalid(changed);
            if (bad != null) {
                Log.w(TAG, "setParameters: " + bad + "=" + changed.get(bad) + " is not supported");
                throw new RuntimeException("setParameters failed");
            }
            String focusBefore = c.params.get("focus-mode") + c.params.get("focus-areas");
            c.params.putAll(changed);
            c.applyControls();
            if (!focusBefore.equals(c.params.get("focus-mode") + c.params.get("focus-areas"))
                    && c.params.get("focus-mode").startsWith("continuous")) {
                c.focus(true);
            }
        }
    }

    static String getParameters(Camera camera) {
        LegacyCamera c = of(camera);
        StringBuilder flat = new StringBuilder();
        synchronized (c) {
            for (Map.Entry<String, String> e : c.params.entrySet()) {
                if (flat.length() > 0) flat.append(';');
                flat.append(e.getKey()).append('=').append(e.getValue());
            }
        }
        return flat.toString();
    }

    static void setDisplayOrientation(Camera camera, int degrees) {
        if (degrees != 0 && degrees != 90 && degrees != 180 && degrees != 270) {
            throw new RuntimeException("set display orientation failed");
        }
        LegacyCamera c = of(camera);
        synchronized (c) {
            c.displayOrientation = degrees;
        }
    }

    static void enableFocusMoveCallback(Camera camera, int enable) {
        LegacyCamera c = of(camera);
        synchronized (c) {
            c.focusMoveCallback = enable != 0;
        }
    }

    // ---- parameters -----------------------------------------------------------------------------

    private static final int ZOOM_STEPS = 30;

    private float zoomRatio(int step) {
        return (float) Math.pow(Math.min(info.maxZoom, 8f), step / (double) ZOOM_STEPS);
    }

    private static String sizes(Iterable<int[]> list) {
        StringBuilder s = new StringBuilder();
        for (int[] z : list) s.append(s.length() > 0 ? "," : "").append(z[0]).append('x').append(z[1]);
        return s.toString();
    }

    private void setDefaults() {
        List<int[]> pictures = CameraServiceImpl.photoSizes(info);
        String previews = sizes(Arrays.asList(PREVIEW_SIZES));
        params.put("preview-size", "640x480");
        params.put("preview-size-values", previews);
        params.put("video-size", "1920x1080");
        params.put("video-size-values", previews);
        params.put("preferred-preview-size-for-video", "1920x1080");
        params.put("preview-format", "yuv420sp");
        params.put("preview-format-values", "yuv420sp,yuv420p");
        params.put("preview-frame-rate", "30");
        params.put("preview-frame-rate-values", "15,24,30");
        params.put("preview-fps-range", "15000,30000");
        params.put("preview-fps-range-values", "(15000,30000),(30000,30000)");
        params.put("picture-size", info.photoWidth + "x" + info.photoHeight);
        params.put("picture-size-values", sizes(pictures));
        params.put("picture-format", "jpeg");
        params.put("picture-format-values", "jpeg");
        params.put("jpeg-quality", "95");
        params.put("jpeg-thumbnail-width", "320");
        params.put("jpeg-thumbnail-height", "240");
        params.put("jpeg-thumbnail-quality", "85");
        params.put("jpeg-thumbnail-size-values", "0x0,160x120,320x240");
        params.put("rotation", "0");
        params.put("focus-mode", info.autofocus ? "auto" : "fixed");
        params.put("focus-mode-values", info.autofocus ? "auto,continuous-picture,continuous-video" : "fixed");
        params.put("focus-areas", "(0,0,0,0,0)");
        params.put("max-num-focus-areas", info.autofocus ? "1" : "0");
        params.put("metering-areas", "(0,0,0,0,0)");
        params.put("max-num-metering-areas", "1");
        params.put("focus-distances", "0.1,1.0,Infinity");
        params.put("focal-length", Float.toString(info.focalLength));
        params.put("horizontal-view-angle", angle(5.6f));  // (the sensor size Camera2 is told, too)
        params.put("vertical-view-angle", angle(4.2f));
        if (info.flash) {
            params.put("flash-mode", "off");
            params.put("flash-mode-values", "off,auto,on,torch");
        }
        params.put("whitebalance", "auto");
        params.put("whitebalance-values", "auto");
        params.put("auto-whitebalance-lock", "false");
        params.put("auto-whitebalance-lock-supported", "false");
        params.put("effect", "none");
        params.put("effect-values", "none");
        params.put("scene-mode", "auto");
        params.put("scene-mode-values", "auto");
        params.put("antibanding", "auto");
        params.put("antibanding-values", "auto");
        params.put("exposure-compensation", "0");
        params.put("min-exposure-compensation", "-12");
        params.put("max-exposure-compensation", "12");
        params.put("exposure-compensation-step", "0.333333");
        params.put("auto-exposure-lock", "false");
        params.put("auto-exposure-lock-supported", "true");
        StringBuilder ratios = new StringBuilder();
        for (int i = 0; i <= ZOOM_STEPS; i++) ratios.append(i > 0 ? "," : "").append(Math.round(zoomRatio(i) * 100));
        params.put("zoom", "0");
        params.put("max-zoom", Integer.toString(ZOOM_STEPS));
        params.put("zoom-ratios", ratios.toString());
        params.put("zoom-supported", "true");
        params.put("smooth-zoom-supported", "false");
        params.put("video-snapshot-supported", "true");
        params.put("video-stabilization", "false");
        params.put("video-stabilization-supported", "false");
        params.put("max-num-detected-faces-hw", "0");
        params.put("max-num-detected-faces-sw", "0");
        params.put("recording-hint", "false");
    }

    private String angle(float sensorMm) {
        return Float.toString((float) Math.toDegrees(2 * Math.atan(sensorMm / 2 / info.focalLength)));
    }

    /** The first key whose value the camera cannot do, or null. */
    private String firstInvalid(Map<String, String> p) {
        // One of the listed values, where there is a list...
        for (String key : new String[] {"preview-size", "picture-size", "preview-format", "picture-format",
                "focus-mode", "flash-mode", "whitebalance", "effect", "scene-mode", "antibanding"}) {
            String v = p.get(key), values = params.get(key + "-values");
            if (v == null || v.equals(params.get(key))) continue;
            if (values == null || !Arrays.asList(values.split(",")).contains(v)) return key;
        }
        // ...and in range.
        String[] numbers = {"zoom", "exposure-compensation", "jpeg-quality", "rotation"};
        int[][] ranges = {{0, ZOOM_STEPS}, {-12, 12}, {1, 100}, {0, 270}};
        for (int i = 0; i < numbers.length; i++) {
            String v = p.get(numbers[i]);
            if (v == null) continue;
            try {
                int n = Integer.parseInt(v.trim());
                if (n < ranges[i][0] || n > ranges[i][1]) return numbers[i];
            } catch (NumberFormatException e) {
                return numbers[i];
            }
        }
        return null;
    }

    private int number(String key) { return Integer.parseInt(params.get(key).trim()); }

    private int[] size(String key) {
        String[] wh = params.get(key).split("x");
        return new int[] {Integer.parseInt(wh[0]), Integer.parseInt(wh[1])};
    }

    private void applyControls() {  // (locked)
        hal.setControls(zoomRatio(number("zoom")), number("exposure-compensation") / 3f,
                "torch".equals(params.get("flash-mode")), "true".equals(params.get("auto-exposure-lock")));
    }

    /** Focuses at the focus (or else the metering) area. */
    private void focus(boolean continuous) {  // (locked)
        float x = 0.5f, y = 0.5f;
        for (String key : new String[] {"focus-areas", "metering-areas"}) {
            // (left,top,right,bottom,weight) of -1000..1000; the first one counts. All zero: up to the camera.
            String[] a = params.get(key).replaceAll("[()\\s]", "").split(",");
            try {
                if (a.length < 5 || Integer.parseInt(a[4]) == 0) continue;
                x = (Integer.parseInt(a[0]) + Integer.parseInt(a[2]) + 2000) / 4000f;
                y = (Integer.parseInt(a[1]) + Integer.parseInt(a[3]) + 2000) / 4000f;
                break;
            } catch (NumberFormatException e) {
                // (the centre)
            }
        }
        hal.focus(x, y, continuous);
    }

    // ---- preview and photos -----------------------------------------------------------------------

    private void setSurface(Surface s, boolean owned) {
        Surface old;
        synchronized (this) {
            old = surfaceOwned ? surface : null;
            surface = s;
            surfaceOwned = owned;
        }
        if (old != null) old.release();
    }

    private void post(int what, int arg1, Object data) {
        Hidden.callStatic(Camera.class, "postEventFromNative", weakCamera, what, arg1, 0, data);
    }

    @Override
    public void onFrame(long timestampNs, boolean focusing, long exposureNs, int iso) {
        Surface to, record;
        int rotation, width, height, recordWidth, recordHeight;
        boolean frame, manual, yv12, focused = false, moved = false;
        byte[] buffer = null;
        synchronized (this) {
            if (closed || !previewing) return;
            to = surface;
            record = recorder;
            recordWidth = recorderWidth;
            recordHeight = recorderHeight;
            // The app's preview is mirrored first and then turned; frames are posted the other way round.
            rotation = info.front ? (360 - displayOrientation) % 360 : displayOrientation;
            int[] size = size("preview-size");
            width = size[0];
            height = size[1];
            yv12 = "yuv420p".equals(params.get("preview-format"));
            manual = manualBuffers;
            frame = callback;
            if (frame && manual) {
                buffer = buffers.poll();
                frame = buffer != null;
            } else if (frame) {
                callback = false;  // (Camera asks for the next one when this one was handled)
            }
            if (focusFrames >= 0) {
                // The lens takes a moment to start moving, and gives up after a while.
                focusFrames++;
                boolean scan = "auto".equals(params.get("focus-mode"));
                if (!scan || (focusFrames >= 4 && !focusing) || focusFrames > 60) {
                    focusFrames = -1;
                    focused = true;
                }
            }
            if (focusing != wasFocusing) {
                wasFocusing = focusing;
                moved = focusMoveCallback && params.get("focus-mode").startsWith("continuous");
            }
        }
        if (to != null) hal.post(to, width, height, rotation, info.front, timestampNs);
        if (record != null) hal.post(record, recordWidth, recordHeight, 0, false, timestampNs);
        if (frame) {
            if (buffer == null) buffer = new byte[frameSize(width, height, yv12)];
            if (hal.copy(buffer, width, height, yv12)) post(MSG_PREVIEW_FRAME, 0, buffer);
            else Log.e(TAG, "a preview callback buffer of " + buffer.length + " bytes is too small");
        }
        if (focused) post(MSG_FOCUS, 1, null);
        if (moved) post(MSG_FOCUS_MOVE, focusing ? 1 : 0, null);
    }

    private static int frameSize(int width, int height, boolean yv12) {
        if (!yv12) return width * height + (width + 1) / 2 * 2 * ((height + 1) / 2);
        int stride = (width + 15) & ~15;
        return stride * height + ((stride / 2 + 15) & ~15) * (height / 2) * 2;
    }

    private void takePicture(int messages) {
        int picture, flash;
        int[] size;
        synchronized (this) {
            if (!previewing || closed) throw new RuntimeException("takePicture failed");
            previewing = false;  // until the app starts it again
            picture = nextPicture++;
            pictures.put(picture, messages);
            size = size("picture-size");
            String mode = params.get("flash-mode");
            flash = "on".equals(mode) ? CameraHal.FLASH_ON : "auto".equals(mode) ? CameraHal.FLASH_AUTO
                    : CameraHal.FLASH_OFF;
        }
        if ((messages & MSG_SHUTTER) != 0) post(MSG_SHUTTER, 0, null);
        if (!hal.takePicture(picture, null, size[0], size[1], number("jpeg-quality"), number("rotation"), flash,
                SystemClock.elapsedRealtimeNanos())) {
            onJpeg(picture, null);
        }
    }

    @Override
    public void onJpeg(int picture, byte[] jpeg) {
        Integer messages;
        synchronized (this) {
            messages = pictures.remove(picture);
            if (messages == null || closed) return;
        }
        if (jpeg == null) {
            Log.w(TAG, "a photo failed");
            post(MSG_ERROR, ERROR_UNKNOWN, null);
            return;
        }
        if ((messages & MSG_RAW) != 0) post(MSG_RAW, 0, null);
        if ((messages & MSG_POSTVIEW) != 0) post(MSG_POSTVIEW, 0, null);
        if ((messages & MSG_JPEG) != 0) post(MSG_JPEG, 0, jpeg);
    }

    @Override
    public void onPicture(int picture, boolean ok) {}

    @Override
    public void onError(boolean notAllowed) {
        Log.w(TAG, notAllowed ? "the user does not allow the camera (iOS Settings)" : "the camera failed");
        post(MSG_ERROR, notAllowed ? ERROR_DISABLED : ERROR_UNKNOWN, null);
    }

    @Override
    public int cameraId() { return id; }

    @Override
    public void evict() {
        shutDown();
        post(MSG_ERROR, ERROR_EVICTED, null);
    }

    private void shutDown() {
        synchronized (this) {
            if (closed) return;
            closed = true;
            previewing = false;
            buffers.clear();
        }
        setSurface(null, false);
        hal.close();
    }
}
