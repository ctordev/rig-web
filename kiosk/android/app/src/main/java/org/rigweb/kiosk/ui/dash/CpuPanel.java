package org.rigweb.kiosk.ui.dash;

import android.graphics.Canvas;
import android.graphics.Paint;

import org.rigweb.kiosk.net.Snapshot;
import org.rigweb.kiosk.sys.BatteryMonitor;
import org.rigweb.kiosk.ui.Draw;
import org.rigweb.kiosk.ui.ScreenFonts;
import org.rigweb.kiosk.ui.Theme;

/**
 * The ЦП strip card (refactor plan §4.2, wave A step 3): label, 0-100
 * load bar and % value, package temperature bar (40..80 °C ramp, growing
 * past 80) and the tablet charge group — bolt (charging only), mini bar,
 * % value and the raw-signed pack current — all on one line. Moved
 * verbatim from MonitorView (computeCpuCard/drawCpuCard): the panel owns
 * the strip geometry and the measured text widths; the Paint fields and
 * the StringBuilder pools stay the facade's and arrive through the
 * constructor (zero allocations in the draw path).
 */
public final class CpuPanel {

    private static final double TEMP_BAR_LO = 40.0;
    private static final double TEMP_BAR_HI = 80.0;

    private final Paint pText;
    private final Paint pBorder;
    private final Paint pFill;
    private final Paint pTrack;
    private final Paint pCard;
    private final StringBuilder sb1;
    private final StringBuilder sb2;
    private final StringBuilder sb3;

    // strip geometry + measured text widths (panel-owned state)
    private float cpuX;
    private float cpuY;
    private float cpuW;
    private float cpuH;
    private float cpuLabelW;
    private float cpuValW;
    private float cpuBarX;
    private float cpuBarY;
    private float cpuBarW;
    private float cpuValX;
    private float tempBarX;
    private float tempBarW;
    private float tempValX;
    private float tempValW;
    private float batBoltX;
    private float batBoltS;
    private float batBarX;
    private float batBarW;
    private float batValX;
    private float batValW;
    private float batCurX;
    private float batCurW;
    // battery bookkeeping of the last drawn frame (write-only record)
    private int drawnBatLevel = -1;
    private int drawnBatDir = -1;
    private int drawnBatMa = Integer.MIN_VALUE;
    // the strip label, handed in with computeMetrics (string res read by
    // the facade once) and read by draw
    private String pCpuLabel;

    // layout inputs refreshed by computeMetrics (the facade recomputes
    // them in computeLayout before calling in)
    private float fLabel;
    private float fTiny;
    private float barH;
    private float innerPad;
    private float cardR;
    private float borderW;

    public CpuPanel(Paint pText, Paint pBorder, Paint pFill, Paint pTrack,
                    Paint pCard, StringBuilder sb1, StringBuilder sb2,
                    StringBuilder sb3) {
        this.pText = pText;
        this.pBorder = pBorder;
        this.pFill = pFill;
        this.pTrack = pTrack;
        this.pCard = pCard;
        this.sb1 = sb1;
        this.sb2 = sb2;
        this.sb3 = sb3;
    }

    /** Outer rect of the strip, set by the facade layout branches. */
    public void layout(float x, float y, float w, float h) {
        cpuX = x;
        cpuY = y;
        cpuW = w;
        cpuH = h;
    }

    /** Battery bookkeeping of the frame about to draw (was written in
     *  onDraw before the card draw; the record is write-only). */
    public void noteBattery(int level, int dir, int ma) {
        drawnBatLevel = level;
        drawnBatDir = dir;
        drawnBatMa = ma;
    }

    /**
     * ЦП collapses to a simple strip (user decision 2026-12-20): label,
     * 0-100 load bar and % value, then the package temperature bar (40..80 °C
     * ramp, growing past 80) and the tablet charge group — bolt (charging
     * only), mini bar, % value and the raw-signed pack current — all on one
     * line. The per-core grid, the temperature frame and the load chart were
     * removed; the speed card is the main block.
     */
    public void computeMetrics(float u, float fLabel, float fTiny, float barH,
                               float innerPad, float cardR, float borderW,
                               String lblCpu) {
        this.fLabel = fLabel;
        this.fTiny = fTiny;
        this.barH = barH;
        this.innerPad = innerPad;
        this.cardR = cardR;
        this.borderW = borderW;
        pCpuLabel = lblCpu;
        pText.setTextSize(fLabel);
        pText.setTypeface(ScreenFonts.regular());
        cpuLabelW = pText.measureText(lblCpu);
        cpuValW = pText.measureText("100 %"); // widest load sample
        tempValW = pText.measureText("100 °C"); // widest temp sample
        batValW = pText.measureText("100 %");
        pText.setTextSize(fTiny);
        batCurW = pText.measureText("-2000 mA"); // widest current sample
        float side = Math.max(6f, 10f * u);
        float mid = Math.max(10f, 16f * u);
        float tight = Math.max(5f, 8f * u);
        tempBarW = Math.max(50f, 70f * u);
        batBarW = Math.max(30f, 44f * u);
        batBoltS = Math.max(10f, 12f * u);
        cpuBarY = cpuY + (cpuH - barH) / 2f;
        float x = cpuX + innerPad + cpuLabelW + side;
        cpuBarX = x;
        // the load bar flexes between the label and the fixed right groups
        float fixedRight = cpuValW + side + mid + tempBarW + side + tempValW
                + mid + batBoltS + side + batBarW + side + batValW + tight
                + batCurW;
        cpuBarW = Math.max(30f, (cpuX + cpuW - innerPad) - x - fixedRight);
        cpuValX = cpuBarX + cpuBarW + side;
        tempBarX = cpuValX + cpuValW + mid;
        tempValX = tempBarX + tempBarW + side;
        batBoltX = tempValX + tempValW + mid;
        batBarX = batBoltX + batBoltS + side;
        batValX = batBarX + batBarW + side;
        batCurX = batValX + batValW + tight;
    }

    public void draw(Canvas canvas, Snapshot s, Theme theme, double load,
                     BatteryMonitor battery) {
        pBorder.setColor(theme.border); // the banner re-colored it
        Draw.card(canvas, pCard, pBorder, cpuX, cpuY, cpuW, cpuH, cardR,
                borderW);

        // label | load bar | value | temp bar | value | battery | value
        float cy = cpuY + cpuH / 2f;
        pText.setColor(theme.textDim);
        pText.setTextSize(fLabel);
        pText.setTypeface(ScreenFonts.regular());
        Draw.text(canvas, pText, pCpuLabel, cpuX + innerPad,
                Draw.baseline(pText, cy));

        pFill.setColor(theme.blue);
        Draw.bar(canvas, pTrack, pFill, cpuBarX, cpuBarY, cpuBarW, barH,
                Double.isNaN(load) ? -1f : clamp01((float) load) / 100f,
                barH / 2f, theme.border);

        pText.setColor(theme.text);
        pText.setTextSize(fLabel);
        pText.setTypeface(ScreenFonts.bold());
        Draw.text(canvas, pText, sbStat(load, 0, " %"), cpuValX,
                Draw.baseline(pText, cy));

        // package temperature: the bar and the value share the 40..80 °C
        // ramp colour (heat.ts tempColor); above 80 the scale grows with
        // the reading, below 40 the bar stays empty
        double temp = s.cpu != null ? s.cpu.tempC : Double.NaN;
        if (Double.isNaN(temp)) {
            pText.setColor(theme.textDim);
            pText.setTypeface(ScreenFonts.regular());
            Draw.text(canvas, pText, Draw.DASH, tempValX,
                    Draw.baseline(pText, cy));
        } else {
            double hi = Math.max(TEMP_BAR_HI, temp);
            float frac = (float) ((temp - TEMP_BAR_LO) / (hi - TEMP_BAR_LO));
            int tempCol = theme.tempLut[Theme.tempBucket(temp)];
            pFill.setColor(tempCol);
            Draw.bar(canvas, pTrack, pFill, tempBarX, cpuBarY, tempBarW, barH,
                    frac < 0f ? 0f : (frac > 1f ? 1f : frac), barH / 2f,
                    theme.border);
            pText.setColor(tempCol);
            pText.setTypeface(ScreenFonts.bold());
            Draw.text(canvas, pText, sbStat(temp, 0, " °C"), tempValX,
                    Draw.baseline(pText, cy));
        }

        // tablet charge (sticky ACTION_BATTERY_CHANGED): green + bolt while
        // charging, AMBER while discharging, RED below 30 %, grey when
        // unknown (user decision 2026-12-20) — the direction follows the
        // raw gauge sign (positive = charging, negative = discharging,
        // measured on the SM-T210); the pack current prints with that same
        // raw sign.
        int pct = battery.levelPct();
        if (pct < 0) {
            pText.setColor(theme.textDim);
            pText.setTypeface(ScreenFonts.regular());
            Draw.text(canvas, pText, Draw.DASH, batValX,
                    Draw.baseline(pText, cy));
        } else {
            int dir = battery.stateDir();
            // discharge amber, red only below 30 % (BatteryMonitor.toneOf)
            int tone = BatteryMonitor.toneOf(dir, pct);
            int col = tone == 1 ? theme.ok : tone == 2 ? theme.warn
                    : tone == 3 ? theme.err : theme.dim;
            if (tone == 1) {
                pFill.setColor(col);
                Draw.iconBolt(canvas, pFill, batBoltX + batBoltS / 2f, cy,
                        batBoltS);
            }
            pFill.setColor(col);
            Draw.bar(canvas, pTrack, pFill, batBarX, cpuBarY, batBarW, barH,
                    pct / 100f, barH / 2f, theme.border);
            pText.setColor(theme.text);
            pText.setTextSize(fLabel);
            pText.setTypeface(ScreenFonts.bold());
            sb1.setLength(0);
            sb1.append(pct).append(" %");
            Draw.text(canvas, pText, sb1, batValX, Draw.baseline(pText, cy));
            if (battery.hasCurrent()) {
                pText.setColor(col);
                pText.setTextSize(fTiny);
                pText.setTypeface(ScreenFonts.regular());
                sb2.setLength(0);
                sb2.append(battery.currentMa()).append(" mA");
                Draw.text(canvas, pText, sb2, batCurX,
                        Draw.baseline(pText, cy));
            }
        }
    }

    private StringBuilder sbStat(double v, int decimals, String suffix) {
        sb3.setLength(0);
        Draw.fmtFixed(sb3, v, decimals);
        if (suffix != null) {
            sb3.append(suffix);
        }
        return sb3;
    }

    private static float clamp01(float v) {
        return v < 0f ? 0f : (v > 100f ? 100f : v);
    }
}