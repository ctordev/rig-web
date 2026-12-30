package io.llmhub.monitor.shell;

import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;

import org.rigweb.android.common.UiCompat;

import java.io.File;
import java.io.FileOutputStream;

import io.llmhub.monitor.net.ApiClient;
import io.llmhub.monitor.net.Profiles;
import io.llmhub.monitor.net.SelfUpdate;
import io.llmhub.monitor.ui.SettingsActivity;

/**
 * The update-helper service (§13.8; plan §17.14 steps 1 and 5): the
 * self-update install-intent runner. Started by the settings «Check for
 * updates» button ({@link #checkAndInstall}), it downloads the APK over
 * the pinned TLS of the picked profile through the batch-4A
 * {@link SelfUpdate} flow (manifest, size + sha256, signing-certificate
 * equality — install only when BOTH match), stages the verified bytes in
 * the app-private cache dir and hands them to the system package
 * installer through {@link UpdateApkProvider} (the content:// hand-off;
 * no root, the user confirms via the standard system dialog).
 *
 * <p>The check is manual-only: §13.8 defines the endpoints and the
 * verification, not a polling cadence, and a started service keeps the
 * flow honest on modern Android (the download runs off the main thread;
 * the install intent is posted to the main handler). When the app is in
 * the background at the moment the installer opens, Android 10+ may
 * block the background activity start — the failure is logged, the
 * verified APK stays staged, and the next check re-runs the flow.</p>
 *
 * <p>The settings screen registers the {@link UpdateInstallHelper.Listener}
 * while it is up; the states reach it on the main thread.</p>
 */
public final class UpdateInstallService extends Service {

    private static final String TAG = "UpdateInstallService";

    /** The start action of the settings button. */
    public static final String ACTION_CHECK_AND_INSTALL =
            "io.llmhub.monitor.shell.action.CHECK_AND_INSTALL";

    /** The process-wide settings listener (null when the settings screen
     *  is not up). Written from the worker thread, read on main. */
    private static volatile UpdateInstallHelper.Listener listener;

    /** One check at a time; the worker clears the flag in its finally. */
    private volatile boolean checking;

    private final Handler main = new Handler(Looper.getMainLooper());

    /** Register the settings-row listener (the settings screen, while
     *  it is up). */
    public static void setListener(UpdateInstallHelper.Listener newListener) {
        listener = newListener;
    }

    /** Start a check-and-install run from the application context (the
     *  settings button; the service must not be started from a binding). */
    public static void checkAndInstall(Context context) {
        Intent intent = new Intent(context, UpdateInstallService.class);
        intent.setAction(ACTION_CHECK_AND_INSTALL);
        context.startService(intent);
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null
                || !ACTION_CHECK_AND_INSTALL.equals(intent.getAction())) {
            stopSelf();
            return START_NOT_STICKY;
        }
        runCheck();
        stopSelf();
        return START_NOT_STICKY;
    }

    private void runCheck() {
        if (checking) {
            return;
        }
        checking = true;
        notifyState(UpdateInstallHelper.STATE_CHECKING, null);
        Thread worker = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    checkAndStage();
                } catch (Throwable failure) {
                    // A broken hub must never take the app down; the
                    // exact cause goes to logcat (English, code text),
                    // the settings row shows the localized generic
                    // failure string.
                    Log.w(TAG, "update check failed: " + failure);
                    notifyState(UpdateInstallHelper.STATE_FAIL, null);
                } finally {
                    checking = false;
                }
            }
        }, "monitor-update-check");
        worker.setDaemon(true);
        worker.start();
    }

    /** The §13.8 flow on a worker thread: manifest → version compare →
     *  download + verify over the pinned TLS → stage → installer. */
    private void checkAndStage() throws Exception {
        ApiClient client = SettingsActivity.Store.newClient(this);
        if (client == null) {
            // Not provisioned: no token, nothing to authenticate with.
            notifyState(UpdateInstallHelper.STATE_FAIL, null);
            return;
        }
        Profiles.Profile profile = UpdateInstallHelper.pickProfile(
                SettingsActivity.Store.profileMode(this),
                SettingsActivity.Store.directOrigin(this) != null,
                SettingsActivity.Store.relayOrigin(this) != null);
        if (profile == null) {
            notifyState(UpdateInstallHelper.STATE_FAIL, null);
            return;
        }
        ApiClient.ProfileKind kind = profile == Profiles.Profile.DIRECT
                ? ApiClient.ProfileKind.DIRECT : ApiClient.ProfileKind.RELAY;

        // The manifest first: an equal or older hub build offers nothing
        // (§13.8 version_code), so the APK body is not downloaded for a
        // downgrade the installer would refuse anyway. downloadAndVerify
        // re-reads the manifest internally — one extra small GET per
        // manual check keeps the batch-4A flow untouched.
        SelfUpdate.Manifest manifest = SelfUpdate.parseManifest(
                client.getVersionManifest(kind));
        if (!UpdateInstallHelper.updateAvailable(manifest.versionCode,
                installedVersionCode())) {
            notifyState(UpdateInstallHelper.STATE_UP_TO_DATE,
                    manifest.versionName);
            return;
        }
        byte[] apk = SelfUpdate.downloadAndVerify(client, kind,
                new SelfUpdate.InstalledSignatureChecker(this));
        stage(apk);
        notifyState(UpdateInstallHelper.STATE_AVAILABLE,
                manifest.versionName);
        openInstaller();
    }

    /** Write the verified bytes into the cache dir under the fixed
     *  staged name (temporary name first, rename into place — the
     *  provider only ever sees a complete file). */
    private void stage(byte[] apk) throws Exception {
        File dir = getCacheDir();
        File tmp = new File(dir, UpdateInstallHelper.STAGED_APK_NAME
                + ".part");
        File staged = new File(dir, UpdateInstallHelper.STAGED_APK_NAME);
        FileOutputStream out = null;
        try {
            out = new FileOutputStream(tmp);
            out.write(apk);
            out.flush();
        } finally {
            if (out != null) {
                try {
                    out.close();
                } catch (java.io.IOException ignored) {
                    // best-effort
                }
            }
        }
        if (staged.exists() && !staged.delete()) {
            tmp.delete();
            throw new java.io.IOException("the staged APK could not be replaced");
        }
        if (!tmp.renameTo(staged)) {
            tmp.delete();
            throw new java.io.IOException("the staged APK could not be moved into place");
        }
    }

    /** The install hand-off (§13.8): the API-26+ gate first — when the
     *  "install unknown apps" grant is missing, the settings screen
     *  opens instead — then the ACTION_VIEW intent on the provider URI
     *  with the per-intent read grant. */
    private void openInstaller() {
        main.post(new Runnable() {
            @Override
            public void run() {
                if (!UpdateInstallHelper.installGateOpen(
                        android.os.Build.VERSION.SDK_INT,
                        UiCompat.canRequestPackageInstalls(
                                UpdateInstallService.this))) {
                    notifyState(UpdateInstallHelper.STATE_NEEDS_PERMISSION,
                            null);
                    UiCompat.openUnknownSourcesSettings(
                            UpdateInstallService.this);
                    return;
                }
                Intent i = new Intent(Intent.ACTION_VIEW);
                i.setDataAndType(Uri.parse(UpdateInstallHelper.installUri(
                                UpdateApkProvider.AUTHORITY,
                                UpdateInstallHelper.STAGED_APK_NAME)),
                        "application/vnd.android.package-archive");
                // Application context: the installer is a separate task;
                // the read grant is per-intent, the provider stays private.
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                        | Intent.FLAG_GRANT_READ_URI_PERMISSION);
                try {
                    startActivity(i);
                } catch (Exception failure) {
                    // Android 10+ background activity start: the app was
                    // not in the foreground when the download finished.
                    // The verified APK stays staged; the next check
                    // re-runs the flow.
                    Log.w(TAG, "the package installer could not open: "
                            + failure);
                    notifyState(UpdateInstallHelper.STATE_FAIL, null);
                }
            }
        });
    }

    /** Deliver one settings-row state on the main thread, if the
     *  settings screen is listening. */
    private void notifyState(final int state, final String detail) {
        final UpdateInstallHelper.Listener l = listener;
        if (l == null) {
            return;
        }
        main.post(new Runnable() {
            @Override
            public void run() {
                l.onUpdateState(state, detail);
            }
        });
    }

    /** The installed versionCode via PackageManager. The int field is
     *  deprecated on API 28+ in favour of the long one, but the values
     *  here are far below the int range and the pattern mirrors the
     *  batch-4A SelfUpdate deprecation handling. */
    @SuppressWarnings("deprecation") // PackageInfo.versionCode: the API 28+ path
    private int installedVersionCode() {
        try {
            return getPackageManager()
                    .getPackageInfo(getPackageName(), 0).versionCode;
        } catch (Exception missing) {
            return 0;
        }
    }

}
