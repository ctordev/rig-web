package org.rigweb.kiosk.ui.strata;

import android.graphics.Canvas;
import android.graphics.Paint;

import org.rigweb.kiosk.net.Snapshot;
import org.rigweb.android.common.Draw;
import org.rigweb.kiosk.ui.Geometry;
import org.rigweb.android.common.ScreenFonts;
import org.rigweb.kiosk.ui.Theme;

/**
 * The «Устройства движка» card (web Strata.tsx:387-434) — refactor plan
 * §4.2, wave B step s5, moved verbatim from StrataMonitorView
 * (drawDevicesCard/drawTopoHint + the dv* geometry). Title row with the
 * topology-mode badge (dim; «—» when the mode is missing) and a
 * six-column device table — the PCIe link column joined with the
 * 2026-12-20 contract wave (the pcie_* keys ride on every device row).
 * Under the table the topology hint (web .hint.topo-line): the split
 * stages «stage N: слои X–Y → GPU D» joined with « · » and the source of
 * the resolution. One line at the kiosk width; a longer stage list clips
 * at the card edge (the web wraps, the kiosk hint is dynamic data —
 * wrapping per frame would allocate). Rows are the full device list: the
 * web table does not filter by the engine device set.
 *
 * The plan files the slot helpers here too (slotCountOf/soloEngine/
 * slotMaxLines/upperState): they stay public static because the facade
 * shape keys and the slots panel read them as well.
 */
public final class DevicesPanel {

    /** Devices table column fractions (web Strata.tsx:396-402; the PCIe
     *  link column joined the table with the 2026-12-20 contract wave, so
     *  the web order GPU / память / util / темп. / мощн. / PCIe is complete;
     *  the PCIe cell carries the longest text and gets the tail share). */
    private static final float[] DEV_COL_FRAC =
            {0.24f, 0.21f, 0.11f, 0.10f, 0.19f, 0.15f};

    private final Paint pCard;
    private final Paint pBorder;
    private final Paint pText;
    private final StringBuilder sb1;
    private final StringBuilder sb2;
    private final Chrome chrome;
    private final Geometry geo;

    // card geometry (panel-owned state)
    private float dvX;
    private float dvY;
    private float dvW;
    private float dvH;
    private float dvLabelY;
    private float dvHeadY;
    private float dvRowsTop;
    private float dvRowH;
    private float dvHintY;
    private final float[] dvColX = new float[6];
    private final float[] dvColW = new float[6];

    // cell labels and units (resource reads; the facade refreshes them
    // on a language switch — E-2, never in the draw path)
    private String strCardDevices;
    private String colMem;
    private String colUtil;
    private String colTemp;
    private String colPower;
    private String colPcie;
    private String topoMax;
    private String topoLayers;
    private String topoSource;
    private String msgNoDevices;
    private String strUnitGiBRu;
    private String strUnitW;
    private String strUnitC;
    private String lblGpu;

    public DevicesPanel(Paint pCard, Paint pBorder, Paint pText,
                        StringBuilder sb1, StringBuilder sb2, Chrome chrome,
                        Geometry geo, String strCardDevices, String colMem,
                        String colUtil, String colTemp, String colPower,
                        String colPcie, String topoMax, String topoLayers,
                        String topoSource, String msgNoDevices,
                        String strUnitGiBRu, String strUnitW,
                        String strUnitC, String lblGpu) {
        this.pCard = pCard;
        this.pBorder = pBorder;
        this.pText = pText;
        this.sb1 = sb1;
        this.sb2 = sb2;
        this.chrome = chrome;
        this.geo = geo;
        setStrings(strCardDevices, colMem, colUtil, colTemp, colPower,
                colPcie, topoMax, topoLayers, topoSource, msgNoDevices,
                strUnitGiBRu, strUnitW, strUnitC, lblGpu);
    }

    /** Language-switch refresh (E-2): the facade re-reads the resources
     *  and pushes them in; the draw path only reads the fields. */
    public void setStrings(String strCardDevices, String colMem,
                           String colUtil, String colTemp, String colPower,
                           String colPcie, String topoMax,
                           String topoLayers, String topoSource,
                           String msgNoDevices, String strUnitGiBRu,
                           String strUnitW, String strUnitC,
                           String lblGpu) {
        this.strCardDevices = strCardDevices;
        this.colMem = colMem;
        this.colUtil = colUtil;
        this.colTemp = colTemp;
        this.colPower = colPower;
        this.colPcie = colPcie;
        this.topoMax = topoMax;
        this.topoLayers = topoLayers;
        this.topoSource = topoSource;
        this.msgNoDevices = msgNoDevices;
        this.strUnitGiBRu = strUnitGiBRu;
        this.strUnitW = strUnitW;
        this.strUnitC = strUnitC;
        this.lblGpu = lblGpu;
    }

    /** The engine's slot count: what the engine itself runs
     *  (slots_effective) when the wire names it, else the model's
     *  declared parallel. */
    public static int slotCountOf(Snapshot s) {
        return s.queue.slotsEffective > 0
                ? s.queue.slotsEffective : s.engine.parallel;
    }

    /** Web soloEngine (engineActivity.ts): a one-slot engine carries no
     *  per-slot story — the active-requests chart hides on it. */
    public static boolean soloEngine(Snapshot s) {
        return s != null && slotCountOf(s) <= 1;
    }

    /** Tallest slot plate body: the worst case over the slots (an active
     *  slot draws one line per counter it reports, an idle one one or two
     *  «кэш» lines). Feeds both the cell height and the shape key — a slot
     *  going idle → decoding changes the height without any count moving. */
    public static int slotMaxLines(Snapshot s) {
        if (s == null) {
            return 1;
        }
        int max = 1;
        for (int i = 0; i < s.slots.length; i++) {
            Snapshot.Slot sl = s.slots[i];
            int lines;
            if (sl.state != null && !"idle".equals(sl.state)) {
                lines = 2;
                if (sl.promptTokensKnown) {
                    lines++;
                }
                if (sl.generatedKnown) {
                    lines++;
                }
                if (!Double.isNaN(sl.elapsedS)) {
                    lines++;
                }
                if (sl.requestId != null) {
                    lines++;
                }
            } else {
                lines = sl.heldTokens > 0 ? 2 : 1;
            }
            if (lines > max) {
                max = lines;
            }
        }
        return max;
    }

    /** Slot state as the web slot card prints it (upper-case vocabulary). */
    public static String upperState(String st) {
        if (st == null) {
            return "IDLE";
        }
        if ("idle".equals(st)) {
            return "IDLE";
        }
        if ("reading".equals(st)) {
            return "READING";
        }
        if ("decoding".equals(st)) {
            return "DECODING";
        }
        if ("prefilling".equals(st)) {
            return "PREFILLING";
        }
        if ("loading".equals(st)) {
            return "LOADING";
        }
        if ("generating".equals(st)) {
            return "GENERATING";
        }
        if ("queued".equals(st)) {
            return "QUEUED";
        }
        if ("unloaded".equals(st)) {
            return "UNLOADED";
        }
        return st.toUpperCase(java.util.Locale.ROOT);
    }

    /**
     * Card geometry at the stacking cursor y (moved verbatim from the
     * facade computeContent); returns the card height including the
     * topology-hint line when the wire carries stages.
     */
    public float layout(Snapshot s, float y, float cardW) {
        float innerPad = geo.innerPad;
        float u = geo.u;
        dvX = geo.pad;
        dvW = cardW;
        dvY = y;
        dvLabelY = dvY + innerPad + geo.fLabel * 0.85f;
        dvHeadY = dvLabelY + Math.max(5f, 8f * u) + geo.fTiny * 0.9f;
        dvRowH = Math.max(16f, 20f * u);
        dvRowsTop = dvHeadY + geo.fLabel + Math.max(3f, 5f * u);
        int nDev0 = s != null ? s.devices.length : 0;
        dvH = (dvRowsTop
                + (nDev0 == 0 ? geo.fValue : nDev0 * dvRowH) + innerPad) - dvY;
        boolean hasStages = s != null && s.topology != null
                && s.topology.stages.length > 0;
        if (hasStages) {
            dvHintY = dvY + dvH + Math.max(2f, 4f * u);
            dvH += Math.max(5f, 8f * u) + geo.fTiny * 1.5f;
        }
        float innerWd = dvW - 2 * innerPad;
        // a real inter-column gap (the web table columns breathe via cell
        // padding): at 1024 the packed fractions touched, and the «моцн.»
        // and «PCIe» heads collided — the gap is reserved out of the
        // fractions so the total still fits the card
        float dcGap = Math.max(5f, 8f * u);
        float dcw = (innerWd - 5 * dcGap);
        float dcx = dvX + innerPad;
        for (int i = 0; i < 6; i++) {
            dvColW[i] = dcw * DEV_COL_FRAC[i];
            dvColX[i] = dcx;
            dcx += dvColW[i] + dcGap;
        }
        return dvH;
    }

    /** Viewport culling gate (wave E E-1 R1): true while the visible
     *  content band [top, bottom) intersects this card's cached rect;
     *  the facade skips a card that sits fully outside the viewport. */
    public boolean visible(float top, float bottom) {
        return dvY < bottom && dvY + dvH > top;
    }

    /** Draws the card (moved verbatim). */
    public void draw(Canvas canvas, Snapshot s, Theme theme) {
        float innerPad = geo.innerPad;
        float borderW = geo.borderW;
        pBorder.setColor(theme.border);
        pBorder.setStrokeWidth(borderW);
        Draw.card(canvas, pCard, pBorder, dvX, dvY, dvW, dvH, geo.cardR,
                borderW);
        float ix = dvX + innerPad;
        float rightX = dvX + dvW - innerPad;

        pText.setColor(theme.textDim);
        pText.setTextSize(geo.fLabel);
        pText.setTypeface(ScreenFonts.bold());
        Draw.text(canvas, pText, strCardDevices, ix, dvLabelY);

        Snapshot.Topology t = s.topology;
        if (t != null) {
            sb1.setLength(0);
            sb1.append(t.mode != null ? t.mode : Draw.DASH);
            chrome.drawBadge(canvas, sb1, theme.textDim, dvX + dvW - innerPad,
                    dvLabelY);
        }

        // column headers: faint tiny caps, the numeric columns right-aligned
        pText.setColor(theme.textFaint);
        pText.setTextSize(geo.fTiny);
        pText.setTypeface(ScreenFonts.bold());
        Draw.text(canvas, pText, lblGpu, dvColX[0], dvHeadY);
        Draw.text(canvas, pText, colMem, dvColX[1], dvHeadY);
        Draw.textRight(canvas, pText, colUtil, dvColX[2] + dvColW[2], dvHeadY);
        Draw.textRight(canvas, pText, colTemp, dvColX[3] + dvColW[3], dvHeadY);
        Draw.textRight(canvas, pText, colPower, dvColX[4] + dvColW[4], dvHeadY);
        Draw.text(canvas, pText, colPcie, dvColX[5], dvHeadY);

        Snapshot.MonitorDevice[] devs = s.devices;
        if (devs.length == 0) {
            pText.setColor(theme.textDim);
            pText.setTextSize(geo.fValue);
            pText.setTypeface(ScreenFonts.regular());
            Draw.text(canvas, pText, msgNoDevices, ix, dvRowsTop + geo.fValue);
            drawTopoHint(canvas, s, ix, rightX, theme);
            return;
        }

        pText.setTextSize(geo.fTiny);
        pText.setTypeface(ScreenFonts.regular());
        for (int i = 0; i < devs.length; i++) {
            Snapshot.MonitorDevice d = devs[i];
            float base = dvRowsTop + i * dvRowH + dvRowH * 0.72f;
            pText.setColor(theme.text);
            // GPU column: «#index · name» (the name is nullable)
            sb1.setLength(0);
            sb1.append('#').append(d.index);
            if (d.name != null) {
                sb1.append(" · ").append(d.name);
            }
            Draw.text(canvas, pText, sb1, dvColX[0], base);
            // память column: «used / total ГиБ» (web gib(): bytes / 2^30,
            // used with one decimal and total with none)
            sb2.setLength(0);
            Draw.fmtFixed(sb2, d.memUsed / (1024.0 * 1024 * 1024), 1);
            sb2.append(" / ");
            Draw.fmtFixed(sb2, d.memTotal / (1024.0 * 1024 * 1024), 0);
            sb2.append(' ').append(strUnitGiBRu);
            Draw.text(canvas, pText, sb2, dvColX[1], base);
            // util / темп. / мощн.: right-aligned numbers (web .num cells);
            // power_limit is a whole on the wire, printed as-is
            sb1.setLength(0);
            Draw.fmtFixed(sb1, d.util, 0);
            sb1.append(" %");
            Draw.textRight(canvas, pText, sb1, dvColX[2] + dvColW[2], base);
            sb1.setLength(0);
            Draw.fmtFixed(sb1, d.temp, 0);
            sb1.append(' ').append(strUnitC);
            Draw.textRight(canvas, pText, sb1, dvColX[3] + dvColW[3], base);
            sb1.setLength(0);
            Draw.fmtFixed(sb1, d.power, 0);
            sb1.append(" / ").append(d.powerLimit);
            sb1.append(' ').append(strUnitW);
            Draw.textRight(canvas, pText, sb1, dvColX[4] + dvColW[4], base);
            // PCIe column: «genN×M» with a «?» for a zero (an absent key
            // coerces to 0 on the wire) and the « (макс genN×M)» tail when
            // the link runs below its maximum (web Strata.tsx:415-420)
            sb1.setLength(0);
            sb1.append("gen").append(d.pcieGen > 0 ? d.pcieGen : '?')
                    .append('×')
                    .append(d.pcieWidth > 0 ? d.pcieWidth : '?');
            if (d.pcieGenMax > 0
                    && (d.pcieGenMax != d.pcieGen
                    || d.pcieWidthMax != d.pcieWidth)) {
                sb1.append(" (").append(topoMax).append(" gen")
                        .append(d.pcieGenMax).append('×')
                        .append(d.pcieWidthMax).append(')');
            }
            Draw.text(canvas, pText, sb1, dvColX[5], base);
        }
        drawTopoHint(canvas, s, ix, rightX, theme);
    }

    /** The topology-hint line under the device table (web .hint.topo-line):
     *  the split stages joined with « · » and « · источник: source». Faint
     *  tiny text, clipped at the card edge (a one-line hint by design). */
    private void drawTopoHint(Canvas canvas, Snapshot s, float ix,
                              float rightX, Theme theme) {
        Snapshot.Topology t = s.topology;
        if (t == null || t.stages.length == 0) {
            return;
        }
        sb1.setLength(0);
        for (int i = 0; i < t.stages.length; i++) {
            Snapshot.Stage st = t.stages[i];
            if (i > 0) {
                sb1.append(" · ");
            }
            sb1.append("stage ").append(st.stage).append(": ")
                    .append(topoLayers).append(' ')
                    .append(st.layerStart).append('–').append(st.layerEnd)
                    .append(" → GPU ").append(st.deviceIndex);
        }
        sb1.append(" · ").append(topoSource).append(": ")
                .append(t.source != null ? t.source : Draw.DASH);
        int save = canvas.save();
        canvas.clipRect(ix, dvHintY - geo.fTiny, rightX,
                dvHintY + geo.fTiny * 2f);
        pText.setColor(theme.textFaint);
        pText.setTextSize(geo.fTiny);
        pText.setTypeface(ScreenFonts.regular());
        Draw.text(canvas, pText, sb1, ix, dvHintY + geo.fTiny * 1.1f);
        // one clip level added: plain restore pops it (API 19-safe;
        // restoreToCount is API 21)
        canvas.restore();
    }
}