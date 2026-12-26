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
import org.rigweb.kiosk.UiCompat;
import org.rigweb.kiosk.net.ProvisionPayload;
import org.rigweb.kiosk.net.RigClient;

import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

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
 * the sensor orientation needs no correction.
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
    /** Target preview resolution for the decoder: enough for a QR at
     *  arm's length, the smallest comfortable buffer for the heap. */
    private static final long PREVIEW_TARGET_PIXELS = 640L * 480L;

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
    private boolean previewStarted;
    private boolean surfaceReady;
    private int camW = 640;
    private int camH = 480;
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
        UiCompat.applyBrightness(this, Prefs.brightness(this));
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
     *  camera keeps running across the rotation; QR detection is
     *  rotation-invariant. */
    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        rebuildHeader();
        UiCompat.applySafeEdges(this, root, Prefs.safeMarginDp(this),
                Prefs.safeSides(this));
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

        // preview area: the SurfaceView fills it, the frame-hint overlay
        // draws on top (transparent)
        FrameLayout body = new FrameLayout(this);
        surfaceView = new SurfaceView(this);
        body.addView(surfaceView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));
        surfaceView.getHolder().addCallback(surfaceCallback);
        overlay = new FrameOverlay(this);
        body.addView(overlay, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));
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
            camera = Camera.open();
        } catch (RuntimeException unavailable) {
            // another app holds the camera, or the device has none
            camera = null;
            setState(ST_ERROR, getString(R.string.scan_camera_unavailable));
            return;
        }
        try {
            Camera.Parameters p = camera.getParameters();
            Camera.Size size = pickPreviewSize(p.getSupportedPreviewSizes());
            if (size != null) {
                p.setPreviewSize(size.width, size.height);
                camW = size.width;
                camH = size.height;
            }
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
            return;
        }
        // surface readiness is tracked by the surfaceCreated /
        // surfaceDestroyed callbacks (SurfaceHolder has no hasSurface);
        // tryStartPreview waits for both the camera and the surface
        tryStartPreview();
        if (camera != null) {
            setState(ST_SCANNING, getString(R.string.scan_hint));
        }
    }

    /** The supported preview size closest to 640x480 by pixel count. */
    @SuppressWarnings("deprecation")
    private static Camera.Size pickPreviewSize(List<Camera.Size> sizes) {
        if (sizes == null) {
            return null;
        }
        Camera.Size best = null;
        long bestScore = Long.MAX_VALUE;
        for (Camera.Size s : sizes) {
            long score = Math.abs(s.width * (long) s.height
                    - PREVIEW_TARGET_PIXELS);
            if (score < bestScore) {
                bestScore = score;
                best = s;
            }
        }
        return best;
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
        } catch (Exception e) {
            Log.w(TAG, "startPreview failed", e);
            releaseCamera();
            setState(ST_ERROR, getString(R.string.scan_camera_unavailable));
        }
    }

    /** Stops the preview (the camera stays open for a quick restart). */
    @SuppressWarnings("deprecation")
    private void stopPreview() {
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
        if (camera != null) {
            try {
                camera.release();
            } catch (RuntimeException e) {
                Log.w(TAG, "camera release failed", e);
            }
            camera = null;
        }
    }

    private final SurfaceHolder.Callback surfaceCallback =
            new SurfaceHolder.Callback() {
                @Override
                public void surfaceCreated(SurfaceHolder holder) {
                    surfaceReady = true;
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
     * next mutation logs in with the new secret. Nothing is persisted
     * before the exchange answered 200 with a secret — a failed run
     * leaves the previous configuration untouched.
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
