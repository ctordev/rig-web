package io.llmhub.monitor.ui;

import io.llmhub.monitor.R;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.view.View;
import android.widget.LinearLayout;

/**
 * The launcher activity (plan §17.13 step 1): the entry point of the
 * monitor. When the device is provisioned (an encrypted token AND at
 * least one profile origin, §13.5) it routes straight to the dashboard;
 * otherwise it shows the provisioning entry — scan the provisioning QR
 * (§11.5) or use the manual-entry form of the settings screen, the
 * permanent fallback for camera-less devices (§13.10).
 *
 * <p>R2 phase 2 (Q35/Q39): the entry screen is one custom-canvas view
 * ({@link MainView}) — the widget layout is gone (res/layout/ deleted
 * with the port).</p>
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
        MainView mainView = new MainView(this, new Palette(this));
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setFitsSystemWindows(true);
        root.setBackgroundColor(Themes.color(this, Themes.isLight(this)
                ? R.color.llmhub_window_light : R.color.llmhub_window_dark));
        root.addView(mainView, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.MATCH_PARENT));
        setContentView(root);
        Fonts.apply(root);
        mainView.scanPill().setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startActivityForResult(new Intent(MainActivity.this,
                        ScanQrActivity.class), REQ_PROVISION);
            }
        });
        mainView.manualPill().setOnClickListener(new View.OnClickListener() {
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
