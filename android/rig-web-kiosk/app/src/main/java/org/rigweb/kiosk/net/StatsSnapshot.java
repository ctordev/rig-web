package org.rigweb.kiosk.net;

/**
 * Immutable snapshot of GET /api/stats (contract: android/rig-web-kiosk/docs/API.md
 * «Статистика»). The usage journal aggregates of the rig: period totals,
 * per-bucket columns (tokens / cost / energy series), the per-model table
 * rows, the rolling speed windows and the price labels the money numbers
 * are computed with.
 *
 * <p>Lenient mapping (the SnapshotParser rule): every missing/null key
 * falls back to a default — numbers 0 (first_ts keeps its null: it is the
 * «the journal is empty» marker), strings null, booleans false, arrays
 * empty; {@code {}} parses into a valid empty snapshot. The degraded
 * server body carries the numbers anyway, so the UI distinguishes «the
 * list could not be read» by the client's own error reporting, not by
 * the shape.
 *
 * <p>Pure JVM (no android.* imports); parsed by
 * {@link SnapshotParser#parseStats(String)}.
 */
public final class StatsSnapshot {

    /** The period the answer belongs to: day|week|month|all|custom. */
    public final String window;
    /** Bucket width in seconds: 3600 for hourly answers, 86400 daily. */
    public final long bucketSec;
    /** Requested range [from, to) in epoch seconds (the server's clamped
     *  answer, never the echoed request). */
    public final double from;
    public final double to;
    /** Epoch of the first journal row; NULL when the journal is empty —
     *  the «нет данных — журнал пуст» state (the web's noData marker). */
    public final Double firstTs;
    /** The rig's UTC offset at answer time in seconds: bucket labels and
     *  drill-down day bounds render on the RIG's calendar, not the
     *  tablet's (the server's server_tz_offset_sec). */
    public final int tzOffsetSec;

    public final Totals totals;
    /** Per-bucket columns, oldest first (the server caps at the newest
     *  400); never null, may be empty. */
    public final Bucket[] buckets;
    /** Per-model table rows, top-12 by prompt+output; never null. */
    public final ModelRow[] byModel;
    /** Rolling last-1000-uses speed windows (window-independent); never
     *  null. Joined onto the table rows by model_raw ?? model. */
    public final SpeedRow[] speeds;
    /** The price labels the money numbers ride (label + $/M prices +
     *  ₽/$ rate + ₽/kWh tariff); never null. */
    public final Prices prices;

    public StatsSnapshot(String window, long bucketSec, double from, double to,
                         Double firstTs, int tzOffsetSec, Totals totals,
                         Bucket[] buckets, ModelRow[] byModel,
                         SpeedRow[] speeds, Prices prices) {
        this.window = window != null ? window : "week";
        this.bucketSec = bucketSec;
        this.from = from;
        this.to = to;
        this.firstTs = firstTs;
        this.tzOffsetSec = tzOffsetSec;
        this.totals = totals != null ? totals : new Totals();
        this.buckets = buckets != null ? buckets : new Bucket[0];
        this.byModel = byModel != null ? byModel : new ModelRow[0];
        this.speeds = speeds != null ? speeds : new SpeedRow[0];
        this.prices = prices != null ? prices : new Prices();
    }

    /** Period totals (the totals block). Every number 0 when absent. */
    public static final class Totals {
        public final long requests;
        public final double promptTokens;
        public final double fresh;
        public final double reused;
        public final double outputTokens;
        public final double promptMs;
        public final double decodeMs;
        public final double apiCostUsd;
        public final double apiCostRub;
        /** Whole watt-hours per device (the energy_wh sub-object). */
        public final double energyGpuWh;
        public final double energyCpuWh;
        /** Seconds the collectors actually measured in the range — the
         *  average-power divisor (the window width would understate it). */
        public final double measuredSec;
        public final double energyRub;

        public Totals() {
            this(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0);
        }

        public Totals(long requests, double promptTokens, double fresh,
                      double reused, double outputTokens, double promptMs,
                      double decodeMs, double apiCostUsd, double apiCostRub,
                      double energyGpuWh, double energyCpuWh,
                      double measuredSec, double energyRub) {
            this.requests = requests;
            this.promptTokens = promptTokens;
            this.fresh = fresh;
            this.reused = reused;
            this.outputTokens = outputTokens;
            this.promptMs = promptMs;
            this.decodeMs = decodeMs;
            this.apiCostUsd = apiCostUsd;
            this.apiCostRub = apiCostRub;
            this.energyGpuWh = energyGpuWh;
            this.energyCpuWh = energyCpuWh;
            this.measuredSec = measuredSec;
            this.energyRub = energyRub;
        }
    }

    /** One bucket column. {@code apiCostUsd} is the server's own cost
     *  (reused INCLUDED): the kiosk recomputes the displayed cost from
     *  fresh/reused/output with the «учитывать reused» toggle, mirroring
     *  the server's _usd_for (StatsMath.costUsd). */
    public static final class Bucket {
        public final double t;          // bucket start, epoch seconds
        public final double requests;
        public final double prompt;
        public final double fresh;
        public final double reused;
        public final double output;
        public final double gpuWh;
        public final double cpuWh;
        public final double measuredSec;
        public final double apiCostUsd;

        public Bucket(double t, double requests, double prompt, double fresh,
                      double reused, double output, double gpuWh,
                      double cpuWh, double measuredSec, double apiCostUsd) {
            this.t = t;
            this.requests = requests;
            this.prompt = prompt;
            this.fresh = fresh;
            this.reused = reused;
            this.output = output;
            this.gpuWh = gpuWh;
            this.cpuWh = cpuWh;
            this.measuredSec = measuredSec;
            this.apiCostUsd = apiCostUsd;
        }
    }

    /** One by_model table row. {@code model} is the display name («—»
     *  for unnamed rows), {@code modelRaw} the journal key ("" for
     *  unnamed); speeds join on modelRaw. */
    public static final class ModelRow {
        public final String model;
        public final String modelRaw;
        public final double requests;
        public final double prompt;
        public final double fresh;
        public final double reused;
        public final double output;
        public final double decodeMs;
        public final double lastTs;
        public final double apiCostUsd;
        /** false when a successful starter scan no longer lists the model
         *  (the row lives only in the journal); true when unknown. */
        public final boolean active;

        public ModelRow(String model, String modelRaw, double requests,
                        double prompt, double fresh, double reused,
                        double output, double decodeMs, double lastTs,
                        double apiCostUsd, boolean active) {
            this.model = model;
            this.modelRaw = modelRaw;
            this.requests = requests;
            this.prompt = prompt;
            this.fresh = fresh;
            this.reused = reused;
            this.output = output;
            this.decodeMs = decodeMs;
            this.lastTs = lastTs;
            this.apiCostUsd = apiCostUsd;
            this.active = active;
        }
    }

    /** One speeds row: the rolling window of the two decode paths.
     *  {@code tpsStream} is the GEN path (solo, one stream),
     *  {@code tps} the slots path (combined across overlapping runs). */
    public static final class SpeedRow {
        public final String model;
        public final String modelRaw;
        public final double tps;
        public final double tpsStream;
        public final double requests;
        public final double soloRequests;
        public final double multiRequests;
        public final boolean active;

        public SpeedRow(String model, String modelRaw, double tps,
                        double tpsStream, double requests,
                        double soloRequests, double multiRequests,
                        boolean active) {
            this.model = model;
            this.modelRaw = modelRaw;
            this.tps = tps;
            this.tpsStream = tpsStream;
            this.requests = requests;
            this.soloRequests = soloRequests;
            this.multiRequests = multiRequests;
            this.active = active;
        }
    }

    /** The price labels ($ per 1M tokens + the money conversions). The
     *  kiosk never edits them (view-only rule); they ride the answer so
     *  the displayed cost matches the rig's configured prices. */
    public static final class Prices {
        public final String label;
        public final double priceInUsd;
        public final double priceCachedUsd;
        public final double priceOutUsd;
        public final double usdRub;
        public final double tariffRubKwh;

        public Prices() {
            this(null, 0, 0, 0, 0, 0);
        }

        public Prices(String label, double priceInUsd, double priceCachedUsd,
                      double priceOutUsd, double usdRub, double tariffRubKwh) {
            this.label = label;
            this.priceInUsd = priceInUsd;
            this.priceCachedUsd = priceCachedUsd;
            this.priceOutUsd = priceOutUsd;
            this.usdRub = usdRub;
            this.tariffRubKwh = tariffRubKwh;
        }
    }
}
