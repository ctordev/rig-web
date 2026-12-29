package io.llmhub.monitor.ui;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Bundle;
import android.view.View;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.TextView;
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

/**
 * The settings screen (plan §13.3; entry hidden by a gesture — a long
 * press on the dashboard title, interpretation in the batch report):
 * server address (the direct profile base URL), relay origin, profile
 * mode direct/relay/auto, the monitor token, the "Add profile manually"
 * form (origin/server, token, header name — validated through
 * {@link QrPayload}, the permanent fallback for camera-less devices and
 * recovery flows, §13.10), the "Import CA" action (§13.5), theme,
 * language, poll period, brightness and orientation.
 *
 * <p>The class also hosts {@link Store}: the shared preference and
 * secret-storage layer of the whole ui package (the file set of batch
 * 4B is fixed, so the single settings owner doubles as the store).</p>
 */
public final class SettingsActivity extends Activity {

    /** Result code of the file picker for the CA import. */
    private static final int REQ_IMPORT_CA = 11;
    /** Result code of the QR scan launched from settings. */
    private static final int REQ_SCAN_QR = 12;

    private Spinner spinMode;
    private Spinner spinKind;
    private Spinner spinTheme;
    private Spinner spinLang;
    private Spinner spinOrient;
    private EditText editDirect;
    private EditText editRelay;
    private EditText editHeader;
    private EditText editToken;
    private EditText editProfileOrigin;
    private EditText editProfileToken;
    private EditText editProfileHeader;
    private EditText editPoll;
    private SeekBar seekBrightness;
    private TextView textCaStatus;
    private TextView textStatus;

    @Override
    protected void attachBaseContext(Context base) {
        super.attachBaseContext(Strings.wrapLocale(base));
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        Themes.apply(this);
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_settings);
        Fonts.apply(findViewById(android.R.id.content));

        spinMode = findViewById(R.id.spin_mode);
        spinKind = findViewById(R.id.spin_kind);
        spinTheme = findViewById(R.id.spin_theme);
        spinLang = findViewById(R.id.spin_lang);
        spinOrient = findViewById(R.id.spin_orient);
        editDirect = findViewById(R.id.edit_direct);
        editRelay = findViewById(R.id.edit_relay);
        editHeader = findViewById(R.id.edit_header);
        editToken = findViewById(R.id.edit_token);
        editProfileOrigin = findViewById(R.id.edit_profile_origin);
        editProfileToken = findViewById(R.id.edit_profile_token);
        editProfileHeader = findViewById(R.id.edit_profile_header);
        editPoll = findViewById(R.id.edit_poll);
        seekBrightness = findViewById(R.id.seek_brightness);
        textCaStatus = findViewById(R.id.text_ca_status);
        textStatus = findViewById(R.id.text_status);

        bindModeSpinner();
        bindKindSpinner();
        bindThemeSpinner();
        bindLangSpinner();
        bindOrientSpinner();

        // The token is never shown in clear (§13.5): the field stays
        // empty with a masked hint; a typed value re-provisions it.
        editToken.setHint(R.string.settings_token_hint);

        editPoll.setText(String.valueOf(Store.pollSeconds(this)));
        seekBrightness.setMax(255);
        seekBrightness.setProgress(Store.brightness(this));
        seekBrightness.setOnSeekBarChangeListener(new android.widget.SeekBar.OnSeekBarChangeListener() {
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

        Button btnSaveConnection = findViewById(R.id.btn_save_connection);
        btnSaveConnection.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                saveConnection();
            }
        });
        Button btnAddProfile = findViewById(R.id.btn_add_profile);
        btnAddProfile.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                addProfileManually();
            }
        });
        Button btnImportCa = findViewById(R.id.btn_import_ca);
        btnImportCa.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                importCa();
            }
        });
        Button btnScan = findViewById(R.id.btn_scan);
        btnScan.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startActivityForResult(new Intent(SettingsActivity.this,
                        ScanQrActivity.class), REQ_SCAN_QR);
            }
        });

        refreshCaStatus();
        refreshTokenStatus();
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshTokenStatus();
        refreshCaStatus();
    }

    // ---- spinners -------------------------------------------------------------

    private void bindModeSpinner() {
        final String[] items = {
                getString(R.string.mode_direct),
                getString(R.string.mode_relay),
                getString(R.string.mode_auto),
        };
        spinMode.setAdapter(simpleAdapter(items));
        Profiles.Mode mode = Store.profileMode(this);
        spinMode.setSelection(mode == Profiles.Mode.DIRECT ? 0
                : mode == Profiles.Mode.RELAY ? 1 : 2);
        spinMode.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                Store.setProfileMode(SettingsActivity.this,
                        position == 0 ? Profiles.Mode.DIRECT
                                : position == 1 ? Profiles.Mode.RELAY
                                : Profiles.Mode.AUTO);
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
            }
        });
    }

    private void bindKindSpinner() {
        spinKind.setAdapter(simpleAdapter(new String[]{
                getString(R.string.settings_kind_direct),
                getString(R.string.settings_kind_relay),
        }));
    }

    private void bindThemeSpinner() {
        spinTheme.setAdapter(simpleAdapter(new String[]{
                getString(R.string.settings_theme_dark),
                getString(R.string.settings_theme_light),
        }));
        spinTheme.setSelection(Themes.themeIndex(this));
        spinTheme.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                Themes.setThemeIndex(SettingsActivity.this, position);
                recreate();
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
            }
        });
    }

    private void bindLangSpinner() {
        spinLang.setAdapter(simpleAdapter(new String[]{
                getString(R.string.settings_lang_en),
                getString(R.string.settings_lang_ru),
        }));
        spinLang.setSelection(Strings.LANG_RU.equals(Strings.language(this)) ? 1 : 0);
        spinLang.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                Strings.setLanguage(SettingsActivity.this,
                        position == 1 ? Strings.LANG_RU : Strings.LANG_EN);
                recreate();
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
            }
        });
    }

    private void bindOrientSpinner() {
        spinOrient.setAdapter(simpleAdapter(new String[]{
                getString(R.string.settings_orient_system),
                getString(R.string.settings_orient_landscape),
                getString(R.string.settings_orient_portrait),
        }));
        String stored = Store.prefs(this).getString(Store.KEY_ORIENTATION,
                Themes.ORIENT_LANDSCAPE);
        spinOrient.setSelection(Themes.ORIENT_SYSTEM.equals(stored) ? 0
                : Themes.ORIENT_PORTRAIT.equals(stored) ? 2 : 1);
        spinOrient.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                Store.prefs(SettingsActivity.this).edit()
                        .putString(Store.KEY_ORIENTATION, position == 0
                                ? Themes.ORIENT_SYSTEM
                                : position == 2 ? Themes.ORIENT_PORTRAIT
                                : Themes.ORIENT_LANDSCAPE)
                        .apply();
                Themes.applyOrientation(SettingsActivity.this);
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
            }
        });
    }

    private ArrayAdapter<String> simpleAdapter(String[] items) {
        ArrayAdapter<String> adapter = new ArrayAdapter<String>(this,
                android.R.layout.simple_spinner_item, items);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        return adapter;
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
                textStatus.setText(R.string.err_no_token);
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
            textStatus.setText(R.string.settings_saved);
            refreshTokenStatus();
        } catch (QrPayload.QrPayloadException e) {
            textStatus.setText(getString(R.string.settings_invalid, e.getMessage()));
        } catch (TokenStore.TokenStoreException e) {
            textStatus.setText(R.string.settings_storage_failed);
        }
    }

    /**
     * The "Add profile manually" form (§13.3): origin/server, token,
     * header name — validated through the QR envelope shape and stored
     * via {@link Store} (TokenStore for the token). The permanent
     * fallback for devices without a camera and for recovery.
     */
    private void addProfileManually() {
        QrPayload.Kind kind = spinKind.getSelectedItemPosition() == 1
                ? QrPayload.Kind.RELAY : QrPayload.Kind.DIRECT;
        try {
            QrPayload payload = QrPayload.manual(kind,
                    trimToNull(editProfileOrigin.getText().toString()),
                    trimToNull(editProfileToken.getText().toString()),
                    trimToNull(editProfileHeader.getText().toString()));
            Store.saveProfile(this, payload);
            editProfileToken.setText("");
            textStatus.setText(R.string.settings_profile_added);
            refreshTokenStatus();
        } catch (QrPayload.QrPayloadException e) {
            textStatus.setText(getString(R.string.settings_invalid, e.getMessage()));
        } catch (TokenStore.TokenStoreException e) {
            textStatus.setText(R.string.settings_storage_failed);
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
            textStatus.setText(R.string.settings_no_picker);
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
            textStatus.setText(R.string.settings_saved);
        }
    }

    private void readCaUri(Uri uri) {
        InputStream in = null;
        try {
            in = getContentResolver().openInputStream(uri);
            if (in == null) {
                textStatus.setText(R.string.settings_ca_invalid_0);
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
            textStatus.setText(R.string.settings_ca_saved);
        } catch (Exception e) {
            textStatus.setText(getString(R.string.settings_ca_invalid, e.getMessage()));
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
        textCaStatus.setText(Store.loadCaPem(this) == null
                ? R.string.settings_ca_status_none : R.string.settings_ca_status_set);
    }

    private void refreshTokenStatus() {
        textStatus.setText(Store.hasToken(this)
                ? R.string.settings_token_stored : R.string.settings_token_missing);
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
