package org.rigweb.kiosk.net;

/**
 * One point of the server-side chart history (GET /api/kiosk/history,
 * kiosk projection of server/events.py _compact(): no cpu.cores_pct,
 * per-point strata.monitor.rates carries the 30 s means). Immutable,
 * pure JVM (no android.* imports).
 *
 * Gap semantics follow the kiosk mapping rules: a missing/null sensor is
 * NaN — the charts break the line on NaN exactly like they break on the
 * nulls of {@link Snapshot}. Integer-ish fields do not exist here: every
 * value is a chart sample.
 *
 * The per-GPU series (gpuUtil/gpuTemp/gpuPcie) are aligned by the position
 * of the entry in the point's gpus[] array (entry i of every series belongs
 * to gpus[i]); all three are never null and empty when the point carries no
 * GPUs. gpuPcie holds the per-GPU rx+tx sum — NaN when either side is
 * missing (a gap, never a zero). gpuIdx carries the HOST idx of gpus[i]
 * (-1 for a missing entry): consumers that address GPUs by idx (the PCIe
 * engine-device sum) must resolve through it, never by array position —
 * the positions need not match the idx values.
 *
 * The wave-2 series (API.md «Дополнения существующих классов»):
 * coresPct seeds the per-core grid across restarts, memHugepagesMib is the
 * third RAM series, and engineDevs keeps the PCIe sum meaning identical
 * across the history/live boundary (the web sums pcie over the engine's
 * device set on every point). All three are never null.
 */
public final class HistoryPoint {

    /** Epoch seconds; 0 when missing. */
    public final double ts;

    public final double cpuLoad1;    // NaN when missing
    public final double cpuLoad5;    // NaN when missing
    public final double cpuLoad15;   // NaN when missing
    public final double cpuTemp;     // NaN when missing
    /** Per-core utilization percent (cpu.cores_pct); NaN entries are gaps.
     *  Never null; empty when the point carries no core series. */
    public final float[] coresPct;

    /** Per-GPU utilization percent; NaN entries are gaps. Never null. */
    public final double[] gpuUtil;
    /** Per-GPU temperature (C); NaN entries are gaps. Never null. */
    public final double[] gpuTemp;
    /** Per-GPU PCIe throughput (rx+tx MiB/s); NaN entries are gaps.
     *  Never null. */
    public final double[] gpuPcie;
    /** Host idx of gpus[i] (-1 when the entry is missing or carries no
     *  idx); aligned with the series above. Never null. */
    public final int[] gpuIdx;
    /** Per-GPU PCIe link counters, the raw sides (gpus[i].pcie_rx_mib_s /
      *  pcie_tx_mib_s); NaN entries are gaps. Never null. The OVERALL PCIe
      *  series sums these sides the way the web pcieSum does (each side
      *  summed over the cards that report it, a card missing one side still
      *  contributes the other) — gpuPcie above keeps the kiosk both-or-gap
      *  contract for the per-card chart. */
    public final double[] gpuPcieRx;
    public final double[] gpuPcieTx;
    /** Per-GPU VRAM used/total (MiB) and power draw/limit (W): the GPU
      *  card side bars read them from the ring (batch-K2, the whole Strata
      *  dashboard renders from the server ring); NaN entries are gaps.
      *  Never null. */
    public final double[] gpuMemUsedMib;
    public final double[] gpuMemTotalMib;
    public final double[] gpuPowerW;
    public final double[] gpuPowerLimit;

    /** strata.monitor.rates.answer_tok_s; NaN when missing. */
    public final double ansTokS;
    /** strata.monitor.rates.prefill_tok_s; NaN when missing. */
    public final double prefillTokS;
    /** strata.monitor.rates.answer_mean_30s (offload wave 2026-12-20):
     *  server-side 30 s sliding mean over the window (ts-30, ts]; a gap
     *  point carries a gap mean (NaN), never a zero. NaN when absent. */
    public final double answerMean30s;
    /** strata.monitor.rates.pcie_mean_30s: rx+tx sum over the point's
     *  engine device set, same window and gap semantics. NaN when absent. */
    public final double pcieMean30s;
    /** strata.monitor.work.active — the active-request count at this
     *  point (charts unification C1, 2026-12-30: the active mini chart
     *  reads the server ring instead of the live poll's queue.active).
     *  NaN when the point carries none (a gap, never a zero). */
    public final double activeNow;
    /** strata.engine.known for this point (the badge's unknown/stopped
      *  branches read it instead of the live poll's engine block). */
    public final boolean engineKnown;
    /** strata.engine.context: the context window the busiest slot fills
      *  (the CtxBar total). NaN when the point carries none. */
    public final double ctxTokens;
    /** strata.monitor.work.slots[] state counts (batch-K2 header mapping):
      *  reading / generating / thinking rows and the busy-slot total the
      *  state chips light from the ring. Queued and error lamps have no
      *  counterpart on the wire (the compact projection carries no queue
      *  table and no recent rows) and stay poll-fed. */
    public final int slotReadCount;
    public final int slotGenCount;
    public final int slotThinkCount;
    public final int slotBusyCount;
    /** strata.engine.up === true for this point (derive.ts speedHist: the
     *  engine state is only zero-fillable when it is CONFIRMED up). */
    public final boolean engineUp;
    /** strata.monitor != null for this point (an up engine WITHOUT a
     *  monitor is unproven — nothing was measured, stays a gap). */
    public final boolean hasMonitor;
    /** strata.monitor.engine_devs — the engine's device set for this
     *  point (the PCIe sum is computed over it, like the web). Empty when
     *  the point carries no set (older payloads); never null. */
    public final int[] engineDevs;

    /** mem.used_gib / avail_gib / total_gib; NaN when missing. */
    public final double memUsedGiB;
    public final double memAvailGiB;
    public final double memTotalGiB;
    /** mem.hugepages_mib; NaN when missing (the third RAM series). */
    public final double memHugepagesMib;
    /** disk.read_mib_s / write_mib_s / io_pct; NaN when missing. */
    public final double diskReadMibS;
    public final double diskWriteMibS;
    public final double diskIoPct;
    /** net.rx_mib_s / net.tx_mib_s; NaN when missing. */
    public final double netRxMiBs;
    public final double netTxMiB;

    /** Agreed public getter names (offload wave, shared with agent A2):
     *  NaN-safe accessors over the two server 30 s mean fields. */
    public double answerMean30s() {
        return answerMean30s;
    }

    public double pcieMean30s() {
        return pcieMean30s;
    }

    public HistoryPoint(double ts,
                        double cpuLoad1, double cpuLoad5, double cpuLoad15,
                        double cpuTemp, float[] coresPct,
                        double[] gpuUtil, double[] gpuTemp, double[] gpuPcie,
                        int[] gpuIdx,
                        double[] gpuPcieRx, double[] gpuPcieTx,
                        double[] gpuMemUsedMib, double[] gpuMemTotalMib,
                        double[] gpuPowerW, double[] gpuPowerLimit,
                        double ansTokS, double prefillTokS,
                        double answerMean30s, double pcieMean30s,
                        double activeNow,
                        boolean engineKnown, double ctxTokens,
                        int slotReadCount, int slotGenCount,
                        int slotThinkCount, int slotBusyCount,
                        int[] engineDevs,
                        boolean engineUp, boolean hasMonitor,
                        double memUsedGiB, double memAvailGiB,
                        double memTotalGiB, double memHugepagesMib,
                        double diskReadMibS, double diskWriteMibS,
                        double diskIoPct,
                        double netRxMiBs, double netTxMiB) {
        this.ts = ts;
        this.cpuLoad1 = cpuLoad1;
        this.cpuLoad5 = cpuLoad5;
        this.cpuLoad15 = cpuLoad15;
        this.cpuTemp = cpuTemp;
        this.coresPct = coresPct != null ? coresPct : new float[0];
        this.gpuUtil = gpuUtil != null ? gpuUtil : new double[0];
        this.gpuTemp = gpuTemp != null ? gpuTemp : new double[0];
        this.gpuPcie = gpuPcie != null ? gpuPcie : new double[0];
        this.gpuIdx = gpuIdx != null ? gpuIdx : new int[0];
        this.gpuPcieRx = gpuPcieRx != null ? gpuPcieRx : new double[0];
        this.gpuPcieTx = gpuPcieTx != null ? gpuPcieTx : new double[0];
        this.gpuMemUsedMib = gpuMemUsedMib != null
                ? gpuMemUsedMib : new double[0];
        this.gpuMemTotalMib = gpuMemTotalMib != null
                ? gpuMemTotalMib : new double[0];
        this.gpuPowerW = gpuPowerW != null ? gpuPowerW : new double[0];
        this.gpuPowerLimit = gpuPowerLimit != null
                ? gpuPowerLimit : new double[0];
        this.ansTokS = ansTokS;
        this.prefillTokS = prefillTokS;
        this.answerMean30s = answerMean30s;
        this.pcieMean30s = pcieMean30s;
        this.activeNow = activeNow;
        this.engineKnown = engineKnown;
        this.ctxTokens = ctxTokens;
        this.slotReadCount = slotReadCount;
        this.slotGenCount = slotGenCount;
        this.slotThinkCount = slotThinkCount;
        this.slotBusyCount = slotBusyCount;
        this.engineDevs = engineDevs != null ? engineDevs : new int[0];
        this.engineUp = engineUp;
        this.hasMonitor = hasMonitor;
        this.memUsedGiB = memUsedGiB;
        this.memAvailGiB = memAvailGiB;
        this.memTotalGiB = memTotalGiB;
        this.memHugepagesMib = memHugepagesMib;
        this.diskReadMibS = diskReadMibS;
        this.diskWriteMibS = diskWriteMibS;
        this.diskIoPct = diskIoPct;
        this.netRxMiBs = netRxMiBs;
        this.netTxMiB = netTxMiB;
    }
}