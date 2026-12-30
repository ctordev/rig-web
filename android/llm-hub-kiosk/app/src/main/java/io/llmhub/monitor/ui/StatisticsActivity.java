package io.llmhub.monitor.ui;

import android.app.Activity;
import android.content.Context;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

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
 */
public final class StatisticsActivity extends Activity {

    /** The three windows of §13.3 (today is computed: midnight to now). */
    private static final int WINDOW_WEEK = 7 * 86400;
    private static final int WINDOW_MONTH = 30 * 86400;

    private final Handler main = new Handler(Looper.getMainLooper());

    private ChartEngine gatewayEngine;
    private ChartView gatewayChart;
    private ChartEngine modelEngine;
    private ChartView modelChart;
    private final HashMap<String, Integer> gatewaySeries = new HashMap<String, Integer>();
    private final HashMap<String, Integer> modelSeries = new HashMap<String, Integer>();
    private int[] palette = new int[0];

    private LinearLayout containerTotals;
    private LinearLayout containerGwTable;
    private LinearLayout containerModelTable;
    private LinearLayout containerClassTable;
    private LinearLayout containerToolTable;
    private LinearLayout containerCost;
    private TextView emptyText;
    private Button[] windowButtons;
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
        setContentView(R.layout.activity_statistics);
        Fonts.apply(findViewById(android.R.id.content));

        palette = Themes.seriesPalette(this);

        containerTotals = findViewById(R.id.container_totals);
        containerGwTable = findViewById(R.id.container_gw_table);
        containerModelTable = findViewById(R.id.container_model_table);
        containerClassTable = findViewById(R.id.container_class_table);
        containerToolTable = findViewById(R.id.container_tool_table);
        containerCost = findViewById(R.id.container_cost);
        emptyText = findViewById(R.id.empty_text);

        gatewayEngine = new ChartEngine();
        gatewayChart = findViewById(R.id.chart_gateways);
        gatewayChart.setEngine(gatewayEngine);
        gatewayChart.setTitle(getString(R.string.chart_gateway_title));
        gatewayChart.setEmptyText(getString(R.string.empty_no_data));

        modelEngine = new ChartEngine();
        modelChart = findViewById(R.id.chart_models);
        modelChart.setEngine(modelEngine);
        modelChart.setTitle(getString(R.string.chart_models_title));
        modelChart.setEmptyText(getString(R.string.empty_no_data));

        windowButtons = new Button[]{
                findViewById(R.id.btn_win_today),
                findViewById(R.id.btn_win_week),
                findViewById(R.id.btn_win_month),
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
        findViewById(R.id.btn_refresh).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                load();
            }
        });
        applyWindowHighlight();
    }

    @Override
    protected void onResume() {
        super.onResume();
        load();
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
        applyWindowHighlight();
        load();
    }

    private void applyWindowHighlight() {
        for (int i = 0; i < windowButtons.length; i++) {
            windowButtons[i].setAlpha(i == selectedWindow ? 1.0f : 0.5f);
        }
    }

    // ---- loading --------------------------------------------------------------------

    private void load() {
        if (loading) {
            return;
        }
        loading = true;
        emptyText.setVisibility(View.VISIBLE);
        emptyText.setText(R.string.loading);
        final ApiClient.ProfileKind kind = activeKind();
        if (kind == null) {
            loading = false;
            emptyText.setText(R.string.err_no_token);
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
                emptyText.setVisibility(View.VISIBLE);
                emptyText.setText(resId);
            }
        });
    }

    // ---- rendering --------------------------------------------------------------------

    private void render(SnapshotParser.State state,
                        SnapshotParser.Point[] points, int windowS) {
        emptyText.setVisibility(View.GONE);
        renderTotals(state.statsBrief, state.gateways);
        renderGwTable(state.gateways);
        renderModelTable(state.models);
        renderToolTables();
        renderCost(state.statsBrief, state.gateways);
        renderCharts(state, points, windowS);
    }

    private void renderTotals(SnapshotParser.StatsBrief brief,
                              SnapshotParser.Gateway[] gateways) {
        containerTotals.removeAllViews();
        if (brief == null) {
            containerTotals.addView(row(getString(R.string.empty_no_data), 13.0f));
            return;
        }
        containerTotals.addView(row(getString(R.string.totals_requests,
                Format.count(brief.requestsToday)), 13.0f));
        containerTotals.addView(row(getString(R.string.totals_tokens,
                Format.count(brief.tokensToday)), 13.0f));
        containerTotals.addView(row(getString(R.string.totals_errors,
                Format.count(brief.errorsToday)), 13.0f));
        containerTotals.addView(row(getString(R.string.totals_external,
                Format.percent(brief.externalSharePct)), 13.0f));
        containerTotals.addView(row(getString(R.string.totals_today_note), 11.0f));
    }

    private void renderGwTable(SnapshotParser.Gateway[] gateways) {
        containerGwTable.removeAllViews();
        containerGwTable.addView(row(getString(R.string.table_header_gateway), 12.0f));
        if (gateways == null || gateways.length == 0) {
            containerGwTable.addView(row(getString(R.string.empty_no_gateways), 12.0f));
            return;
        }
        for (SnapshotParser.Gateway gw : gateways) {
            String flags = (gw.paid ? getString(R.string.badge_paid) : "")
                    + (gw.external
                            ? (gw.paid ? " · " : "") + getString(R.string.badge_external)
                            : "");
            containerGwTable.addView(row(getString(R.string.table_gw_row,
                    gw.id == null ? Format.N_A : gw.id,
                    statusLabel(gw.status),
                    String.valueOf(gw.inflight),
                    Format.rate(gw.tokS),
                    Format.ms(gw.ttftMs),
                    flags), 12.0f));
        }
    }

    private void renderModelTable(SnapshotParser.Model[] models) {
        containerModelTable.removeAllViews();
        containerModelTable.addView(row(getString(R.string.table_header_model), 12.0f));
        if (models == null || models.length == 0) {
            containerModelTable.addView(row(getString(R.string.empty_no_models), 12.0f));
            return;
        }
        for (SnapshotParser.Model model : models) {
            containerModelTable.addView(row(getString(R.string.table_model_row,
                    model.id == null ? Format.N_A : model.id,
                    model.gateway == null ? Format.N_A : model.gateway,
                    statusLabel(model.status),
                    String.valueOf(model.inflight),
                    String.valueOf(model.activeSessions),
                    Format.rate(model.tokSagg)), 12.0f));
        }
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
        containerClassTable.removeAllViews();
        containerClassTable.addView(row(getString(R.string.table_header_class), 12.0f));
        if (byClass.isEmpty()) {
            containerClassTable.addView(row(getString(R.string.tools_no_events), 12.0f));
        } else {
            for (HashMap.Entry<String, int[]> entry : byClass.entrySet()) {
                containerClassTable.addView(row(getString(R.string.table_count_row,
                        entry.getKey(), String.valueOf(entry.getValue()[0]),
                        String.valueOf(entry.getValue()[1])), 12.0f));
            }
        }
        containerToolTable.removeAllViews();
        containerToolTable.addView(row(getString(R.string.table_header_tool), 12.0f));
        if (byTool.isEmpty()) {
            containerToolTable.addView(row(getString(R.string.tools_no_events), 12.0f));
        } else {
            for (HashMap.Entry<String, int[]> entry : byTool.entrySet()) {
                containerToolTable.addView(row(getString(R.string.table_count_row,
                        entry.getKey(), String.valueOf(entry.getValue()[0]),
                        String.valueOf(entry.getValue()[1])), 12.0f));
            }
        }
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
        containerCost.removeAllViews();
        int paidCount = 0;
        if (gateways != null) {
            for (SnapshotParser.Gateway gw : gateways) {
                if (gw.paid) {
                    paidCount++;
                }
            }
        }
        containerCost.addView(row(getString(R.string.cost_line,
                brief == null ? Format.N_A : Format.percent(brief.externalSharePct),
                String.valueOf(paidCount)), 13.0f));
        // The monitor contract carries no price data: say so in the UI
        // instead of inventing numbers (interpretation in the report).
        containerCost.addView(row(getString(R.string.cost_note), 11.0f));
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
        if (engine.seriesCount() >= palette.length) {
            return null;
        }
        int index = engine.addSeries(palette[engine.seriesCount() % palette.length],
                id, false, 0.0, 0);
        registry.put(id, index);
        return index;
    }

    // ---- small builders ------------------------------------------------------------------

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

    private View row(String text, float textSizeSp) {
        TextView view = new TextView(this);
        view.setText(text);
        view.setTextSize(textSizeSp);
        view.setTypeface(Fonts.regular());
        int pad = getResources().getDimensionPixelSize(R.dimen.row_padding_v);
        view.setPadding(0, pad, 0, pad);
        return view;
    }

    private ApiClient.ProfileKind activeKind() {
        if (!SettingsActivity.Store.hasToken(this)) {
            return null;
        }
        return SettingsActivity.Store.directOrigin(this) != null
                ? ApiClient.ProfileKind.DIRECT : ApiClient.ProfileKind.RELAY;
    }
}
