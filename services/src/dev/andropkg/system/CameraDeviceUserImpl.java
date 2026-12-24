package dev.andropkg.system;

import android.os.Handler;
import android.os.SystemClock;
import android.util.Log;
import android.util.Size;
import android.view.Surface;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * android.hardware.camera2.ICameraDeviceUser: an open camera. Capture requests are matched with
 * the frames the host's camera delivers: single ones first, then the repeating ones over and
 * over; each frame goes to the surfaces of its request, and the request's settings come back as
 * its result with what the camera did (focus, exposure).
 *
 * The app's callbacks run on CameraHal.callbackHandler(), never under this object's lock.
 */
final class CameraDeviceUserImpl implements CameraHal.Client, CameraServiceImpl.Holder {
    private static final String TAG = "andropkg-camera";

    static final int TEMPLATE_PREVIEW = 1, TEMPLATE_STILL = 2, TEMPLATE_RECORD = 3, TEMPLATE_SNAPSHOT = 4,
            TEMPLATE_ZSL = 5;
    // ICameraDeviceCallbacks.ERROR_CAMERA_*
    private static final int ERROR_DISCONNECTED = 0, ERROR_DEVICE = 1, ERROR_REQUEST = 3, ERROR_BUFFER = 5,
            ERROR_DISABLED = 6;
    private static final int NO_FRAMES = -1;
    private static final long STOP_WHEN_IDLE_MS = 1000;

    final int id;
    final LocalService.LocalBinder binder;
    private final CameraServiceImpl service;
    private final CameraHal.Info info;
    private final Object callbacks;  // ICameraDeviceCallbacks
    private final CameraHal hal;
    private final Handler handler = CameraHal.callbackHandler();

    private static final class Stream {
        Object config;           // OutputConfiguration
        List<Surface> surfaces;  // instead of one, from native code
        int width, height, format;

        List<?> surfaces() { return config == null ? surfaces : (List<?>) Hidden.call(config, "getSurfaces"); }
    }

    private static final class Target {
        final Surface surface;
        final Stream stream;
        final int streamId;

        Target(Surface surface, Stream stream, int streamId) {
            this.surface = surface;
            this.stream = stream;
            this.streamId = streamId;
        }
    }

    /** One CaptureRequest of a submitted (or repeating) burst. */
    static final class Request {
        int requestId, index;  // the index in its burst
        CameraMeta settings;
        final List<Target> targets = new ArrayList<>();
        // The triggers of a repeating request act once (Android's 3A sees them on every frame, but
        // a trigger's meaning is its start).
        boolean triggered;
        // Parsed settings
        int afMode, afTrigger, aeMode, precapture, flashMode, jpegQuality, jpegOrientation;
        float zoom, exposureBias;
        boolean aeLock, awbLock;
        float focusX = 0.5f, focusY = 0.5f;
        boolean focusRegion;
    }

    /** Focus and exposure as Camera2 reports them (CONTROL_AF_STATE_*, CONTROL_AE_STATE_*). */
    static final class State {
        int af = 0, ae = 2;
        int frames;     // since the focus scan started
        int precapture;  // frames left of a precapture sequence
        boolean flash;
    }

    private static final int AF_INACTIVE = 0, AF_PASSIVE_SCAN = 1, AF_PASSIVE_FOCUSED = 2, AF_ACTIVE_SCAN = 3,
            AF_FOCUSED_LOCKED = 4;
    private static final int AE_INACTIVE = 0, AE_CONVERGED = 2, AE_LOCKED = 3, AE_PRECAPTURE = 5;

    // Guarded by `this`.
    private final Map<Integer, Stream> streams = new HashMap<>();
    private int nextStreamId, nextRequestId;
    private final ArrayDeque<Request> queue = new ArrayDeque<>();
    private List<Request> repeating;
    private int repeatingNext;
    private long repeatingLastFrame = NO_FRAMES;
    private long frameNumber;  // the next frame's
    private boolean idle = true, running, closed;
    private int startedWidth, startedHeight;
    private final Map<Integer, Object[]> pictures = new HashMap<>();  // id -> {extras args}
    private int nextPictureId;

    // The frame thread's.
    private final State state = new State();
    private int appliedAfMode = -1;
    private float appliedZoom = 1, appliedBias, appliedX = 0.5f, appliedY = 0.5f;
    private boolean appliedTorch, appliedLock;

    CameraDeviceUserImpl(CameraServiceImpl service, int id, CameraHal.Info info, Object callbacks) {
        this.service = service;
        this.id = id;
        this.info = info;
        this.callbacks = callbacks;
        binder = LocalService.create("android.hardware.camera2.ICameraDeviceUser", this);
        hal = new CameraHal(id, this);
    }

    // ---- callbacks to the app ----------------------------------------------------------------

    private void callback(String method, Object... args) {
        handler.post(() -> {
            try {
                Hidden.call(callbacks, method, args);
            } catch (RuntimeException e) {
                Log.w(TAG, method, e);
            }
        });
    }

    private static Object extras(int requestId, int index, long frame, int errorStream) {
        return Hidden.newInstance(Hidden.cls("android.hardware.camera2.impl.CaptureResultExtras"), requestId, index,
                0, 0, frame, 1, errorStream, null, -1L, -1L, -1L, false, 0L);
    }

    @Override
    public int cameraId() { return id; }

    /** Another client took the camera. */
    @Override
    public void evict() {
        shutDown();
        callback("onDeviceError", ERROR_DISCONNECTED, extras(-1, -1, -1, -1));
    }

    // ---- ICameraDeviceUser -------------------------------------------------------------------

    public void disconnect() {
        shutDown();
        service.closed(this);
    }

    private void shutDown() {
        synchronized (this) {
            if (closed) return;
            closed = true;
            running = false;
            queue.clear();
            repeating = null;
            notifyAll();
        }
        hal.close();
    }

    public Object submitRequest(Object request, boolean isRepeating) {
        return submitRequestList(new Object[] {request}, isRepeating);
    }

    public Object submitRequestList(Object[] requests, boolean isRepeating) {
        List<Request> list = new ArrayList<>(requests.length);
        for (int i = 0; i < requests.length; i++) list.add(parse(requests[i], i));
        long[] submitted = submit(list, isRepeating);
        return Hidden.newInstance(Hidden.cls("android.hardware.camera2.utils.SubmitInfo"), (int) submitted[0],
                submitted[1]);
    }

    /** The request's id and its last frame (repeating: that of the one it replaces). */
    long[] submit(List<Request> list, boolean isRepeating) {
        long lastFrame;
        int requestId;
        synchronized (this) {
            if (closed) throw new IllegalStateException("camera " + id + " is disconnected");
            requestId = nextRequestId++;
            for (Request r : list) r.requestId = requestId;
            if (isRepeating) {
                lastFrame = repeatingLastFrame;  // of the repeating request this one replaces
                repeating = list;
                repeatingNext = 0;
                repeatingLastFrame = NO_FRAMES;
            } else {
                queue.addAll(list);
                lastFrame = frameNumber + queue.size() - 1;
            }
            idle = false;
            int[] size = captureSize();
            if (!running || size[0] != startedWidth || size[1] != startedHeight) {
                running = true;
                hal.start(startedWidth = size[0], startedHeight = size[1]);
            }
        }
        return new long[] {requestId, lastFrame};
    }

    /** What the camera must deliver: 4:3 unless every stream is wide, as large as the largest. */
    private int[] captureSize() {  // (locked)
        int width = 640;
        boolean wide = !streams.isEmpty();
        for (Stream s : streams.values()) {
            // (Photos are taken apart from the frames, but only the larger formats have full-size ones.)
            width = Math.max(width, s.format == CameraServiceImpl.FORMAT_BLOB ? 1920 : Math.min(s.width, 1920));
            if (s.width * 10 < s.height * 16) wide = false;
        }
        return new int[] {width, wide ? width * 9 / 16 : width * 3 / 4};
    }

    private Request parse(Object request, int index) {
        // (A copy, as the caller's may change; other processes get one through the parcel.)
        CameraMeta settings = new CameraMeta(Hidden.getField(request, "mLogicalCameraSettings"));
        // CaptureRequest.convertSurfaceToStreamId has put the targets here for us.
        return request(settings, (int[]) Hidden.getField(request, "mStreamIdxArray"),
                (int[]) Hidden.getField(request, "mSurfaceIdxArray"), index);
    }

    /** For surface surfaceIds[i] of stream streamIds[i], ...; `index` in its burst. */
    Request request(CameraMeta settings, int[] streamIds, int[] surfaceIds, int index) {
        Request r = new Request();
        r.index = index;
        r.settings = settings;
        synchronized (this) {
            for (int i = 0; streamIds != null && i < streamIds.length; i++) {
                Stream s = streams.get(streamIds[i]);
                List<?> surfaces = s == null ? null : s.surfaces();
                if (surfaces == null || surfaceIds[i] >= surfaces.size()) {
                    throw new IllegalArgumentException("request for a surface that is not configured");
                }
                r.targets.add(new Target((Surface) surfaces.get(surfaceIds[i]), s, streamIds[i]));
            }
        }
        if (r.targets.isEmpty()) throw new IllegalArgumentException("request without targets");
        CameraMeta m = r.settings;
        r.afMode = m.getByte("control.afMode", 0);
        r.afTrigger = m.getByte("control.afTrigger", 0);
        r.aeMode = m.getByte("control.aeMode", 1);
        r.precapture = m.getByte("control.aePrecaptureTrigger", 0);
        r.aeLock = m.getByte("control.aeLock", 0) != 0;
        r.awbLock = m.getByte("control.awbLock", 0) != 0;
        r.flashMode = m.getByte("flash.mode", 0);
        r.jpegQuality = m.getByte("jpeg.quality", 95);
        r.jpegOrientation = m.getInt("jpeg.orientation", 0);
        r.exposureBias = m.getInt("control.aeExposureCompensation", 0) / 3f;
        r.zoom = m.getFloat("control.zoomRatio", 1f);
        int[] crop = m.getInts("scaler.cropRegion", 4);  // x, y, width, height
        if (r.zoom == 1f && crop != null && crop[2] > 0 && crop[3] > 0) {
            r.zoom = Math.min((float) info.photoWidth / crop[2], (float) info.photoHeight / crop[3]);
        }
        r.zoom = Math.max(1f, Math.min(r.zoom, info.maxZoom));
        int[] region = m.getInts("control.afRegions", 5);  // xmin, ymin, xmax, ymax, weight
        if (region == null || region[4] == 0) region = m.getInts("control.aeRegions", 5);
        if (region != null && region[4] > 0 && region[2] > region[0] && region[3] > region[1]) {
            r.focusX = clamp01((region[0] + region[2]) / 2f / info.photoWidth);
            r.focusY = clamp01((region[1] + region[3]) / 2f / info.photoHeight);
            r.focusRegion = true;
        }
        return r;
    }

    private static float clamp01(float v) { return Math.max(0f, Math.min(1f, v)); }

    public synchronized long cancelRequest(int requestId) {
        if (repeating == null || repeating.get(0).requestId != requestId) return NO_FRAMES;
        return stopRepeating();
    }

    private long stopRepeating() {  // (locked)
        long last = repeatingLastFrame;
        repeating = null;
        repeatingLastFrame = NO_FRAMES;
        becomeIdleIfDone();
        return last;
    }

    public long flush() {
        List<Request> dropped;
        long first, last;
        synchronized (this) {
            dropped = new ArrayList<>(queue);
            queue.clear();
            first = frameNumber;
            frameNumber += dropped.size();  // (the numbers their callers were told)
            for (int i = 0; i < dropped.size(); i++) {
                Request r = dropped.get(i);
                callback("onDeviceError", ERROR_REQUEST, extras(r.requestId, r.index, first + i, -1));
            }
            last = repeating == null ? NO_FRAMES : repeatingLastFrame;
            repeating = null;
            repeatingLastFrame = NO_FRAMES;
            becomeIdleIfDone();
        }
        return last;
    }

    /** Nothing left to capture: tells the app, and stops the camera unless more comes soon. */
    private void becomeIdleIfDone() {  // (locked)
        if (idle || closed || repeating != null || !queue.isEmpty() || !pictures.isEmpty()) return;
        idle = true;
        notifyAll();
        callback("onRequestQueueEmpty");
        callback("onDeviceIdle");
        long since = frameNumber;
        handler.postDelayed(() -> {
            synchronized (this) {
                if (!idle || closed || !running || since != frameNumber) return;
                running = false;
                hal.stop();
            }
        }, STOP_WHEN_IDLE_MS);
    }

    /**
     * Captures already asked for are finished. Bounded: the first frames wait for the user's
     * answer to the camera permission, and the caller holds locks.
     */
    public synchronized void waitUntilIdle() {
        long until = SystemClock.uptimeMillis() + 2000;
        while (!closed && !idle && repeating == null) {
            long left = until - SystemClock.uptimeMillis();
            if (left <= 0) return;
            try {
                wait(left);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    public void beginConfigure() {}

    public int[] endConfigure(int operatingMode, Object sessionParams, long startTimeMs) { return new int[0]; }

    public boolean isSessionConfigurationSupported(Object sessionConfiguration) { return true; }

    public synchronized int createStream(Object outputConfiguration) {
        Stream s = new Stream();
        configure(s, outputConfiguration);
        int streamId = nextStreamId++;
        streams.put(streamId, s);
        return streamId;
    }

    /** For surfaces of native code, whose size may be set with ANativeWindow_setBuffersGeometry. */
    synchronized int createStream(List<Surface> surfaces, int width, int height) {
        Stream s = new Stream();
        s.surfaces = surfaces;
        configure(s, new Size(width, height));
        int streamId = nextStreamId++;
        streams.put(streamId, s);
        return streamId;
    }

    private static void configure(Stream s, Object outputConfiguration) {
        s.config = outputConfiguration;
        configure(s, (Size) Hidden.getField(outputConfiguration, "mConfiguredSize"));
    }

    private static void configure(Stream s, Size size) {
        s.format = CameraServiceImpl.FORMAT_PRIVATE;
        List<?> surfaces = s.surfaces();
        if (!surfaces.isEmpty()) {  // (none yet: a deferred SurfaceView/SurfaceTexture)
            s.format = (Integer) Hidden.callStatic(Hidden.cls("android.hardware.camera2.utils.SurfaceUtils"),
                    "getSurfaceFormat", surfaces.get(0));
        }
        s.width = size.getWidth();
        s.height = size.getHeight();
        if (s.format == CameraServiceImpl.FORMAT_BLOB || s.format == CameraServiceImpl.FORMAT_YUV) return;
        // A window's surface has any size; the camera draws the nearest one it supports, and the
        // surface scales it.
        long best = Long.MAX_VALUE;
        for (int[] z : CameraServiceImpl.SIZES) {
            long dw = z[0] - size.getWidth(), dh = z[1] - size.getHeight();
            if (dw * dw + dh * dh < best) {
                best = dw * dw + dh * dh;
                s.width = z[0];
                s.height = z[1];
            }
        }
    }

    public synchronized void deleteStream(int streamId) {
        if (streams.remove(streamId) == null) throw new IllegalArgumentException("no stream " + streamId);
    }

    public synchronized void updateOutputConfiguration(int streamId, Object outputConfiguration) {
        Stream s = streams.get(streamId);
        if (s == null) throw new IllegalArgumentException("no stream " + streamId);
        s.config = outputConfiguration;
    }

    public synchronized void finalizeOutputConfigurations(int streamId, Object outputConfiguration) {
        Stream s = streams.get(streamId);
        if (s == null) throw new IllegalArgumentException("no stream " + streamId);
        configure(s, outputConfiguration);
    }

    public void prepare(int streamId) { callback("onPrepared", streamId); }

    public void prepare2(int maxCount, int streamId) { callback("onPrepared", streamId); }

    public void tearDown(int streamId) {}

    public void setCameraAudioRestriction(int mode) {}

    public int getGlobalAudioRestriction() { return 0; }

    public Object getCameraInfo() {
        return service.getCameraCharacteristics(Integer.toString(id), android.os.Build.VERSION.SDK_INT, false);
    }

    CameraMeta defaultRequest(int template) { return template(info, template); }

    public Object createDefaultRequest(int template) {
        if (template < TEMPLATE_PREVIEW || template > TEMPLATE_ZSL) {
            throw new IllegalArgumentException("template " + template + " is not supported");  // (manual control)
        }
        return template(info, template).object;
    }

    static CameraMeta template(CameraHal.Info c, int template) {
        boolean video = template == TEMPLATE_RECORD || template == TEMPLATE_SNAPSHOT;
        boolean still = template == TEMPLATE_STILL || template == TEMPLATE_SNAPSHOT;
        CameraMeta m = new CameraMeta()
                .bytes("colorCorrection.aberrationMode", 1)
                .bytes("control.aeAntibandingMode", 3)
                .ints("control.aeExposureCompensation", 0)
                .bytes("control.aeLock", 0)
                .bytes("control.aeMode", 1)
                .ints("control.aeRegions", 0, 0, 0, 0, 0)
                .ints("control.aeTargetFpsRange", video ? 30 : 15, 30)
                .bytes("control.aePrecaptureTrigger", 0)
                .bytes("control.afMode", !c.autofocus ? 0 : video ? 3 : 4)
                .ints("control.afRegions", 0, 0, 0, 0, 0)
                .bytes("control.afTrigger", 0)
                .bytes("control.awbLock", 0)
                .bytes("control.awbMode", 1)
                .bytes("control.captureIntent", template)
                .bytes("control.effectMode", 0)
                .bytes("control.mode", 1)
                .bytes("control.sceneMode", 0)
                .bytes("control.videoStabilizationMode", 0)
                .floats("control.zoomRatio", 1f)
                .bytes("control.enableZsl", 0)
                .bytes("edge.mode", still ? 2 : 1)
                .bytes("flash.mode", 0)
                .bytes("hotPixel.mode", still ? 2 : 1)
                .ints("jpeg.orientation", 0)
                .bytes("jpeg.quality", 95)
                .bytes("jpeg.thumbnailQuality", 85)
                .ints("jpeg.thumbnailSize", 320, 240)
                .floats("lens.aperture", c.aperture)
                .floats("lens.filterDensity", 0f)
                .floats("lens.focalLength", c.focalLength)
                .floats("lens.focusDistance", 0f)
                .bytes("lens.opticalStabilizationMode", 0)
                .bytes("noiseReduction.mode", still ? 2 : 1)
                .ints("scaler.cropRegion", 0, 0, c.photoWidth, c.photoHeight)
                .bytes("shading.mode", still ? 2 : 1)
                .bytes("statistics.faceDetectMode", 0)
                .bytes("statistics.hotPixelMapMode", 0)
                .bytes("statistics.lensShadingMapMode", 0)
                .bytes("tonemap.mode", still ? 2 : 1);
        return m;
    }

    // ---- frames ------------------------------------------------------------------------------

    /** What the camera did for a frame, on top of its request's settings. */
    static void addResults(CameraMeta m, State s, long timestampNs, long exposureNs, int iso, CameraHal.Info c) {
        m.bytes("control.afState", s.af)
                .bytes("control.aeState", s.ae)
                .bytes("control.awbState", 2)
                .bytes("flash.state", !c.flash ? 0 : s.flash ? 3 : 2)
                .bytes("lens.state", s.af == AF_PASSIVE_SCAN || s.af == AF_ACTIVE_SCAN ? 1 : 0)
                .floats("lens.focusRange", 0f, 0f)
                .bytes("request.pipelineDepth", 3)
                .longs("sensor.timestamp", timestampNs)
                .longs("sensor.exposureTime", exposureNs)
                .longs("sensor.frameDuration", 33333333L)
                .longs("sensor.rollingShutterSkew", 20000000L)
                .ints("sensor.sensitivity", iso)
                .bytes("statistics.sceneFlicker", 0);
    }

    @Override
    public void onFrame(long timestampNs, boolean focusing, long exposureNs, int iso) {
        Request r;
        long frame;
        synchronized (this) {
            if (closed) return;
            r = queue.poll();
            if (r == null && repeating != null) {
                r = repeating.get(repeatingNext);
                repeatingNext = (repeatingNext + 1) % repeating.size();
                repeatingLastFrame = frameNumber;
            }
            if (r == null) return;
            frame = frameNumber++;
        }
        apply(r, focusing);
        callback("onCaptureStarted", extras(r.requestId, r.index, frame, -1), timestampNs);
        CameraMeta result = new CameraMeta(r.settings.object);
        addResults(result, state, timestampNs, exposureNs, iso, info);
        for (Target t : r.targets) {
            if (t.stream.format == CameraServiceImpl.FORMAT_BLOB) takePicture(r, t, frame, timestampNs);
            else hal.post(t.surface, t.stream.width, t.stream.height,
                    info.orientation | CameraHal.DEVICE_UPRIGHT, info.front, timestampNs);
        }
        callback("onResultReceived", result.object, extras(r.requestId, r.index, frame, -1),
                java.lang.reflect.Array.newInstance(
                        Hidden.cls("android.hardware.camera2.impl.PhysicalCaptureResultInfo"), 0));
        synchronized (this) {
            becomeIdleIfDone();
        }
    }

    private void takePicture(Request r, Target t, long frame, long timestampNs) {
        int picture;
        synchronized (this) {
            picture = nextPictureId++;
            pictures.put(picture, new Object[] {r.requestId, r.index, frame, t.streamId});
        }
        int flash = !info.flash ? CameraHal.FLASH_OFF
                : r.aeMode == 3 || (r.aeMode == 1 && r.flashMode == 1) ? CameraHal.FLASH_ON
                : r.aeMode == 2 ? CameraHal.FLASH_AUTO : CameraHal.FLASH_OFF;
        if (!hal.takePicture(picture, t.surface, t.stream.width, t.stream.height, r.jpegQuality, r.jpegOrientation,
                flash, timestampNs)) {
            onPicture(picture, false);
        }
    }

    @Override
    public void onPicture(int picture, boolean ok) {
        synchronized (this) {
            Object[] p = pictures.remove(picture);
            if (p == null || closed) return;
            if (!ok) {
                Log.w(TAG, "a photo failed");
                callback("onDeviceError", ERROR_BUFFER, extras((Integer) p[0], (Integer) p[1], (Long) p[2], (Integer) p[3]));
            }
            becomeIdleIfDone();
        }
    }

    @Override
    public void onError(boolean notAllowed) {
        Log.w(TAG, notAllowed ? "the user does not allow the camera (iOS Settings)" : "the camera failed");
        callback("onDeviceError", notAllowed ? ERROR_DISABLED : ERROR_DEVICE, extras(-1, -1, -1, -1));
    }

    /** Hands the request's changes to the camera and advances the focus and exposure states. */
    private void apply(Request r, boolean focusing) {
        boolean torch = r.flashMode == 2;
        if (r.zoom != appliedZoom || r.exposureBias != appliedBias || torch != appliedTorch || r.aeLock != appliedLock) {
            hal.setControls(appliedZoom = r.zoom, appliedBias = r.exposureBias, appliedTorch = torch,
                    appliedLock = r.aeLock);
        }
        state.flash = torch;

        boolean auto = r.afMode == 1 || r.afMode == 2, continuous = r.afMode == 3 || r.afMode == 4;
        boolean moved = r.focusX != appliedX || r.focusY != appliedY;
        int trigger = r.triggered ? 0 : r.afTrigger, precapture = r.triggered ? 0 : r.precapture;
        r.triggered = true;
        if (r.afMode != appliedAfMode) {
            // A still capture's own mode (say, OFF for one frame) must not undo a finished scan.
            state.af = continuous ? AF_PASSIVE_SCAN : AF_INACTIVE;
            if (continuous) focus(r, true);
            appliedAfMode = r.afMode;
        } else if (moved && continuous && state.af != AF_FOCUSED_LOCKED) {
            focus(r, true);
        } else if (moved && r.focusRegion && !auto && !continuous) {
            focus(r, true);  // (a fixed-focus camera still exposes for the point)
        }
        if (trigger == 1 && (auto || continuous)) {
            if (auto) focus(r, false);
            state.af = AF_ACTIVE_SCAN;
            state.frames = 0;
        } else if (trigger == 2) {
            state.af = continuous ? AF_PASSIVE_SCAN : AF_INACTIVE;
            if (continuous) focus(r, true);
        } else if (state.af == AF_ACTIVE_SCAN) {
            // The lens takes a moment to start moving, and gives up after a while.
            state.frames++;
            if ((state.frames >= 4 && !focusing) || state.frames > 60) state.af = AF_FOCUSED_LOCKED;
        } else if (continuous && state.af != AF_FOCUSED_LOCKED) {
            state.af = focusing ? AF_PASSIVE_SCAN : AF_PASSIVE_FOCUSED;
        }

        if (precapture == 1) state.precapture = 4;
        else if (precapture == 2) state.precapture = 0;
        if (r.aeMode == 0) state.ae = AE_INACTIVE;
        else if (r.aeLock) state.ae = AE_LOCKED;
        else if (state.precapture > 0) {
            state.precapture--;
            state.ae = AE_PRECAPTURE;
        } else state.ae = AE_CONVERGED;
    }

    private void focus(Request r, boolean continuous) {
        hal.focus(appliedX = r.focusX, appliedY = r.focusY, continuous);
    }
}
