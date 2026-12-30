package org.rigweb.kiosk.ui;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.ImageFormat;
import android.graphics.Paint;
import android.graphics.drawable.ColorDrawable;
import android.hardware.Camera;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.google.zxing.BinaryBitmap;
import com.google.zxing.BarcodeFormat;
import com.google.zxing.DecodeHintType;
import com.google.zxing.GrayscaleLuminanceSource;
import com.google.zxing.MultiFormatReader;
import com.google.zxing.Result;
import com.google.zxing.common.HybridBinarizer;

import org.rigweb.kiosk.Prefs;
import org.rigweb.kiosk.R;
import org.rigweb.android.common.UiCompat;
import org.rigweb.kiosk.net.ProvisionPayload;
import org.rigweb.kiosk.net.RigClient;

import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import org.rigweb.android.common.ScreenFonts;

/**
 * QR provisioning scan screen (K13b, user requirement 2026-12-26): the
 * kiosk provisions itself by scanning the «Доступ» card QR
 * ({@code <origin>/#prov=<one-time code>}) IN ADDITION to the manual
 * secret+URL entry, which stays fully intact. Flow: scan → strict parse
 * (net.ProvisionPayload: https-only, token_urlsafe code) → exchange the
 * code through {@link RigClient#provision} (the same connection helper,
 * so the K12 TLS factory applies) → persist base URL + secret through
 * the SAME setters the manual «Подключение» save uses → wake the poll
 * loop exactly like the manual save does.
 *
 * <p>Camera policy (the privacy comment the feature requires): the
 * camera is used ONLY while this screen is open — onResume opens it,
 * onPause releases it — frames are decoded IN MEMORY at ~4 frames per
 * second and nothing is recorded or stored; the decoded payload leaves
 * the device only as the one-time provision code POSTed to the rig, and
 * the answer's secret goes to app-private prefs only.
 *
 * <p>Camera stack: android.hardware.Camera with a SurfaceView preview —
 * the API-1-compatible stack, because the reference tablet runs API 19
 * (Camera2 is API 21+). Frames are NV21: the Y plane feeds the ZXing
 * luminance pipeline pinned to QR_CODE. The decode runs on its own
 * worker thread (a dedicated HandlerThread) — the camera callback only
 * copies the Y plane and hands it over, so the UI thread never decodes.
 * QR detection is rotation-invariant (the three finder patterns), so
 * DETECTION needs no orientation correction — the PREVIEW DISPLAY does
 * (K18, live reports 2026-12-26; K32, user report 2026-12-28): the
 * correction angle comes from the platform's own model —
 * CameraInfo.facing + CameraInfo.orientation + the display rotation
 * (previewRotationDeg) — instead of a per-device observation table;
 * the BACK camera is opened by explicit id (Camera.open() takes the
 * device default, which on some phones is the front one); the
 * SurfaceView is letterboxed to the displayed frame's aspect instead
 * of stretched over the body (the POCO showed a squashed frame; the
 * aspect swaps when the correction turns the frame), the focus mode is
 * picked continuous-first instead of the fixed-lens default, and the
 * window brightness stays on the system auto instead of a pinned
 * override.
 *
 * <p>Permission handling: CAMERA is a normal (install-time) permission;
 * API 23+ additionally gates it behind a runtime request, made when the
 * screen opens (API 19 needs no request — the manifest grant is fixed).
 * A denied permission shows the error state with a retry pill instead
 * of crashing; the screen never finishes on its own except after
 * success.
 *
 * <p>Structure follows the app's other screens: {@link Lang} first, the
 * persisted theme, {@link ScreenFonts}, the shared {@link PageHeader},
 * immersive mode and the forced orientation/safe edges of
 * {@link SettingsActivity}.
 */
public class ScanActivity extends Activity {

    private static final String TAG = "Scan";

    /** Runtime camera-permission request code (API 23+). */
    private static final int REQ_CAMERA = 4813;
    /** Decode throttle: one attempt every 250 ms ≈ 4 frames per second
     *  (the feature's 3-5/s band) — enough to catch a held QR, light
     *  enough for the API 19 tablet's weak CPU. */
    private static final long DECODE_INTERVAL_MS = 250L;
    /** The success state stays on screen this long, then the screen
     *  closes back to the settings (the reconnect already runs). */
    private static final long SUCCESS_SHOW_MS = 2000L;
    /** Decode-quality floor for the preview frame (K18): below ~640x480
     *  pixels a QR at arm's length stops reliably decodable. */
    private static final long PREVIEW_MIN_PIXELS = 640L * 480L;
    /** CPU ceiling for the preview frame (K18): above ~1280x720 the
     *  per-frame Y-plane copy plus the ZXing pass gets heavy on the
     *  API 19 tablet's weak cores. */
    private static final long PREVIEW_MAX_PIXELS = 1280L * 720L;
    /** Tie tolerance for the aspect-distance comparison in the pure
     *  preview size pick (identical 4:3 frames tie, larger wins). */
    private static final double ASPECT_EPS = 1e-9;
    /** AUTO focus re-trigger interval (K18): a device without a
     *  continuous focus mode only focuses on demand; ~2 s keeps a held
     *  QR sharp without hammering the lens. */
    private static final long AUTOFOCUS_INTERVAL_MS = 2000L;

    // screen states
    private static final int ST_WAITING_PERMISSION = 0;
    private static final int ST_SCANNING = 1;
    private static final int ST_EXCHANGING = 2;
    private static final int ST_SUCCESS = 3;
    private static final int ST_ERROR = 4;

    private LinearLayout root;
    private LinearLayout header;
    private SurfaceView surfaceView;
    private FrameOverlay overlay;
    private TextView statusText;
    private Pill retryPill;

    /** The camera handle; null whenever it is not open. Every Camera
     *  API call happens on the main thread (the lifecycle thread). */
    private Camera camera;
    /** Facing and sensor orientation of the OPENED camera (K32), read
     *  from CameraInfo at open time: the rotation correction is derived
     *  from them, never from a per-device table. Defaults describe the
     *  common back sensor; applyPreviewRotation only runs with a camera. */
    private int cameraFacing = Camera.CameraInfo.CAMERA_FACING_BACK;
    private int cameraSensorDeg = 90;
    /** The angle currently applied via setDisplayOrientation (K32): the
     *  letterbox fits the SWAPPED aspect when it is 90/270, because the
     *  correction turns the frame for the screen. */
    private int previewRotDeg;
    private boolean previewStarted;
    private boolean surfaceReady;
    private int camW = 640;
    private int camH = 480;
    /** The viewfinder container the SurfaceView is letterboxed into
     *  (K18): its laid-out dimensions drive the preview rectangle. */
    private FrameLayout body;
    /** True once the camera parameters (size, focus, format) are
     *  applied: the first onResume can run before the first layout,
     *  and surfaceCreated completes the setup once the viewfinder has
     *  its dimensions (K18 — the size pick reads the body aspect). */
    private boolean parametersApplied;
    /** True when the focus pick chose AUTO (no continuous mode
     *  available): the autoFocusTask re-trigger chain runs while the
     *  scan is up. */
    private boolean needAutoFocus;
    /** Written on the camera-callback thread, read there only. */
    private volatile long lastDecodeMs;
    /** Written by the main thread, read by the camera callback thread:
     *  the decode loop must stop the moment the exchange starts. */
    private volatile int state = ST_SCANNING;
    /** One exchange at a time: set before the provision POST, cleared
     *  by either listener callback (both always fire). */
    private volatile boolean exchangePending;
    /** The base URL of the exchange in flight (persisted on success). */
    private String exchangeBase;
    /** Lazily built on the decode worker (single-threaded use). */
    private MultiFormatReader reader;

    /** The decode worker: the camera callback copies the Y plane here,
     *  the CPU-heavy ZXing pass runs off the UI thread. */
    private HandlerThread decodeThread;
    private Handler decodeHandler;
    /** The Y plane handed to the worker (own copy — the camera reuses
     *  its buffer the moment the callback returns). */
    private volatile byte[] pendingYuv;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable finishDelayed = new Runnable() {
        @Override
        public void run() {
            finish();   // success shown long enough: back to settings
        }
    };
    private final Runnable decodeTask = new Runnable() {
        @Override
        public void run() {
            byte[] yuv = pendingYuv;
            pendingYuv = null;
            if (yuv != null) {
                decode(yuv);
            }
        }
    };
    /** AUTO focus result sink (K18): the re-trigger chain runs on its
     *  own throttle; a missed lock is only logged — the next tick
     *  tries again while the scan runs. */
    @SuppressWarnings("deprecation")
    private final Camera.AutoFocusCallback autoFocusCallback =
            new Camera.AutoFocusCallback() {
                @Override
                public void onAutoFocus(boolean success, Camera cam) {
                    if (!success) {
                        Log.i(TAG, "autoFocus did not lock focus");
                    }
                }
            };
    /** AUTO focus re-trigger (K18, POCO «камера не фокусируется»): a
     *  camera without a continuous focus mode only focuses on demand —
     *  without the periodic re-trigger the lens drifts out of focus
     *  while the user aims. Throttled to ~2 s, only while the scan
     *  runs; any refusal (lens busy, mode gone) stops the chain. */
    private final Runnable autoFocusTask = new Runnable() {
        @Override
        public void run() {
            Camera cam = camera;
            if (cam == null || !previewStarted || state != ST_SCANNING) {
                return;   // the scan moved on: the chain stops itself
            }
            try {
                cam.autoFocus(autoFocusCallback);
            } catch (RuntimeException refused) {
                Log.w(TAG, "autoFocus refused", refused);
                return;   // the lens is done: stop retrying
            }
            main.postDelayed(this, AUTOFOCUS_INTERVAL_MS);
        }
    };

    // ------------------------------------------------------------- lifecycle

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // First line: every getString below reads the picked dictionary
        // (the E-2 contract, same as SettingsActivity).
        Lang.apply(this);
        setTheme(Prefs.THEME_LIGHT.equals(Prefs.theme(this))
                ? R.style.Kiosk_Light : R.style.Kiosk_Dark);
        // Bundled Noto Sans for the header and the status band.
        ScreenFonts.ensure(this);
        decodeThread = new HandlerThread("scan-decode");
        decodeThread.start();
        decodeHandler = new Handler(decodeThread.getLooper());
        buildUi();
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        UiCompat.enterImmersive(this);
        UiCompat.applyOrientation(this, Prefs.orientation(this));
        UiCompat.applySafeEdges(this, root, Prefs.safeMarginDp(this),
                Prefs.safeSides(this));
        setState(ST_SCANNING, getString(R.string.scan_hint));
    }

    @Override
    protected void onResume() {
        super.onResume();
        // system auto-brightness, NOT the pinned Prefs value (K18,
        // POCO «автояркости нет»: a fixed screenBrightness override
        // disables the ambient-light sensor for this window)
        UiCompat.applyBrightnessAuto(this);
        UiCompat.applyOrientation(this, Prefs.orientation(this));
        UiCompat.applySafeEdges(this, root, Prefs.safeMarginDp(this),
                Prefs.safeSides(this));
        ensureCamera();
    }

    @Override
    protected void onPause() {
        super.onPause();
        // The camera is used ONLY while the screen is open: leaving the
        // screen releases it (the preview surface dies with the window
        // anyway; releasing here keeps the hardware contract honest).
        main.removeCallbacks(finishDelayed);
        releaseCamera();
    }

    @Override
    protected void onDestroy() {
        main.removeCallbacks(finishDelayed);
        releaseCamera();
        if (decodeThread != null) {
            decodeThread.quitSafely();
            decodeThread = null;
            decodeHandler = null;
        }
        super.onDestroy();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            UiCompat.enterImmersive(this);
        }
    }

    /** Rotation without recreate (the manifest declares configChanges):
     *  the header bakes its scale at build time — rebuild it and
     *  re-apply the safe edges (the SettingsActivity pattern). The
     *  camera keeps running across the rotation; the preview follows
     *  the new effective orientation (K18, the SM-T210 «при повороте
     *  экрана слетел интерфейс» report): the orientation policy is
     *  re-asserted, the rotation correction re-applied, and the
     *  letterbox refits through the body's layout listener once the
     *  new dimensions land. QR detection stays rotation-invariant. */
    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        // re-assert the app orientation policy (K18): a forced setting
        // snaps the window back when the buffer rotated against it,
        // "auto" is a no-op (the sensor keeps deciding)
        UiCompat.applyOrientation(this, Prefs.orientation(this));
        rebuildHeader();
        UiCompat.applySafeEdges(this, root, Prefs.safeMarginDp(this),
                Prefs.safeSides(this));
        applyPreviewRotation();
    }

    // -------------------------------------------------------------------- ui

    private void buildUi() {
        Theme theme = Theme.get(Prefs.theme(this));
        getWindow().setBackgroundDrawable(new ColorDrawable(theme.bg));

        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        header = buildHeader();
        root.addView(header, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));

        // preview area: the SurfaceView starts match-parent and is
        // letterboxed to the chosen frame's aspect once the body has
        // its dimensions (K18 — a stretched 4:3 frame was the POCO's
        // «изображение сплюснуто»); the frame-hint overlay draws on
        // top and is letterboxed together with it, so the brackets
        // keep framing the actual preview
        body = new FrameLayout(this);
        surfaceView = new SurfaceView(this);
        body.addView(surfaceView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));
        surfaceView.getHolder().addCallback(surfaceCallback);
        overlay = new FrameOverlay(this);
        body.addView(overlay, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));
        body.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            @Override
            public void onLayoutChange(View v, int left, int top,
                                       int right, int bottom,
                                       int oldLeft, int oldTop,
                                       int oldRight, int oldBottom) {
                // the viewfinder dimensions changed (first layout or a
                // rotation): refit the preview rectangle (K18)
                if (right - left != oldRight - oldLeft
                        || bottom - top != oldBottom - oldTop) {
                    letterboxPreview();
                }
            }
        });
        root.addView(body, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        // status band: the state line + the retry pill (error states
        // only); below the preview so the camera feed stays clean
        LinearLayout band = new LinearLayout(this);
        band.setOrientation(LinearLayout.VERTICAL);
        band.setGravity(Gravity.CENTER_HORIZONTAL);
        int pad = dp(12f);
        band.setPadding(pad, pad, pad, pad);
        statusText = new TextView(this);
        statusText.setGravity(Gravity.CENTER);
        statusText.setTypeface(ScreenFonts.regular());
        statusText.setTextSize(TypedValue.COMPLEX_UNIT_PX,
                14f * getResources().getDisplayMetrics().density);
        band.addView(statusText, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));
        retryPill = new Pill(this, theme, ThemedDialogs.unit(this),
                getString(R.string.scan_retry), Pill.TONE_ACCENT, 12.5f);
        retryPill.setVisibility(View.GONE);
        retryPill.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                onRetry();
            }
        });
        LinearLayout.LayoutParams retryLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        retryLp.topMargin = dp(10f);
        band.addView(retryPill, retryLp);
        root.addView(band, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));

        setContentView(root);
    }

    /** Header bar: title + the shared back control (the Settings/Models
     *  shape); Back finishes to the settings screen. */
    private LinearLayout buildHeader() {
        return PageHeader.build(this, Theme.get(Prefs.theme(this)),
                R.string.scan_title, getString(R.string.settings_back),
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        finish();
                    }
                }, true);
    }

    /** Swaps the header for a freshly themed one (rotation rebuild). */
    private void rebuildHeader() {
        if (root == null || header == null) {
            return;
        }
        root.removeView(header);
        header = buildHeader();
        root.addView(header, 0, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));
    }

    private int dp(float v) {
        return (int) (getResources().getDisplayMetrics().density * v + 0.5f);
    }

    /** One place for every state transition: the status line text +
     *  color, the retry pill and the frame-hint overlay follow. */
    private void setState(int newState, CharSequence text) {
        state = newState;
        Theme theme = Theme.get(Prefs.theme(this));
        int color;
        switch (newState) {
            case ST_SUCCESS:
                color = theme.ok;
                break;
            case ST_ERROR:
                color = theme.err;
                break;
            case ST_EXCHANGING:
                color = theme.warn;
                break;
            default:
                color = theme.textDim;
                break;
        }
        statusText.setText(text);
        statusText.setTextColor(color);
        // the frame hint guides the aim while the camera runs; it is
        // noise over an error or a permission wall
        overlay.setVisibility(newState == ST_ERROR
                || newState == ST_WAITING_PERMISSION
                ? View.GONE : View.VISIBLE);
        retryPill.setVisibility(newState == ST_ERROR
                ? View.VISIBLE : View.GONE);
    }

    // -------------------------------------------------------------- camera

    /**
     * Opens the camera when the permission allows it. API 23+ asks at
     * runtime when the screen opens (CAMERA is a dangerous permission
     * there); API 19-22 have no runtime model — the manifest grant is
     * fixed at install — so they open directly.
     */
    private void ensureCamera() {
        if (isFinishing()) {
            return;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
                && checkSelfPermission(Manifest.permission.CAMERA)
                        != PackageManager.PERMISSION_GRANTED) {
            setState(ST_WAITING_PERMISSION, getString(R.string.scan_hint));
            requestPermissions(
                    new String[]{Manifest.permission.CAMERA}, REQ_CAMERA);
            return;
        }
        startCamera();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode,
                                           String[] permissions,
                                           int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions,
                grantResults);
        if (requestCode != REQ_CAMERA) {
            return;
        }
        if (grantResults.length > 0 && grantResults[0]
                == PackageManager.PERMISSION_GRANTED) {
            startCamera();
        } else {
            // denied (or permanently): the error state with the retry
            // pill — the retry re-asks, the system dialog decides
            setState(ST_ERROR, getString(R.string.scan_permission_needed));
        }
    }

    /** Retry pill: re-ask the permission, or restart the scan. */
    private void onRetry() {
        if (state != ST_ERROR) {
            return;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
                && checkSelfPermission(Manifest.permission.CAMERA)
                        != PackageManager.PERMISSION_GRANTED) {
            ensureCamera();
            return;
        }
        exchangeBase = null;
        if (camera == null) {
            startCamera();
        } else {
            tryStartPreview();
            setState(ST_SCANNING, getString(R.string.scan_hint));
        }
    }

    /** Opens the camera and prepares the preview; every failure lands
     *  on the error state (the screen stays open, the retry pill tries
     *  again — nothing crashes over a camera). */
    @SuppressWarnings("deprecation") // android.hardware.Camera: the
    // API-1-compatible stack the feature requires (Camera2 is API 21+,
    // the reference tablet runs API 19); the platform keeps it working.
    private void startCamera() {
        if (isFinishing() || camera != null) {
            return;
        }
        try {
            openBackCamera();
        } catch (RuntimeException unavailable) {
            // another app holds the camera, or the device has none
            camera = null;
            setState(ST_ERROR, getString(R.string.scan_camera_unavailable));
            return;
        }
        if (body != null && (body.getWidth() <= 0 || body.getHeight() <= 0)) {
            // first resume before the first layout (K18): the size
            // pick needs the viewfinder's laid-out aspect —
            // surfaceCreated completes the parameter setup once the
            // surface (and the layout with it) is up, then starts
            // the preview
            setState(ST_SCANNING, getString(R.string.scan_hint));
            return;
        }
        if (!configureCamera()) {
            return;   // configureCamera already landed on the error state
        }
        // surface readiness is tracked by the surfaceCreated /
        // surfaceDestroyed callbacks (SurfaceHolder has no hasSurface);
        // tryStartPreview waits for both the camera and the surface
        tryStartPreview();
        if (camera != null) {
            setState(ST_SCANNING, getString(R.string.scan_hint));
        }
    }

    /**
     * Opens the BACK camera by explicit id (K32, user report
     * 2026-12-28): Camera.open() takes the device DEFAULT camera, which
     * on some phones is the front one (a mirrored preview). The
     * enumeration also records the facing and the sensor orientation
     * the rotation correction reads (previewRotationDeg). A device that
     * refuses the enumeration (or has none: the count reads 0 and
     * Camera.open() throws) falls back to the plain default open, and
     * the caller's catch lands on the error state.
     */
    @SuppressWarnings("deprecation")
    private void openBackCamera() {
        int id = -1;
        try {
            int count = Camera.getNumberOfCameras();
            for (int i = 0; i < count; i++) {
                Camera.CameraInfo info = new Camera.CameraInfo();
                Camera.getCameraInfo(i, info);
                if (info.facing == Camera.CameraInfo.CAMERA_FACING_BACK) {
                    id = i;
                    break;
                }
            }
        } catch (RuntimeException refused) {
            Log.i(TAG, "camera enumeration refused", refused);
        }
        if (id >= 0) {
            Camera.CameraInfo info = new Camera.CameraInfo();
            Camera.getCameraInfo(id, info);
            cameraFacing = info.facing;
            cameraSensorDeg = info.orientation;
            camera = Camera.open(id);
        } else {
            cameraFacing = Camera.CameraInfo.CAMERA_FACING_BACK;
            cameraSensorDeg = 90;
            camera = Camera.open();
        }
    }

    /**
     * Applies the preview configuration to the open camera: the
     * rotation correction first (K18), then the size/focus/format
     * picks. The size pick reads the viewfinder's laid-out aspect —
     * the first onResume can run before the first layout, and
     * surfaceCreated re-runs this once the body has its dimensions
     * (K18: the aspect drives the no-stretch letterbox). Every pick is
     * individually guarded — a refused focus mode or orientation never
     * kills the scan; only a parameter setup the device outright
     * refuses lands on the error state. Returns false when the error
     * state is already set.
     */
    @SuppressWarnings("deprecation")
    private boolean configureCamera() {
        applyPreviewRotation();
        Camera.Parameters p;
        try {
            p = camera.getParameters();
        } catch (RuntimeException e) {
            Log.w(TAG, "camera parameters unavailable", e);
            releaseCamera();
            setState(ST_ERROR, getString(R.string.scan_camera_unavailable));
            return false;
        }
        try {
            int bodyW = body != null ? body.getWidth() : 0;
            int bodyH = body != null ? body.getHeight() : 0;
            Camera.Size size = pickPreviewSize(
                    p.getSupportedPreviewSizes(), bodyW, bodyH);
            if (size != null) {
                p.setPreviewSize(size.width, size.height);
                camW = size.width;
                camH = size.height;
            }
            applyFocusMode(p);
            try {
                // NV21: the Y plane the decoder reads sits first in the
                // frame buffer. A device refusing NV21 keeps its default
                // format — every YUV420-family format starts with the Y
                // plane, so the decode path is unchanged.
                p.setPreviewFormat(ImageFormat.NV21);
            } catch (RuntimeException ignored) {
                Log.i(TAG, "device kept its default preview format");
            }
            camera.setParameters(p);
        } catch (RuntimeException e) {
            Log.w(TAG, "camera parameter setup failed", e);
            releaseCamera();
            setState(ST_ERROR, getString(R.string.scan_camera_unavailable));
            return false;
        }
        parametersApplied = true;
        letterboxPreview();
        return true;
    }

    /**
     * Focus pick (K18, POCO «камера для скана кода не фокусируется»):
     * the legacy Camera defaults to a fixed lens on most devices — it
     * never focuses at arm's length, so the QR stays blurry and
     * undecodable. pickFocusMode orders the supported modes
     * continuous-first; a device without continuous focus gets AUTO,
     * re-triggered by autoFocusTask while the scan runs. A refused
     * mode keeps the device default and never kills the scan.
     */
    private void applyFocusMode(Camera.Parameters p) {
        try {
            String focusMode = pickFocusMode(p.getSupportedFocusModes());
            needAutoFocus =
                    Camera.Parameters.FOCUS_MODE_AUTO.equals(focusMode);
            if (focusMode != null) {
                p.setFocusMode(focusMode);
            }
        } catch (RuntimeException refused) {
            needAutoFocus = false;
            Log.i(TAG, "device kept its default focus mode");
        }
    }

    /**
     * The supported preview size within the pixel bounds whose aspect
     * is closest to the viewfinder body (K18) — the letterbox then
     * fits the SurfaceView to it, so the preview is never stretched.
     * Exotic device (every supported size outside the bounds): keeps
     * the legacy closest-to-the-floor pick, so camW/camH still match
     * the real buffer (the letterbox fits the rectangle to it either
     * way, so nothing stretches).
     */
    @SuppressWarnings("deprecation")
    private static Camera.Size pickPreviewSize(List<Camera.Size> sizes,
                                               int bodyW, int bodyH) {
        if (sizes == null || sizes.isEmpty()) {
            return null;
        }
        int[][] wh = new int[sizes.size()][2];
        for (int i = 0; i < sizes.size(); i++) {
            Camera.Size s = sizes.get(i);
            wh[i][0] = s.width;
            wh[i][1] = s.height;
        }
        int idx = pickPreviewIndex(wh, bodyW, bodyH);
        if (idx >= 0) {
            return sizes.get(idx);
        }
        Camera.Size best = null;
        long bestScore = Long.MAX_VALUE;
        for (Camera.Size s : sizes) {
            long score = Math.abs(s.width * (long) s.height
                    - PREVIEW_MIN_PIXELS);
            if (score < bestScore) {
                bestScore = score;
                best = s;
            }
        }
        return best;
    }

    /**
     * Pure preview size pick (K18, the «сплюснуто»/wide-angle look):
     * among the supported sizes WITHIN the pixel bounds
     * ([{@link #PREVIEW_MIN_PIXELS}, {@link #PREVIEW_MAX_PIXELS}]),
     * the index of the one whose aspect ratio is closest to the
     * viewfinder body's — sizes outside the bounds are never picked,
     * however close their aspect is. Ties on the aspect distance
     * resolve to the larger frame (more decode margin); a body
     * without laid-out dimensions (0) falls back to the classic 4:3
     * target; -1 when nothing survives the bounds.
     */
    static int pickPreviewIndex(int[][] sizesWH, int bodyW, int bodyH) {
        if (sizesWH == null) {
            return -1;
        }
        double bodyAspect = bodyW > 0 && bodyH > 0
                ? (double) bodyW / bodyH : 4.0 / 3.0;
        int best = -1;
        double bestDist = Double.MAX_VALUE;
        long bestPixels = -1L;
        for (int i = 0; i < sizesWH.length; i++) {
            int[] wh = sizesWH[i];
            if (wh == null || wh.length < 2 || wh[0] <= 0 || wh[1] <= 0) {
                continue;
            }
            long pixels = (long) wh[0] * wh[1];
            if (pixels < PREVIEW_MIN_PIXELS || pixels > PREVIEW_MAX_PIXELS) {
                continue;
            }
            double dist = Math.abs((double) wh[0] / wh[1] - bodyAspect);
            boolean better = dist < bestDist - ASPECT_EPS
                    || (Math.abs(dist - bestDist) <= ASPECT_EPS
                            && pixels > bestPixels);
            if (better) {
                best = i;
                bestDist = dist;
                bestPixels = pixels;
            }
        }
        return best;
    }

    /**
     * Pure focus-mode priority (K18): CONTINUOUS_PICTURE first (the
     * lens keeps hunting without a tap), then CONTINUOUS_VIDEO, then
     * on-demand AUTO (the caller re-triggers it), then FIXED last;
     * null when nothing is supported — the caller keeps the device
     * default. The FOCUS_MODE_* constants are compile-time strings,
     * so the JVM tests exercise this directly.
     */
    static String pickFocusMode(List<String> supported) {
        if (supported == null) {
            return null;
        }
        String[] priority = {
                Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE,
                Camera.Parameters.FOCUS_MODE_CONTINUOUS_VIDEO,
                Camera.Parameters.FOCUS_MODE_AUTO,
                Camera.Parameters.FOCUS_MODE_FIXED,
        };
        for (String mode : priority) {
            if (supported.contains(mode)) {
                return mode;
            }
        }
        return null;
    }

    /**
     * Pure letterbox fit (K18, the «изображение сплюснуто» report):
     * the largest rectangle with the preview frame's aspect ratio
     * that fits inside the body, centered — the camera's own preview
     * scaling then never stretches the image. {0,0} on degenerate
     * dimensions (the caller keeps match-parent until the body has
     * its laid-out size).
     */
    static int[] letterboxSize(int bodyW, int bodyH,
                               int previewW, int previewH) {
        if (bodyW <= 0 || bodyH <= 0 || previewW <= 0 || previewH <= 0) {
            return new int[]{0, 0};
        }
        double scale = Math.min((double) bodyW / previewW,
                (double) bodyH / previewH);
        int w = (int) Math.round(previewW * scale);
        int h = (int) Math.round(previewH * scale);
        return new int[]{Math.min(w, bodyW), Math.min(h, bodyH)};
    }

    /**
     * Pure preview rotation correction (K32, user report 2026-12-28 —
     * the fourth phone showed the preview rotated 90° in portrait):
     * the angle for camera.setDisplayOrientation, derived from the
     * platform's own model instead of the K18 per-device observation
     * table (the table was right only on the two devices its rows came
     * from — every other sensor mounting fell into a gap; the fourth
     * phone's portrait hold is exactly such a gap):
     * <ul>
     * <li>back camera: (sensorDeg - displayDeg) mod 360 — the
     *     canonical formula the platform camera examples use;</li>
     * <li>front camera: the mirror compensation,
     *     (360 - (sensorDeg + displayDeg) mod 360) mod 360.</li>
     * </ul>
     * The K18 observations reproduce exactly: POCO forced landscape
     * (sensor 90, display 90) reads 0, Huawei forced reverse landscape
     * (sensor 90, display 270) reads 180, SM-T210 auto landscape hold
     * (sensor 180, display 0) reads 180 — and a portrait phone with
     * the standard sensor 90 held upright (display 0) now reads 90
     * instead of the table's wrong 0.
     *
     * @param facing     Camera.CameraInfo.CAMERA_FACING_BACK or
     *                   _FRONT (compile-time int constants, so the JVM
     *                   tests exercise this directly)
     * @param sensorDeg  CameraInfo.orientation of the opened camera
     * @param displayDeg the display surface rotation in degrees
     *                   (Display.getRotation * 90)
     */
    static int previewRotationDeg(int facing, int sensorDeg,
                                  int displayDeg) {
        int s = ((sensorDeg % 360) + 360) % 360;
        int d = ((displayDeg % 360) + 360) % 360;
        if (facing == Camera.CameraInfo.CAMERA_FACING_FRONT) {
            return (360 - (s + d) % 360) % 360;
        }
        return (s - d + 360) % 360;
    }

    /** Starts the preview once the camera AND the surface are both up
     *  (the permission dialog can delay either one). */
    @SuppressWarnings("deprecation")
    private void tryStartPreview() {
        if (camera == null || previewStarted || !surfaceReady
                || isFinishing()) {
            return;
        }
        try {
            camera.setPreviewCallback(previewCallback);
            camera.setPreviewDisplay(surfaceView.getHolder());
            camera.startPreview();
            previewStarted = true;
            armAutoFocus();
        } catch (Exception e) {
            Log.w(TAG, "startPreview failed", e);
            releaseCamera();
            setState(ST_ERROR, getString(R.string.scan_camera_unavailable));
        }
    }

    /** Arms the AUTO-focus re-trigger chain after the preview starts
     *  (K18: no-op when the device picked a continuous mode). */
    private void armAutoFocus() {
        main.removeCallbacks(autoFocusTask);
        if (needAutoFocus) {
            main.post(autoFocusTask);
        }
    }

    /** Stops the preview (the camera stays open for a quick restart). */
    @SuppressWarnings("deprecation")
    private void stopPreview() {
        main.removeCallbacks(autoFocusTask);
        if (camera == null) {
            return;
        }
        try {
            camera.setPreviewCallback(null);
            if (previewStarted) {
                camera.stopPreview();
                previewStarted = false;
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "stopPreview failed", e);
        }
    }

    /** Releases the camera completely (leaving the screen, dying
     *  surface). */
    @SuppressWarnings("deprecation")
    private void releaseCamera() {
        stopPreview();
        parametersApplied = false;
        needAutoFocus = false;
        if (camera != null) {
            try {
                camera.release();
            } catch (RuntimeException e) {
                Log.w(TAG, "camera release failed", e);
            }
            camera = null;
        }
    }

    /**
     * Re-applies the preview rotation correction for the effective
     * orientation (K18, SM-T210 «камера вверх ногами»): safe while the
     * preview runs — the API allows it — and re-run from
     * onConfigurationChanged after a rotation. A refused call never
     * kills the scan: the preview simply keeps its current angle.
     */
    private void applyPreviewRotation() {
        Camera cam = camera;
        if (cam == null) {
            return;
        }
        int angle = previewRotationDeg(cameraFacing, cameraSensorDeg,
                displayRotationDeg());
        try {
            cam.setDisplayOrientation(angle);
        } catch (RuntimeException refused) {
            Log.w(TAG, "setDisplayOrientation refused", refused);
            // the preview keeps its current angle: remember that one,
            // not the refused one, so the letterbox stays honest
            return;
        }
        previewRotDeg = angle;
        // the correction turns the frame for the screen: refit the
        // letterbox to the displayed (possibly swapped) aspect
        letterboxPreview();
    }

    /** Current display surface rotation in degrees (0 when unknown) —
     *  the same source the safe-edge frame reads (Display.getRotation,
     *  API 8+; minSdk 19 needs no guard). */
    private int displayRotationDeg() {
        try {
            return getWindowManager().getDefaultDisplay().getRotation() * 90;
        } catch (Throwable unavailable) {
            return 0;
        }
    }

    /**
     * Letterboxes the preview (K18, the «изображение сплюснуто»
     * report): the SurfaceView — and the frame-hint overlay, so the
     * brackets keep framing the actual preview — is sized to the
     * largest rectangle of the chosen frame's aspect that fits the
     * viewfinder, centered; the trimmed band shows the window
     * background. Match-parent stays until the body has laid-out
     * dimensions. Runs from the body's layout listener (first layout,
     * rotation), surfaceCreated and the parameter setup.
     */
    private void letterboxPreview() {
        if (body == null) {
            return;
        }
        // the correction turns the frame for the screen (K32): at
        // 90/270 a landscape buffer displays as a portrait rectangle,
        // so the letterbox fits the SWAPPED aspect
        boolean turned = previewRotDeg % 180 != 0;
        int[] rect = letterboxSize(body.getWidth(), body.getHeight(),
                turned ? camH : camW, turned ? camW : camH);
        if (rect[0] <= 0 || rect[1] <= 0) {
            return;   // not laid out yet: keep match-parent
        }
        surfaceView.setLayoutParams(new FrameLayout.LayoutParams(
                rect[0], rect[1], Gravity.CENTER));
        if (overlay != null) {
            overlay.setLayoutParams(new FrameLayout.LayoutParams(
                    rect[0], rect[1], Gravity.CENTER));
        }
    }

    private final SurfaceHolder.Callback surfaceCallback =
            new SurfaceHolder.Callback() {
                @Override
                public void surfaceCreated(SurfaceHolder holder) {
                    surfaceReady = true;
                    if (camera != null && !parametersApplied) {
                        // the camera opened before the first layout
                        // (K18): the viewfinder now has its dimensions
                        // — finish the parameter setup (the size pick
                        // reads the real aspect) before starting
                        if (!configureCamera()) {
                            return;   // error state already set
                        }
                    }
                    letterboxPreview();
                    tryStartPreview();
                }

                @Override
                public void surfaceChanged(SurfaceHolder holder, int format,
                                           int w, int h) {
                    // nothing to re-configure: the preview size is fixed
                }

                @Override
                public void surfaceDestroyed(SurfaceHolder holder) {
                    surfaceReady = false;
                    // no surface, no preview: release until the next
                    // resume (onPause releases too — this covers a
                    // destroyed surface while the activity stays up)
                    releaseCamera();
                }
            };

    /**
     * The decode throttle: the camera callback copies the frame's Y
     * plane (the camera buffer is reused right after the callback) and
     * hands it to the decode worker — the camera is used ONLY while
     * this screen is open, frames are decoded in memory, nothing is
     * recorded or stored.
     */
    @SuppressWarnings("deprecation")
    private final Camera.PreviewCallback previewCallback =
            new Camera.PreviewCallback() {
                @Override
                public void onPreviewFrame(byte[] data, Camera cam) {
                    if (data == null || state != ST_SCANNING) {
                        return;
                    }
                    long now = SystemClock.uptimeMillis();
                    if (now - lastDecodeMs < DECODE_INTERVAL_MS) {
                        return;
                    }
                    if (data.length < camW * camH) {
                        return;   // unexpected buffer: skip the frame
                    }
                    lastDecodeMs = now;
                    // NV21 layout: the first camW*camH bytes are the Y
                    // (luma) plane — copy it into an own buffer (the
                    // camera reuses its frame buffer after this return)
                    // and let the worker decode it.
                    byte[] yuv = new byte[camW * camH];
                    System.arraycopy(data, 0, yuv, 0, yuv.length);
                    pendingYuv = yuv;
                    if (decodeHandler != null) {
                        decodeHandler.post(decodeTask);
                    }
                }
            };

    /** The ZXing pass on the decode worker: luminance source →
     *  binarizer → QR-only multi-format reader. */
    private void decode(byte[] yuv) {
        try {
            // The current zxing core dropped RGBLuminanceSource's byte[]
            // overload (it takes ARGB int[] now); GrayscaleLuminance-
            // Source — its parent class — IS the byte[] luminance
            // source: the same pipeline the feature describes (luminance
            // source + HybridBinarizer + MultiFormatReader, QR only).
            // The decode is synchronous on this worker, so the copied
            // Y plane stays valid for the whole call.
            GrayscaleLuminanceSource source =
                    new GrayscaleLuminanceSource(camW, camH, yuv);
            BinaryBitmap bitmap = new BinaryBitmap(
                    new HybridBinarizer(source));
            Result raw = reader().decodeWithState(bitmap);
            if (raw != null && raw.getText() != null) {
                final String text = raw.getText();
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        handleDecode(text);
                    }
                });
            }
        } catch (Throwable noCodeInFrame) {
            // NotFoundException (the usual case) and anything else: the
            // frame simply carried no QR — keep scanning
        }
    }

    /** The QR-pinned reader (built once, on the decode worker). */
    private MultiFormatReader reader() {
        if (reader == null) {
            Map<DecodeHintType, Object> hints =
                    new EnumMap<DecodeHintType, Object>(
                            DecodeHintType.class);
            hints.put(DecodeHintType.POSSIBLE_FORMATS,
                    Collections.singletonList(BarcodeFormat.QR_CODE));
            reader = new MultiFormatReader();
            reader.setHints(hints);
        }
        return reader;
    }

    // -------------------------------------------------- scan → exchange

    /**
     * A QR was decoded (main thread): parse STRICTLY (https-only,
     * token_urlsafe code — net.ProvisionPayload) and exchange the code.
     * A parse refusal never touches the network and never persists
     * anything.
     */
    private void handleDecode(String text) {
        if (isFinishing() || exchangePending || state != ST_SCANNING) {
            return;   // stale hit: the screen already moved on
        }
        ProvisionPayload payload = ProvisionPayload.parse(text);
        if (!payload.isParsed()) {
            stopPreview();
            setState(ST_ERROR, errorMessage(payload.error));
            return;
        }
        exchangePending = true;
        exchangeBase = payload.baseUrl;
        state = ST_EXCHANGING;   // the camera callback stops decoding
        stopPreview();           // the frozen frame stays on screen
        setState(ST_EXCHANGING, getString(R.string.scan_exchanging));
        RigClient.get(this).provision(payload.baseUrl, payload.code,
                provisionListener);
    }

    /** Maps a parse refusal onto its localized message. The https rule
     *  is the security boundary: an http payload would carry the secret
     *  in clear, so it is refused with its own explanation. */
    private CharSequence errorMessage(ProvisionPayload.Error error) {
        switch (error) {
            case NOT_HTTPS:
                return getString(R.string.scan_error_scheme);
            default:
                return getString(R.string.scan_error_payload);
        }
    }

    private final RigClient.ProvisionListener provisionListener =
            new RigClient.ProvisionListener() {
                @Override
                public void onProvisioned(String secret, String name) {
                    exchangePending = false;
                    if (isFinishing()) {
                        return;   // the exchange landed after the exit
                    }
                    persistProvisioned(secret, name);
                }

                @Override
                public void onProvisionFailed(int httpCode, String detail) {
                    exchangePending = false;
                    if (isFinishing()) {
                        return;
                    }
                    // error state, screen stays open for retry: the code
                    // is one-time, so an automatic re-scan of the same
                    // QR would only burn the rate limit
                    setState(ST_ERROR, provisionErrorText(httpCode, detail));
                }
            };

    /** 404 = dead code, 429 = the per-IP limit, anything else = the
     *  detail text (safe: the server error field, never the body). */
    private CharSequence provisionErrorText(int httpCode, String detail) {
        if (httpCode == 404) {
            return getString(R.string.scan_error_code_rejected);
        }
        if (httpCode == 429) {
            return getString(R.string.scan_error_rate_limited);
        }
        return getString(R.string.scan_error_failed,
                detail != null ? detail : "");
    }

    /**
     * Persists the provisioned identity through the SAME setters the
     * manual «Подключение» save uses (SettingsActivity.saveUrl +
     * saveAuthSecret) and triggers the same reconnect: the new base URL
     * wakes the poll loop (client.setBaseUrl persists + pollNow, exactly
     * the save path), and the stale session cookie is discarded so the
     * next mutation logs in with the new secret. K31 (user requirement
     * 2026-12-27): the ensure hook then establishes the session itself
     * within one poll tick — the new secret lands together with the
     * login, no restart needed. Nothing is persisted before the exchange
     * answered 200 with a secret — a failed run leaves the previous
     * configuration untouched.
     */
    private void persistProvisioned(String secret, String name) {
        String normalized = Prefs.normalizeSecret(secret);
        if (normalized == null || normalized.length() == 0) {
            // no usable secret in the answer: refuse, never persist half
            setState(ST_ERROR, getString(R.string.scan_error_failed, ""));
            return;
        }
        Prefs.setBaseUrl(this, exchangeBase);    // manual save's setter
        Prefs.setAuthSecret(this, normalized);   // manual save's setter
        RigClient client = RigClient.get(this);
        client.clearAuthSession();               // new secret -> re-login
        client.setBaseUrl(exchangeBase);         // persists + wakes the poll
        client.pollNow();
        // K31 (user requirement 2026-12-27): the session must be
        // established AT THE MOMENT the secret lands — AFTER the Prefs
        // writes and the clear above (so the NEW secret is the one the
        // login uses), the ensure hook logs the kiosk in within one
        // poll tick, no restart needed.
        client.ensureAuthSession();
        // K22 A: the connection changed — mark the transient hint so
        // the settings screen (behind this one) points at its Save
        // pill on the next resume; a failed run never reaches here
        PendingConnChange.mark();
        exchangeBase = null;
        setState(ST_SUCCESS, name != null && name.length() > 0
                ? getString(R.string.scan_success_named, name)
                : getString(R.string.scan_success));
        main.postDelayed(finishDelayed, SUCCESS_SHOW_MS);
    }

    // ------------------------------------------------------------- overlay

    /**
     * The scan-frame hint: four corner brackets around a centered
     * square in the active accent color — the only overlay on the
     * camera feed (the preview itself is the SurfaceView below; a
     * SurfaceView draws on its own surface, so this view redraws only
     * on state/layout changes, never per frame).
     */
    private static final class FrameOverlay extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

        FrameOverlay(Context ctx) {
            super(ctx);
            setWillNotDraw(false);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            Theme theme = Theme.get(Prefs.theme(getContext()));
            float w = getWidth();
            float h = getHeight();
            if (w <= 0 || h <= 0) {
                return;
            }
            float side = Math.min(w, h) * 0.7f;
            float left = (w - side) / 2f;
            float top = (h - side) / 2f;
            float len = side * 0.18f;
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(Math.max(2f, side * 0.02f));
            paint.setColor(theme.accent);
            // top-left
            canvas.drawLine(left, top, left + len, top, paint);
            canvas.drawLine(left, top, left, top + len, paint);
            // top-right
            canvas.drawLine(left + side, top, left + side - len, top, paint);
            canvas.drawLine(left + side, top, left + side, top + len, paint);
            // bottom-left
            canvas.drawLine(left, top + side, left + len, top + side, paint);
            canvas.drawLine(left, top + side, left, top + side - len, paint);
            // bottom-right
            canvas.drawLine(left + side, top + side, left + side - len,
                    top + side, paint);
            canvas.drawLine(left + side, top + side, left + side,
                    top + side - len, paint);
        }
    }
}
