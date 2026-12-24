package dev.andropkg.system;

import android.os.IBinder;
import android.util.Log;
import java.lang.reflect.Array;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * android.hardware.ICameraService ("media.camera") over the host's cameras: "0" is the back one,
 * "1" the front one, as on phones. One camera is open at a time.
 */
final class CameraServiceImpl {
    private static final String TAG = "andropkg-camera";

    // ICameraServiceListener.STATUS_* and TORCH_STATUS_*
    static final int STATUS_PRESENT = 1, STATUS_NOT_AVAILABLE = -2;
    private static final int TORCH_NOT_AVAILABLE = 0, TORCH_OFF = 1, TORCH_ON = 2;
    // ICameraService.ERROR_*
    private static final int ERROR_PERMISSION_DENIED = 1, ERROR_ILLEGAL_ARGUMENT = 3, ERROR_MAX_CAMERAS_IN_USE = 7;

    static final int FORMAT_PRIVATE = 0x22, FORMAT_YUV = 0x23, FORMAT_BLOB = 0x21;

    /** Output sizes (besides the photo's), largest first within a shape. */
    static final int[][] SIZES = {
        {1920, 1440}, {1920, 1080}, {1600, 1200}, {1440, 1080}, {1280, 960}, {1280, 720}, {1024, 768}, {960, 540},
        {800, 600}, {720, 480}, {640, 480}, {640, 360}, {352, 288}, {320, 240}, {176, 144},
    };

    /** Who has a camera open: a Camera2 device, or a LegacyCamera. */
    interface Holder {
        int cameraId();

        /** Another client takes the camera. */
        void evict();
    }

    static final CameraServiceImpl INSTANCE = new CameraServiceImpl();

    // Guarded by `this`; the listeners are called on CameraHal.callbackHandler().
    private final Map<IBinder, Object> listeners = new LinkedHashMap<>();
    private Holder open;
    private int torchOn = -1;
    private final Map<Integer, Object> characteristics = new LinkedHashMap<>();  // CameraMetadataNative

    // ---- cameras ---------------------------------------------------------------------------

    private static int parse(String cameraId) {
        int id;
        try {
            id = Integer.parseInt(cameraId);
        } catch (NumberFormatException e) {
            id = -1;
        }
        if (id < 0 || id >= CameraHal.list().length) throw error(ERROR_ILLEGAL_ARGUMENT, "no camera \"" + cameraId + "\"");
        return id;
    }

    private static RuntimeException error(int code, String message) {
        return (RuntimeException) Hidden.newInstance(Hidden.cls("android.os.ServiceSpecificException"), code, message);
    }

    /** PackageManager.FEATURE_CAMERA*. */
    static boolean hasFeature(String name) {
        if (name == null || !name.startsWith("android.hardware.camera")) return false;
        for (CameraHal.Info c : CameraHal.list()) {
            switch (name) {
                case "android.hardware.camera.any": return true;
                case "android.hardware.camera": if (!c.front) return true; break;
                case "android.hardware.camera.front": if (c.front) return true; break;
                case "android.hardware.camera.autofocus": if (c.autofocus) return true; break;
                case "android.hardware.camera.flash": if (c.flash) return true; break;
                default: return false;
            }
        }
        return false;
    }

    public int getNumberOfCameras(int type) { return CameraHal.list().length; }

    public boolean supportsCameraApi(String cameraId, int api) { return true; }

    public boolean isHiddenPhysicalCamera(String cameraId) { return false; }

    public Object getCameraCharacteristics(String cameraId, int targetSdk, boolean overrideToPortrait) {
        int id = parse(cameraId);
        synchronized (characteristics) {
            Object c = characteristics.get(id);
            if (c == null) characteristics.put(id, c = characteristicsOf(CameraHal.list()[id]));
            return new CameraMeta(c).object;  // (the caller changes and closes it)
        }
    }

    public Object connectDevice(Object callbacks, String cameraId, String opPackage, String featureId,
            int uid, int oomScoreOffset, int targetSdk, boolean overrideToPortrait) {
        return connect(callbacks, cameraId).binder.iface;
    }

    /** `callbacks`: an ICameraDeviceCallbacks, or an object with its methods. */
    synchronized CameraDeviceUserImpl connect(Object callbacks, String cameraId) {
        int id = parse(cameraId);
        if (HostPermissions.check(HostPermissions.CAMERA) != 0) {
            throw error(ERROR_PERMISSION_DENIED, "camera " + id + ": the app does not have the CAMERA permission");
        }
        if (!makeRoom(id)) throw error(ERROR_MAX_CAMERAS_IN_USE, "camera " + open.cameraId() + " is open");
        CameraDeviceUserImpl device = new CameraDeviceUserImpl(this, id, CameraHal.list()[id], callbacks);
        opened(device);
        return device;
    }

    /**
     * Whether camera `id` can be opened now. A client that opens its camera again takes it over;
     * two cameras at once need a multi-camera session, which is not offered
     * (getConcurrentCameraIds is empty).
     */
    synchronized boolean makeRoom(int id) {
        if (open != null) {
            if (open.cameraId() != id) return false;
            open.evict();
        }
        setTorch(-1);
        return true;
    }

    synchronized void opened(Holder holder) {
        open = holder;
        int id = holder.cameraId();
        String cameraId = Integer.toString(id);
        Log.i(TAG, "camera " + id + " opened");
        notifyListeners("onStatusChanged", STATUS_NOT_AVAILABLE, cameraId);
        if (CameraHal.list()[id].flash) notifyListeners("onTorchStatusChanged", TORCH_NOT_AVAILABLE, cameraId);
    }

    /** `holder` closed its camera. */
    synchronized void closed(Holder holder) {
        if (open != holder) return;
        open = null;
        int id = holder.cameraId();
        Log.i(TAG, "camera " + id + " closed");
        String cameraId = Integer.toString(id);
        notifyListeners("onStatusChanged", STATUS_PRESENT, cameraId);
        if (CameraHal.list()[id].flash) notifyListeners("onTorchStatusChanged", TORCH_OFF, cameraId);
    }

    // ---- listeners -------------------------------------------------------------------------

    public synchronized Object addListener(Object listener) {
        listeners.put(((android.os.IInterface) listener).asBinder(), listener);
        CameraHal.Info[] cameras = CameraHal.list();
        Class<?> statusClass = Hidden.cls("android.hardware.CameraStatus");
        Object statuses = Array.newInstance(statusClass, cameras.length);
        for (int i = 0; i < cameras.length; i++) {
            Object s = Hidden.newInstance(statusClass);
            Hidden.setField(s, "cameraId", Integer.toString(i));
            Hidden.setField(s, "status", open != null && open.cameraId() == i ? STATUS_NOT_AVAILABLE : STATUS_PRESENT);
            Hidden.setField(s, "unavailablePhysicalCameras", new String[0]);
            Hidden.setField(s, "clientPackage", "");
            Array.set(statuses, i, s);
            if (cameras[i].flash) {
                int torch = open != null && open.cameraId() == i ? TORCH_NOT_AVAILABLE : torchOn == i ? TORCH_ON : TORCH_OFF;
                String cameraId = Integer.toString(i);
                CameraHal.callbackHandler().post(() -> Hidden.call(listener, "onTorchStatusChanged", torch, cameraId));
            }
        }
        return statuses;
    }

    public synchronized void removeListener(Object listener) {
        listeners.remove(((android.os.IInterface) listener).asBinder());
    }

    private void notifyListeners(String method, int status, String cameraId) {  // (locked)
        List<Object> to = new ArrayList<>(listeners.values());
        CameraHal.callbackHandler().post(() -> {
            for (Object l : to) Hidden.call(l, method, status, cameraId);
        });
    }

    // ---- torch -----------------------------------------------------------------------------

    public synchronized void setTorchMode(String cameraId, boolean on, IBinder client) {
        int id = parse(cameraId);
        if (!CameraHal.list()[id].flash) throw error(ERROR_ILLEGAL_ARGUMENT, "camera " + id + " has no flash");
        if (open != null) throw error(ERROR_MAX_CAMERAS_IN_USE, "camera " + open.cameraId() + " is open");
        if (on) setTorch(id);
        else if (torchOn == id) setTorch(-1);
    }

    public void turnOnTorchWithStrengthLevel(String cameraId, int level, IBinder client) {
        setTorchMode(cameraId, true, client);
    }

    public int getTorchStrengthLevel(String cameraId) { return 1; }

    private void setTorch(int id) {  // (locked) -1: off
        if (torchOn == id) return;
        if (torchOn >= 0) {
            CameraHal.setTorch(torchOn, false);
            notifyListeners("onTorchStatusChanged", TORCH_OFF, Integer.toString(torchOn));
        }
        torchOn = id;
        if (id >= 0) {
            CameraHal.setTorch(id, true);
            notifyListeners("onTorchStatusChanged", TORCH_ON, Integer.toString(id));
        }
    }

    // ---- what a camera can do ----------------------------------------------------------------

    /** The photo sizes offered: the full one, its 16:9 part, common smaller ones, the stream sizes. */
    static List<int[]> photoSizes(CameraHal.Info c) {
        List<int[]> sizes = new ArrayList<>();
        sizes.add(new int[] {c.photoWidth, c.photoHeight});
        int[][] more = {{c.photoWidth, (c.photoWidth * 9 / 16) & ~1}, {3264, 2448}, {2592, 1944}, {2048, 1536}};
        for (int[] s : more) if (s[0] <= c.photoWidth && s[1] <= c.photoHeight) sizes.add(s);
        for (int[] s : SIZES) {
            if (s[0] < c.photoWidth && s[1] <= c.photoHeight) sizes.add(s);
        }
        return sizes;
    }

    private static Object characteristicsOf(CameraHal.Info c) {
        List<int[]> configs = new ArrayList<>();
        for (int format : new int[] {FORMAT_PRIVATE, FORMAT_YUV}) {
            for (int[] s : SIZES) configs.add(new int[] {format, s[0], s[1]});
        }
        for (int[] s : photoSizes(c)) configs.add(new int[] {FORMAT_BLOB, s[0], s[1]});
        int n = configs.size();
        int[] streams = new int[n * 4];
        long[] frame = new long[n * 4], stall = new long[n * 4];
        for (int i = 0; i < n; i++) {
            int[] s = configs.get(i);
            for (int k = 0; k < 3; k++) {
                streams[i * 4 + k] = s[k];
                frame[i * 4 + k] = stall[i * 4 + k] = s[k];
            }
            streams[i * 4 + 3] = 0;  // an output
            frame[i * 4 + 3] = 33333333L;
            stall[i * 4 + 3] = s[0] == FORMAT_BLOB ? 200000000L : 0;
        }
        int[] none = {0}, both = {1, 2};
        CameraMeta m = new CameraMeta()
                .bytes("info.supportedHardwareLevel", 0)  // LIMITED
                .bytes("colorCorrection.availableAberrationModes", 1, 2)
                .bytes("control.aeAvailableAntibandingModes", 3)
                .bytes("control.aeAvailableModes", c.flash ? new int[] {1, 2, 3} : new int[] {1})
                .ints("control.aeAvailableTargetFpsRanges", 15, 30, 24, 30, 30, 30)
                .ints("control.aeCompensationRange", -12, 12)
                .ints("control.aeCompensationStep", 1, 3)
                .bytes("control.aeLockAvailable", 1)
                .bytes("control.awbLockAvailable", 1)
                .bytes("control.afAvailableModes", c.autofocus ? new int[] {0, 1, 2, 3, 4} : none)
                .bytes("control.awbAvailableModes", 1)
                .bytes("control.availableEffects", 0)
                .bytes("control.availableSceneModes", 0)
                .bytes("control.availableModes", 1)
                .bytes("control.availableVideoStabilizationModes", 0)
                .ints("control.maxRegions", 1, 0, c.autofocus ? 1 : 0)
                .floats("control.zoomRatioRange", 1f, c.maxZoom)
                .bytes("edge.availableEdgeModes", 0, 1, 2)
                .bytes("flash.info.available", c.flash ? 1 : 0)
                .bytes("hotPixel.availableHotPixelModes", both)
                .ints("jpeg.availableThumbnailSizes", 0, 0, 160, 120, 320, 240)
                .bytes("lens.facing", c.front ? 0 : 1)
                .floats("lens.info.availableApertures", c.aperture)
                .floats("lens.info.availableFilterDensities", 0f)
                .floats("lens.info.availableFocalLengths", c.focalLength)
                .bytes("lens.info.availableOpticalStabilization", 0)
                .floats("lens.info.hyperfocalDistance", 0.2f)
                .floats("lens.info.minimumFocusDistance", c.autofocus ? 10f : 0f)
                .bytes("lens.info.focusDistanceCalibration", 0)
                .bytes("noiseReduction.availableNoiseReductionModes", 0, 1, 2)
                .bytes("request.availableCapabilities", 0)  // BACKWARD_COMPATIBLE
                .ints("request.maxNumOutputStreams", 0, 3, 1)
                .ints("request.maxNumInputStreams", 0)
                .ints("request.partialResultCount", 1)
                .bytes("request.pipelineMaxDepth", 4)
                .floats("scaler.availableMaxDigitalZoom", c.maxZoom)
                .bytes("scaler.croppingType", 0)
                .ints("scaler.availableStreamConfigurations", streams)
                .longs("scaler.availableMinFrameDurations", frame)
                .longs("scaler.availableStallDurations", stall)
                .bytes("shading.availableModes", both)
                .ints("sensor.info.activeArraySize", 0, 0, c.photoWidth, c.photoHeight)
                .ints("sensor.info.preCorrectionActiveArraySize", 0, 0, c.photoWidth, c.photoHeight)
                .ints("sensor.info.pixelArraySize", c.photoWidth, c.photoHeight)
                .floats("sensor.info.physicalSize", 5.6f, 4.2f)
                .bytes("sensor.info.timestampSource", 0)
                .ints("sensor.orientation", c.orientation)
                .ints("sensor.availableTestPatternModes", 0)
                .bytes("statistics.info.availableFaceDetectModes", 0)
                .ints("statistics.info.maxFaceCount", 0)
                .bytes("statistics.info.availableHotPixelMapModes", 0)
                .bytes("statistics.info.availableLensShadingMapModes", 0)
                .bytes("tonemap.availableToneMapModes", both)
                .ints("tonemap.maxCurvePoints", 64)
                .ints("sync.maxLatency", -1);  // unknown
        CameraMeta request = CameraDeviceUserImpl.template(c, CameraDeviceUserImpl.TEMPLATE_PREVIEW);
        int[] requestKeys = request.writtenTags();
        m.ints("request.availableRequestKeys", requestKeys);
        CameraDeviceUserImpl.addResults(request, new CameraDeviceUserImpl.State(), 0, 0, 0, c);
        m.ints("request.availableResultKeys", request.writtenTags());
        // (Lists itself too, as cameras do.)
        m.ints("request.availableCharacteristicsKeys", 0);
        m.ints("request.availableCharacteristicsKeys", m.writtenTags());
        return m.object;
    }
}
