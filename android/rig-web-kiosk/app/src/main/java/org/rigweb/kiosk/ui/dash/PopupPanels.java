package org.rigweb.kiosk.ui.dash;

import android.graphics.Paint;

import org.rigweb.android.common.ScreenFonts;
import org.rigweb.kiosk.ui.settings.SettingsSections;

/**
 * Resolved geometry of the two dashboard popup panels — the quick
 * brightness panel (double-tap) and the swipe-revealed nav panel
 * (Models | Strata | Settings | Stats) — DPI-aware (batch K4, user feedback
 * 2026-12-25: the settings-screen control scaling pleased the user,
 * «сделать так же для контролов на дашборд»). The same mechanism as
 * the settings screen (SettingsSections, batch K3), scoped to the two
 * panels:
 *
 * <ul>
 * <li>CONTROL geometry follows the physical screen width in dp —
 * {@code uC = clamp((w/density)/1024, CONTROL_FLOOR, 1)} (w/density IS
 * the dpi-aware px-to-dp conversion). Every expression keeps its
 * reference-grid (tablet, u = 1, density = 1) value as the design term
 * and its {@code max(...)} floor, but the floors are now PHYSICAL (dp)
 * instead of px: a floor that only binds in px collapses on phones
 * (max(44, 56 u) gave a 44 px = 22 dp strip on a density-2 phone), so
 * each dimension resolves to {@code max(floorDp, refDp x uC) x density}.
 * The absolute touch minimums hold by construction: the theme button
 * floor is 30 dp, the panel height floor 44 dp (the pills' hit band)
 * and the slider touch band floor 16 dp half-extent = 32 dp full —
 * every one above {@link SettingsSections#TOUCH_MIN_DP} (24 dp, the
 * WCAG minimum target) on any density, pinned by PopupPanelsTest.</li>
 * <li>PANEL TEXT (the pill labels) gets the density-floor legibility
 * treatment of the settings labels (K1): the reference-grid physical
 * size (15 px at density 1 — the old fLabel value at the reference
 * grid) on every screen, {@code 15 x max(density, w/1024)} px. The
 * GLOBAL dashboard text (fTiny/fLabel/fValue everywhere else) keeps
 * the old pixel-ratio scale — only the two panels' geometry and their
 * internal text changed. The pill widths feed off the resolved size
 * (measure + 2 x navBtnPadX), so the pills stay well-proportioned.</li>
 * <li>TABLET IDENTITY: at the reference grid (1024x600, density 1.0)
 * uC = 1.0 and every dimension reduces to the old formula evaluated at
 * u = 1 — bit-identical, pinned by PopupPanelsTest.</li>
 * </ul>
 *
 * The shared popup height coupling is kept (user correction
 * 2026-12-21): {@code navPanelH = quickPanelH}, one popup size for
 * both bottom slots. Behaviour is untouched — positioning above the
 * footer, the amber frame and the auto-hide timers are MonitorView's;
 * this class only resolves the numbers. Allocation happens once per
 * layout (computeLayout), never in the draw path. API ≤ 19.
 */
public final class PopupPanels {

    /** Control scale: clamp((w/density)/1024, CONTROL_FLOOR, 1) — the
     *  dpi-proportional fraction of the reference grid the panel
     *  geometry carries (resolved in compute, read back by the tests). */
    public float uC;
    /** Panel-internal text size in px (the pill labels): the reference
     *  physical size on every screen, 15 x max(density, w/1024). */
    public float navTextSize;

    // quick panel (brightness strip), px
    public float quickPanelX;
    public float quickPanelY;
    public float quickPanelW;
    public float quickPanelH;
    public float quickSliderX;
    public float quickSliderW;
    public float quickSliderCy;
    public float quickTrackH;
    public float quickThumbR;
    /** Thumb ring stroke width (px): panel geometry, carries uC. */
    public float quickThumbRingW;
    /** Slider touch band HALF-extent around the track centre (px): the
     *  drag/hit area of the thumb; the physical floors keep the full
     *  band >= 32 dp (the visual thumb radius may stay smaller — the
     *  hit area is what matters). */
    public float quickSliderBand;
    public float quickBtnX;
    public float quickBtnY;
    public float quickBtnSize;
    public float quickGlyphCx;
    public float quickGlyphCy;
    public float quickGlyphSize;

    // nav panel (Models | Strata | Settings | Stats pills), px
    public float navPanelX;
    public float navPanelY;
    public float navPanelW;
    /** Shared with the quick panel (user correction 2026-12-21). */
    public float navPanelH;
    public final float[] navBtnX = new float[4];
    public final float[] navBtnW = new float[4];
    public float navBtnPadX;

    /**
     * Resolves every panel dimension from the view width, the display
     * density and the global dashboard numbers the panels position
     * against (footerY, pad, gap). pText is the facade's shared text
     * paint — its text size is set here for the pill measurement (the
     * draw path sets its own state before drawing, as before). The nav
     * labels arrive as parameters (the facade owns the localized
     * strings); measurement uses the CharSequence/int/int overload so
     * the JVM tests can stub Paint (SettingsSectionsTest.WidthPaint).
     */
    public void compute(int w, float density, float footerY, float pad,
                        float gap, Paint pText, String navModels,
                        String navStrata, String navSettings,
                        String navStats) {
        // Control scale (K3 mechanism, scoped to the panels): the
        // geometry follows the physical screen width in dp. The 1024-dp
        // reference grid gives uC = 1.0 (tablet identity), a 360-dp
        // phone gives 360/1024 = 0.35 clamped up to the 0.7 floor, a
        // wider-than-reference screen stays at the cap.
        uC = Math.min(Math.max(w / density / 1024f,
                SettingsSections.CONTROL_FLOOR), 1f);

        // Panel text: the density-floor legibility scale (K1) at the
        // reference-grid physical size of the old fLabel (15 px at
        // density 1): 15 px x density on a phone keeps the pills at
        // 15 dp instead of the old width-only 7.5 dp.
        navTextSize = 15f * Math.max(density, w / 1024f);

        // ---- quick panel: every term keeps its reference value and
        // its floor intent, expressed in physical dp and converted to
        // px via density (the floors survive density now).
        float panelHDp = Math.max(44f, 56f * uC);
        quickPanelH = panelHDp * density;
        quickPanelW = Math.min(w - 2f * pad, 460f * uC * density);
        quickPanelX = (w - quickPanelW) / 2f;
        quickPanelY = footerY - quickPanelH - gap;
        float qPad = Math.max(10f, 14f * uC) * density;
        // max(12, 14u) floor intent (E-4 3.7) in physical terms: at the
        // reference grid the thumb ring reaches quickThumbR + ringW/2 =
        // 11 px, so the 12 dp floor keeps the same ~3 px of air on both
        // sides of the track (quickSliderW is derived, nothing
        // overflows)
        float qGap = Math.max(12f, 14f * uC) * density;
        // theme button: 30 dp floor >= TOUCH_MIN_DP, so the button is
        // always a valid touch target
        quickBtnSize = Math.max(30f, 36f * uC) * density;
        quickBtnX = quickPanelX + quickPanelW - qPad - quickBtnSize;
        quickBtnY = quickPanelY + (quickPanelH - quickBtnSize) / 2f;
        quickGlyphSize = Math.max(16f, 20f * uC) * density;
        quickGlyphCx = quickPanelX + qPad + quickGlyphSize / 2f;
        quickGlyphCy = quickPanelY + quickPanelH / 2f;
        quickTrackH = Math.max(5f, 5f * uC) * density;
        quickThumbR = Math.max(8f, 10f * uC) * density;
        quickThumbRingW = Math.max(2f, 2f * uC) * density;
        quickSliderX = quickGlyphCx + quickGlyphSize / 2f + qGap;
        quickSliderW = Math.max(40f * density,
                quickBtnX - qGap - quickSliderX);
        quickSliderCy = quickPanelY + quickPanelH / 2f;
        // slider touch band: the old inline min(max(16, 20u), H/2) in
        // physical terms — 16 dp half-extent floor (32 dp full >=
        // TOUCH_MIN_DP), never leaving the panel
        quickSliderBand = Math.min(Math.max(16f, 20f * uC),
                panelHDp / 2f) * density;

        // ---- nav panel: same slots, same physical floors; the pills
        // measure at the resolved panel text size.
        navBtnPadX = Math.max(8f, 12f * uC) * density;
        float btnGap = Math.max(6f, 10f * uC) * density;
        pText.setTextSize(navTextSize);
        pText.setTypeface(ScreenFonts.regular());
        float buttonsW = 0f;
        for (int i = 0; i < 4; i++) {
            String lbl = i == 0 ? navModels
                    : i == 1 ? navStrata
                    : i == 2 ? navSettings : navStats;
            navBtnW[i] = pText.measureText(lbl, 0, lbl.length())
                    + 2 * navBtnPadX;
            buttonsW += navBtnW[i];
        }
        buttonsW += 3 * btnGap;
        navPanelW = buttonsW + 2 * navBtnPadX;
        // ONE shared popup height (user correction 2026-12-21: keep the
        // coupling — the nav panel grows to the quick panel's size)
        navPanelH = quickPanelH;
        navPanelX = (w - navPanelW) / 2f;
        navPanelY = footerY - navPanelH - gap;
        float bx = navPanelX + navBtnPadX;
        for (int i = 0; i < 4; i++) {
            navBtnX[i] = bx;
            bx += navBtnW[i] + btnGap;
        }
    }
}
