package org.rigweb.kiosk.net;

/**
 * Immutable snapshot of GET /api/kiosk/state (contract: android/rig-web-kiosk/docs/API.md).
 *
 * Mapping rules (API.md «Java-модель»):
 * - JSON keys are camelCased ({@code prompt_read} -> {@code promptRead});
 * - sensor numbers are {@code double}/{@code float}: NaN when null/missing;
 * - integer counts are {@code int}/{@code long}: 0 when null/missing;
 * - strings are {@code String}: null when null/missing;
 * - arrays are never null (empty when the block is absent);
 * - optional nested objects ({@code live}, {@code rates}, {@code topology},
 *   {@code engine.loading}) are null when the block is absent.
 *
 * The class is pure JVM (no android.* imports) so the parser and every
 * consumer can be unit-tested off-device. The UI exchanges it by volatile
 * reference swap — no locks on the render path.
 */
public final class Snapshot {

    /** Server epoch seconds of the snapshot. */
    public final double ts;
    /** Server build string; nullable. */
    public final String build;
    /** Mirrors the server power gate (config.POWER_ENABLED == "1"). */
    public final boolean powerEnabled;

    public final Engine engine;          // never null
    public final Instance instance;      // nullable (monitor.instance)
    public final ModelInfo model;        // nullable (monitor.model)
    public final String source;          // nullable (monitor.source)
    public final Live live;              // nullable
    public final Slot[] slots;           // never null
    public final RequestRow[] requests;  // never null
    public final QueueInfo queue;        // never null
    public final Rates rates;            // nullable
    public final Totals totals;          // never null
    public final RecentEntry[] recent;   // never null
    public final Topology topology;      // nullable
    public final MonitorDevice[] devices;// never null
    public final Cpu cpu;                // never null
    public final Gpu[] gpus;             // never null
    public final Mem mem;                // never null
    public final Disk disk;              // never null
    public final Net net;                // never null
    public final Procs procs;            // never null
    public final ComfyProgress comfy;    // never null

    public Snapshot(double ts, String build, boolean powerEnabled, Engine engine,
                    Instance instance, ModelInfo model, String source,
                    Live live, Slot[] slots, RequestRow[] requests, QueueInfo queue,
                    Rates rates, Totals totals, RecentEntry[] recent,
                    Topology topology,
                    MonitorDevice[] devices,
                    Cpu cpu, Gpu[] gpus, Mem mem, Disk disk, Net net,
                    Procs procs, ComfyProgress comfy) {
        this.ts = ts;
        this.build = build;
        this.powerEnabled = powerEnabled;
        this.engine = require(engine, "engine");
        this.instance = instance;
        this.model = model;
        this.source = source;
        this.live = live;
        this.slots = clone(slots);
        this.requests = clone(requests);
        this.queue = require(queue, "queue");
        this.rates = rates;
        this.totals = require(totals, "totals");
        this.recent = clone(recent);
        this.topology = topology;
        this.devices = clone(devices);
        this.cpu = require(cpu, "cpu");
        this.gpus = clone(gpus);
        this.mem = require(mem, "mem");
        this.disk = require(disk, "disk");
        this.net = require(net, "net");
        this.procs = require(procs, "procs");
        this.comfy = require(comfy, "comfy");
    }

    private static <T> T require(T value, String what) {
        if (value == null) {
            throw new IllegalArgumentException(what + " must not be null");
        }
        return value;
    }

    @SuppressWarnings("unchecked") // T[] from a T[] argument: always safe
    private static <T> T[] clone(T[] value) {
        if (value == null) {
            // Defensive: the parser never passes null; keep the "arrays are
            // never null" invariant even for hand-built snapshots.
            return (T[]) new Object[0];
        }
        T[] copy = java.util.Arrays.copyOf(value, value.length);
        return copy;
    }

    // ---------------------------------------------------------------- engine

    /** strata.engine projection (the {@code port} key is dropped server-side). */
    public static final class Engine {
        public final boolean up;
        public final boolean known;
        /** Nullable; e.g. "ok", "error", "timeout". */
        public final String reason;
        /** Nullable; served model id. */
        public final String modelId;
        /** Nullable; e.g. "loaded", "down", "loading". */
        public final String state;
        public final int context;
        public final int parallel;
        /** Nullable; non-null while the engine loads a model. */
        public final Loading loading;

        public Engine(boolean up, boolean known, String reason, String modelId,
                      String state, int context, int parallel, Loading loading) {
            this.up = up;
            this.known = known;
            this.reason = reason;
            this.modelId = modelId;
            this.state = state;
            this.context = context;
            this.parallel = parallel;
            this.loading = loading;
        }
    }

    /** engine.loading: {model_id, since, ttl_sec}. */
    public static final class Loading {
        public final String modelId;   // nullable
        public final double since;     // epoch seconds
        public final int ttlSec;

        public Loading(String modelId, double since, int ttlSec) {
            this.modelId = modelId;
            this.since = since;
            this.ttlSec = ttlSec;
        }
    }

    /** monitor.instance as carried verbatim (the «Инстанс · модель» card
     *  reads boot_time for uptime and the id/state/server pair). */
    public static final class Instance {
        public final String id;      // nullable
        public final String state;   // nullable
        public final String server;  // nullable
        /** Epoch seconds; NaN when null. */
        public final double bootTime;
        /** Seconds; NaN when null. */
        public final double uptimeS;

        public Instance(String id, String state, String server,
                        double bootTime, double uptimeS) {
            this.id = id;
            this.state = state;
            this.server = server;
            this.bootTime = bootTime;
            this.uptimeS = uptimeS;
        }
    }

    /** monitor.model as carried verbatim: the loaded badge and the context
     *  stat of the «Инстанс · модель» card (model.context ?? engine.context). */
    public static final class ModelInfo {
        public final String id;   // nullable
        /** False when the key is absent; the presence flag tells the two
         *  apart on the badge (web: model?.loaded === true / false / null). */
        public final boolean loaded;
        public final boolean loadedKnown;
        public final int context;
        public final int parallel;

        public ModelInfo(String id, boolean loaded, boolean loadedKnown,
                         int context, int parallel) {
            this.id = id;
            this.loaded = loaded;
            this.loadedKnown = loadedKnown;
            this.context = context;
            this.parallel = parallel;
        }
    }

    // ---------------------------------------------------------------- monitor

    /** monitor.live: the current operation progress card source. */
    public static final class Live {
        public final String state;   // nullable
        public final String phase;   // nullable
        public final int queued;
        public final int running;
        public final long promptRead;
        public final long promptTotal;
        public final long generated;
        public final long maxTokens;
        public final long reused;
        public final double elapsedS;
        public final double tokS;
        public final double tokSMean;
        public final double prefillTokS;
        // The live block's own prompt counter. During generation the wire
        // carries prompt_tokens (the tracked request's full prompt, known at
        // admission) while prompt_read/prompt_total may be null; the kiosk
        // contract coerces null counters to 0, so the *Known flags restore
        // the null-awareness the web ctxFill relies on (derive.ts:
        // prompt_tokens ?? prompt_read ?? null).
        public final long promptTokens;
        public final boolean promptTokensKnown;
        public final boolean promptReadKnown;

        public Live(String state, String phase, int queued, int running,
                    long promptRead, long promptTotal, long generated,
                    long maxTokens, long reused,
                    double elapsedS, double tokS, double tokSMean, double prefillTokS,
                    long promptTokens, boolean promptTokensKnown,
                    boolean promptReadKnown) {
            this.state = state;
            this.phase = phase;
            this.queued = queued;
            this.running = running;
            this.promptRead = promptRead;
            this.promptTotal = promptTotal;
            this.generated = generated;
            this.maxTokens = maxTokens;
            this.reused = reused;
            this.elapsedS = elapsedS;
            this.tokS = tokS;
            this.tokSMean = tokSMean;
            this.prefillTokS = prefillTokS;
            this.promptTokens = promptTokens;
            this.promptTokensKnown = promptTokensKnown;
            this.promptReadKnown = promptReadKnown;
        }
    }

    /** One monitor work slot. */
    public static final class Slot {
        public final int slot;
        public final String state;      // nullable
        public final String requestId;  // nullable
        public final long heldTokens;
        public final long promptTokens;
        public final long promptRead;
        public final long generated;
        public final double elapsedS;
        public final double tokS;
        // Null-awareness for the ctx bar's ?? chain (see Live above): the
        // coerced longs cannot tell an absent counter from a real 0. The
        // slot plate needs the same for held/gen (web hides a line whose
        // counter is null and prints «—» for held).
        public final boolean promptTokensKnown;
        public final boolean promptReadKnown;
        public final boolean heldTokensKnown;
        public final boolean generatedKnown;
        // Placement keys: the slot plate prints «G<group>» and the live
        // request table the «R<replica>/S<slot>» route (API.md projection
        // keeps group/replica on both rows).
        public final int group;
        public final int replica;
        public final boolean groupKnown;
        public final boolean replicaKnown;

        public Slot(int slot, String state, String requestId,
                    long heldTokens, long promptTokens, long promptRead,
                    long generated, double elapsedS, double tokS,
                    boolean promptTokensKnown, boolean promptReadKnown,
                    boolean heldTokensKnown, boolean generatedKnown,
                    int group, int replica,
                    boolean groupKnown, boolean replicaKnown) {
            this.slot = slot;
            this.state = state;
            this.requestId = requestId;
            this.heldTokens = heldTokens;
            this.promptTokens = promptTokens;
            this.promptRead = promptRead;
            this.generated = generated;
            this.elapsedS = elapsedS;
            this.tokS = tokS;
            this.promptTokensKnown = promptTokensKnown;
            this.promptReadKnown = promptReadKnown;
            this.heldTokensKnown = heldTokensKnown;
            this.generatedKnown = generatedKnown;
            this.group = group;
            this.replica = replica;
            this.groupKnown = groupKnown;
            this.replicaKnown = replicaKnown;
        }
    }

    /** One active request row. */
    public static final class RequestRow {
        public final String id;     // nullable
        public final String state;  // nullable
        /** -1 when the wire carries none (slot-less request). */
        public final int slot;
        public final long promptTokens;
        public final long promptRead;
        public final long generated;
        public final double firstEngineTokenS;
        public final double queuedAt;
        public final double admittedAt;
        // The live table's prompt column falls back to the live block
        // (prompt_tokens ?? live prompt_total), so the row's own counters
        // need presence flags like the slot's do.
        public final boolean promptTokensKnown;
        public final boolean promptReadKnown;
        public final boolean generatedKnown;
        // Route keys: «R<replica>/S<slot>» (replica absent → «S<slot>»,
        // slot absent → «solo»).
        public final int group;
        public final int replica;
        public final boolean groupKnown;
        public final boolean replicaKnown;

        public RequestRow(String id, String state, int slot,
                          long promptTokens, long promptRead, long generated,
                          double firstEngineTokenS, double queuedAt, double admittedAt,
                          boolean promptTokensKnown, boolean promptReadKnown,
                          boolean generatedKnown,
                          int group, int replica,
                          boolean groupKnown, boolean replicaKnown) {
            this.id = id;
            this.state = state;
            this.slot = slot;
            this.promptTokens = promptTokens;
            this.promptRead = promptRead;
            this.generated = generated;
            this.firstEngineTokenS = firstEngineTokenS;
            this.queuedAt = queuedAt;
            this.admittedAt = admittedAt;
            this.promptTokensKnown = promptTokensKnown;
            this.promptReadKnown = promptReadKnown;
            this.generatedKnown = generatedKnown;
            this.group = group;
            this.replica = replica;
            this.groupKnown = groupKnown;
            this.replicaKnown = replicaKnown;
        }
    }

    /** monitor.work queue/admission summary. */
    public static final class QueueInfo {
        public final int queued;
        public final int maxQueue;
        public final int admissionRejected;
        /** NaN when null (no request waiting). */
        public final double oldestQueueS;
        public final int active;
        public final int slotsEffective;
        // The queue card's second row (web Strata.tsx queue stats): waiting
        // requests, engine groups, occupied vs outside slots, admission
        // timeouts and client disconnect cancels — counters, always numbers.
        public final int waiting;
        public final int groups;
        public final int occupiedSlots;
        public final int outsideSlots;
        public final int queueTimeouts;
        public final int clientDisconnectCancels;

        public QueueInfo(int queued, int maxQueue, int admissionRejected,
                         double oldestQueueS, int active, int slotsEffective,
                         int waiting, int groups, int occupiedSlots,
                         int outsideSlots, int queueTimeouts,
                         int clientDisconnectCancels) {
            this.queued = queued;
            this.maxQueue = maxQueue;
            this.admissionRejected = admissionRejected;
            this.oldestQueueS = oldestQueueS;
            this.active = active;
            this.slotsEffective = slotsEffective;
            this.waiting = waiting;
            this.groups = groups;
            this.occupiedSlots = occupiedSlots;
            this.outsideSlots = outsideSlots;
            this.queueTimeouts = queueTimeouts;
            this.clientDisconnectCancels = clientDisconnectCancels;
        }
    }

    /** monitor.rates (the speed line's IO-register counter rides along). */
    public static final class Rates {
        public final double answerTokS;
        public final double answerWindowS;
        public final double prefillTokS;
        /** The engine IO ledger's output counter; NaN when null. */
        public final double outputTokensServerCounter;
        /** Top-level rates.answer_mean_30s (offload wave 2026-12-20):
         *  server-side 30 s sliding mean, gap point -> gap (NaN). */
        public final double answerMean30s;
        /** Top-level rates.pcie_mean_30s: rx+tx over the engine device
         *  set, same window and gap semantics. */
        public final double pcieMean30s;

        public Rates(double answerTokS, double answerWindowS, double prefillTokS,
                     double outputTokensServerCounter,
                     double answerMean30s, double pcieMean30s) {
            this.answerTokS = answerTokS;
            this.answerWindowS = answerWindowS;
            this.prefillTokS = prefillTokS;
            this.outputTokensServerCounter = outputTokensServerCounter;
            this.answerMean30s = answerMean30s;
            this.pcieMean30s = pcieMean30s;
        }

        /** Agreed public getter names (offload wave, shared with A2). */
        public double answerMean30s() {
            return answerMean30s;
        }

        public double pcieMean30s() {
            return pcieMean30s;
        }
    }

    /** monitor.totals: the engine IO ledger totals (the projection carries
     *  the block verbatim). Missing block -> zeros (the projection emits {}
     *  then). */
    public static final class Totals {
        public final long promptTokens;  // 0 when null/missing
        public final long requests;      // 0 when null/missing
        /** output_tokens: the web «output токенов» stat reads it verbatim. */
        public final long outputTokens;  // 0 when null/missing

        public Totals(long promptTokens, long requests, long outputTokens) {
            this.promptTokens = promptTokens;
            this.requests = requests;
            this.outputTokens = outputTokens;
        }
    }

    /** One monitor.recent row, carried verbatim (API.md «Правила проекции»:
     *  the «Последние запросы» table reads the whole row). The dashboard
     *  Error lamp still reads only {@code time} + {@code finish} — the
     *  errors120 formula of web/src/components/engineActivity.ts. */
    public static final class RecentEntry {
        /** Row timestamp (epoch seconds); NaN when missing (the lamp then
         *  never fires on the row — an untimestamped row is not an error). */
        public final double time;
        /** Row finish state; nullable. */
        public final String finish;
        public final String id;   // nullable
        /** Seconds; NaN when null. */
        public final double durationS;
        public final long promptTokens;
        public final long reused;
        public final long outputTokens;
        public final boolean promptTokensKnown;
        public final boolean reusedKnown;
        public final boolean outputTokensKnown;
        /** Milliseconds; NaN when null (the t/s columns divide by them). */
        public final double promptMs;
        public final double decodeMs;
        public final double firstEngineTokenS;

        public RecentEntry(String id, double time, String finish,
                           double durationS,
                           long promptTokens, long reused, long outputTokens,
                           boolean promptTokensKnown, boolean reusedKnown,
                           boolean outputTokensKnown,
                           double promptMs, double decodeMs,
                           double firstEngineTokenS) {
            this.id = id;
            this.time = time;
            this.finish = finish;
            this.durationS = durationS;
            this.promptTokens = promptTokens;
            this.reused = reused;
            this.outputTokens = outputTokens;
            this.promptTokensKnown = promptTokensKnown;
            this.reusedKnown = reusedKnown;
            this.outputTokensKnown = outputTokensKnown;
            this.promptMs = promptMs;
            this.decodeMs = decodeMs;
            this.firstEngineTokenS = firstEngineTokenS;
        }
    }

    /**
     * monitor.topology: the card hint reads {@code stages} and {@code
     * source}; {@code engineDevs} comes from monitor.engine_devs and the
     * ram pair from monitor.ram, merged by the server projection.
     */
    public static final class Topology {
        public final String mode;             // nullable
        public final String configuredSplit;  // nullable
        public final int[] selectedDevices;   // never null
        public final int[] engineDevs;        // never null
        /** Bytes; NaN when null. */
        public final double ramUsed;
        /** Bytes; NaN when null. */
        public final double ramTotal;
        /** Split stages of the hint («stage N: слои X–Y → GPU D»); never null. */
        public final Stage[] stages;
        /** Source string of the topology resolution; nullable. */
        public final String source;
        /** Whether the topology was resolved at all. */
        public final boolean resolved;

        public Topology(String mode, String configuredSplit,
                        int[] selectedDevices, int[] engineDevs,
                        double ramUsed, double ramTotal,
                        Stage[] stages, String source, boolean resolved) {
            this.mode = mode;
            this.configuredSplit = configuredSplit;
            this.selectedDevices = selectedDevices != null ? selectedDevices : new int[0];
            this.engineDevs = engineDevs != null ? engineDevs : new int[0];
            this.ramUsed = ramUsed;
            this.ramTotal = ramTotal;
            this.stages = stages != null ? stages : new Stage[0];
            this.source = source;
            this.resolved = resolved;
        }
    }

    /** One topology stage: {stage, layer_start, layer_end, engine_ordinal,
     *  device_index}. */
    public static final class Stage {
        public final int stage;
        public final int layerStart;
        public final int layerEnd;
        public final int engineOrdinal;
        public final int deviceIndex;

        public Stage(int stage, int layerStart, int layerEnd,
                     int engineOrdinal, int deviceIndex) {
            this.stage = stage;
            this.layerStart = layerStart;
            this.layerEnd = layerEnd;
            this.engineOrdinal = engineOrdinal;
            this.deviceIndex = deviceIndex;
        }
    }

    /** One monitor device (the PCIe link keys ride along for the devices
     *  table column; throughput keys stay on the gpus block). */
    public static final class MonitorDevice {
        public final int index;
        public final String name;   // nullable
        /** Bytes. */
        public final long memUsed;
        /** Bytes. */
        public final long memTotal;
        public final double util;
        public final double temp;
        public final double power;
        public final int powerLimit;
        /** PCIe link generation/width, current and max; 0 when the key is
         *  absent — the UI prints «?» for a zero. */
        public final int pcieGen;
        public final int pcieGenMax;
        public final int pcieWidth;
        public final int pcieWidthMax;

        public MonitorDevice(int index, String name, long memUsed, long memTotal,
                             double util, double temp, double power, int powerLimit,
                             int pcieGen, int pcieGenMax,
                             int pcieWidth, int pcieWidthMax) {
            this.index = index;
            this.name = name;
            this.memUsed = memUsed;
            this.memTotal = memTotal;
            this.util = util;
            this.temp = temp;
            this.power = power;
            this.powerLimit = powerLimit;
            this.pcieGen = pcieGen;
            this.pcieGenMax = pcieGenMax;
            this.pcieWidth = pcieWidth;
            this.pcieWidthMax = pcieWidthMax;
        }
    }

    // ----------------------------------------------------------- system block

    /** cpu block. */
    public static final class Cpu {
        public final double load1;
        public final double load5;
        public final double load15;
        public final float[] coresPct;  // never null
        /** NaN when null (no sensor). */
        public final double tempC;

        public Cpu(double load1, double load5, double load15,
                   float[] coresPct, double tempC) {
            this.load1 = load1;
            this.load5 = load5;
            this.load15 = load15;
            this.coresPct = coresPct != null ? coresPct : new float[0];
            this.tempC = tempC;
        }
    }

    /** One GPU row (the dashboard GPU cards draw the PCIe series too). */
    public static final class Gpu {
        public final int idx;
        public final String name;   // nullable
        public final double utilPct;
        public final long memUsedMib;
        public final long memTotalMib;
        public final double tempC;
        public final double powerW;
        public final int powerLimit;
        /** PCIe link throughput; NaN when the source did not answer. */
        public final double pcieRxMibS;
        public final double pcieTxMibS;
        /** False when this card has no PCIe throughput source at all. */
        public final boolean pcieCounters;

        public Gpu(int idx, String name, double utilPct,
                   long memUsedMib, long memTotalMib,
                   double tempC, double powerW, int powerLimit,
                   double pcieRxMibS, double pcieTxMibS, boolean pcieCounters) {
            this.idx = idx;
            this.name = name;
            this.utilPct = utilPct;
            this.memUsedMib = memUsedMib;
            this.memTotalMib = memTotalMib;
            this.tempC = tempC;
            this.powerW = powerW;
            this.powerLimit = powerLimit;
            this.pcieRxMibS = pcieRxMibS;
            this.pcieTxMibS = pcieTxMibS;
            this.pcieCounters = pcieCounters;
        }
    }

    /** mem block (the swap badge and the hugepages readout ride along). */
    public static final class Mem {
        public final double totalGib;
        public final double usedGib;
        public final double availGib;
        /** swap_used_gib; NaN when null. */
        public final double swapGib;
        /** hugepages_mib; NaN when null. */
        public final double hugepagesMib;

        public Mem(double totalGib, double usedGib, double availGib,
                   double swapGib, double hugepagesMib) {
            this.totalGib = totalGib;
            this.usedGib = usedGib;
            this.availGib = availGib;
            this.swapGib = swapGib;
            this.hugepagesMib = hugepagesMib;
        }
    }

    /** disk block (the per-process IO rows and the filesystem rows ride
     *  along — the kiosk disk card mirrors the web one). */
    public static final class Disk {
        public final double readMibS;
        public final double writeMibS;
        public final double ioPct;
        public final DiskTopProc[] top;  // never null
        public final DiskFs[] fs;        // never null

        public Disk(double readMibS, double writeMibS, double ioPct,
                    DiskTopProc[] top, DiskFs[] fs) {
            this.readMibS = readMibS;
            this.writeMibS = writeMibS;
            this.ioPct = ioPct;
            this.top = top != null ? top : new DiskTopProc[0];
            this.fs = fs != null ? fs : new DiskFs[0];
        }
    }

    /** One disk-IO top row: {pid, cmd, read_mib_s, write_mib_s}. */
    public static final class DiskTopProc {
        public final int pid;
        public final String cmd;      // nullable
        public final double readMibS;   // NaN when null
        public final double writeMibS;  // NaN when null

        public DiskTopProc(int pid, String cmd,
                           double readMibS, double writeMibS) {
            this.pid = pid;
            this.cmd = cmd;
            this.readMibS = readMibS;
            this.writeMibS = writeMibS;
        }
    }

    /** One filesystem row: {mount, device, fstype, free_gib, total_gib,
     *  pct}. */
    public static final class DiskFs {
        public final String mount;    // nullable
        public final String device;   // nullable
        public final String fstype;   // nullable
        public final double freeGib;  // NaN when null
        public final double totalGib; // NaN when null
        public final double pct;      // NaN when null

        public DiskFs(String mount, String device, String fstype,
                      double freeGib, double totalGib, double pct) {
            this.mount = mount;
            this.device = device;
            this.fstype = fstype;
            this.freeGib = freeGib;
            this.totalGib = totalGib;
            this.pct = pct;
        }
    }

    /** net block. */
    public static final class Net {
        public final double rxMibS;
        public final double txMibS;

        public Net(double rxMibS, double txMibS) {
            this.rxMibS = rxMibS;
            this.txMibS = txMibS;
        }
    }

    /** procs block: the web processes card's source. */
    public static final class Procs {
        /** Top rows, cpu_pct desc (null rates last), at most 10 — the
         *  server projection guarantees the bound; the parser stays
         *  faithful to the payload. Never null. */
        public final Proc[] top;
        public final int total;

        public Procs(Proc[] top, int total) {
            this.top = top != null ? top : new Proc[0];
            this.total = total;
        }
    }

    /** One process row: {pid, name, cmd, cpu_pct, mem_pct, rss_mib}. */
    public static final class Proc {
        public final int pid;
        public final String name;   // nullable
        public final String cmd;    // nullable
        public final double cpuPct;  // NaN when null
        public final double memPct;  // NaN when null
        public final double rssMib;  // NaN when null

        public Proc(int pid, String name, String cmd,
                    double cpuPct, double memPct, double rssMib) {
            this.pid = pid;
            this.name = name;
            this.cmd = cmd;
            this.cpuPct = cpuPct;
            this.memPct = memPct;
            this.rssMib = rssMib;
        }
    }

    /** comfy.progress projection: {state, pct, node_class, link}. */
    public static final class ComfyProgress {
        /** Never null; "unknown" when the block is missing. */
        public final String state;
        /** Nullable. */
        public final String nodeClass;
        /** Never null; "down" when the block is missing. */
        public final String link;
        /** NaN when null. */
        public final double pct;

        public ComfyProgress(String state, String nodeClass, String link, double pct) {
            this.state = state;
            this.nodeClass = nodeClass;
            this.link = link;
            this.pct = pct;
        }
    }
}
