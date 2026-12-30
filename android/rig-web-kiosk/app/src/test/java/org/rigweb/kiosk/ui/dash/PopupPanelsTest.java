package org.rigweb.kiosk.ui.dash;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;
import org.rigweb.kiosk.ui.settings.SettingsSections;

import android.graphics.Paint;
import android.graphics.Typeface;
import org.rigweb.android.common.ScreenFonts;

/**
 * Geometry regression for the two dashboard popup panels (quick
 * brightness panel + swipe nav panel), batch K4 — user feedback
 * 2026-12-25: the settings-screen DPI-proportional control scaling
 * (K3) pleased the user, «сделать так же для контролов на дашборд».
 * Before the fix the panel geometry was a pure pixel ratio (u =
 * min(w/1024, h/600)): on a 720 px density-2.0 phone u = 0.70 and
 * every px value then shrank AGAIN by density in physical terms — the
 * quick panel collapsed to a 44 px = 22 dp strip with a 30 px = 15 dp
 * theme button and a 16 px = 8 dp slider touch band. Four invariants:
 *
 * <ul>
 * <li>TABLET IDENTITY — at the reference grid (1024x600, density 1.0,
 * the SM-T210-class AVD) every resolved dimension equals the pre-fix
 * formula evaluated at u = 1 (uC = clamp((w/density)/1024, 0.7, 1) =
 * 1.0 there, density = 1). Pinned, never edited.</li>
 * <li>PHONE PORTRAIT — the control geometry follows the physical
 * screen width in dp (uC = 0.7 floor binds on 360-dp phones) with the
 * old max(...) floors expressed in PHYSICAL terms, so every touch
 * target stays >= SettingsSections.TOUCH_MIN_DP (24 dp): theme button
 * 30 dp, panel height (the pills' hit band) 44 dp, slider touch band
 * 32 dp full. Panel text keeps its reference-grid physical size (K1
 * density floor).</li>
 * <li>CLAMP BOUNDS — a 512-dp-wide device sits below the floor (uC =
 * 0.7), a 1280-dp device above the cap (uC = 1.0).</li>
 * <li>NO OVERFLOW — on phones and in landscape both panels stay
 * inside the screen, their controls inside the panels, the pills
 * disjoint; the shared popup height coupling (navPanelH ==
 * quickPanelH, user correction 2026-12-21) holds everywhere.</li>
 * </ul>
 *
 * The android.jar in unit tests is stubbed, so {@link WidthPaint}
 * stands in for the real metrics with the length-proportional width
 * model of SettingsSectionsTest.WidthPaint; the assertions are about
 * the placement logic given a measurement, not exact device pixels
 * (the real rendering is the device check). ScreenFonts is never
 * ensured in JVM tests, so regular() returns null — the stub typeface
 * setter absorbs it.
 */
public class PopupPanelsTest {

    /**
     * Paint stub with a length-proportional width model: digits 0.62,
     * spaces 0.30, other glyphs 0.50 (per em), scaled by the current
     * text size like the real Paint.measureText (the pill widths feed
     * the panel widths — the size scaling is load-bearing).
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

    // The nav labels are identical in both dictionaries (res/values and
    // res/values-ru strings.xml: nav_models / nav_strata / nav_settings);
    // nav_stats differs («Stats» / «Статистика») — the pins below use the
    // ENGLISH labels, the longer Russian one is covered by the overflow
    // grid margins (10 chars x 0.5 em still fits both 360-dp phones).
    private static final String NAV_MODELS = "Models";
    private static final String NAV_STRATA = "Strata";
    private static final String NAV_SETTINGS = "Settings";
    private static final String NAV_STATS = "Stats";

    private static final float EPS = 0.01f;

    /**
     * Drives compute() with the layout numbers MonitorView.computeLayout
     * derives per viewport (mirrored here exactly like GpuPanelTest's
     * Layout fixture): u = max(0.4, min(w/1024, h/600)), pad/gap from
     * u, footerY = h - pad.
     */
    private static PopupPanels compute(int w, int h, float density) {
        float u = Math.min(w / 1024f, h / 600f);
        if (u < 0.4f) {
            u = 0.4f;
        }
        float pad = Math.max(5f, 9f * u);
        float gap = Math.max(4f, 7f * u);
        PopupPanels p = new PopupPanels();
        p.compute(w, density, h - pad, pad, gap, new WidthPaint(),
                NAV_MODELS, NAV_STRATA, NAV_SETTINGS, NAV_STATS);
        return p;
    }

    // ------------------------------------------------- tablet identity

    /**
     * The reference grid (1024x600, density 1.0 — the SM-T210-class
     * AVD) must resolve EXACTLY the pre-fix geometry: every constant
     * below is the old pixel-ratio formula evaluated at u = 1
     * (max(44, 56 u) = 56, min(w - 2*pad, 460 u) = 460 with pad = 9,
     * max(30, 36 u) = 36, ...); uC = 1.0 and density = 1.0, so the new
     * physical expressions reduce to the same floats bit-for-bit.
     * The shared popup height coupling is pinned here too.
     */
    @Test
    public void tabletReferenceGridIdentity() {
        PopupPanels p = compute(1024, 600, 1.0f);

        assertEquals(1.0f, p.uC, EPS);
        // panel text: 15 x max(density, w/1024) = 15 px = the old fLabel
        assertEquals(15f, p.navTextSize, EPS);

        // quick panel (footerY = 591, gap = 7, pad = 9)
        assertEquals(56f, p.quickPanelH, EPS);
        assertEquals(460f, p.quickPanelW, EPS);
        assertEquals(282f, p.quickPanelX, EPS);
        assertEquals(528f, p.quickPanelY, EPS);
        assertEquals(5f, p.quickTrackH, EPS);
        assertEquals(10f, p.quickThumbR, EPS);
        assertEquals(2f, p.quickThumbRingW, EPS);
        assertEquals(20f, p.quickSliderBand, EPS);   // min(max(16,20), 28)
        assertEquals(36f, p.quickBtnSize, EPS);
        assertEquals(692f, p.quickBtnX, EPS);        // 282+460-14-36
        assertEquals(538f, p.quickBtnY, EPS);        // 528+(56-36)/2
        assertEquals(20f, p.quickGlyphSize, EPS);
        assertEquals(306f, p.quickGlyphCx, EPS);     // 282+14+10
        assertEquals(556f, p.quickGlyphCy, EPS);     // 528+56/2
        assertEquals(330f, p.quickSliderX, EPS);     // 306+10+14
        assertEquals(348f, p.quickSliderW, EPS);     // 692-14-330
        assertEquals(556f, p.quickSliderCy, EPS);

        // nav panel: stub widths — every label letter 0.5 em, so
        // Models/Strata 45 px, Settings 60 px, Stats 37.5 px at the
        // 15 px text size
        assertEquals(12f, p.navBtnPadX, EPS);
        assertEquals(69f, p.navBtnW[0], EPS);        // 45+2*12
        assertEquals(69f, p.navBtnW[1], EPS);
        assertEquals(84f, p.navBtnW[2], EPS);        // 60+2*12
        assertEquals(61.5f, p.navBtnW[3], EPS);      // 37.5+2*12
        assertEquals(337.5f, p.navPanelW, EPS);      // 283.5+3*10+2*12
        assertEquals(56f, p.navPanelH, EPS);         // shared height
        assertEquals(p.quickPanelH, p.navPanelH, 0f);
        assertEquals(343.25f, p.navPanelX, EPS);     // (1024-337.5)/2
        assertEquals(528f, p.navPanelY, EPS);
        assertEquals(355.25f, p.navBtnX[0], EPS);    // 343.25+12
        assertEquals(434.25f, p.navBtnX[1], EPS);    // 355.25+69+10
        assertEquals(513.25f, p.navBtnX[2], EPS);    // 434.25+69+10
        assertEquals(607.25f, p.navBtnX[3], EPS);    // 513.25+84+10
    }

    // ---------------------------------------------------- phone portrait

    /**
     * The reported bug case (batch K4): a 720 px-wide portrait phone at
     * density 2.0 — 360 dp physical. The old pixel ratio gave u = 0.70
     * and the panels collapsed physically (22 dp strip, 15 dp button,
     * 8 dp touch band). Now uC = clamp(360/1024, 0.7, 1) = 0.7 (the
     * floor binds) and every dimension carries its reference physical
     * size scaled by uC, converted through density — with the physical
     * floors: panel 44 dp, button 30 dp, touch band 32 dp full, all
     * above the 24 dp minimum. Panel text keeps the reference physical
     * size (30 px = 15 dp), the K1 density floor.
     */
    @Test
    public void phonePortraitControlsScalePhysically() {
        PopupPanels p = compute(720, 1280, 2.0f);

        assertEquals(0.7f, p.uC, EPS);   // floor binds: 360/1024 < 0.7
        assertEquals(30f, p.navTextSize, EPS);   // 15 x density = 15 dp
        assertTrue("panel text physical dp",
                p.navTextSize / 2.0f >= 15f);

        // quick panel: 44 dp strip (the old 22 dp bug, doubled)
        assertEquals(88f, p.quickPanelH, EPS);   // max(44, 56x0.7)x2
        assertEquals(44f, p.quickPanelH / 2.0f, EPS);
        assertEquals(644f, p.quickPanelW, EPS);  // 460x0.7x2 (bound free)
        assertEquals(38f, p.quickPanelX, EPS);
        assertEquals(1180.75f, p.quickPanelY, EPS);
        assertEquals(10f, p.quickTrackH, EPS);   // 5 dp
        assertEquals(16f, p.quickThumbR, EPS);   // 8 dp visual thumb
        assertEquals(4f, p.quickThumbRingW, EPS);
        // slider touch band: 16 dp half-extent = 32 dp full >= 24 dp
        assertEquals(32f, p.quickSliderBand, EPS);
        assertTrue("slider band dp",
                2f * p.quickSliderBand / 2.0f >= SettingsSections.TOUCH_MIN_DP);
        // theme button: 30 dp >= 24 dp touch minimum
        assertEquals(60f, p.quickBtnSize, EPS);
        assertTrue("button dp",
                p.quickBtnSize / 2.0f >= SettingsSections.TOUCH_MIN_DP);
        assertEquals(602f, p.quickBtnX, EPS);    // 38+644-20-60
        assertEquals(32f, p.quickGlyphSize, EPS);   // 16 dp
        assertEquals(74f, p.quickGlyphCx, EPS);     // 38+20+16
        assertEquals(114f, p.quickSliderX, EPS);    // 74+16+24
        assertEquals(464f, p.quickSliderW, EPS);    // 602-24-114 (derived)
        // the slider never reaches the button: right edge = btnX - qGap
        assertEquals(p.quickBtnX - 24f,
                p.quickSliderX + p.quickSliderW, EPS);

        // nav panel: pills at 15 dp physical text, 8.4 dp padX, 7 dp gap
        assertEquals(16.8f, p.navBtnPadX, EPS);   // 12x0.7x2
        assertEquals(123.6f, p.navBtnW[0], EPS);  // 90+2x16.8
        assertEquals(123.6f, p.navBtnW[1], EPS);
        assertEquals(153.6f, p.navBtnW[2], EPS);  // 120+2x16.8
        assertEquals(108.6f, p.navBtnW[3], EPS);  // 75+2x16.8 (Stats)
        assertEquals(585f, p.navPanelW, EPS);     // 509.4+3x14+2x16.8
        assertEquals(p.quickPanelH, p.navPanelH, 0f);   // shared height
        assertEquals(67.5f, p.navPanelX, EPS);    // (720-585)/2
        assertEquals(84.3f, p.navBtnX[0], EPS);   // 67.5+16.8
        assertTrue("pill height dp (hit band)",
                p.navPanelH / 2.0f >= SettingsSections.TOUCH_MIN_DP);
        assertTrue("pill width dp",
                p.navBtnW[0] / 2.0f >= SettingsSections.TOUCH_MIN_DP);
    }

    // ------------------------------------------------------- clamp bounds

    /**
     * The clamp bounds of the control scale (the two tuning knobs, same
     * as K3): a hypothetical 512-dp-wide device sits below the floor
     * (uC = 0.7 — the panels stop shrinking there and the touch targets
     * stay >= 24 dp); a 1280-dp device sits above the cap (uC = 1.0 —
     * the panels keep the reference physical sizes, wider screens do
     * not grow them).
     */
    @Test
    public void controlScaleClampBounds() {
        // 512 dp wide: 1024 px at density 2.0
        PopupPanels narrow = compute(1024, 2048, 2.0f);
        assertEquals(0.7f, narrow.uC, EPS);
        assertEquals(88f, narrow.quickPanelH, EPS);    // 44 dp floor
        assertEquals(60f, narrow.quickBtnSize, EPS);   // 30 dp
        assertEquals(32f, narrow.quickSliderBand, EPS);

        // 1280 dp wide: 2560 px at density 2.0 — uC caps at 1.0, the
        // panels equal the reference physical sizes in px x density
        PopupPanels wide = compute(2560, 1600, 2.0f);
        assertEquals(1.0f, wide.uC, EPS);
        assertEquals(112f, wide.quickPanelH, EPS);    // 56 dp reference
        assertEquals(72f, wide.quickBtnSize, EPS);    // 36 dp reference
        assertEquals(40f, wide.quickSliderBand, EPS);
        assertEquals(37.5f, wide.navTextSize, EPS);   // 15 x max(2, 2.5)
        assertEquals(24f, wide.navBtnPadX, EPS);      // 12 dp reference
    }

    // --------------------------------------------------- landscape sanity

    /**
     * Landscape sanity (the reduction must never misfire): the phone
     * rotated — 1440 px wide at density 2.0 (720 dp) — gives uC =
     * 720/1024 = 0.703, between the floor and the cap: the panels
     * follow the wider physical screen proportionally where the design
     * term beats the floor (the pill paddings), the physical floors
     * hold the rest, and every target stays >= 24 dp.
     */
    @Test
    public void landscapeScalesProportionally() {
        PopupPanels p = compute(1440, 720, 2.0f);

        assertEquals(720f / 1024f, p.uC, EPS);   // 0.703125
        assertEquals(30f, p.navTextSize, EPS);   // 15 x max(2, 1.406)
        assertEquals(88f, p.quickPanelH, EPS);   // 44 dp: floor binds
        assertEquals(646.875f, p.quickPanelW, EPS);   // 460x0.703x2
        assertEquals(396.5625f, p.quickPanelX, EPS);
        assertEquals(60f, p.quickBtnSize, EPS);  // 30 dp
        assertEquals(32f, p.quickSliderBand, EPS);
        assertTrue("slider band dp",
                2f * p.quickSliderBand / 2.0f >= SettingsSections.TOUCH_MIN_DP);
        // the paddings scale with uC (above their floors): 12x0.703x2
        assertEquals(16.875f, p.navBtnPadX, EPS);
        assertTrue("pill width dp",
                p.navBtnW[0] / 2.0f >= SettingsSections.TOUCH_MIN_DP);
        assertTrue("panel inside the screen",
                p.navPanelX >= 0f
                        && p.navPanelX + p.navPanelW <= 1440f + EPS);
    }

    // ---------------------------------------------------- no overflow

    /**
     * The panels must never overflow the screen or their own frame on
     * phones (both dictionaries' labels are the same short Latin words
     * here): both panels inside the viewport, the quick panel's glyph /
     * slider / button inside the panel with the slider clear of the
     * button, the three pills disjoint and inside the nav panel, the
     * shared height coupling intact, and the panels glued above the
     * footer. Two realistic 360-dp portrait phones: 720 px at density
     * 2.0 and 1080 px at density 3.0.
     */
    @Test
    public void phonePanelsNeverOverflow() {
        // footerY/gap are the MonitorView numbers: h - pad, pad = 9 u
        assertContained("720@2.0", compute(720, 1280, 2.0f), 720, 2.0f,
                1280 - Math.max(5f, 9f * (720 / 1024f)),
                Math.max(4f, 7f * (720 / 1024f)));
        float u3 = 1080 / 1024f;
        assertContained("1080@3.0", compute(1080, 2340, 3.0f), 1080, 3.0f,
                2340 - Math.max(5f, 9f * u3),
                Math.max(4f, 7f * u3));
    }

    private void assertContained(String tag, PopupPanels p, int w,
                                 float density, float footerY, float gap) {
        // both panels inside the viewport horizontally
        assertTrue(tag + " quick panel left", p.quickPanelX >= 0f);
        assertTrue(tag + " quick panel right",
                p.quickPanelX + p.quickPanelW <= w + EPS);
        assertTrue(tag + " nav panel left", p.navPanelX >= 0f);
        assertTrue(tag + " nav panel right",
                p.navPanelX + p.navPanelW <= w + EPS);
        // both panels above the footer line (positioning contract)
        assertTrue(tag + " quick panel above footer",
                p.quickPanelY + p.quickPanelH <= footerY - gap + EPS);
        assertTrue(tag + " nav panel above footer",
                p.navPanelY + p.navPanelH <= footerY - gap + EPS);
        // the shared popup height coupling holds on every grid
        assertEquals(tag + " shared height", p.quickPanelH, p.navPanelH, 0f);

        // quick panel controls inside the panel frame
        float panelBottom = p.quickPanelY + p.quickPanelH;
        assertTrue(tag + " glyph inside",
                p.quickGlyphCx - p.quickGlyphSize / 2f >= p.quickPanelX - EPS
                        && p.quickGlyphCy + p.quickGlyphSize / 2f
                        <= panelBottom + EPS);
        assertTrue(tag + " button inside",
                p.quickBtnX >= p.quickPanelX - EPS
                        && p.quickBtnX + p.quickBtnSize
                        <= p.quickPanelX + p.quickPanelW + EPS
                        && p.quickBtnY >= p.quickPanelY - EPS
                        && p.quickBtnY + p.quickBtnSize
                        <= panelBottom + EPS);
        // slider band inside the panel, slider track clear of the glyph
        // and of the button
        assertTrue(tag + " band inside panel",
                p.quickSliderCy - p.quickSliderBand >= p.quickPanelY - EPS
                        && p.quickSliderCy + p.quickSliderBand
                        <= panelBottom + EPS);
        assertTrue(tag + " slider clear of button",
                p.quickSliderX + p.quickSliderW
                        <= p.quickBtnX + EPS);

        // pills disjoint, inside the nav panel, never overlapping each
        // other; every pill a valid touch target
        assertTrue(tag + " pills inside panel",
                p.navBtnX[0] >= p.navPanelX - EPS
                        && p.navBtnX[3] + p.navBtnW[3]
                        <= p.navPanelX + p.navPanelW + EPS);
        for (int i = 0; i < 4; i++) {
            assertTrue(tag + " pill " + i + " width dp",
                    p.navBtnW[i] / density
                            >= SettingsSections.TOUCH_MIN_DP);
            assertTrue(tag + " pill " + i + " height dp",
                    p.navPanelH / density
                            >= SettingsSections.TOUCH_MIN_DP);
            if (i > 0) {
                assertTrue(tag + " pills " + (i - 1) + "/" + i + " disjoint",
                        p.navBtnX[i - 1] + p.navBtnW[i - 1]
                                <= p.navBtnX[i] + EPS);
            }
        }
        // touch targets on the reduced path
        assertTrue(tag + " button dp", p.quickBtnSize / density
                >= SettingsSections.TOUCH_MIN_DP);
        assertTrue(tag + " slider band dp",
                2f * p.quickSliderBand / density
                        >= SettingsSections.TOUCH_MIN_DP);
    }
}
