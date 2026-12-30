package io.llmhub.monitor.ui;

import android.app.Activity;
import android.content.Context;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import io.llmhub.monitor.R;
import io.llmhub.monitor.net.ApiClient;
import io.llmhub.monitor.net.SnapshotParser;
import io.llmhub.monitor.tools.Format;

/**
 * The model list screen (plan §13.3): one row per known model from
 * {@code GET /api/monitor/state} — id, gateway, status, load (in-flight
 * requests and active agent sessions) and the aggregate generation speed.
 * Every value is bound as plain text (§13.4 escaping rule).
 */
public final class ModelListActivity extends Activity {

    private LinearLayout rowContainer;
    private TextView emptyText;
    private final Handler main = new Handler(Looper.getMainLooper());

    @Override
    protected void attachBaseContext(Context base) {
        super.attachBaseContext(Strings.wrapLocale(base));
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        Themes.apply(this);
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_model_list);
        Fonts.apply(findViewById(android.R.id.content));
        rowContainer = findViewById(R.id.model_rows);
        emptyText = findViewById(R.id.empty_text);
        findViewById(R.id.btn_refresh).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                load();
            }
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        load();
    }

    private void load() {
        emptyText.setVisibility(View.VISIBLE);
        emptyText.setText(R.string.loading);
        final ApiClient.ProfileKind kind = activeKind();
        if (kind == null) {
            emptyText.setText(R.string.err_no_token);
            return;
        }
        Thread worker = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    ApiClient client = SettingsActivity.Store.newClient(
                            ModelListActivity.this);
                    if (client == null) {
                        postEmpty(R.string.err_no_token);
                        return;
                    }
                    String json = client.getState(kind);
                    SnapshotParser.State state = SnapshotParser.parseState(json);
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            render(state.models);
                        }
                    });
                } catch (Exception e) {
                    postEmpty(R.string.transport_error_generic);
                }
            }
        }, "model-list-load");
        worker.setDaemon(true);
        worker.start();
    }

    private void postEmpty(final int resId) {
        main.post(new Runnable() {
            @Override
            public void run() {
                rowContainer.removeAllViews();
                emptyText.setVisibility(View.VISIBLE);
                emptyText.setText(resId);
            }
        });
    }

    private void render(SnapshotParser.Model[] models) {
        rowContainer.removeAllViews();
        if (models == null || models.length == 0) {
            emptyText.setVisibility(View.VISIBLE);
            emptyText.setText(R.string.empty_no_models);
            return;
        }
        emptyText.setVisibility(View.GONE);
        for (SnapshotParser.Model model : models) {
            rowContainer.addView(buildRow(model));
        }
    }

    private View buildRow(SnapshotParser.Model model) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setBackgroundResource(Themes.cardBg(this));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = getResources().getDimensionPixelSize(R.dimen.card_gap);
        row.setLayoutParams(lp);
        int pad = getResources().getDimensionPixelSize(R.dimen.card_padding);
        row.setPadding(pad, pad, pad, pad);

        TextView id = new TextView(this);
        id.setText(model.id == null ? Format.N_A : model.id);
        id.setTextSize(14.0f);
        id.setTypeface(Fonts.regular());
        row.addView(id);

        TextView status = new TextView(this);
        status.setText(getString(R.string.model_status_line,
                model.gateway == null ? Format.N_A : model.gateway,
                statusLabel(model.status)));
        status.setTextColor(Themes.statusColor(this, model.status));
        status.setTextSize(12.0f);
        status.setTypeface(Fonts.regular());
        row.addView(status);

        TextView load = new TextView(this);
        load.setText(getString(R.string.model_load_line,
                String.valueOf(model.inflight),
                String.valueOf(model.activeSessions),
                Format.rate(model.tokSagg)));
        load.setTextSize(12.0f);
        load.setTypeface(Fonts.regular());
        load.setTextColor(Themes.themeAttr(this, android.R.attr.textColorSecondary));
        row.addView(load);
        return row;
    }

    private String statusLabel(String status) {
        if ("up".equals(status)) {
            return getString(R.string.status_up);
        }
        if ("degraded".equals(status)) {
            return getString(R.string.status_degraded);
        }
        if ("down".equals(status)) {
            return getString(R.string.status_down);
        }
        return getString(R.string.status_misconfigured);
    }

    private ApiClient.ProfileKind activeKind() {
        if (!SettingsActivity.Store.hasToken(this)) {
            return null;
        }
        return SettingsActivity.Store.directOrigin(this) != null
                ? ApiClient.ProfileKind.DIRECT : ApiClient.ProfileKind.RELAY;
    }
}
