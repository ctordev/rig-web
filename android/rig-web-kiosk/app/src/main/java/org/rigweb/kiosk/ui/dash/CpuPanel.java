package org.rigweb.kiosk.ui.dash;

import android.graphics.Canvas;
import android.graphics.Paint;

import org.rigweb.kiosk.net.Snapshot;
import org.rigweb.kiosk.sys.BatteryMonitor;
import org.rigweb.android.common.Draw;
import org.rigweb.android.common.ScreenFonts;
import org.rigweb.kiosk.ui.Theme;

/**
 * The ЦП strip card (refactor plan §4.2, wave A step 3): label, 0-100
 * load bar and % value, package temperature bar (40..80 °C ramp, growing
 * past 80) and the tablet charge group — bolt (charging only), mini bar,
 * % value and the raw-signed pack current — all on one line. Moved
 * verbatim from MonitorView (computeCpuCard/drawCpuCard): the panel owns
 * the strip geometry and the measured text widths; every draw resource
 * (Paints, StringBuilders, theme, battery scalars) arrives through the
 * PanelCtx draw context (kiosk-perf 0.6.27 design §3.2), so the same
 * code runs on the main thread (the facade's resources) and on the bake
 * worker (its own clones and captured scalars) — zero allocations in the
 * draw path.
 */
public final class CpuPanel {

    private static final double TEMP_BAR_LO = 40.0;
    private static final double TEMP_BAR_HI = 80.0;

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
    // auth chip column (K22 B): the right-most strip column, reserved
    // only while the facade shows the chip (the server answered
    // enabled=true — web AuthChip semantics). K25 (user decision
    // 2026-12-26: minimal): the chip is icon-only, so the column is
    // the icon band plus its gaps — no label is measured. The chip
    // itself draws on the main thread over the baked strip
    // (MonitorView.drawAuthChip), the panel owns only the reservation
    // and the column geometry
    private boolean authChipShown;
    private float authIconCx;
    private float authChipCy;
    private float authIconS;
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

    /** Outer rect of the strip, set by the facade layout branches. */
    public void layout(float x, float y, float w, float h) {
        cpuX = x;
        cpuY = y;
        cpuW = w;
        cpuH = h;
    }

    /**
     * ЦП collapses to a simple strip (user decision 2026-12-20): label,
     * 0-100 load bar and % value, then the package temperature bar (40..80 °C
     * ramp, growing past 80) and the tablet charge group — bolt (charging
     * only), mini bar, % value and the raw-signed pack current — all on one
     * line. The per-core grid, the temperature frame and the load chart were
     * removed; the speed card is the main block.
     *
     * <p>K28 (user bug 2026-12-27): every column pair is separated by
     * ONE gap rhythm — max(5, 8·u) — instead of the old three-tier
     * side/mid/tight scheme; the unified gap equals the old tight, so
     * the icon and the current column do not move and only the
     * main-strip gaps shrink.
     *
     * The current column is conditional (user request 2026-12-23): when
     * {@code batCurrent} is false no current text is drawn and its width
     * (plus the gap before it) is not reserved, so the load bar grows into
     * the freed space instead of leaving a hole. The facade re-runs the
     * layout when the source availability flips.
     *
     * <p>The auth chip column (K22 B, icon-only since K25) follows the
     * same conditional shape: {@code authShown} false (server answered
     * enabled=false or has not answered yet) reserves nothing; true
     * reserves the [gap][icon][trailing gap] band anchored at the right
     * inner edge and the load bar gives up that width. The chip itself
     * is NOT drawn here — the baked body carries the strip only,
     * MonitorView draws the chip over it on the main thread (the bake
     * worker never sees the live auth state).
     */
    public void computeMetrics(PanelCtx ctx, float u, float fLabel,
                               float fTiny, float barH, float innerPad,
                               float cardR, float borderW, String lblCpu,
                               boolean batCurrent, boolean authShown) {
        Paint pText = ctx.pText();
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
        batCurW = batCurrent ? pText.measureText("-2000 mA") : 0f;
        // the auth chip is icon-only (K25): nothing to measure at the
        // tiny size — the reservation is the [gap][icon][trailing gap]
        // band (user bug 2026-12-27: the icon used to end flush with
        // the inner edge and read as glued to the card border)
        authChipShown = authShown;
        authIconS = Math.max(10f, 13f * u);
        // K28 (user bug 2026-12-27: the ЦП strip read as unevenly
        // spaced): ONE gap rhythm for the whole strip. The old
        // three-tier scheme (side max(6, 10u) / mid max(10, 16u) /
        // tight max(5, 8u)) alternated wide and narrow gaps between
        // the blocks; 8u equals the old tight, so the icon and the
        // current column keep their exact positions (the K25 inset
        // fix stands) while the main-strip gaps shrink.
        float gap = Math.max(5f, 8f * u);
        tempBarW = Math.max(50f, 70f * u);
        batBarW = Math.max(30f, 44f * u);
        batBoltS = Math.max(10f, 12f * u);
        cpuBarY = cpuY + (cpuH - barH) / 2f;
        float x = cpuX + innerPad + cpuLabelW + gap;
        cpuBarX = x;
        // the load bar flexes between the label and the fixed right groups;
        // the current column (gap + text) only counts while it is drawn
        // and the auth chip column (gap + icon + trailing gap) only while
        // the chip shows (K22 B, icon-only since K25)
        float fixedRight = cpuValW + gap + gap + tempBarW + gap + tempValW
                + gap + batBoltS + gap + batBarW + gap + batValW
                + (batCurrent ? gap + batCurW : 0f)
                + (authChipShown ? gap + authIconS + gap : 0f);
        cpuBarW = Math.max(30f, (cpuX + cpuW - innerPad) - x - fixedRight);
        cpuValX = cpuBarX + cpuBarW + gap;
        tempBarX = cpuValX + cpuValW + gap;
        tempValX = tempBarX + tempBarW + gap;
        batBoltX = tempValX + tempValW + gap;
        batBarX = batBoltX + batBoltS + gap;
        batValX = batBarX + batBarW + gap;
        batCurX = batValX + batValW + gap;
        if (authChipShown) {
            // icon-only chip (K25), right-anchored with a trailing gap
            // (user bug 2026-12-27: the icon ended exactly at the card's
            // inner edge — glued to the border). Resolved from the right
            // instead of chained off the battery column, so the 30f
            // load-bar clamp can never push the icon outside the card
            // (when it clamps, the battery-current text may crowd the
            // icon — the pre-existing clamp trade-off); the icon's right
            // edge sits one strip gap inside the inner edge, the centre
            // rides the strip's centre line. Since K28 that gap is the
            // same single constant every column uses — and it equals
            // the old tight, so the icon keeps its exact K25 position.
            float iconX = (cpuX + cpuW - innerPad) - gap - authIconS;
            authIconCx = iconX + authIconS / 2f;
            authChipCy = cpuY + cpuH / 2f;
        }
    }

    // ------------------------------------------- auth chip accessors (K22 B)

    /** Whether the last computeMetrics reserved the auth chip column. */
    public boolean authChipShown() {
        return authChipShown;
    }

    /** Chip icon centre x (valid only while {@link #authChipShown()}). */
    public float authIconCx() {
        return authIconCx;
    }

    /** Chip icon centre y = the strip centre line. */
    public float authChipCy() {
        return authChipCy;
    }

    /** Chip icon size (the strip rhythm: max(10, 13u)). */
    public float authIconS() {
        return authIconS;
    }

    // ------------------------------------------------ test pins (K28)
    // Package-private column views for CpuPanelGeometryTest (same
    // package): the geometry test pins the unified-gap scheme with
    // these. Production code never reads them — draw() uses the
    // fields directly.

    float cpuBarX() {
        return cpuBarX;
    }

    float cpuBarW() {
        return cpuBarW;
    }

    float cpuValX() {
        return cpuValX;
    }

    float tempBarX() {
        return tempBarX;
    }

    float tempValX() {
        return tempValX;
    }

    float batBoltX() {
        return batBoltX;
    }

    float batBarX() {
        return batBarX;
    }

    float batValX() {
        return batValX;
    }

    float batCurX() {
        return batCurX;
    }

    public void draw(Canvas canvas, PanelCtx ctx, Snapshot s, double load) {
        Theme theme = ctx.theme();
        Paint pText = ctx.pText();
        Paint pBorder = ctx.pBorder();
        Paint pFill = ctx.pFill();
        Paint pTrack = ctx.pTrack();
        Paint pCard = ctx.pCard();
        StringBuilder sb1 = ctx.sb1();
        StringBuilder sb2 = ctx.sb2();
        StringBuilder sb3 = ctx.sb3();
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
        Draw.text(canvas, pText, sbStat(sb3, load, 0, " %"), cpuValX,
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
            Draw.text(canvas, pText, sbStat(sb3, temp, 0, " °C"), tempValX,
                    Draw.baseline(pText, cy));
        }

        // tablet charge (sticky ACTION_BATTERY_CHANGED): green + bolt while
        // charging, AMBER while discharging, RED below 30 %, grey when
        // unknown (user decision 2026-12-20) — the direction follows the
        // raw gauge sign (positive = charging, negative = discharging,
        // measured on the SM-T210); the pack current prints with that same
        // raw sign. The scalars arrive through the context: the main
        // thread reads the live BatteryMonitor, the bake worker the
        // captured ones (design §3.6 — battery is baked into the body).
        int pct = ctx.batteryLevel();
        if (pct < 0) {
            pText.setColor(theme.textDim);
            pText.setTypeface(ScreenFonts.regular());
            Draw.text(canvas, pText, Draw.DASH, batValX,
                    Draw.baseline(pText, cy));
        } else {
            int dir = ctx.batteryDir();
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
            if (ctx.batteryHasCurrent()) {
                pText.setColor(col);
                pText.setTextSize(fTiny);
                pText.setTypeface(ScreenFonts.regular());
                sb2.setLength(0);
                sb2.append(ctx.batteryMa()).append(" mA");
                Draw.text(canvas, pText, sb2, batCurX,
                        Draw.baseline(pText, cy));
            }
        }
    }

    private static StringBuilder sbStat(StringBuilder sb, double v,
                                        int decimals, String suffix) {
        sb.setLength(0);
        Draw.fmtFixed(sb, v, decimals);
        if (suffix != null) {
            sb.append(suffix);
        }
        return sb;
    }

    private static float clamp01(float v) {
        return v < 0f ? 0f : (v > 100f ? 100f : v);
    }
}
