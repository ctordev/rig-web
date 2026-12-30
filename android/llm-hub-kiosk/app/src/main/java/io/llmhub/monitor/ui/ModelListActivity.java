package io.llmhub.monitor.ui;

import android.app.Activity;
import android.content.Context;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ScrollView;

import io.llmhub.monitor.R;
import io.llmhub.monitor.net.ApiClient;
import io.llmhub.monitor.net.SnapshotParser;
import io.llmhub.monitor.tools.Format;

/**
 * The model list screen (plan §13.3): one row per known model from
 * {@code GET /api/monitor/state} — id, gateway, status, load (in-flight
 * requests and active agent sessions) and the aggregate generation speed.
 * Every value is bound as plain text (§13.4 escaping rule).
 *
 * <p>R2 phase 2 (Q35/Q39): the screen is one custom-canvas view
 * ({@link ModelListView}) in a ScrollView — the widget layout is gone
 * (res/layout/ deleted with the port).</p>
 */
public final class ModelListActivity extends Activity {

    private ModelListView listView;
    private final Handler main = new Handler(Looper.getMainLooper());

    @Override
    protected void attachBaseContext(Context base) {
        super.attachBaseContext(Strings.wrapLocale(base));
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        Themes.apply(this);
        super.onCreate(savedInstanceState);

        listView = new ModelListView(this, new Palette(this));
        ScrollView scroll = new ScrollView(this);
        scroll.addView(listView, new ScrollView.LayoutParams(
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

        listView.refreshPill().setOnClickListener(new View.OnClickListener() {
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
        listView.setEmptyText(getString(R.string.loading));
        final ApiClient.ProfileKind kind = activeKind();
        if (kind == null) {
            listView.setEmptyText(getString(R.string.err_no_token));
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
                listView.setRows(new ModelListView.Row[0]);
                listView.setEmptyText(getString(resId));
            }
        });
    }

    private void render(SnapshotParser.Model[] models) {
        if (models == null || models.length == 0) {
            listView.setRows(new ModelListView.Row[0]);
            listView.setEmptyText(getString(R.string.empty_no_models));
            return;
        }
        listView.setEmptyText(null);
        ModelListView.Row[] rows = new ModelListView.Row[models.length];
        for (int i = 0; i < models.length; i++) {
            SnapshotParser.Model model = models[i];
            ModelListView.Row row = new ModelListView.Row();
            row.id = model.id == null ? Format.N_A : model.id;
            row.status = getString(R.string.model_status_line,
                    model.gateway == null ? Format.N_A : model.gateway,
                    statusLabel(model.status));
            row.statusColor = Themes.statusColor(this, model.status);
            row.load = getString(R.string.model_load_line,
                    String.valueOf(model.inflight),
                    String.valueOf(model.activeSessions),
                    Format.rate(model.tokSagg));
            rows[i] = row;
        }
        listView.setRows(rows);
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
