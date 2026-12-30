package io.llmhub.monitor.ui;

import android.app.Activity;
import android.content.Context;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.widget.LinearLayout;
import android.widget.ScrollView;

import java.util.Calendar;
import java.util.HashMap;
import java.util.TimeZone;

import io.llmhub.monitor.R;
import io.llmhub.monitor.net.ApiClient;
import io.llmhub.monitor.net.SnapshotParser;
import io.llmhub.monitor.tools.Format;
import org.rigweb.android.common.ChartEngine;

/**
 * The statistics screen (plan §13.3): windows (today/week/month),
 * totals, charts, tables by model/gateway/agent class, tools
 * (calls/blocks), errors and cost (paid and external separately).
 *
 * <p>Scope of the monitor contract (docs/API.md is the only contract of
 * this app): the totals come from {@code stats_brief} of
 * {@code /api/monitor/state} (the current local day), the charts from
 * {@code /api/monitor/history} over the selected window (the ring is
 * server-bounded), and the agent-class and tool tables aggregate the SSE
 * toolcall events this session observed ({@link DashboardActivity.ToolcallLog}
 * — the contract has no toolcall history endpoint). A per-window cost
 * breakdown is not part of the monitor contract; the cost card shows the
 * external share and the paid-gateway count and says so (interpretation
 * in the batch report).</p>
 *
 * <p>R2 phase 2 (Q35/Q39): the screen is one custom-canvas view
 * ({@link StatisticsView}) in a ScrollView — the widget layout is gone
 * (res/layout/ deleted with the port). The charts stay ChartView
 * children of the canvas view (§13.4 mechanics unchanged).</p>
 */
public final class StatisticsActivity extends Activity
        implements StatisticsView.Listener {

    /** The three windows of §13.3 (today is computed: midnight to now). */
    private static final int WINDOW_WEEK = 7 * 86400;
    private static final int WINDOW_MONTH = 30 * 86400;
    /** The ring capacity of both statistics engines: the server history
     *  ring holds 4500 points (hub usage ring), so the capacity keeps a
     *  margin over the server retention — a smaller capacity would let
     *  the ring's overwrite-oldest add silently evict the oldest seeded
     *  points of a full history answer. */
    private static final int CHART_CAPACITY = 4800;

    private final Handler main = new Handler(Looper.getMainLooper());

    private ChartEngine gatewayEngine;
    private ChartView gatewayChart;
    private ChartEngine modelEngine;
    private ChartView modelChart;
    private final HashMap<String, Integer> gatewaySeries = new HashMap<String, Integer>();
    private final HashMap<String, Integer> modelSeries = new HashMap<String, Integer>();
    private int[] palette = new int[0];

    private StatisticsView listView;
    private int selectedWindow = 0;
    private volatile boolean loading;

    @Override
    protected void attachBaseContext(Context base) {
        super.attachBaseContext(Strings.wrapLocale(base));
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        Themes.apply(this);
        super.onCreate(savedInstanceState);

        palette = Themes.seriesPalette(this);

        listView = new StatisticsView(this, new Palette(this));
        listView.setListener(this);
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

        gatewayEngine = new ChartEngine(CHART_CAPACITY);
        gatewayChart = new ChartView(this);
        gatewayChart.setEngine(gatewayEngine);
        gatewayChart.setTitle(getString(R.string.chart_gateway_title));
        gatewayChart.setEmptyText(getString(R.string.empty_no_data));
        listView.addChart(gatewayChart);

        modelEngine = new ChartEngine(CHART_CAPACITY);
        modelChart = new ChartView(this);
        modelChart.setEngine(modelEngine);
        modelChart.setTitle(getString(R.string.chart_models_title));
        modelChart.setEmptyText(getString(R.string.empty_no_data));
        listView.addChart(modelChart);

        listView.setSelectedWindow(selectedWindow);
    }

    @Override
    protected void onResume() {
        super.onResume();
        load();
    }

    // ---- the canvas screen's callbacks ---------------------------------------------

    @Override
    public void onRefresh() {
        load();
    }

    @Override
    public void onWindow(int index) {
        selectWindow(index);
    }

    // ---- windows ------------------------------------------------------------------

    private int windowSeconds(int index) {
        if (index == 0) {
            Calendar now = Calendar.getInstance(TimeZone.getDefault());
            int secondOfDay = now.get(Calendar.HOUR_OF_DAY) * 3600
                    + now.get(Calendar.MINUTE) * 60 + now.get(Calendar.SECOND);
            return Math.max(60, secondOfDay);
        }
        return index == 1 ? WINDOW_WEEK : WINDOW_MONTH;
    }

    private void selectWindow(int index) {
        if (index == selectedWindow) {
            return;
        }
        selectedWindow = index;
        listView.setSelectedWindow(selectedWindow);
        load();
    }

    // ---- loading --------------------------------------------------------------------

    private void load() {
        if (loading) {
            return;
        }
        loading = true;
        listView.setEmptyText(getString(R.string.loading));
        final ApiClient.ProfileKind kind = activeKind();
        if (kind == null) {
            loading = false;
            listView.setEmptyText(getString(R.string.err_no_token));
            return;
        }
        final int windowS = windowSeconds(selectedWindow);
        Thread worker = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    ApiClient client = SettingsActivity.Store.newClient(
                            StatisticsActivity.this);
                    if (client == null) {
                        postError(R.string.err_no_token);
                        return;
                    }
                    String stateJson = client.getState(kind);
                    final SnapshotParser.State state =
                            SnapshotParser.parseState(stateJson);
                    String historyJson;
                    try {
                        historyJson = client.getHistory(kind, windowS);
                    } catch (Exception e) {
                        historyJson = null; // the charts stay empty, the tables load
                    }
                    final SnapshotParser.Point[] points = historyJson == null
                            ? null : SnapshotParser.parseHistory(historyJson);
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            loading = false;
                            render(state, points, windowS);
                        }
                    });
                } catch (Exception e) {
                    postError(R.string.transport_error_generic);
                }
            }
        }, "statistics-load");
        worker.setDaemon(true);
        worker.start();
    }

    private void postError(final int resId) {
        main.post(new Runnable() {
            @Override
            public void run() {
                loading = false;
                listView.setEmptyText(getString(resId));
            }
        });
    }

    // ---- rendering --------------------------------------------------------------------

    private void render(SnapshotParser.State state,
                        SnapshotParser.Point[] points, int windowS) {
        listView.setEmptyText(null);
        renderTotals(state.statsBrief, state.gateways);
        renderGwTable(state.gateways);
        renderModelTable(state.models);
        renderToolTables();
        renderCost(state.statsBrief, state.gateways);
        renderCharts(state, points, windowS);
    }

    private void renderTotals(SnapshotParser.StatsBrief brief,
                              SnapshotParser.Gateway[] gateways) {
        if (brief == null) {
            listView.setTotals(new String[]{getString(R.string.empty_no_data)});
            return;
        }
        listView.setTotals(new String[]{
                getString(R.string.totals_requests,
                        Format.count(brief.requestsToday)),
                getString(R.string.totals_tokens,
                        Format.count(brief.tokensToday)),
                getString(R.string.totals_errors,
                        Format.count(brief.errorsToday)),
                getString(R.string.totals_external,
                        Format.percent(brief.externalSharePct)),
                getString(R.string.totals_today_note),
        });
    }

    private void renderGwTable(SnapshotParser.Gateway[] gateways) {
        String[] rows = new String[(gateways == null ? 0 : gateways.length)
                + 1];
        rows[0] = getString(R.string.table_header_gateway);
        if (gateways == null || gateways.length == 0) {
            rows[1] = getString(R.string.empty_no_gateways);
            listView.setGwTable(rows);
            return;
        }
        for (int i = 0; i < gateways.length; i++) {
            SnapshotParser.Gateway gw = gateways[i];
            String flags = (gw.paid ? getString(R.string.badge_paid) : "")
                    + (gw.external
                            ? (gw.paid ? " · " : "") + getString(R.string.badge_external)
                            : "");
            rows[i + 1] = getString(R.string.table_gw_row,
                    gw.id == null ? Format.N_A : gw.id,
                    statusLabel(gw.status),
                    String.valueOf(gw.inflight),
                    Format.rate(gw.tokS),
                    Format.ms(gw.ttftMs),
                    flags);
        }
        listView.setGwTable(rows);
    }

    private void renderModelTable(SnapshotParser.Model[] models) {
        String[] rows = new String[(models == null ? 0 : models.length) + 1];
        rows[0] = getString(R.string.table_header_model);
        if (models == null || models.length == 0) {
            rows[1] = getString(R.string.empty_no_models);
            listView.setModelTable(rows);
            return;
        }
        for (int i = 0; i < models.length; i++) {
            SnapshotParser.Model model = models[i];
            rows[i + 1] = getString(R.string.table_model_row,
                    model.id == null ? Format.N_A : model.id,
                    model.gateway == null ? Format.N_A : model.gateway,
                    statusLabel(model.status),
                    String.valueOf(model.inflight),
                    String.valueOf(model.activeSessions),
                    Format.rate(model.tokSagg));
        }
        listView.setModelTable(rows);
    }

    /**
     * The agent-class and tool tables aggregate the toolcall events this
     * session observed over SSE (the monitor contract has no toolcall
     * history endpoint — interpretation in the batch report).
     */
    private void renderToolTables() {
        SnapshotParser.ToolcallEvent[] events =
                DashboardActivity.ToolcallLog.snapshot();
        HashMap<String, int[]> byClass = new HashMap<String, int[]>();
        HashMap<String, int[]> byTool = new HashMap<String, int[]>();
        for (SnapshotParser.ToolcallEvent event : events) {
            accumulate(byClass, event.agentClass == null
                    ? getString(R.string.unknown) : event.agentClass, event.blocked);
            accumulate(byTool, event.tool == null
                    ? getString(R.string.unknown) : event.tool, event.blocked);
        }
        listView.setClassTable(countRows(getString(R.string.table_header_class),
                byClass, getString(R.string.tools_no_events)));
        listView.setToolTable(countRows(getString(R.string.table_header_tool),
                byTool, getString(R.string.tools_no_events)));
    }

    private String[] countRows(String header, HashMap<String, int[]> map,
                               String emptyText) {
        if (map.isEmpty()) {
            return new String[]{header, emptyText};
        }
        String[] rows = new String[map.size() + 1];
        rows[0] = header;
        int i = 1;
        for (HashMap.Entry<String, int[]> entry : map.entrySet()) {
            rows[i++] = getString(R.string.table_count_row,
                    entry.getKey(), String.valueOf(entry.getValue()[0]),
                    String.valueOf(entry.getValue()[1]));
        }
        return rows;
    }

    private void accumulate(HashMap<String, int[]> map, String key, boolean blocked) {
        int[] counts = map.get(key);
        if (counts == null) {
            counts = new int[2];
            map.put(key, counts);
        }
        counts[0]++;
        if (blocked) {
            counts[1]++;
        }
    }

    private void renderCost(SnapshotParser.StatsBrief brief,
                            SnapshotParser.Gateway[] gateways) {
        int paidCount = 0;
        if (gateways != null) {
            for (SnapshotParser.Gateway gw : gateways) {
                if (gw.paid) {
                    paidCount++;
                }
            }
        }
        // The monitor contract carries no price data: say so in the UI
        // instead of inventing numbers (interpretation in the report).
        listView.setCost(new String[]{
                getString(R.string.cost_line,
                        brief == null ? Format.N_A
                                : Format.percent(brief.externalSharePct),
                        String.valueOf(paidCount)),
                getString(R.string.cost_note),
        });
    }

    private void renderCharts(SnapshotParser.State state,
                              SnapshotParser.Point[] points, int windowS) {
        int window = Math.max(60, windowS);
        gatewayEngine.setWindowSeconds(window);
        modelEngine.setWindowSeconds(window);
        gatewayChart.windowChanged();
        modelChart.windowChanged();
        gatewayEngine.clearAll();
        modelEngine.clearAll();
        if (points == null) {
            return;
        }
        for (SnapshotParser.Point point : points) {
            if (point.gateways != null) {
                for (SnapshotParser.GatewayPoint gp : point.gateways) {
                    Integer index = seriesIndex(gatewaySeries, gatewayEngine, gp.id);
                    if (index != null) {
                        gatewayEngine.addPoint(index, point.ts, gp.tokS);
                    }
                }
            }
            if (point.models != null) {
                for (SnapshotParser.ModelPoint mp : point.models) {
                    Integer index = seriesIndex(modelSeries, modelEngine, mp.id);
                    if (index != null) {
                        modelEngine.addPoint(index, point.ts, mp.tokSagg);
                    }
                }
            }
        }
    }

    private Integer seriesIndex(HashMap<String, Integer> registry,
                                ChartEngine engine, String id) {
        if (id == null) {
            return null;
        }
        Integer existing = registry.get(id);
        if (existing != null) {
            return existing;
        }
        // No series cap (the owner's «never drop silently» rule): every
        // model/gateway id gets a series; the color wraps over the
        // palette. The legend of the chart skips entries that do not
        // fit the width (ChartView), so a wide hub degrades the legend,
        // never the data.
        int index = engine.addSeries(palette[engine.seriesCount() % palette.length],
                id, false, 0.0, 0);
        registry.put(id, index);
        return index;
    }

    // ---- small helpers ------------------------------------------------------------------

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
