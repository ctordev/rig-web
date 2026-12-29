package io.llmhub.monitor.ui;

import io.llmhub.monitor.R;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.view.View;
import android.widget.Button;

/**
 * The launcher activity (plan §17.13 step 1): the entry point of the
 * monitor. When the device is provisioned (an encrypted token AND at
 * least one profile origin, §13.5) it routes straight to the dashboard;
 * otherwise it shows the provisioning entry — scan the provisioning QR
 * (§11.5) or use the manual-entry form of the settings screen, the
 * permanent fallback for camera-less devices (§13.10).
 */
public final class MainActivity extends Activity {

    private static final int REQ_PROVISION = 21;

    @Override
    protected void attachBaseContext(Context base) {
        super.attachBaseContext(Strings.wrapLocale(base));
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        Themes.apply(this);
        super.onCreate(savedInstanceState);
        if (SettingsActivity.Store.isProvisioned(this)) {
            startActivity(new Intent(this, DashboardActivity.class));
            finish();
            return;
        }
        setContentView(R.layout.activity_main);
        Fonts.apply(findViewById(android.R.id.content));
        Button btnScan = findViewById(R.id.btn_scan_qr);
        btnScan.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startActivityForResult(new Intent(MainActivity.this,
                        ScanQrActivity.class), REQ_PROVISION);
            }
        });
        Button btnManual = findViewById(R.id.btn_manual_entry);
        btnManual.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startActivityForResult(new Intent(MainActivity.this,
                        SettingsActivity.class), REQ_PROVISION);
            }
        });
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_PROVISION
                && SettingsActivity.Store.isProvisioned(this)) {
            startActivity(new Intent(this, DashboardActivity.class));
            finish();
        }
    }
}
