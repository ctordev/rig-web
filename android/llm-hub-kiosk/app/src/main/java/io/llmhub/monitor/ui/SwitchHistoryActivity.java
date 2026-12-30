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
 * The switch history screen (plan §13.3): the recent route switches of
 * {@code GET /api/monitor/state} (docs/API.md), newest last, one row per
 * switch: timestamp, alias, from → to and the reason. Every value is
 * bound as plain text — hub-provided data is never markup (§13.4).
 */
public final class SwitchHistoryActivity extends Activity {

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
        setContentView(R.layout.activity_switch_history);
        Fonts.apply(findViewById(android.R.id.content));
        rowContainer = findViewById(R.id.switch_rows);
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
                rowContainer.removeAllViews();
                emptyText.setVisibility(View.VISIBLE);
                emptyText.setText(resId);
            }
        });
    }

    private void render(SnapshotParser.Switch[] switches) {
        rowContainer.removeAllViews();
        if (switches == null || switches.length == 0) {
            emptyText.setVisibility(View.VISIBLE);
            emptyText.setText(R.string.empty_no_switches);
            return;
        }
        emptyText.setVisibility(View.GONE);
        for (SnapshotParser.Switch sw : switches) {
            rowContainer.addView(buildRow(sw));
        }
    }

    private View buildRow(SnapshotParser.Switch sw) {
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

        TextView ts = new TextView(this);
        ts.setText(sw.ts == null ? Format.N_A : sw.ts);
        ts.setTextSize(12.0f);
        ts.setTypeface(Fonts.regular());
        ts.setTextColor(Themes.themeAttr(this, android.R.attr.textColorSecondary));
        row.addView(ts);

        String from = sw.from == null || sw.from.isEmpty()
                ? getString(R.string.first_switch) : sw.from;
        String to = sw.to == null ? Format.N_A : sw.to;
        TextView route = new TextView(this);
        route.setText(getString(R.string.switch_route, from, to));
        route.setTextSize(14.0f);
        route.setTypeface(Fonts.regular());
        row.addView(route);

        TextView reason = new TextView(this);
        reason.setText(getString(R.string.switch_reason,
                sw.alias == null ? "" : sw.alias,
                sw.reason == null ? "" : sw.reason));
        reason.setTextSize(12.0f);
        reason.setTypeface(Fonts.regular());
        reason.setTextColor(Themes.themeAttr(this, android.R.attr.textColorSecondary));
        row.addView(reason);
        return row;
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
