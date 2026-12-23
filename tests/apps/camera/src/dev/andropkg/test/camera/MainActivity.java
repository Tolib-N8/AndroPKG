package dev.andropkg.test.camera;

import android.Manifest;
import android.app.Activity;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.ImageFormat;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureFailure;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.TotalCaptureResult;
import android.hardware.camera2.params.MeteringRectangle;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.ExifInterface;
import android.media.Image;
import android.media.ImageReader;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.provider.MediaStore;
import android.util.Log;
import android.util.Size;
import android.view.Gravity;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.TextureView;
import android.widget.FrameLayout;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Camera2 as camera apps use it: permission, characteristics, a preview on a TextureView (left)
 * and a SurfaceView (right) with YUV analysis, focus lock, a JPEG, then the front camera (on a
 * tap). Before that, two photos from the camera app (ACTION_IMAGE_CAPTURE). The test camera's picture has red, green, blue and white quarters, clockwise from the
 * sensor's top left.
 */
public class MainActivity extends Activity {
    static final String TAG = "CameraTest";

    private TextureView texture;
    private SurfaceView view;
    private boolean permission, textureReady, viewReady, started;
    private Handler camera;
    private CameraManager manager;
    private CameraDevice device;
    private CameraCaptureSession session;
    private ImageReader yuv, jpeg;
    private CaptureRequest.Builder preview;

    static void log(String s) { Log.i(TAG, "[camera] " + s); }

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        FrameLayout root = new FrameLayout(this);
        texture = new TextureView(this);
        FrameLayout.LayoutParams left = new FrameLayout.LayoutParams(540, 720, Gravity.TOP | Gravity.LEFT);
        left.topMargin = 300;
        root.addView(texture, left);
        view = new SurfaceView(this);
        FrameLayout.LayoutParams right = new FrameLayout.LayoutParams(540, 720, Gravity.TOP | Gravity.LEFT);
        right.topMargin = 300;
        right.leftMargin = 540;
        root.addView(view, right);
        root.setOnClickListener(v -> camera.post(this::switchToFront));
        setContentView(root);

        HandlerThread thread = new HandlerThread("camera");
        thread.start();
        camera = new Handler(thread.getLooper());
        manager = (CameraManager) getSystemService(CAMERA_SERVICE);
        texture.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            @Override public void onSurfaceTextureAvailable(SurfaceTexture st, int w, int h) { textureReady = true; start(); }
            @Override public void onSurfaceTextureSizeChanged(SurfaceTexture st, int w, int h) {}
            @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture st) { return true; }
            @Override public void onSurfaceTextureUpdated(SurfaceTexture st) {}
        });
        view.getHolder().setFixedSize(1280, 960);
        view.getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override public void surfaceCreated(SurfaceHolder h) {}
            @Override public void surfaceChanged(SurfaceHolder h, int f, int w, int hh) { viewReady = true; start(); }
            @Override public void surfaceDestroyed(SurfaceHolder h) {}
        });
        PackageManager pm = getPackageManager();
        log("features back=" + pm.hasSystemFeature(PackageManager.FEATURE_CAMERA)
                + " any=" + pm.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)
                + " front=" + pm.hasSystemFeature(PackageManager.FEATURE_CAMERA_FRONT)
                + " nfc=" + pm.hasSystemFeature(PackageManager.FEATURE_NFC));
        log("camera app=" + (new Intent(MediaStore.ACTION_IMAGE_CAPTURE).resolveActivity(pm) != null));
        log("allowed before=" + (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED));
        requestPermissions(new String[] {Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO}, 7);
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] permissions, int[] results) {
        log("permissions code=" + code + " " + Arrays.toString(permissions) + "=" + Arrays.toString(results)
                + " allowed after=" + (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED));
        if (System.getenv("ANDROPKG_TEST_CAPTURE") != null) {
            startActivityForResult(new Intent(MediaStore.ACTION_IMAGE_CAPTURE), 1);
        } else {  // (the real camera screen needs someone to press its button)
            permission = true;
            start();
        }
    }

    private Uri output;

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == 1) {
            Bitmap thumbnail = data != null && data.getExtras() != null ? (Bitmap) data.getExtras().get("data") : null;
            log("capture result=" + result + " thumbnail=" + (thumbnail == null ? "none"
                    : thumbnail.getWidth() + "x" + thumbnail.getHeight()));
            ContentValues v = new ContentValues();
            v.put(MediaStore.Images.Media.DISPLAY_NAME, "andropkg-camera-test");
            v.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
            output = getContentResolver().insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v);
            // (Through a chooser, as many apps do.)
            startActivityForResult(Intent.createChooser(
                    new Intent(MediaStore.ACTION_IMAGE_CAPTURE).putExtra(MediaStore.EXTRA_OUTPUT, output), "Camera"), 2);
        } else if (request == 2) {
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            try (InputStream in = getContentResolver().openInputStream(output)) {
                BitmapFactory.decodeStream(in, null, o);
            } catch (IOException e) {
                Log.e(TAG, "[camera] capture output", e);
            }
            log("capture result=" + result + " output=" + o.outWidth + "x" + o.outHeight);
            getContentResolver().delete(output, null, null);
            permission = true;
            start();
        }
    }

    private void start() {
        if (started || !permission || !textureReady || !viewReady) return;
        started = true;
        camera.post(() -> {
            try {
                describe();
                torch();
            } catch (Exception e) {
                Log.e(TAG, "[camera] failed", e);
            }
        });
    }

    private void describe() throws CameraAccessException {
        String[] ids = manager.getCameraIdList();
        log("ids=" + Arrays.toString(ids));
        for (String id : ids) {
            CameraCharacteristics c = manager.getCameraCharacteristics(id);
            StreamConfigurationMap map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            Size[] jpegs = map.getOutputSizes(ImageFormat.JPEG);
            log("camera " + id + " facing=" + c.get(CameraCharacteristics.LENS_FACING)
                    + " orientation=" + c.get(CameraCharacteristics.SENSOR_ORIENTATION)
                    + " level=" + c.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)
                    + " array=" + c.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
                    + " flash=" + c.get(CameraCharacteristics.FLASH_INFO_AVAILABLE)
                    + " preview=" + map.getOutputSizes(SurfaceTexture.class).length
                    + " yuv=" + map.getOutputSizes(ImageFormat.YUV_420_888).length
                    + " jpeg=" + jpegs.length + " first " + jpegs[0]
                    + " fps=" + Arrays.toString(c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES))
                    + " zoom=" + c.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE));
            log("camera " + id + " keys " + (c.getKeys().size() > 50) + " request " + (c.getAvailableCaptureRequestKeys().size() > 30)
                    + " result " + (c.getAvailableCaptureResultKeys().size() > 40)
                    + " mandatory=" + (c.get(CameraCharacteristics.SCALER_MANDATORY_STREAM_COMBINATIONS) != null));
        }
    }

    private void torch() throws CameraAccessException {
        manager.registerTorchCallback(new CameraManager.TorchCallback() {
            private int changes;
            @Override public void onTorchModeUnavailable(String id) { log("torch " + id + " unavailable"); }
            @Override public void onTorchModeChanged(String id, boolean on) {
                log("torch " + id + " on=" + on);
                try {
                    changes++;
                    if (changes == 1) manager.setTorchMode(id, true);
                    if (changes == 2) manager.setTorchMode(id, false);
                    if (changes == 3) open("0");
                } catch (CameraAccessException e) {
                    Log.e(TAG, "[camera] torch", e);
                }
            }
        }, camera);
    }

    private void open(String id) throws CameraAccessException {
        manager.openCamera(id, new CameraDevice.StateCallback() {
            @Override public void onOpened(CameraDevice d) {
                log("opened " + d.getId());
                device = d;
                try {
                    configure();
                } catch (CameraAccessException e) {
                    Log.e(TAG, "[camera] configure", e);
                }
            }
            @Override public void onClosed(CameraDevice d) {
                log("closed " + d.getId());
                if (!d.getId().equals("0")) return;
                try {
                    open("1");
                } catch (CameraAccessException e) {
                    Log.e(TAG, "[camera] open 1", e);
                }
            }
            @Override public void onDisconnected(CameraDevice d) { log("disconnected " + d.getId()); }
            @Override public void onError(CameraDevice d, int error) { log("error " + d.getId() + " " + error); }
        }, camera);
    }

    private void configure() throws CameraAccessException {
        texture.getSurfaceTexture().setDefaultBufferSize(1440, 1080);
        Surface left = new Surface(texture.getSurfaceTexture());
        boolean back = device.getId().equals("0");
        yuv = ImageReader.newInstance(640, 480, ImageFormat.YUV_420_888, 2);
        int[] frames = {0};
        yuv.setOnImageAvailableListener(r -> {
            try (Image image = r.acquireLatestImage()) {
                if (image == null || ++frames[0] != 5) return;
                log(device.getId() + " yuv " + image.getWidth() + "x" + image.getHeight() + " planes=" + image.getPlanes().length
                        + " " + yuvAt(image, 160, 120) + " " + yuvAt(image, 480, 120) + " " + yuvAt(image, 480, 360) + " "
                        + yuvAt(image, 160, 360));
            }
        }, camera);
        List<Surface> outputs = new ArrayList<>(Arrays.asList(left, view.getHolder().getSurface(), yuv.getSurface()));
        if (back) {
            jpeg = ImageReader.newInstance(1920, 1440, ImageFormat.JPEG, 1);
            jpeg.setOnImageAvailableListener(this::onPhoto, camera);
            outputs.add(jpeg.getSurface());
        }
        preview = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
        for (int i = 0; i < 3; i++) preview.addTarget(outputs.get(i));
        device.createCaptureSession(outputs, new CameraCaptureSession.StateCallback() {
            @Override public void onConfigured(CameraCaptureSession s) {
                session = s;
                try {
                    s.setRepeatingRequest(preview.build(), new Preview(back), camera);
                } catch (CameraAccessException e) {
                    Log.e(TAG, "[camera] repeating", e);
                }
            }
            @Override public void onConfigureFailed(CameraCaptureSession s) { log("configure failed"); }
            @Override public void onReady(CameraCaptureSession s) { log(device.getId() + " session ready"); }
            @Override public void onClosed(CameraCaptureSession s) { log("session closed"); }
        }, camera);
    }

    /** The preview's results: ten frames, then focus on a point, then the photo. */
    private final class Preview extends CameraCaptureSession.CaptureCallback {
        final boolean back;
        int frames;
        long last;
        boolean monotonic = true, focusing, done;
        final List<Integer> afStates = new ArrayList<>();

        Preview(boolean back) { this.back = back; }

        @Override public void onCaptureCompleted(CameraCaptureSession s, CaptureRequest request, TotalCaptureResult result) {
            long t = result.get(CaptureResult.SENSOR_TIMESTAMP);
            monotonic &= t > last && Math.abs(System.nanoTime() - t) < 2_000_000_000L;
            last = t;
            int af = result.get(CaptureResult.CONTROL_AF_STATE);
            if (afStates.isEmpty() || afStates.get(afStates.size() - 1) != af) afStates.add(af);
            if (++frames == 10) {
                log(device.getId() + " preview 10 frames monotonic=" + monotonic + " ae=" + result.get(CaptureResult.CONTROL_AE_STATE)
                        + " aspect=" + result.get(CaptureResult.SCALER_CROP_REGION));
                if (back) lockFocus();
            }
            if (focusing && !done && af == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED) {
                done = true;
                log("focus states=" + afStates);
                takePhoto();
            }
        }
        @Override public void onCaptureFailed(CameraCaptureSession s, CaptureRequest request, CaptureFailure failure) {
            log("capture failed " + failure.getReason());
        }

        private void lockFocus() {
            try {
                preview.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO);
                preview.set(CaptureRequest.CONTROL_AF_REGIONS,
                        new MeteringRectangle[] {new MeteringRectangle(100, 100, 400, 400, 1000)});
                session.setRepeatingRequest(preview.build(), this, camera);
                preview.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START);
                session.capture(preview.build(), this, camera);
                preview.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE);
                focusing = true;
            } catch (CameraAccessException e) {
                Log.e(TAG, "[camera] focus", e);
            }
        }
    }

    private void takePhoto() {
        try {
            CaptureRequest.Builder b = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE);
            b.addTarget(jpeg.getSurface());
            b.set(CaptureRequest.JPEG_ORIENTATION, 90);
            b.set(CaptureRequest.JPEG_QUALITY, (byte) 90);
            session.stopRepeating();
            session.abortCaptures();
            session.capture(b.build(), new CameraCaptureSession.CaptureCallback() {
                @Override public void onCaptureStarted(CameraCaptureSession s, CaptureRequest r, long t, long frame) {
                    log("photo started");
                }
                @Override public void onCaptureCompleted(CameraCaptureSession s, CaptureRequest r, TotalCaptureResult result) {
                    log("photo completed orientation=" + result.get(CaptureResult.JPEG_ORIENTATION));
                }
                @Override public void onCaptureFailed(CameraCaptureSession s, CaptureRequest r, CaptureFailure failure) {
                    log("photo failed " + failure.getReason());
                }
                @Override public void onCaptureSequenceCompleted(CameraCaptureSession s, int sequence, long frame) {
                    log("photo sequence completed");
                    try {
                        s.setRepeatingRequest(preview.build(), new Preview(false), camera);
                    } catch (CameraAccessException e) {
                        Log.e(TAG, "[camera] preview after the photo", e);
                    }
                }
            }, camera);
        } catch (CameraAccessException e) {
            Log.e(TAG, "[camera] photo", e);
        }
    }

    private void onPhoto(ImageReader reader) {
        try (Image image = reader.acquireNextImage()) {
            ByteBuffer b = image.getPlanes()[0].getBuffer();
            byte[] data = new byte[b.remaining()];
            b.get(data);
            Bitmap bitmap = BitmapFactory.decodeByteArray(data, 0, data.length);
            int orientation = new ExifInterface(new ByteArrayInputStream(data)).getAttributeInt(ExifInterface.TAG_ORIENTATION, 0);
            int w = bitmap.getWidth(), h = bitmap.getHeight();
            log("photo " + image.getWidth() + "x" + image.getHeight() + " decoded " + w + "x" + h + " exif=" + orientation + " "
                    + color(bitmap, w / 4, h / 4) + " " + color(bitmap, w * 3 / 4, h / 4) + " "
                    + color(bitmap, w * 3 / 4, h * 3 / 4) + " " + color(bitmap, w / 4, h * 3 / 4));
            save(data);
        } catch (Exception e) {
            Log.e(TAG, "[camera] photo", e);
        }
    }

    /** Into the gallery, as camera apps do: a pending item, its bytes, then published. */
    private void save(byte[] data) throws IOException {
        ContentResolver resolver = getContentResolver();
        ContentValues v = new ContentValues();
        v.put(MediaStore.Images.Media.DISPLAY_NAME, "andropkg-camera-test");
        v.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
        v.put(MediaStore.Images.Media.RELATIVE_PATH, "DCIM/AndropkgTest");
        v.put(MediaStore.Images.Media.IS_PENDING, 1);
        Uri item = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v);
        try (OutputStream out = resolver.openOutputStream(item)) {
            out.write(data);
        }
        v.clear();
        v.put(MediaStore.Images.Media.IS_PENDING, 0);
        int updated = resolver.update(item, v, null, null);
        try (Cursor c = resolver.query(item, new String[] {"_display_name", "relative_path", "_size", "width", "height",
                "is_pending", "orientation"}, null, null, null)) {
            boolean found = c.moveToFirst();
            log("saved updated=" + updated + " found=" + found + " " + c.getString(1) + c.getString(0) + " complete="
                    + (c.getLong(2) == data.length) + " " + c.getInt(3) + "x" + c.getInt(4) + " pending=" + c.getInt(5)
                    + " orientation=" + c.getInt(6)
                    + " deleted=" + resolver.delete(item, null, null));
        }
    }

    private void switchToFront() {
        log("switch");
        if (device != null && device.getId().equals("0")) device.close();
    }

    /** The nearest pure colour. */
    static String color(Bitmap b, int x, int y) {
        int c = b.getPixel(x, y);
        return ((c >> 16 & 255) > 127 ? "R" : "") + ((c >> 8 & 255) > 127 ? "G" : "") + ((c & 255) > 127 ? "B" : "");
    }

    /** The same through YUV (BT.601, full range). */
    static String yuvAt(Image image, int x, int y) {
        Image.Plane[] p = image.getPlanes();
        double l = at(p[0], x, y), u = at(p[1], x / 2, y / 2) - 128, v = at(p[2], x / 2, y / 2) - 128;
        double r = l + 1.402 * v, g = l - 0.344 * u - 0.714 * v, b = l + 1.772 * u;
        return (r > 127 ? "R" : "") + (g > 127 ? "G" : "") + (b > 127 ? "B" : "");
    }

    static int at(Image.Plane p, int x, int y) {
        return p.getBuffer().get(y * p.getRowStride() + x * p.getPixelStride()) & 255;
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (device != null) device.close();
    }
}
