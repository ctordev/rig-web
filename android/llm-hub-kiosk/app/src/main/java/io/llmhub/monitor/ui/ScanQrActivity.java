package io.llmhub.monitor.ui;

import android.Manifest;
import android.annotation.TargetApi;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.ImageFormat;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.media.Image;
import android.media.ImageReader;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.Toast;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

import io.llmhub.monitor.R;
import io.llmhub.monitor.net.QrPayload;
import io.llmhub.monitor.net.TokenStore;
import io.llmhub.monitor.tools.QrDecoder;

/**
 * The QR provisioning screen (plan §13.3, §13.10, §17.13 step 3):
 * Camera2 + {@link ImageReader} with {@code YUV_420_888}; every frame's
 * Y plane is converted to the luminance array (row stride and pixel
 * stride handled, buffers reused) and passed to
 * {@link QrDecoder#decode(byte[], int, int)}; a failed decode just tries
 * the next frame. On success the payload goes through
 * {@link QrPayload#parse} and is stored via {@link SettingsActivity.Store}
 * (TokenStore for the token, §13.5).
 *
 * <p>minSdk 19 discipline (interpretation in the batch report): Camera2
 * needs API 21 and the CAMERA runtime permission needs API 23. Every
 * Camera2 type and call lives in {@link CameraQrScanner}, a nested class
 * instantiated only under an {@code SDK_INT >= 21} guard — devices below
 * API 21 never load it; the permission check and request are
 * SDK-guarded in this class. On older devices, on a missing camera or on
 * a denied permission the screen says so and offers the manual-entry
 * form of the settings screen, the documented fallback (§13.3, §13.10).</p>
 *
 * <p>R2 phase 2 (Q35/Q39): the control plate is a drawn overlay
 * ({@link ScanOverlayView}, the rig-web kiosk ScanActivity pattern);
 * the widget layout is gone (res/layout/ deleted with the port). The
 * Camera2 preview stays a SurfaceView — camera output is not UI canvas
 * content (§2.3 of the batch brief; the dependency-free decoder of
 * §13.2 is untouched).</p>
 */
public final class ScanQrActivity extends Activity implements SurfaceHolder.Callback {

    private static final int REQ_CAMERA_PERMISSION = 31;

    private SurfaceHolder holder;
    private ScanOverlayView overlay;
    private final Handler main = new Handler(Looper.getMainLooper());

    private HandlerThread decodeThread;
    private Handler decodeHandler;

    /** The camera pipeline; non-null only while the camera is open. */
    private CameraQrScanner scanner;
    private boolean cameraOpened;
    private volatile boolean running;
    volatile boolean payloadHandled;

    @Override
    protected void attachBaseContext(Context base) {
        super.attachBaseContext(Strings.wrapLocale(base));
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        Themes.apply(this);
        super.onCreate(savedInstanceState);

        // The camera preview fills the screen; the drawn control plate
        // (hint + manual-entry / close pills) rides on top — the
        // rig-web kiosk ScanActivity pattern (R2 phase 2).
        FrameLayout root = new FrameLayout(this);
        root.setFitsSystemWindows(true);
        root.setBackgroundColor(Themes.color(this, Themes.isLight(this)
                ? R.color.llmhub_window_light : R.color.llmhub_window_dark));
        SurfaceView preview = new SurfaceView(this);
        root.addView(preview, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));
        overlay = new ScanOverlayView(this, new Palette(this));
        root.addView(overlay, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));
        setContentView(root);
        Fonts.apply(root);
        holder = preview.getHolder();
        holder.addCallback(this);
        overlay.manualPill().setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startActivity(new Intent(ScanQrActivity.this,
                        SettingsActivity.class));
            }
        });
        overlay.closePill().setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                finish();
            }
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (Build.VERSION.SDK_INT < 21) {
            // Camera2 is API 21+: the manual entry is the fallback (§13.10).
            overlay.setHint(getString(R.string.qr_camera_unsupported));
            return;
        }
        if (!hasCameraPermission()) {
            if (Build.VERSION.SDK_INT >= 23) {
                requestPermissions(
                        new String[]{Manifest.permission.CAMERA},
                        REQ_CAMERA_PERMISSION);
            }
            overlay.setHint(getString(R.string.qr_permission_denied));
            return;
        }
        running = true;
        startDecodeThread();
        openCameraIfPossible();
    }

    @Override
    protected void onPause() {
        running = false;
        closeCamera();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        HandlerThread thread = decodeThread;
        decodeThread = null;
        decodeHandler = null;
        if (thread != null) {
            thread.quitSafely();
        }
        super.onDestroy();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode,
                                           String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQ_CAMERA_PERMISSION) {
            return;
        }
        if (grantResults.length > 0
                && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            running = true;
            startDecodeThread();
            openCameraIfPossible();
        } else {
            // The manual entry stays available (§13.3, §13.10).
            overlay.setHint(getString(R.string.qr_permission_denied));
        }
    }

    private boolean hasCameraPermission() {
        if (Build.VERSION.SDK_INT < 23) {
            return true; // the install-time grant is enough below 23
        }
        return checkSelfPermission(Manifest.permission.CAMERA)
                == PackageManager.PERMISSION_GRANTED;
    }

    // ---- SurfaceHolder.Callback --------------------------------------------------

    @Override
    public void surfaceCreated(SurfaceHolder sh) {
        openCameraIfPossible();
    }

    @Override
    public void surfaceChanged(SurfaceHolder sh, int format, int w, int h) {
        // The preview resolution follows the SurfaceView; nothing to do.
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder sh) {
        // Release the camera; a recreated surface reopens it while the
        // activity stays resumed.
        closeCamera();
    }

    // ---- camera lifecycle -----------------------------------------------------------

    private void openCameraIfPossible() {
        if (Build.VERSION.SDK_INT < 21 || !running || cameraOpened) {
            return;
        }
        if (!holder.getSurface().isValid()) {
            return; // wait for surfaceCreated
        }
        if (scanner == null) {
            scanner = new CameraQrScanner(this, decodeHandler);
        }
        scanner.open(holder.getSurface());
    }

    private void closeCamera() {
        cameraOpened = false;
        CameraQrScanner closing = scanner;
        scanner = null;
        if (closing != null) {
            closing.close();
        }
    }

    // ---- scanner callbacks (the scanner posts, this runs on the main thread) --------

    void onPreviewRunning() {
        cameraOpened = true;
        main.post(new Runnable() {
            @Override
            public void run() {
                overlay.setHint(getString(R.string.qr_scanning));
            }
        });
    }

    void onScannerError(final int messageRes) {
        main.post(new Runnable() {
            @Override
            public void run() {
                overlay.setHint(getString(messageRes));
            }
        });
    }

    void onQrDecoded(final String payload) {
        main.post(new Runnable() {
            @Override
            public void run() {
                handlePayload(payload);
            }
        });
    }

    private void startDecodeThread() {
        if (decodeThread != null) {
            return;
        }
        decodeThread = new HandlerThread("qr-decode");
        decodeThread.start();
        decodeHandler = new Handler(decodeThread.getLooper());
    }

    // ---- provisioning result -----------------------------------------------------------

    private void handlePayload(String payload) {
        if (payloadHandled) {
            return;
        }
        QrPayload parsed;
        try {
            parsed = QrPayload.parse(payload);
        } catch (QrPayload.QrPayloadException e) {
            // An invalid envelope is not fatal: keep scanning.
            Toast.makeText(this,
                    getString(R.string.qr_invalid, e.getMessage()),
                    Toast.LENGTH_SHORT).show();
            return;
        }
        try {
            SettingsActivity.Store.saveProfile(this, parsed);
        } catch (TokenStore.TokenStoreException e) {
            Toast.makeText(this, R.string.settings_storage_failed,
                    Toast.LENGTH_SHORT).show();
            return;
        }
        payloadHandled = true;
        Toast.makeText(this,
                parsed.kind() == QrPayload.Kind.DIRECT
                        ? R.string.qr_saved_direct : R.string.qr_saved_relay,
                Toast.LENGTH_LONG).show();
        setResult(RESULT_OK);
        finish();
    }

    // ---- the Camera2 pipeline (API 21+) --------------------------------------------------

    /**
     * The whole Camera2 pipeline, instantiated only under an
     * {@code SDK_INT >= 21} guard in {@link #openCameraIfPossible}, so
     * devices below API 21 never load this class (lazy class loading);
     * the {@link TargetApi} annotation documents that discipline for
     * lint. The decode runs on the activity's decode thread, the camera
     * callbacks on the main thread.
     */
    @TargetApi(Build.VERSION_CODES.LOLLIPOP)
    private static final class CameraQrScanner {
        /** The analysis stream size — enough for QR codes, cheap to decode. */
        private static final int ANALYSIS_WIDTH = 640;
        private static final int ANALYSIS_HEIGHT = 480;

        private final ScanQrActivity activity;
        private final Handler decodeHandler;
        private final Handler main = new Handler(Looper.getMainLooper());
        private final byte[] lumaBuffer =
                new byte[ANALYSIS_WIDTH * ANALYSIS_HEIGHT];

        private CameraDevice cameraDevice;
        private CameraCaptureSession captureSession;
        private ImageReader imageReader;
        private boolean openRequested;

        CameraQrScanner(ScanQrActivity activity, Handler decodeHandler) {
            this.activity = activity;
            this.decodeHandler = decodeHandler;
        }

        void open(Surface previewSurface) {
            if (openRequested) {
                return;
            }
            openRequested = true;
            try {
                CameraManager manager = (CameraManager)
                        activity.getSystemService(Context.CAMERA_SERVICE);
                String cameraId = pickBackCameraId(manager);
                if (cameraId == null) {
                    activity.onScannerError(R.string.qr_no_camera);
                    return;
                }
                // The CAMERA permission was checked before this class was
                // instantiated; a revocation in between surfaces as a
                // SecurityException here.
                manager.openCamera(cameraId, stateCallback, main);
            } catch (SecurityException e) {
                activity.onScannerError(R.string.qr_permission_denied);
            } catch (Exception e) {
                activity.onScannerError(R.string.qr_no_camera);
            }
        }

        private String pickBackCameraId(CameraManager manager) throws Exception {
            String[] ids = manager.getCameraIdList();
            String fallback = null;
            for (String id : ids) {
                Integer facing = manager.getCameraCharacteristics(id)
                        .get(CameraCharacteristics.LENS_FACING);
                if (facing != null
                        && facing.intValue() == CameraCharacteristics.LENS_FACING_BACK) {
                    return id;
                }
                if (fallback == null) {
                    // Prefer a back camera; any camera works for a QR —
                    // an unusable one fails at session setup and shows
                    // the manual-entry hint.
                    fallback = id;
                }
            }
            return fallback;
        }

        private final CameraDevice.StateCallback stateCallback =
                new CameraDevice.StateCallback() {
                    @Override
                    public void onOpened(CameraDevice camera) {
                        // Identity guard (the narrow reopen race):
                        // closeCamera() nulls the field and closes, but
                        // this callback — already posted on main — can
                        // land AFTER onResume() set running=true again.
                        // The running check alone then passes for the
                        // OLD scanner, which would build a second
                        // capture session on the same camera id
                        // (CAMERA_IN_USE / wrong hint). The window is
                        // narrow; the guard is two lines, so close the
                        // stale camera and let the current scanner own
                        // the device.
                        if (activity.scanner != CameraQrScanner.this) {
                            camera.close();
                            return;
                        }
                        if (!activity.running) {
                            camera.close();
                            return;
                        }
                        cameraDevice = camera;
                        createCaptureSession();
                    }

                    @Override
                    public void onDisconnected(CameraDevice camera) {
                        camera.close();
                        cameraDevice = null;
                    }

                    @Override
                    public void onError(CameraDevice camera, int error) {
                        camera.close();
                        cameraDevice = null;
                        activity.onScannerError(R.string.qr_no_camera);
                    }
                };

        private void createCaptureSession() {
            if (cameraDevice == null
                    || !activity.holder.getSurface().isValid()) {
                return;
            }
            try {
                imageReader = ImageReader.newInstance(ANALYSIS_WIDTH,
                        ANALYSIS_HEIGHT, ImageFormat.YUV_420_888, 3);
                imageReader.setOnImageAvailableListener(readerListener,
                        decodeHandler);
                List<Surface> targets = new ArrayList<Surface>();
                targets.add(activity.holder.getSurface());
                targets.add(imageReader.getSurface());
                cameraDevice.createCaptureSession(targets, sessionCallback, main);
            } catch (Exception e) {
                activity.onScannerError(R.string.qr_no_camera);
            }
        }

        private final CameraCaptureSession.StateCallback sessionCallback =
                new CameraCaptureSession.StateCallback() {
                    @Override
                    public void onConfigured(CameraCaptureSession session) {
                        // Same identity guard as onOpened: a stale
                        // scanner's session callback must not configure
                        // a session on the surface the current scanner
                        // owns.
                        if (activity.scanner != CameraQrScanner.this) {
                            session.close();
                            return;
                        }
                        if (!activity.running) {
                            session.close();
                            return;
                        }
                        captureSession = session;
                        startRepeatingPreview();
                    }

                    @Override
                    public void onConfigureFailed(CameraCaptureSession session) {
                        activity.onScannerError(R.string.qr_no_camera);
                    }
                };

        private void startRepeatingPreview() {
            if (captureSession == null || cameraDevice == null
                    || imageReader == null) {
                return;
            }
            try {
                CaptureRequest.Builder builder = cameraDevice.createCaptureRequest(
                        CameraDevice.TEMPLATE_PREVIEW);
                builder.addTarget(activity.holder.getSurface());
                builder.addTarget(imageReader.getSurface());
                builder.set(CaptureRequest.CONTROL_AF_MODE,
                        CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
                captureSession.setRepeatingRequest(builder.build(), null, main);
                activity.onPreviewRunning();
            } catch (Exception e) {
                activity.onScannerError(R.string.qr_no_camera);
            }
        }

        private final ImageReader.OnImageAvailableListener readerListener =
                new ImageReader.OnImageAvailableListener() {
                    @Override
                    public void onImageAvailable(ImageReader reader) {
                        Image image = null;
                        try {
                            image = reader.acquireLatestImage();
                            if (image == null || !activity.running
                                    || activity.payloadHandled) {
                                return;
                            }
                            if (image.getWidth() * image.getHeight()
                                    > lumaBuffer.length) {
                                return;
                            }
                            extractLumaPlane(image);
                            // A failed decode just tries the next frame (§13.10).
                            String payload = QrDecoder.decode(lumaBuffer,
                                    image.getWidth(), image.getHeight());
                            if (payload != null) {
                                activity.onQrDecoded(payload);
                            }
                        } catch (Exception ignored) {
                            // Any decode failure: the next frame tries again.
                        } finally {
                            if (image != null) {
                                image.close();
                            }
                        }
                    }
                };

        /**
         * Convert the Y plane to the row-major luminance array: the row
         * stride and the pixel stride are handled (the Y plane is
         * normally packed with stride 1), into the reused buffer — no
         * per-frame allocation.
         */
        private void extractLumaPlane(Image image) {
            Image.Plane yPlane = image.getPlanes()[0];
            ByteBuffer buffer = yPlane.getBuffer();
            int width = image.getWidth();
            int height = image.getHeight();
            int rowStride = yPlane.getRowStride();
            int pixelStride = yPlane.getPixelStride();
            int limit = buffer.limit();
            if (pixelStride == 1 && rowStride == width) {
                int len = Math.min(Math.min(lumaBuffer.length, width * height),
                        buffer.remaining());
                buffer.get(lumaBuffer, 0, len);
            } else if (pixelStride == 1) {
                for (int row = 0; row < height; row++) {
                    int offset = row * rowStride;
                    if (offset >= limit) {
                        break;
                    }
                    int len = Math.min(width, limit - offset);
                    buffer.position(offset);
                    buffer.get(lumaBuffer, row * width, len);
                }
            } else {
                for (int row = 0; row < height; row++) {
                    for (int col = 0; col < width; col++) {
                        int offset = row * rowStride + col * pixelStride;
                        if (offset < limit) {
                            lumaBuffer[row * width + col] = buffer.get(offset);
                        }
                    }
                }
            }
        }

        void close() {
            CameraCaptureSession session = captureSession;
            captureSession = null;
            if (session != null) {
                try {
                    session.close();
                } catch (RuntimeException ignored) {
                    // best-effort
                }
            }
            CameraDevice device = cameraDevice;
            cameraDevice = null;
            if (device != null) {
                try {
                    device.close();
                } catch (RuntimeException ignored) {
                    // best-effort
                }
            }
            ImageReader reader = imageReader;
            imageReader = null;
            if (reader != null) {
                try {
                    reader.close();
                } catch (RuntimeException ignored) {
                    // best-effort
                }
            }
        }
    }
}
