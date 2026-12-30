package io.llmhub.monitor.ui;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.InputStream;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

import io.llmhub.monitor.R;
import io.llmhub.monitor.net.ApiClient;
import io.llmhub.monitor.net.Profiles;
import io.llmhub.monitor.net.SnapshotParser;
import io.llmhub.monitor.net.SseClient;
import io.llmhub.monitor.net.TokenStore;
import io.llmhub.monitor.tools.Format;
import org.rigweb.android.common.ChartEngine;

/**
 * The dashboard (plan §13.3): gateway blocks (status, in-flight, tok/s,
 * TTFT, paid/external badges), active alias routes, model load (in-flight
 * requests + active agent sessions) with a chart of each active model's
 * aggregate generation speed, recent route switches and the live charts.
 *
 * <p>Data flow (§13.4): the ring charts are seeded from
 * {@code GET /api/monitor/history} at start and after every SSE
 * (re)connect; live points come from the SSE stream
 * {@code GET /api/monitor/events}; polling of {@code GET /api/monitor/state}
 * at the configured period runs as the fallback transport (and drives the
 * §11.7 profile fallback state machine of {@link Profiles} — transport
 * errors and consecutive 5xx switch AUTO mode to the relay, the 60 s
 * direct probe switches back). All transport goes through the 4A
 * {@link ApiClient}/{@link SseClient} classes; this activity never opens
 * a socket itself.</p>
 *
 * <p>Threading: the poller and the SSE client run on their own threads;
 * every parse and every ring write is posted to the main thread, which is
 * the single writer of the chart rings (§13.4). Every value bound to a
 * view is plain text — hub-provided data is never markup (§13.4, the
 * Android equivalent of the web rendering rule).</p>
 *
 * <p>The settings entry is hidden by a gesture (§13.3): a long press on
 * the dashboard title opens {@link SettingsActivity}.</p>
 */
public final class DashboardActivity extends Activity {

    /** The switchable chart windows (§13.4), seconds. */
    private static final int[] WINDOW_OPTIONS = {60, 300, 900, 3600};
    /** The in-flight value that maps to full red on the heat ramp. */
    private static final double INFLIGHT_HEAT_REF = 8.0;
    /** The maximum number of gateway series on the shared chart. */
    private static final int MAX_GATEWAY_SERIES = 8;
    /** Recent switches shown on the dashboard (the full list has its own screen). */
    private static final int RECENT_SWITCHES = 5;

    private final Handler main = new Handler(Looper.getMainLooper());

    private ApiClient client;
    private Profiles profiles;
    private SseClient sse;
    private Thread pollThread;
    private volatile boolean feedRunning;
    private volatile boolean sseConnected;
    private volatile String lastError;
    private ApiClient.ProfileKind lastProfileKind;
    private final Object seedLock = new Object();
    private volatile boolean seeding;

    private ChartEngine gatewayEngine;
    private ChartView gatewayChart;
    private final HashMap<String, Integer> gatewaySeries = new HashMap<String, Integer>();
    private final HashMap<String, ModelChart> modelCharts =
            new HashMap<String, ModelChart>();
    private String activeModelKey = "";
    private int[] palette = new int[0];

    private TextView textStatus;
    private LinearLayout containerGateways;
    private LinearLayout containerModels;
    private LinearLayout containerRoutes;
    private LinearLayout containerCharts;
    private LinearLayout containerSwitches;
    private Button[] windowButtons;
    private int selectedWindow;

    @Override
    protected void attachBaseContext(Context base) {
        super.attachBaseContext(Strings.wrapLocale(base));
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        Themes.apply(this);
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_dashboard);
        Fonts.apply(findViewById(android.R.id.content));

        palette = Themes.seriesPalette(this);

        textStatus = findViewById(R.id.text_status);
        containerGateways = findViewById(R.id.container_gateways);
        containerModels = findViewById(R.id.container_models);
        containerRoutes = findViewById(R.id.container_routes);
        containerCharts = findViewById(R.id.container_charts);
        containerSwitches = findViewById(R.id.container_switches);

        TextView title = findViewById(R.id.text_title);
        // The hidden settings entry (§13.3): long press on the title.
        title.setOnLongClickListener(new View.OnLongClickListener() {
            @Override
            public boolean onLongClick(View v) {
                startActivity(new Intent(DashboardActivity.this,
                        SettingsActivity.class));
                return true;
            }
        });
        findViewById(R.id.btn_stats).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startActivity(new Intent(DashboardActivity.this,
                        StatisticsActivity.class));
            }
        });
        findViewById(R.id.btn_switches).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startActivity(new Intent(DashboardActivity.this,
                        SwitchHistoryActivity.class));
            }
        });
        findViewById(R.id.btn_models).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startActivity(new Intent(DashboardActivity.this,
                        ModelListActivity.class));
            }
        });
        findViewById(R.id.btn_all_switches).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startActivity(new Intent(DashboardActivity.this,
                        SwitchHistoryActivity.class));
            }
        });

        windowButtons = new Button[]{
                findViewById(R.id.btn_win_60), findViewById(R.id.btn_win_300),
                findViewById(R.id.btn_win_900), findViewById(R.id.btn_win_3600),
        };
        for (int i = 0; i < windowButtons.length; i++) {
            final int index = i;
            windowButtons[i].setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    selectWindow(index);
                }
            });
        }

        // The shared gateway chart: one tok/s series per gateway (§13.4).
        gatewayEngine = new ChartEngine();
        gatewayChart = new ChartView(this);
        gatewayChart.setEngine(gatewayEngine);
        gatewayChart.setTitle(getString(R.string.chart_gateway_title));
        gatewayChart.setEmptyText(getString(R.string.empty_no_data));
        containerCharts.addView(chartCard(gatewayChart));

        selectedWindow = windowIndexOf(
                SettingsActivity.Store.chartWindowSeconds(this));
        applyWindow(WINDOW_OPTIONS[selectedWindow]);
    }

    @Override
    protected void onResume() {
        super.onResume();
        startFeed();
        setChartsLiveVisible(true);
    }

    @Override
    protected void onPause() {
        setChartsLiveVisible(false);
        stopFeed();
        super.onPause();
    }

    // ---- the live feed ----------------------------------------------------------

    private void startFeed() {
        if (feedRunning) {
            return;
        }
        try {
            client = SettingsActivity.Store.newClient(this);
        } catch (TokenStore.TokenStoreException | ApiClient.ApiClientException e) {
            client = null;
        }
        if (client == null) {
            textStatus.setText(R.string.err_no_token);
            return;
        }
        profiles = new Profiles();
        profiles.setMode(SettingsActivity.Store.profileMode(this),
                SystemClock.elapsedRealtime());
        lastProfileKind = kindOf(profiles.activeProfile());
        feedRunning = true;
        seedHistory();
        startSse();
        startPoller();
        updateStatusLine();
    }

    private void stopFeed() {
        feedRunning = false;
        SseClient stopping = sse;
        sse = null;
        if (stopping != null) {
            stopping.stop();
        }
    }

    private void startSse() {
        sse = new SseClient(new SseClient.StreamOpener() {
            @Override
            public InputStream open() throws Exception {
                // The opener reads the CURRENT profile on every (re)open,
                // so a profile switch plus restart reopens on the new leg.
                return client.openEventStream(kindOf(profiles.activeProfile()));
            }
        }, new SseClient.Listener() {
            @Override
            public void onPoint(final SnapshotParser.Point point) {
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        ingestPoint(point);
                    }
                });
            }

            @Override
            public void onStatus(final SnapshotParser.StatusEvent event) {
                // Health transitions: the status colors refresh on the next
                // state poll; nothing to chart here (§13.3).
            }

            @Override
            public void onToolcall(final SnapshotParser.ToolcallEvent event) {
                // The toolcall log feeds the statistics tables; it is
                // thread-safe and needs no main-thread hop.
                ToolcallLog.add(event);
            }

            @Override
            public void onReseed() {
                // §13.4: on (re)connect the seed is re-read from history.
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        sseConnected = true;
                        lastError = null;
                        seedHistory();
                        updateStatusLine();
                    }
                });
            }

            @Override
            public void onStopped(Throwable error) {
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        sseConnected = false;
                        updateStatusLine();
                    }
                });
            }
        });
        sse.start();
    }

    private void startPoller() {
        pollThread = new Thread(new Runnable() {
            @Override
            public void run() {
                long interval = SettingsActivity.Store.pollMs(
                        DashboardActivity.this);
                while (feedRunning) {
                    try {
                        Thread.sleep(interval);
                    } catch (InterruptedException e) {
                        break;
                    }
                    if (!feedRunning) {
                        break;
                    }
                    pollOnce();
                }
            }
        }, "monitor-state-poll");
        pollThread.setDaemon(true);
        pollThread.start();
    }

    /** One poll cycle: state fetch + the §11.7 fallback state machine. */
    private void pollOnce() {
        ApiClient.ProfileKind kind = kindOf(profiles.activeProfile());
        long now = SystemClock.elapsedRealtime();
        try {
            String json = client.getState(kind);
            profiles.reportSuccess();
            final SnapshotParser.State state = SnapshotParser.parseState(json);
            main.post(new Runnable() {
                @Override
                public void run() {
                    lastError = null;
                    renderState(state);
                    updateStatusLine();
                }
            });
        } catch (ApiClient.ApiException e) {
            if (e.statusCode >= 500) {
                profiles.reportServerError(now);
            }
            rememberError(e.getMessage());
        } catch (Exception e) {
            profiles.reportTransportError(now);
            rememberError(e.getMessage());
        }
        // §11.7: the 60 s background probe of DIRECT while on RELAY.
        if (profiles.probeDue(now)) {
            probeDirect();
        }
        // A profile switch (from the failure reporting above or from the
        // probe) restarts the SSE leg on the new profile. Checked after
        // the probe so one detection covers every transition.
        ApiClient.ProfileKind current = kindOf(profiles.activeProfile());
        if (current != lastProfileKind) {
            lastProfileKind = current;
            main.post(new Runnable() {
                @Override
                public void run() {
                    restartSse();
                    updateStatusLine();
                }
            });
        }
    }

    private void probeDirect() {
        long now = SystemClock.elapsedRealtime();
        boolean reachable;
        try {
            client.getState(ApiClient.ProfileKind.DIRECT);
            reachable = true;
        } catch (Exception e) {
            reachable = false;
        }
        // The switch-back (if any) is picked up by the profile-change
        // check of the calling poll cycle.
        profiles.reportProbeResult(reachable, now);
    }

    private void restartSse() {
        SseClient old = sse;
        sse = null;
        if (old != null) {
            old.stop();
        }
        if (feedRunning) {
            startSse();
            seedHistory();
        }
    }

    private void rememberError(final String message) {
        main.post(new Runnable() {
            @Override
            public void run() {
                lastError = message;
                updateStatusLine();
            }
        });
    }

    private void updateStatusLine() {
        if (!feedRunning || client == null) {
            textStatus.setText(R.string.err_no_token);
            return;
        }
        StringBuilder sb = new StringBuilder();
        sb.append(getString(R.string.status_line,
                profiles.activeProfile() == Profiles.Profile.DIRECT
                        ? getString(R.string.profile_direct)
                        : getString(R.string.profile_relay),
                modeLabel(profiles.mode()),
                sseConnected ? getString(R.string.status_live)
                        : getString(R.string.status_poll_fallback)));
        if (lastError != null) {
            sb.append(" · ").append(getString(R.string.transport_error, lastError));
        }
        textStatus.setText(sb.toString());
    }

    private String modeLabel(Profiles.Mode mode) {
        if (mode == Profiles.Mode.DIRECT) {
            return getString(R.string.mode_direct);
        }
        if (mode == Profiles.Mode.RELAY) {
            return getString(R.string.mode_relay);
        }
        return getString(R.string.mode_auto);
    }

    // ---- history seeding ------------------------------------------------------------

    private void seedHistory() {
        if (client == null || profiles == null) {
            return;
        }
        synchronized (seedLock) {
            if (seeding) {
                return; // one seed at a time; the latest wins
            }
            seeding = true;
        }
        final ApiClient.ProfileKind kind = kindOf(profiles.activeProfile());
        final int window = (int) gatewayEngine.windowSeconds();
        final ApiClient apiClient = client;
        Thread worker = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    String json = apiClient.getHistory(kind, window);
                    final SnapshotParser.Point[] points =
                            SnapshotParser.parseHistory(json);
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            seedCharts(points);
                        }
                    });
                } catch (Exception e) {
                    // A failed seed is not fatal: SSE points and the state
                    // poll keep the dashboard alive (§12.2 degradation).
                } finally {
                    synchronized (seedLock) {
                        seeding = false;
                    }
                }
            }
        }, "history-seed");
        worker.setDaemon(true);
        worker.start();
    }

    private void seedCharts(SnapshotParser.Point[] points) {
        gatewayEngine.clearAll();
        for (ModelChart chart : modelCharts.values()) {
            chart.engine.clearAll();
        }
        if (points == null) {
            return;
        }
        for (SnapshotParser.Point point : points) {
            ingestPoint(point);
        }
    }

    /** Fan one ring point out to the charts that carry its series. */
    private void ingestPoint(SnapshotParser.Point point) {
        if (point == null) {
            return;
        }
        if (point.gateways != null) {
            for (SnapshotParser.GatewayPoint gp : point.gateways) {
                Integer index = gatewaySeriesIndex(gp.id);
                if (index != null) {
                    gatewayEngine.addPoint(index, point.ts, gp.tokS);
                }
            }
        }
        if (point.models != null) {
            for (SnapshotParser.ModelPoint mp : point.models) {
                ModelChart chart = modelCharts.get(mp.id);
                if (chart != null) {
                    chart.engine.addPoint(0, point.ts, mp.tokSagg);
                    chart.engine.addPoint(1, point.ts, mp.inflight);
                }
            }
        }
    }

    private Integer gatewaySeriesIndex(String gatewayId) {
        if (gatewayId == null) {
            return null;
        }
        Integer existing = gatewaySeries.get(gatewayId);
        if (existing != null) {
            return existing;
        }
        if (gatewayEngine.seriesCount() >= MAX_GATEWAY_SERIES) {
            return null;
        }
        int index = gatewayEngine.addSeries(
                palette[gatewayEngine.seriesCount() % palette.length],
                gatewayId, false, 0.0, 0);
        gatewaySeries.put(gatewayId, index);
        return index;
    }

    // ---- state rendering -------------------------------------------------------------

    private void renderState(SnapshotParser.State state) {
        renderGateways(state.gateways);
        renderModels(state.models);
        renderRoutes(state.routes);
        renderSwitches(state.switches);
        updateModelCharts(state.models);
    }

    private void renderGateways(SnapshotParser.Gateway[] gateways) {
        containerGateways.removeAllViews();
        if (gateways == null || gateways.length == 0) {
            containerGateways.addView(emptyLabel(R.string.empty_no_gateways));
            return;
        }
        for (SnapshotParser.Gateway gw : gateways) {
            containerGateways.addView(gatewayCard(gw));
        }
    }

    private View gatewayCard(final SnapshotParser.Gateway gw) {
        LinearLayout card = cardLayout();
        int pad = getResources().getDimensionPixelSize(R.dimen.card_padding);
        card.setPadding(pad, pad, pad, pad);

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        TextView name = new TextView(this);
        name.setText(gw.name == null ? gw.id : gw.name);
        name.setTextSize(15.0f);
        name.setTypeface(Fonts.bold());
        name.setLayoutParams(new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1.0f));
        head.addView(name);
        if (gw.paid) {
            head.addView(badge(R.string.badge_paid, true));
        }
        if (gw.external) {
            head.addView(badge(R.string.badge_external, false));
        }
        card.addView(head);

        TextView status = new TextView(this);
        status.setText(statusLabel(gw.status));
        status.setTextSize(12.0f);
        status.setTypeface(Fonts.regular());
        status.setTextColor(Themes.statusColor(this, gw.status));
        card.addView(status);

        TextView stats = new TextView(this);
        stats.setText(getString(R.string.gw_stats_line,
                Format.count(gw.inflight), Format.rate(gw.tokS),
                Format.ms(gw.ttftMs)));
        stats.setTextSize(13.0f);
        stats.setTypeface(Fonts.regular());
        stats.setTextColor(Themes.themeAttr(this, android.R.attr.textColorSecondary));
        card.addView(stats);
        return card;
    }

    private void renderModels(SnapshotParser.Model[] models) {
        containerModels.removeAllViews();
        if (models == null || models.length == 0) {
            containerModels.addView(emptyLabel(R.string.empty_no_models));
            return;
        }
        for (SnapshotParser.Model model : models) {
            containerModels.addView(modelCard(model));
        }
    }

    private View modelCard(SnapshotParser.Model model) {
        LinearLayout card = cardLayout();
        int pad = getResources().getDimensionPixelSize(R.dimen.card_padding);
        card.setPadding(pad, pad, pad, pad);

        TextView id = new TextView(this);
        id.setText(model.id == null ? Format.N_A : model.id);
        id.setTextSize(14.0f);
        id.setTypeface(Fonts.bold());
        card.addView(id);

        TextView status = new TextView(this);
        status.setText(getString(R.string.model_status_line,
                model.gateway == null ? Format.N_A : model.gateway,
                statusLabel(model.status)));
        status.setTextSize(12.0f);
        status.setTypeface(Fonts.regular());
        status.setTextColor(Themes.statusColor(this, model.status));
        card.addView(status);

        TextView load = new TextView(this);
        load.setText(getString(R.string.model_load_line,
                String.valueOf(model.inflight),
                String.valueOf(model.activeSessions),
                Format.rate(model.tokSagg)));
        load.setTextSize(12.0f);
        load.setTypeface(Fonts.regular());
        load.setTextColor(Themes.themeAttr(this, android.R.attr.textColorSecondary));
        card.addView(load);

        // Models inactive within the window are dimmed (§12.1).
        boolean active = model.inflight > 0 || model.activeSessions > 0
                || model.tokSagg > 0.0;
        card.setAlpha(active ? 1.0f : 0.5f);
        return card;
    }

    private void renderRoutes(SnapshotParser.Route[] routes) {
        containerRoutes.removeAllViews();
        if (routes == null || routes.length == 0) {
            containerRoutes.addView(emptyLabel(R.string.empty_none));
            return;
        }
        for (SnapshotParser.Route route : routes) {
            containerRoutes.addView(simpleCard(getString(R.string.route_line,
                    route.alias == null ? "" : route.alias,
                    route.gateway == null ? Format.N_A : route.gateway,
                    route.model == null ? Format.N_A : route.model,
                    route.reason == null ? "" : route.reason), 13.0f));
        }
    }

    private void renderSwitches(SnapshotParser.Switch[] switches) {
        containerSwitches.removeAllViews();
        if (switches == null || switches.length == 0) {
            containerSwitches.addView(emptyLabel(R.string.empty_no_switches));
            return;
        }
        int from = Math.max(0, switches.length - RECENT_SWITCHES);
        for (int i = from; i < switches.length; i++) {
            SnapshotParser.Switch sw = switches[i];
            String fromId = sw.from == null || sw.from.isEmpty()
                    ? getString(R.string.first_switch) : sw.from;
            containerSwitches.addView(simpleCard(getString(R.string.switch_line,
                    sw.ts == null ? "" : sw.ts,
                    sw.alias == null ? "" : sw.alias,
                    getString(R.string.switch_route, fromId,
                            sw.to == null ? Format.N_A : sw.to),
                    sw.reason == null ? "" : sw.reason), 12.0f));
        }
    }

    // ---- model charts -------------------------------------------------------------------

    private void updateModelCharts(SnapshotParser.Model[] models) {
        java.util.HashSet<String> active = new java.util.HashSet<String>();
        StringBuilder key = new StringBuilder();
        if (models != null) {
            for (SnapshotParser.Model model : models) {
                if (model.inflight > 0 || model.activeSessions > 0
                        || model.tokSagg > 0.0) {
                    active.add(model.id);
                    key.append(model.id).append('\n');
                }
            }
        }
        if (key.toString().equals(activeModelKey)) {
            return;
        }
        activeModelKey = key.toString();

        // Drop the charts of models that went inactive.
        Iterator<Map.Entry<String, ModelChart>> it = modelCharts.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, ModelChart> entry = it.next();
            if (!active.contains(entry.getKey())) {
                containerCharts.removeView(entry.getValue().card);
                it.remove();
            }
        }
        // Add the charts of newly active models.
        if (models != null) {
            for (SnapshotParser.Model model : models) {
                if (!active.contains(model.id) || modelCharts.containsKey(model.id)) {
                    continue;
                }
                ModelChart chart = new ModelChart(model.id);
                modelCharts.put(model.id, chart);
                containerCharts.addView(chart.card);
                chart.view.setLiveVisible(feedRunning);
            }
        }
    }

    /** One per active model: tok_s_agg on y1 + in-flight (heat) on y2. */
    private final class ModelChart {
        final ChartEngine engine = new ChartEngine();
        final ChartView view;
        final LinearLayout card;

        ModelChart(String modelId) {
            engine.addSeries(palette[1], modelId, false, 0.0, 0);
            engine.addSeries(palette[2], getString(R.string.series_inflight),
                    true, INFLIGHT_HEAT_REF, 1);
            engine.setWindowSeconds(WINDOW_OPTIONS[selectedWindow]);
            view = new ChartView(DashboardActivity.this);
            view.setEngine(engine);
            view.setEmptyText(getString(R.string.empty_no_data));
            view.setTitle(getString(R.string.chart_model_title, modelId));
            card = chartCard(view);
        }
    }

    // ---- chart windows ---------------------------------------------------------------------

    private int windowIndexOf(int seconds) {
        for (int i = 0; i < WINDOW_OPTIONS.length; i++) {
            if (WINDOW_OPTIONS[i] == seconds) {
                return i;
            }
        }
        return 1; // default 5 minutes
    }

    private void selectWindow(int index) {
        if (index == selectedWindow) {
            return;
        }
        selectedWindow = index;
        int seconds = WINDOW_OPTIONS[index];
        SettingsActivity.Store.setChartWindowSeconds(this, seconds);
        applyWindow(seconds);
        // Re-seed with the new window (§13.4: windows are switchable).
        seedHistory();
    }

    private void applyWindow(int seconds) {
        for (int i = 0; i < windowButtons.length; i++) {
            windowButtons[i].setAlpha(i == selectedWindow ? 1.0f : 0.5f);
        }
        gatewayEngine.setWindowSeconds(seconds);
        gatewayChart.windowChanged();
        for (ModelChart chart : modelCharts.values()) {
            chart.engine.setWindowSeconds(seconds);
            chart.view.windowChanged();
        }
    }

    private void setChartsLiveVisible(boolean visible) {
        gatewayChart.setLiveVisible(visible);
        for (ModelChart chart : modelCharts.values()) {
            chart.view.setLiveVisible(visible);
        }
    }

    // ---- small view builders -----------------------------------------------------------------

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

    private LinearLayout cardLayout() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackgroundResource(Themes.cardBg(this));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = getResources().getDimensionPixelSize(R.dimen.card_gap);
        card.setLayoutParams(lp);
        return card;
    }

    private View badge(int textRes, boolean paid) {
        TextView view = new TextView(this);
        view.setText(textRes);
        view.setTextSize(10.0f);
        view.setTypeface(Fonts.regular());
        // The chip recipe: tint background drawable + hue ink (per theme).
        view.setTextColor(Themes.color(this, Themes.badgeInk(this, paid)));
        view.setBackgroundResource(paid
                ? R.drawable.badge_paid_bg : R.drawable.badge_external_bg);
        int padH = getResources().getDimensionPixelSize(R.dimen.badge_padding_h);
        int padV = getResources().getDimensionPixelSize(R.dimen.badge_padding_v);
        view.setPadding(padH, padV, padH, padV);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = getResources().getDimensionPixelSize(R.dimen.card_gap);
        view.setLayoutParams(lp);
        return view;
    }

    private TextView emptyLabel(int textRes) {
        TextView view = new TextView(this);
        view.setText(textRes);
        view.setTextSize(13.0f);
        view.setTypeface(Fonts.regular());
        view.setTextColor(Themes.themeAttr(this, android.R.attr.textColorSecondary));
        int pad = getResources().getDimensionPixelSize(R.dimen.card_padding);
        view.setPadding(pad, pad, pad, pad);
        return view;
    }

    private View simpleCard(String text, float textSizeSp) {
        LinearLayout card = cardLayout();
        int pad = getResources().getDimensionPixelSize(R.dimen.card_padding);
        card.setPadding(pad, pad, pad, pad);
        TextView view = new TextView(this);
        view.setText(text);
        view.setTextSize(textSizeSp);
        view.setTypeface(Fonts.regular());
        card.addView(view);
        return card;
    }

    private LinearLayout chartCard(ChartView chart) {
        LinearLayout card = cardLayout();
        int pad = getResources().getDimensionPixelSize(R.dimen.card_padding);
        card.setPadding(pad, pad, pad, pad);
        chart.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));
        card.addView(chart);
        return card;
    }

    private static ApiClient.ProfileKind kindOf(Profiles.Profile profile) {
        return profile == Profiles.Profile.DIRECT
                ? ApiClient.ProfileKind.DIRECT : ApiClient.ProfileKind.RELAY;
    }

    // ---- the session toolcall log ---------------------------------------------------------

    /**
     * The bounded log of SSE toolcall events observed during this app
     * session. The monitor contract streams tool calls over SSE but has
     * no toolcall history endpoint, so the statistics screen aggregates
     * what the session observed (interpretation in the batch report).
     * Thread-safe: the SSE client thread adds, the UI thread snapshots.
     */
    public static final class ToolcallLog {
        private static final int CAPACITY = 500;
        private static final SnapshotParser.ToolcallEvent[] ENTRIES =
                new SnapshotParser.ToolcallEvent[CAPACITY];
        private static int head;
        private static int count;

        private ToolcallLog() {
        }

        public static synchronized void add(SnapshotParser.ToolcallEvent event) {
            if (event == null) {
                return;
            }
            ENTRIES[head] = event;
            head = head + 1 == CAPACITY ? 0 : head + 1;
            count = count < CAPACITY ? count + 1 : CAPACITY;
        }

        public static synchronized int size() {
            return count;
        }

        /** A snapshot copy, oldest first. */
        public static synchronized SnapshotParser.ToolcallEvent[] snapshot() {
            SnapshotParser.ToolcallEvent[] out = new SnapshotParser.ToolcallEvent[count];
            int start = (head - count + CAPACITY) % CAPACITY;
            for (int i = 0; i < count; i++) {
                out[i] = ENTRIES[(start + i) % CAPACITY];
            }
            return out;
        }
    }
}
