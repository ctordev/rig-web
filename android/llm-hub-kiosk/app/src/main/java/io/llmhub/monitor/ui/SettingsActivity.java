package io.llmhub.monitor.ui;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Toast;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.security.cert.X509Certificate;
import java.util.Locale;

import io.llmhub.monitor.R;
import io.llmhub.monitor.net.ApiClient;
import io.llmhub.monitor.net.Profiles;
import io.llmhub.monitor.net.QrPayload;
import io.llmhub.monitor.net.TokenStore;
import io.llmhub.monitor.shell.FullscreenHelper;
import io.llmhub.monitor.shell.KioskMode;
import io.llmhub.monitor.shell.ShellSettings;
import io.llmhub.monitor.shell.UpdateInstallHelper;
import io.llmhub.monitor.shell.UpdateInstallService;

/**
 * The settings screen (plan §13.3; entry hidden by a gesture — a long
 * press on the dashboard title, interpretation in the batch report):
 * server address (the direct profile base URL), relay origin, profile
 * mode direct/relay/auto, the monitor token, the "Add profile manually"
 * form (origin/server, token, header name — validated through
 * {@link QrPayload}, the permanent fallback for camera-less devices and
 * recovery flows, §13.10), the "Import CA" action (§13.5), theme,
 * language, poll period, brightness, orientation and the batch 4C
 * system section (§13.7: autostart, kiosk mode, the connectivity
 * screen policy, the Wi-Fi button) plus the self-update button (§13.8,
 * run by {@link UpdateInstallService}).
 *
 * <p>The class also hosts {@link Store}: the shared preference and
 * secret-storage layer of the whole ui package (the file set of batch
 * 4B is fixed, so the single settings owner doubles as the store).</p>
 */
public final class SettingsActivity extends Activity
        implements UpdateInstallHelper.Listener {

    /** Result code of the file picker for the CA import. */
    private static final int REQ_IMPORT_CA = 11;
    /** Result code of the QR scan launched from settings. */
    private static final int REQ_SCAN_QR = 12;

    private SettingsView settingsView;
    private CyclePill spinMode;
    private CyclePill spinKind;
    private CyclePill spinTheme;
    private CyclePill spinLang;
    private CyclePill spinOrient;
    private EditText editDirect;
    private EditText editRelay;
    private EditText editHeader;
    private EditText editToken;
    private EditText editProfileOrigin;
    private EditText editProfileToken;
    private EditText editProfileHeader;
    private EditText editPoll;
    private SeekBar seekBrightness;

    @Override
    protected void attachBaseContext(Context base) {
        super.attachBaseContext(Strings.wrapLocale(base));
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        Themes.apply(this);
        super.onCreate(savedInstanceState);

        // The canvas screen (R2 phase 2): the sections, captions and
        // status lines are drawn; the inputs are real children of the
        // canvas view (kiosk SettingsView precedent). The widget layout
        // is gone (res/layout/ deleted with the port).
        settingsView = new SettingsView(this, new Palette(this));
        ScrollView scroll = new ScrollView(this);
        scroll.addView(settingsView, new ScrollView.LayoutParams(
                ScrollView.LayoutParams.MATCH_PARENT,
                ScrollView.LayoutParams.WRAP_CONTENT));
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setFitsSystemWindows(true);
        root.setBackgroundColor(Themes.color(this, Themes.isLight(this)
                ? R.color.llmhub_window_light : R.color.llmhub_window_dark));
        root.addView(scroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1.0f));
        setContentView(root);
        Fonts.apply(root);

        spinMode = settingsView.modePill();
        spinKind = settingsView.kindPill();
        spinTheme = settingsView.themePill();
        spinLang = settingsView.langPill();
        spinOrient = settingsView.orientPill();
        editDirect = settingsView.editDirect();
        editRelay = settingsView.editRelay();
        editHeader = settingsView.editHeader();
        editToken = settingsView.editToken();
        editProfileOrigin = settingsView.editProfileOrigin();
        editProfileToken = settingsView.editProfileToken();
        editProfileHeader = settingsView.editProfileHeader();
        editPoll = settingsView.editPoll();
        seekBrightness = settingsView.seekBrightness();

        bindModeCycle();
        bindKindCycle();
        bindThemeCycle();
        bindLangCycle();
        bindOrientCycle();

        // The token is never shown in clear (§13.5): the field stays
        // empty with a masked hint; a typed value re-provisions it.
        // (The hint is set by the view at construction.)

        editPoll.setText(String.valueOf(Store.pollSeconds(this)));
        seekBrightness.setProgress(Store.brightness(this));
        seekBrightness.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                // The value is stored here; the screen policy that applies
                // it is the system-integration layer (plan §13.7).
                Store.setBrightness(SettingsActivity.this, progress);
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
            }
        });

        settingsView.savePill().setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                saveConnection();
            }
        });
        settingsView.addProfilePill().setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                addProfileManually();
            }
        });
        settingsView.importCaPill().setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                importCa();
            }
        });
        settingsView.scanPill().setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startActivityForResult(new Intent(SettingsActivity.this,
                        ScanQrActivity.class), REQ_SCAN_QR);
            }
        });

        // Batch 4C (§13.7–§13.8): the system section.
        bindSystemSection();
        settingsView.wifiPill().setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openWifiSettings();
            }
        });
        settingsView.updatePill().setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                UpdateInstallService.checkAndInstall(SettingsActivity.this);
            }
        });

        // Fullscreen treatment (§13.7): immersive + the stored
        // orientation; the safe insets ride the root's
        // fitsSystemWindows.
        FullscreenHelper.apply(this,
                Store.prefs(this).getString(Store.KEY_ORIENTATION,
                        Themes.ORIENT_LANDSCAPE), root);

        refreshCaStatus();
        refreshTokenStatus();
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshTokenStatus();
        refreshCaStatus();
        // Re-assert the kiosk pairing (preference <-> HOME alias
        // component state) after an external component toggle.
        KioskMode.syncComponentState(this);
    }

    @Override
    protected void onDestroy() {
        // The settings screen owns the update-row listener while up.
        UpdateInstallService.setListener(null);
        super.onDestroy();
    }

    // ---- the batch 4C system section (§13.7–§13.8) ---------------------------

    /** Bind the autostart, kiosk and screen-policy cycles and register
     *  the update-row listener. */
    private void bindSystemSection() {
        final CyclePill autostart = settingsView.autostartPill();
        autostart.setIndex(ShellSettings.autostartEnabled(this) ? 1 : 0);
        autostart.setCycleListener(new CyclePill.CycleListener() {
            @Override
            public void onCycle(CyclePill pill) {
                ShellSettings.setAutostartEnabled(SettingsActivity.this,
                        pill.getSelectedIndex() == 1);
            }
        });

        final CyclePill kiosk = settingsView.kioskPill();
        kiosk.setIndex(ShellSettings.kioskEnabled(this) ? 1 : 0);
        kiosk.setCycleListener(new CyclePill.CycleListener() {
            @Override
            public void onCycle(CyclePill pill) {
                boolean enabled = pill.getSelectedIndex() == 1;
                // The preference and the HOME alias component state move
                // together (§13.7: off by default, clearly reversible).
                KioskMode.setEnabled(SettingsActivity.this, enabled);
                settingsView.setStatusText(getString(enabled
                        ? R.string.settings_kiosk_enabled
                        : R.string.settings_kiosk_disabled));
            }
        });

        final CyclePill policy = settingsView.policyPill();
        policy.setIndex(policyIndex(ShellSettings.screenPolicy(this)));
        policy.setCycleListener(new CyclePill.CycleListener() {
            @Override
            public void onCycle(CyclePill pill) {
                ShellSettings.setScreenPolicy(SettingsActivity.this,
                        policyValue(pill.getSelectedIndex()));
            }
        });

        UpdateInstallService.setListener(this);
    }

    /** The stored policy value -> the cycle pill index. */
    private static int policyIndex(String value) {
        if (ShellSettings.POLICY_OFF.equals(value)) {
            return 0;
        }
        if (ShellSettings.POLICY_SLEEP.equals(value)) {
            return 2;
        }
        return 1;   // dim (the default)
    }

    /** The cycle pill index -> the stored policy value. */
    private static String policyValue(int index) {
        return index == 0 ? ShellSettings.POLICY_OFF
                : index == 2 ? ShellSettings.POLICY_SLEEP
                : ShellSettings.POLICY_DIM;
    }

    /** The Wi-Fi settings button (§13.7): the standard system screen,
     *  no root. A device without the screen simply stays silent. */
    private void openWifiSettings() {
        try {
            startActivity(new Intent(Settings.ACTION_WIFI_SETTINGS));
        } catch (ActivityNotFoundException missing) {
            // No Wi-Fi settings screen on this device: nothing to open.
        }
    }

    /** The update-row states (§13.8), localized here — the service only
     *  carries state codes. */
    @Override
    public void onUpdateState(int state, String detail) {
        String version = detail == null ? "" : detail;
        switch (state) {
            case UpdateInstallHelper.STATE_CHECKING:
                settingsView.setStatusText(getString(R.string.update_checking));
                break;
            case UpdateInstallHelper.STATE_UP_TO_DATE:
                settingsView.setStatusText(
                        getString(R.string.update_up_to_date, version));
                break;
            case UpdateInstallHelper.STATE_AVAILABLE:
                settingsView.setStatusText(
                        getString(R.string.update_available, version));
                break;
            case UpdateInstallHelper.STATE_NEEDS_PERMISSION:
                settingsView.setStatusText(
                        getString(R.string.update_installs_disabled));
                break;
            case UpdateInstallHelper.STATE_FAIL:
            default:
                settingsView.setStatusText(getString(R.string.update_fail));
                break;
        }
    }

    // ---- the cycle pills (the old Spinners) -------------------------------------------

    private void bindModeCycle() {
        Profiles.Mode mode = Store.profileMode(this);
        spinMode.setIndex(mode == Profiles.Mode.DIRECT ? 0
                : mode == Profiles.Mode.RELAY ? 1 : 2);
        spinMode.setCycleListener(new CyclePill.CycleListener() {
            @Override
            public void onCycle(CyclePill pill) {
                int position = pill.getSelectedIndex();
                Store.setProfileMode(SettingsActivity.this,
                        position == 0 ? Profiles.Mode.DIRECT
                                : position == 1 ? Profiles.Mode.RELAY
                                : Profiles.Mode.AUTO);
            }
        });
    }

    private void bindKindCycle() {
        // no listener: the add-profile action reads the selection
    }

    private void bindThemeCycle() {
        spinTheme.setIndex(Themes.themeIndex(this));
        spinTheme.setCycleListener(new CyclePill.CycleListener() {
            @Override
            public void onCycle(CyclePill pill) {
                Themes.setThemeIndex(SettingsActivity.this,
                        pill.getSelectedIndex());
                recreate();
            }
        });
    }

    private void bindLangCycle() {
        spinLang.setIndex(Strings.LANG_RU.equals(Strings.language(this))
                ? 1 : 0);
        spinLang.setCycleListener(new CyclePill.CycleListener() {
            @Override
            public void onCycle(CyclePill pill) {
                Strings.setLanguage(SettingsActivity.this,
                        pill.getSelectedIndex() == 1 ? Strings.LANG_RU
                                : Strings.LANG_EN);
                recreate();
            }
        });
    }

    private void bindOrientCycle() {
        String stored = Store.prefs(this).getString(Store.KEY_ORIENTATION,
                Themes.ORIENT_LANDSCAPE);
        spinOrient.setIndex(Themes.ORIENT_SYSTEM.equals(stored) ? 0
                : Themes.ORIENT_PORTRAIT.equals(stored) ? 2 : 1);
        spinOrient.setCycleListener(new CyclePill.CycleListener() {
            @Override
            public void onCycle(CyclePill pill) {
                int position = pill.getSelectedIndex();
                Store.prefs(SettingsActivity.this).edit()
                        .putString(Store.KEY_ORIENTATION, position == 0
                                ? Themes.ORIENT_SYSTEM
                                : position == 2 ? Themes.ORIENT_PORTRAIT
                                : Themes.ORIENT_LANDSCAPE)
                        .apply();
                Themes.applyOrientation(SettingsActivity.this);
            }
        });
    }

    // ---- actions ----------------------------------------------------------------

    /** Save the top-level connection fields (§13.3). */
    private void saveConnection() {
        String tokenField = trimToNull(editToken.getText().toString());
        String direct = trimToNull(editDirect.getText().toString());
        String relay = trimToNull(editRelay.getText().toString());
        String header = trimToNull(editHeader.getText().toString());
        try {
            String token = tokenField != null ? tokenField : Store.loadToken(this);
            if (token == null) {
                settingsView.setStatusText(getString(R.string.err_no_token));
                return;
            }
            if (tokenField != null) {
                Store.saveToken(this, tokenField);
            }
            if (direct != null) {
                // The same envelope validation as a scanned LAN QR (§11.5).
                QrPayload.manual(QrPayload.Kind.DIRECT, direct, token, null);
                Store.setDirectOrigin(this, direct);
            }
            if (relay != null) {
                QrPayload.manual(QrPayload.Kind.RELAY, relay, token,
                        header == null ? "" : header);
                Store.setRelayOrigin(this, relay, header);
            }
            int poll = parsePollSeconds();
            if (poll < 0) {
                return;
            }
            Store.setPollSeconds(this, poll);
            settingsView.setStatusText(getString(R.string.settings_saved));
            refreshTokenStatus();
        } catch (QrPayload.QrPayloadException e) {
            settingsView.setStatusText(getString(R.string.settings_invalid, e.getMessage()));
        } catch (TokenStore.TokenStoreException e) {
            settingsView.setStatusText(getString(R.string.settings_storage_failed));
        }
    }

    /**
     * The "Add profile manually" form (§13.3): origin/server, token,
     * header name — validated through the QR envelope shape and stored
     * via {@link Store} (TokenStore for the token). The permanent
     * fallback for devices without a camera and for recovery.
     */
    private void addProfileManually() {
        QrPayload.Kind kind = spinKind.getSelectedIndex() == 1
                ? QrPayload.Kind.RELAY : QrPayload.Kind.DIRECT;
        try {
            QrPayload payload = QrPayload.manual(kind,
                    trimToNull(editProfileOrigin.getText().toString()),
                    trimToNull(editProfileToken.getText().toString()),
                    trimToNull(editProfileHeader.getText().toString()));
            Store.saveProfile(this, payload);
            editProfileToken.setText("");
            settingsView.setStatusText(getString(R.string.settings_profile_added));
            refreshTokenStatus();
        } catch (QrPayload.QrPayloadException e) {
            settingsView.setStatusText(getString(R.string.settings_invalid, e.getMessage()));
        } catch (TokenStore.TokenStoreException e) {
            settingsView.setStatusText(getString(R.string.settings_storage_failed));
        }
    }

    /** The "Import CA" action (§13.5): platform file picker → PEM. */
    private void importCa() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        try {
            startActivityForResult(intent, REQ_IMPORT_CA);
        } catch (android.content.ActivityNotFoundException e) {
            settingsView.setStatusText(getString(R.string.settings_no_picker));
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_IMPORT_CA && resultCode == RESULT_OK
                && data != null && data.getData() != null) {
            readCaUri(data.getData());
        } else if (requestCode == REQ_SCAN_QR && resultCode == RESULT_OK) {
            refreshTokenStatus();
            settingsView.setStatusText(getString(R.string.settings_saved));
        }
    }

    private void readCaUri(Uri uri) {
        InputStream in = null;
        try {
            in = getContentResolver().openInputStream(uri);
            if (in == null) {
                settingsView.setStatusText(getString(R.string.settings_ca_invalid_0));
                return;
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            byte[] bytes = out.toByteArray();
            String pem = new String(bytes, "UTF-8");
            // Parse and validate the certificate before storing it.
            X509Certificate cert = (X509Certificate) java.security.cert
                    .CertificateFactory.getInstance("X.509")
                    .generateCertificate(new java.io.ByteArrayInputStream(bytes));
            cert.checkValidity();
            Store.saveCaPem(this, pem);
            refreshCaStatus();
            settingsView.setStatusText(getString(R.string.settings_ca_saved));
        } catch (Exception e) {
            settingsView.setStatusText(getString(R.string.settings_ca_invalid, e.getMessage()));
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (java.io.IOException ignored) {
                    // best-effort
                }
            }
        }
    }

    private void refreshCaStatus() {
        settingsView.setCaStatusText(Store.loadCaPem(this) == null
                ? getString(R.string.settings_ca_status_none)
                : getString(R.string.settings_ca_status_set));
    }

    private void refreshTokenStatus() {
        settingsView.setStatusText(Store.hasToken(this)
                ? getString(R.string.settings_token_stored)
                : getString(R.string.settings_token_missing));
    }

    /** The poll-period field; -1 when invalid (a toast says why). */
    private int parsePollSeconds() {
        int seconds;
        try {
            seconds = Integer.parseInt(editPoll.getText().toString().trim());
        } catch (NumberFormatException e) {
            seconds = -1;
        }
        if (seconds < Store.MIN_POLL_S || seconds > Store.MAX_POLL_S) {
            Toast.makeText(this, R.string.settings_poll_invalid, Toast.LENGTH_SHORT)
                    .show();
            return -1;
        }
        return seconds;
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    // ---- the shared settings store (ui package) --------------------------------

    /**
     * The preference and secret-storage layer of the ui package: one
     * preferences file for the UI settings, the encrypted token store
     * (§13.5) and the imported CA PEM in private storage. No component
     * outside ui/ reads these keys.
     */
    public static final class Store {
        public static final String PREFS_FILE = "llmhub_monitor";
        public static final String KEY_THEME = "theme";
        public static final String KEY_LANG = "lang";
        public static final String KEY_POLL_S = "poll_s";
        public static final String KEY_MODE = "profile_mode";
        public static final String KEY_DIRECT_ORIGIN = "direct_origin";
        public static final String KEY_RELAY_ORIGIN = "relay_origin";
        public static final String KEY_RELAY_HEADER = "relay_header";
        public static final String KEY_ORIENTATION = "orientation";
        public static final String KEY_BRIGHTNESS = "brightness";
        public static final String KEY_CHART_WINDOW_S = "chart_window_s";
        public static final String CA_FILE = "hub-ca.pem";

        public static final int DEFAULT_POLL_S = 5;
        public static final int MIN_POLL_S = 2;
        public static final int MAX_POLL_S = 300;
        public static final int DEFAULT_CHART_WINDOW_S = 300;

        private Store() {
        }

        public static SharedPreferences prefs(Context context) {
            return context.getSharedPreferences(PREFS_FILE, Context.MODE_PRIVATE);
        }

        // ---- poll period -------------------------------------------------------

        public static int pollSeconds(Context context) {
            int stored = prefs(context).getInt(KEY_POLL_S, DEFAULT_POLL_S);
            return stored >= MIN_POLL_S && stored <= MAX_POLL_S ? stored : DEFAULT_POLL_S;
        }

        public static void setPollSeconds(Context context, int seconds) {
            prefs(context).edit().putInt(KEY_POLL_S, seconds).apply();
        }

        public static long pollMs(Context context) {
            return pollSeconds(context) * 1000L;
        }

        // ---- profile mode and origins ------------------------------------------

        public static Profiles.Mode profileMode(Context context) {
            String stored = prefs(context).getString(KEY_MODE, "auto");
            if ("direct".equals(stored)) {
                return Profiles.Mode.DIRECT;
            }
            if ("relay".equals(stored)) {
                return Profiles.Mode.RELAY;
            }
            return Profiles.Mode.AUTO;
        }

        public static void setProfileMode(Context context, Profiles.Mode mode) {
            prefs(context).edit()
                    .putString(KEY_MODE, mode.name().toLowerCase(Locale.ROOT))
                    .apply();
        }

        public static String directOrigin(Context context) {
            return trim(prefs(context).getString(KEY_DIRECT_ORIGIN, null));
        }

        public static void setDirectOrigin(Context context, String origin) {
            prefs(context).edit().putString(KEY_DIRECT_ORIGIN, origin).apply();
        }

        public static String relayOrigin(Context context) {
            return trim(prefs(context).getString(KEY_RELAY_ORIGIN, null));
        }

        public static String relayHeader(Context context) {
            return trim(prefs(context).getString(KEY_RELAY_HEADER, null));
        }

        public static void setRelayOrigin(Context context, String origin, String header) {
            SharedPreferences.Editor editor = prefs(context).edit()
                    .putString(KEY_RELAY_ORIGIN, origin);
            if (header != null) {
                editor.putString(KEY_RELAY_HEADER, header);
            }
            editor.apply();
        }

        /** Store a scanned or manually entered profile (§11.5, §13.3). */
        public static void saveProfile(Context context, QrPayload payload)
                throws TokenStore.TokenStoreException {
            if (payload.kind() == QrPayload.Kind.DIRECT) {
                setDirectOrigin(context, payload.origin());
            } else {
                setRelayOrigin(context, payload.origin(), payload.headerName());
            }
            saveToken(context, payload.token());
        }

        // ---- chart window --------------------------------------------------------

        public static int chartWindowSeconds(Context context) {
            int stored = prefs(context).getInt(KEY_CHART_WINDOW_S,
                    DEFAULT_CHART_WINDOW_S);
            return stored > 0 ? stored : DEFAULT_CHART_WINDOW_S;
        }

        public static void setChartWindowSeconds(Context context, int seconds) {
            prefs(context).edit().putInt(KEY_CHART_WINDOW_S, seconds).apply();
        }

        // ---- brightness -----------------------------------------------------------

        public static int brightness(Context context) {
            int stored = prefs(context).getInt(KEY_BRIGHTNESS, 255);
            return stored >= 0 && stored <= 255 ? stored : 255;
        }

        public static void setBrightness(Context context, int value) {
            prefs(context).edit().putInt(KEY_BRIGHTNESS, value).apply();
        }

        // ---- token (§13.5: encrypted, never logged, never shown in clear) ----------

        private static TokenStore tokenStore(Context context) {
            File dir = new File(context.getFilesDir(), "secure");
            return new TokenStore(dir, new TokenStore.AndroidVault(context, dir));
        }

        public static boolean hasToken(Context context) {
            return tokenStore(context).hasToken();
        }

        public static String loadToken(Context context)
                throws TokenStore.TokenStoreException {
            // The exception message never carries the token (§13.5).
            return tokenStore(context).loadToken();
        }

        public static void saveToken(Context context, String token)
                throws TokenStore.TokenStoreException {
            tokenStore(context).saveToken(token);
        }

        // ---- imported CA (§13.5) ----------------------------------------------------

        public static String loadCaPem(Context context) {
            File file = new File(context.getFilesDir(), CA_FILE);
            if (!file.isFile()) {
                return null;
            }
            InputStream in = null;
            try {
                in = new java.io.FileInputStream(file);
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[4096];
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                }
                return new String(out.toByteArray(), "UTF-8");
            } catch (java.io.IOException e) {
                return null;
            } finally {
                if (in != null) {
                    try {
                        in.close();
                    } catch (java.io.IOException ignored) {
                        // best-effort
                    }
                }
            }
        }

        public static void saveCaPem(Context context, String pem) {
            File file = new File(context.getFilesDir(), CA_FILE);
            java.io.OutputStream out = null;
            try {
                out = new java.io.FileOutputStream(file);
                out.write(pem.getBytes("UTF-8"));
            } catch (java.io.IOException ignored) {
                // The caller re-reads the status; a failed write shows as
                // "no CA stored" on the next refresh.
            } finally {
                if (out != null) {
                    try {
                        out.close();
                    } catch (java.io.IOException ignored) {
                        // best-effort
                    }
                }
            }
        }

        // ---- provisioning state ------------------------------------------------------

        /** True when a token AND at least one profile origin are stored. */
        public static boolean isProvisioned(Context context) {
            if (!hasToken(context)) {
                return false;
            }
            return directOrigin(context) != null || relayOrigin(context) != null;
        }

        /**
         * Build the API client from the stored configuration; null when
         * no token is stored (not provisioned).
         */
        public static ApiClient newClient(Context context)
                throws ApiClient.ApiClientException, TokenStore.TokenStoreException {
            String token = loadToken(context);
            if (token == null) {
                return null;
            }
            return new ApiClient(directOrigin(context), relayOrigin(context),
                    relayHeader(context), token, loadCaPem(context));
        }

        private static String trim(String value) {
            if (value == null) {
                return null;
            }
            String trimmed = value.trim();
            return trimmed.isEmpty() ? null : trimmed;
        }
    }
}
