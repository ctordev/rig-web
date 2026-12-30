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
 * The switch history screen (plan §13.3): the recent route switches of
 * {@code GET /api/monitor/state} (docs/API.md), newest last, one row per
 * switch: timestamp, alias, from → to and the reason. Every value is
 * bound as plain text — hub-provided data is never markup (§13.4).
 *
 * <p>R2 phase 2 (Q35/Q39): the screen is one custom-canvas view
 * ({@link SwitchHistoryView}) in a ScrollView — the widget layout is
 * gone (res/layout/ deleted with the port).</p>
 */
public final class SwitchHistoryActivity extends Activity {

    private SwitchHistoryView listView;
    private final Handler main = new Handler(Looper.getMainLooper());

    @Override
    protected void attachBaseContext(Context base) {
        super.attachBaseContext(Strings.wrapLocale(base));
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        Themes.apply(this);
        super.onCreate(savedInstanceState);

        listView = new SwitchHistoryView(this, new Palette(this));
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
                            SwitchHistoryActivity.this);
                    if (client == null) {
                        postEmpty(R.string.err_no_token);
                        return;
                    }
                    String json = client.getState(kind);
                    SnapshotParser.State state = SnapshotParser.parseState(json);
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            render(state.switches);
                        }
                    });
                } catch (final Exception e) {
                    postEmpty(R.string.transport_error_generic);
                }
            }
        }, "switch-history-load");
        worker.setDaemon(true);
        worker.start();
    }

    private void postEmpty(final int resId) {
        main.post(new Runnable() {
            @Override
            public void run() {
                listView.setRows(new SwitchHistoryView.Row[0]);
                listView.setEmptyText(getString(resId));
            }
        });
    }

    private void render(SnapshotParser.Switch[] switches) {
        if (switches == null || switches.length == 0) {
            listView.setRows(new SwitchHistoryView.Row[0]);
            listView.setEmptyText(getString(R.string.empty_no_switches));
            return;
        }
        listView.setEmptyText(null);
        SwitchHistoryView.Row[] rows = new SwitchHistoryView.Row[switches.length];
        for (int i = 0; i < switches.length; i++) {
            SnapshotParser.Switch sw = switches[i];
            SwitchHistoryView.Row row = new SwitchHistoryView.Row();
            row.ts = sw.ts == null ? Format.N_A : sw.ts;
            String from = sw.from == null || sw.from.isEmpty()
                    ? getString(R.string.first_switch) : sw.from;
            String to = sw.to == null ? Format.N_A : sw.to;
            row.route = getString(R.string.switch_route, from, to);
            row.reason = getString(R.string.switch_reason,
                    sw.alias == null ? "" : sw.alias,
                    sw.reason == null ? "" : sw.reason);
            rows[i] = row;
        }
        listView.setRows(rows);
    }

    /** The profile the one-shot request should use (null when unprovisioned). */
    private ApiClient.ProfileKind activeKind() {
        if (!SettingsActivity.Store.hasToken(this)) {
            return null;
        }
        return SettingsActivity.Store.directOrigin(this) != null
                ? ApiClient.ProfileKind.DIRECT : ApiClient.ProfileKind.RELAY;
    }
}
