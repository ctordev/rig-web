package org.rigweb.kiosk.ui.dash;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import android.graphics.Paint;
import android.graphics.Typeface;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;

/**
 * Geometry regression for the K28 ЦП-strip gap unification (batch K28,
 * user bugs 2026-12-27, measured on three devices): the strip read as
 * unevenly spaced — the old three-tier gap scheme (side max(6, 10u) /
 * mid max(10, 16u) / tight max(5, 8u)) alternated wide and narrow gaps
 * between the load, temperature and battery blocks, and the widest-sample
 * value reservations left visibly empty bands under narrow readings.
 * The fix collapses the three constants into ONE gap rhythm,
 * max(5, 8u), used by every column pair; 8u equals the old tight, so
 * the icon column (K25 inset fix) and the current column keep their
 * exact positions while the main-strip gaps shrink (the fixed-right gap
 * budget drops from side·4 + mid·2 + tight·3 = 96 to 9·8 = 72 at u = 1,
 * feeding 24 px back to the flexing load bar).
 *
 * <p>Four invariants are pinned:
 *
 * <ul>
 * <li>TABLET IDENTITY — at the reference grid (1024x600, u = 1, the
 *     SM-T210-class landscape) every column resolves to the unified-gap
 *     chain, every adjacent pair sits exactly one gap apart, and the
 *     load bar stays far above its 30f clamp (the narrowest real layout
 *     never clamps).</li>
 * <li>ICON COLUMN KEEPS THE K25 POSITION — the icon centre rides
 *     gap + authIconS/2 inside the right inner edge at every u (the
 *     unified gap IS the old tight), including the u floor.</li>
 * <li>HIDDEN CHIP RESERVES NOTHING — with the chip hidden (auth
 *     disabled/unknown) the icon band is not reserved at all: the load
 *     bar absorbs it and the internal rhythm is the same one gap
 *     everywhere (the K22 flex behaviour, unchanged).</li>
 * <li>FLOOR GRID NEVER CLAMPS — at the u = 0.4 clamp floor (410x240)
 *     the fixed-right chain still leaves the load bar above its 30f
 *     minimum with the chip AND the current column reserved.</li>
 * </ul>
 *
 * <p>The android.jar in unit tests is stubbed (isReturnDefaultValues):
 * {@link WidthPaint} stands in for the real metrics exactly like
 * PopupPanelsTest's — plus the one-argument measureText(String)
 * overload, the one CpuPanel actually calls — and the PanelCtx surface
 * (46 methods across four interfaces) is served by a {@link Proxy}:
 * computeMetrics reads exactly one thing from it, the text paint; every
 * other scalar arrives as a parameter. The assertions pin the placement
 * arithmetic given a measurement model, not exact device pixels (the
 * real rendering is the device check).
 */
public class CpuPanelGeometryTest {

    private static final float EPS = 0.01f;

    /**
     * Paint stub with the length-proportional width model of
     * PopupPanelsTest.WidthPaint: digits 0.62, spaces 0.30, other glyphs
     * 0.50 (per em), scaled by the current text size. CpuPanel measures
     * through the one-argument String overload, so that carries the
     * model too.
     */
    private static final class WidthPaint extends Paint {
        private float size;

        @Override
        public Typeface setTypeface(Typeface tf) {
            return tf;
        }

        @Override
        public void setTextSize(float size) {
            this.size = size;
        }

        @Override
        public float measureText(String text) {
            return measureText(text, 0, text.length());
        }

        @Override
        public float measureText(CharSequence text, int start, int end) {
            float w = 0f;
            for (int i = start; i < end; i++) {
                char c = text.charAt(i);
                if (c >= '0' && c <= '9') {
                    w += 0.62f;
                } else if (c == ' ') {
                    w += 0.30f;
                } else {
                    w += 0.50f;
                }
            }
            return w * size;
        }

        @Override
        public float measureText(String text, int start, int end) {
            return measureText((CharSequence) text, start, end);
        }
    }

    /** The context computeMetrics draws from: only the text paint is
      *  ever read (every other scalar arrives as a parameter), so the
      *  46-method interface is served by a proxy that hands out the
      *  paint and defaults the rest (primitive-safe). */
    private static PanelCtx ctxFor(final Paint pText) {
        return (PanelCtx) Proxy.newProxyInstance(
                PanelCtx.class.getClassLoader(),
                new Class<?>[] { PanelCtx.class },
                new InvocationHandler() {
                    @Override
                    public Object invoke(Object proxy, Method method,
                                         Object[] args) {
                        if ("pText".equals(method.getName())) {
                            return pText;
                        }
                        Class<?> rt = method.getReturnType();
                        if (rt == float.class) {
                            return 0f;
                        }
                        if (rt == int.class) {
                            return 0;
                        }
                        if (rt == boolean.class) {
                            return false;
                        }
                        if (rt == long.class) {
                            return 0L;
                        }
                        return null;
                    }
                });
    }

    // ------------------------------------------------- layout fixture

    /**
     * Mirrors MonitorView.computeLayout's numbers for a viewport (banner
     * off): the unit clamp, the typography floors, pad/innerPad/barH,
     * the card metrics and the ЦП strip rect (the thin load bar stack:
     * cpuH = max(20, 26u), the strip at the card margin).
     */
    private static final class Layout {
        final float u;
        final float pad;
        final float innerPad;
        final float fLabel;
        final float fTiny;
        final float barH;
        final float cardR;
        final float borderW;
        final float cpuX;
        final float cpuY;
        final float cpuW;
        final float cpuH;

        Layout(int w, int h) {
            float u0 = Math.min(w / 1024f, h / 600f);
            u = u0 < 0.4f ? 0.4f : u0;
            fTiny = Math.max(12f, 12f * u);
            fLabel = Math.max(15f, 14.5f * u);
            pad = Math.max(5f, 9f * u);
            innerPad = pad;
            cardR = Math.max(6f, 14f * u);
            borderW = Math.max(1f, u);
            barH = Math.max(6f, 9f * u);
            cpuH = Math.max(20f, 26f * u);
            cpuX = pad;
            cpuY = pad;
            cpuW = w - 2 * pad;
        }

        /** The unified strip gap (K28): max(5, 8u) — the old tight. */
        float gap() {
            return Math.max(5f, 8f * u);
        }
    }

    /** Runs computeMetrics with the fixture's numbers. The strip label
      *  is two characters in both dictionaries (CPU / ЦП), so the stub
      *  measures 1.0 em either way. */
    private static CpuPanel strip(Layout L, boolean batCurrent,
                                  boolean authShown) {
        CpuPanel p = new CpuPanel();
        p.layout(L.cpuX, L.cpuY, L.cpuW, L.cpuH);
        p.computeMetrics(ctxFor(new WidthPaint()), L.u, L.fLabel, L.fTiny,
                L.barH, L.innerPad, L.cardR, L.borderW, "ЦП", batCurrent,
                authShown);
        return p;
    }

    /** The right inner edge of the strip card (the icon anchors off it). */
    private static float innerRight(CpuPanel p, Layout L) {
        return L.cpuX + L.cpuW - L.innerPad;
    }

    // --------------------------------------------- tablet identity (u=1)

    /**
     * The reference grid (1024x600 — the SM-T210 landscape, the
     * narrowest real layout): u = 1, gap = 8, the chip AND the current
     * column reserved. Widths under the stub model: «ЦП» 15, «100 %»
     * 39.9, «100 °C» 47.4 at fLabel = 15, «-2000 mA» 51.36 at
     * fTiny = 12; tempBarW = 70, batBarW = 44, batBoltS = 12,
     * authIconS = 13. The chain resolves to the positions below — and
     * every adjacent pair sits exactly one gap (8) apart, where the old
     * scheme alternated 10/16/8. The load bar lands at 575.44, far
     * above the 30f clamp (the old scheme left it 551.44 — the gap fix
     * feeds 24 px of it back to the flexing bar).
     */
    @Test
    public void tabletReferenceGridIdentity() {
        Layout L = new Layout(1024, 600);
        CpuPanel p = strip(L, true, true);

        // the columns (hand-computed from the stub widths above)
        assertEquals(41f, p.cpuBarX(), EPS);      // 9+9+15+8
        assertEquals(575.44f, p.cpuBarW(), EPS);  // 1006-41-389.56
        assertEquals(624.44f, p.cpuValX(), EPS);  // 41+575.44+8
        assertEquals(672.34f, p.tempBarX(), EPS); // 624.44+39.9+8
        assertEquals(750.34f, p.tempValX(), EPS); // 672.34+70+8
        assertEquals(805.74f, p.batBoltX(), EPS); // 750.34+47.4+8
        assertEquals(825.74f, p.batBarX(), EPS);  // 805.74+12+8
        assertEquals(877.74f, p.batValX(), EPS);  // 825.74+44+8
        assertEquals(925.64f, p.batCurX(), EPS);  // 877.74+39.9+8

        // ONE gap rhythm: every adjacent pair is exactly `gap` apart
        float g = L.gap();
        assertEquals(8f, g, EPS);
        assertEquals(g, p.cpuBarX() - (L.cpuX + L.innerPad + 15f), EPS);
        assertEquals(g, p.cpuValX() - (p.cpuBarX() + p.cpuBarW()), EPS);
        assertEquals(g, p.tempBarX() - (p.cpuValX() + 39.9f), EPS);
        assertEquals(g, p.tempValX() - (p.tempBarX() + 70f), EPS);
        assertEquals(g, p.batBoltX() - (p.tempValX() + 47.4f), EPS);
        assertEquals(g, p.batBarX() - (p.batBoltX() + 12f), EPS);
        assertEquals(g, p.batValX() - (p.batBarX() + 44f), EPS);
        assertEquals(g, p.batCurX() - (p.batValX() + 39.9f), EPS);
        // the current column keeps its two single gaps (entry + exit),
        // unchanged by K28: text right edge -> icon left edge
        float iconLeft = innerRight(p, L) - g - p.authIconS();
        assertEquals(g, iconLeft - (p.batCurX() + 51.36f), EPS);

        // the icon column keeps the K25 position: centre gap + s/2
        // inside the right inner edge, right edge one gap inside it
        assertEquals(13f, p.authIconS(), EPS);
        assertEquals(991.5f, p.authIconCx(), EPS); // 1006-8-6.5
        assertEquals(22f, p.authChipCy(), EPS);    // 9 + 26/2
        assertEquals(g, innerRight(p, L) - (p.authIconCx()
                + p.authIconS() / 2f), EPS);

        // the narrowest real layout never clamps the load bar
        assertTrue("load bar above the clamp", p.cpuBarW() > 30f);
    }

    // ------------------------------------- icon column keeps its K25 spot

    /**
     * The K25 inset survives the unification on every unit: the icon
     * centre sits gap + authIconS/2 = max(5, 8u) + max(10, 13u)/2
     * inside the right inner edge — the unified gap IS the old tight,
     * so the position is bit-identical to the K25 formula. The
     * phone-like grid (1440x675, u = 1.125 — height-bound) lands the
     * centre 26.44 px inside the card's right edge (innerPad 10.125 +
     * gap 9 + s/2 7.3125), matching the 26.6 px measured on the POCO
     * capture; the u floor keeps the floors binding (gap 5, s 10).
     */
    @Test
    public void iconColumnKeepsK25Position() {
        // phone-like landscape: u = min(1440/1024, 675/600) = 1.125
        Layout phone = new Layout(1440, 675);
        CpuPanel pp = strip(phone, true, true);
        assertEquals(1.125f, phone.u, EPS);
        assertEquals(9f, phone.gap(), EPS);
        assertEquals(14.625f, pp.authIconS(), EPS);
        assertEquals(1403.4375f, pp.authIconCx(), EPS);
        assertEquals(phone.gap() + pp.authIconS() / 2f,
                innerRight(pp, phone) - pp.authIconCx(), EPS);
        // the screen-edge offset the user measures: innerPad + gap + s/2
        assertEquals(26.4375f, (phone.cpuX + phone.cpuW) - pp.authIconCx(),
                EPS);
        assertEquals(phone.cpuY + phone.cpuH / 2f, pp.authChipCy(), EPS);

        // the u floor (410x240 -> u = 0.4): the floors bind
        Layout floor = new Layout(410, 240);
        CpuPanel fp = strip(floor, true, true);
        assertEquals(0.4f, floor.u, EPS);
        assertEquals(5f, floor.gap(), EPS);
        assertEquals(10f, fp.authIconS(), EPS);
        assertEquals(390f, fp.authIconCx(), EPS); // 400-5-5
        assertEquals(floor.gap() + fp.authIconS() / 2f,
                innerRight(fp, floor) - fp.authIconCx(), EPS);
        assertEquals(floor.cpuY + floor.cpuH / 2f, fp.authChipCy(), EPS);
    }

    // --------------------------------------- hidden chip reserves nothing

    /**
     * The default identity (auth disabled/unknown — the chip never
     * shows): the reservation stays empty (K22), so the icon band is
     * NOT taken from the strip — the load bar absorbs it (575.44 ->
     * 604.44 at u = 1, +29 = gap + s + gap) and the internal rhythm is
     * the same one gap everywhere. The rightmost column with the chip
     * hidden is the current text, which ends exactly at the inner edge
     * — the pre-existing flush behaviour, identical under the old gap
     * scheme (no regression either way).
     */
    @Test
    public void hiddenChipReservesNothing() {
        Layout L = new Layout(1024, 600);
        CpuPanel shown = strip(L, true, true);
        CpuPanel hidden = strip(L, true, false);

        assertFalse(hidden.authChipShown());
        assertTrue(shown.authChipShown());
        // the band the chip reserved: gap + icon + gap
        float band = L.gap() + shown.authIconS() + L.gap();
        assertEquals(29f, band, EPS);
        // the load bar absorbs exactly the band
        assertEquals(shown.cpuBarW() + band, hidden.cpuBarW(), EPS);
        assertEquals(604.44f, hidden.cpuBarW(), EPS);
        // the right group shifts right by exactly the band
        assertEquals(shown.batValX() + band, hidden.batValX(), EPS);
        assertEquals(906.74f, hidden.batValX(), EPS);
        assertEquals(shown.batCurX() + band, hidden.batCurX(), EPS);
        assertEquals(954.64f, hidden.batCurX(), EPS);
        // the internal rhythm is the same one gap everywhere
        assertEquals(L.gap(), hidden.cpuValX()
                - (hidden.cpuBarX() + hidden.cpuBarW()), EPS);
        assertEquals(L.gap(), hidden.tempBarX()
                - (hidden.cpuValX() + 39.9f), EPS);
        assertEquals(L.gap(), hidden.batBarX()
                - (hidden.batBoltX() + 12f), EPS);
        assertEquals(L.gap(), hidden.batCurX()
                - (hidden.batValX() + 39.9f), EPS);
        // the current text ends exactly at the inner edge (flush, as
        // under the old scheme — the icon band simply is not there)
        assertEquals(0f, innerRight(hidden, L)
                - (hidden.batCurX() + 51.36f), EPS);
    }

    // --------------------------------------------- floor grid never clamps

    /**
     * The fixed-right math on the tightest grid the clamp allows
     * (410x240 -> u = 0.4): with the chip AND the current column
     * reserved, the chain still leaves the load bar above its 30f
     * minimum — 46.44 px, no clamp, no overflow (the icon right edge
     * ends one gap = 5 inside the inner edge, the current text one gap
     * clear of the icon).
     */
    @Test
    public void floorGridNeverClamps() {
        Layout L = new Layout(410, 240);
        CpuPanel p = strip(L, true, true);

        assertEquals(30f, p.cpuBarX(), EPS);      // 5+5+15+5
        assertEquals(46.44f, p.cpuBarW(), EPS);   // 400-30-323.56
        assertTrue("load bar above the clamp", p.cpuBarW() > 30f);
        assertEquals(81.44f, p.cpuValX(), EPS);
        assertEquals(126.34f, p.tempBarX(), EPS);
        assertEquals(181.34f, p.tempValX(), EPS);
        assertEquals(233.74f, p.batBoltX(), EPS);
        assertEquals(248.74f, p.batBarX(), EPS);
        assertEquals(283.74f, p.batValX(), EPS);
        assertEquals(328.64f, p.batCurX(), EPS);
        // the icon fits: left edge one gap right of the current text,
        // right edge one gap inside the inner edge
        float iconLeft = innerRight(p, L) - L.gap() - p.authIconS();
        assertEquals(385f, iconLeft, EPS);
        assertEquals(L.gap(), iconLeft - (p.batCurX() + 51.36f), EPS);
        assertEquals(L.gap(), innerRight(p, L)
                - (p.authIconCx() + p.authIconS() / 2f), EPS);
    }
}
