package org.rigweb.kiosk.ui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;
import org.rigweb.kiosk.ui.dash.PopupPanels;
import org.rigweb.kiosk.ui.settings.SettingsSections;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

import android.graphics.Paint;
import android.graphics.Typeface;

import java.io.File;

import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;

/**
 * Geometry and gesture-gate regression for the K14 dashboard fixes
 * (batch K14, user decisions 2026-12-26):
 *
 * <ul>
 * <li>GEAR CHIP (#56b / K17) — the settings chip is a WAITING-SCREEN
 *     affordance only (user bug 2026-12-26, after the live test): its
 *     geometry is a pure function of the resolved layout numbers
 *     (MonitorView.gearChipRect): the tablet reference grid reduces to
 *     the reference values, the phone grids keep the popup panels'
 *     physical touch floors (batch K4), and the placement contract
 *     holds on every grid — the chip never overlaps the banner plate
 *     (it sits at/below the banner-aware content top), never reaches
 *     the bottom popup panels, never enters the scroll-indicator
 *     column (the card margin is always clear of it) and stays inside
 *     the view (the root view carries the safe-edge padding). The
 *     shared draw/hit-test gate (MonitorView.gearChipActive) exposes
 *     it exactly while no snapshot is present — the working dashboard
 *     neither draws it nor lets its rect swallow a tap.</li>
 * <li>PLATE HOLD + GEAR TAP HIT-TESTS (#56a/#56b) — MonitorView.inRect
 *     is the shared inclusive rect predicate; the banner hit region
 *     feeds it the cached banner geometry drawBanner draws from.</li>
 * <li>HOLD MOVEMENT GATE (#8) — MonitorView.beyondMoveGate is the pure
 *     squared-distance predicate the three-finger settings hold and
 *     the plate hold share with the swipe arbitration threshold: a
 *     displacement AT the threshold does not disarm, beyond it does.</li>
 * <li>DICTIONARY PARITY — the BACK exit confirmation strings (K14
 *     #64) exist in BOTH dictionaries (values/ + values-ru/), the
 *     key-set equality rule; the gear chip itself carries no string
 *     (the canvas glyph-control pattern, see the test body).</li>
 * </ul>
 *
 * The android.jar in unit tests is stubbed (isReturnDefaultValues);
 * the static helpers touch no Android state, and {@link WidthPaint}
 * stands in for the real metrics exactly like PopupPanelsTest's — the
 * assertions pin the pure helpers' arithmetic (the exact pixels the
 * placement contract resolves to); the real rendering stays the device
 * check.
 */
public class MonitorViewGeometryTest {

    private static final float EPS = 0.001f;

    /**
     * Paint stub with the length-proportional width model of
     * PopupPanelsTest.WidthPaint (the pill widths feed the panel
     * geometry the gear placement is checked against).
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

    // nav_models / nav_strata / nav_settings are identical in both
    // dictionaries (res/values and res/values-ru strings.xml); nav_stats
    // differs («Stats» / «Статистика») — the pins use the ENGLISH label,
    // the longer Russian one fits the grids with margin (see
    // PopupPanelsTest).
    private static final String NAV_MODELS = "Models";
    private static final String NAV_STRATA = "Strata";
    private static final String NAV_SETTINGS = "Settings";
    private static final String NAV_STATS = "Stats";

    // ------------------------------------------------- layout fixture

    /** Mirrors MonitorView.computeLayout's unit clamp: u =
      *  max(0.4, min(w/1024, h/600)). */
    private static float unit(int w, int h) {
        float u = Math.min(w / 1024f, h / 600f);
        return u < 0.4f ? 0.4f : u;
    }

    /** Mirrors computeLayout: pad = max(5, 9u). */
    private static float pad(float u) {
        return Math.max(5f, 9f * u);
    }

    /** Mirrors computeLayout: gap = max(4, 7u). */
    private static float gap(float u) {
        return Math.max(4f, 7f * u);
    }

    /** Mirrors computeLayout's banner strip: bannerH = max(13, 16u). */
    private static float bannerH(float u) {
        return Math.max(13f, 16f * u);
    }

    /** Mirrors computeLayout's content top (mainY): below the banner
      *  strip when it is active (banner bottom + max(3, 5u)), at the
      *  card margin otherwise. */
    private static float contentTop(int w, int h, boolean banner) {
        float u = unit(w, h);
        float p = pad(u);
        return banner ? p + bannerH(u) + Math.max(3f, 5f * u) : p;
    }

    /** Resolves the gear chip for a grid through the production helper. */
    private static float[] gear(int w, int h, float density, boolean banner) {
        float[] out = new float[3];
        MonitorView.gearChipRect(out, w, density, pad(unit(w, h)),
                contentTop(w, h, banner));
        return out;
    }

    // ------------------------------------------------- tablet identity

    /**
     * The reference grid (1024x600, density 1.0 — the SM-T210-class
     * AVD): uC = 1.0, the chip is the quick panel theme button's
     * reference size (36 px = 36 dp), right-aligned at the card margin
     * (x = 1024 - 9 - 36 = 979) and sitting at the content top — the
     * card margin without the banner, below the 16 px banner strip
     * with it (9 + 16 + 5 = 30).
     */
    @Test
    public void tabletReferenceGridIdentity() {
        float[] noBanner = gear(1024, 600, 1.0f, false);
        assertEquals(979f, noBanner[0], EPS);   // 1024 - 9 - 36
        assertEquals(9f, noBanner[1], EPS);     // contentTop = pad
        assertEquals(36f, noBanner[2], EPS);    // max(30, 36 x 1) x 1

        float[] banner = gear(1024, 600, 1.0f, true);
        assertEquals(979f, banner[0], EPS);
        assertEquals(30f, banner[1], EPS);      // 9 + 16 + 5
        assertEquals(36f, banner[2], EPS);
    }

    // -------------------------------------------------- phone grids

    /**
     * The reported bug case (batch K4 mechanism, applied to the gear):
     * the 720 px density-2.0 phone gives uC = 0.7 (the floor binds),
     * so the chip keeps the theme button's physical size (30 dp = 60
     * px) instead of collapsing with the px ratio; the card margin is
     * 6.33 px and the banner-aware content top 22.84 px. The 1080 px
     * density-3.0 phone shares the uC floor (0.35 -> 0.7) — same 30 dp
     * chip on a wider viewport (90 px at density 3).
     */
    @Test
    public void phoneChipKeepsPhysicalTouchFloor() {
        float[] p720 = gear(720, 1280, 2.0f, true);
        assertEquals(653.671875f, p720[0], EPS);  // 720 - 6.328125 - 60
        assertEquals(22.84375f, p720[1], EPS);    // 6.328125 + 13 + 3.515625
        assertEquals(60f, p720[2], EPS);          // max(30, 25.2) x 2
        assertEquals(30f, p720[2] / 2.0f, EPS);   // 30 dp physical

        float[] p1080 = gear(1080, 2340, 3.0f, false);
        assertEquals(980.5078125f, p1080[0], EPS); // 1080 - 9.4921875 - 90
        assertEquals(9.4921875f, p1080[1], EPS);
        assertEquals(90f, p1080[2], EPS);          // max(30, 25.2) x 3
        assertEquals(30f, p1080[2] / 3.0f, EPS);   // 30 dp physical
    }

    // ------------------------------------------- placement contract

    /**
     * The placement contract on every grid, banner state included:
     * the chip is a valid touch target (&gt;= TOUCH_MIN_DP), inside the
     * view at/below the card margin, AT the content top (never above
     * it — the banner clearance), below the banner strip whenever the
     * banner is active, left of the scroll-indicator column (the card
     * margin always beats sbW + 2), and far above the bottom popup
     * panels (the quick panel / nav band slot).
     */
    @Test
    public void chipNeverOverlapsBannerPanelsScrollIndicator() {
        assertPlacement("tablet-plain", gear(1024, 600, 1.0f, false),
                1024, 600, 1.0f, false);
        assertPlacement("tablet-banner", gear(1024, 600, 1.0f, true),
                1024, 600, 1.0f, true);
        assertPlacement("phone720-plain", gear(720, 1280, 2.0f, false),
                720, 1280, 2.0f, false);
        assertPlacement("phone720-banner", gear(720, 1280, 2.0f, true),
                720, 1280, 2.0f, true);
        assertPlacement("phone1080-plain", gear(1080, 2340, 3.0f, false),
                1080, 2340, 3.0f, false);
        assertPlacement("phone1080-banner", gear(1080, 2340, 3.0f, true),
                1080, 2340, 3.0f, true);
        // the smallest u the clamp allows (0.4): the indicator-column
        // clearance margin is tightest near the u floor
        assertPlacement("tiny-floor", gear(410, 240, 1.0f, true),
                410, 240, 1.0f, true);
    }

    private void assertPlacement(String tag, float[] g, int w, int h,
                                 float density, boolean banner) {
        float u = unit(w, h);
        float p = pad(u);
        float size = g[2];
        // valid touch target: the popup panels' physical floor
        assertTrue(tag + " chip dp",
                size / density >= SettingsSections.TOUCH_MIN_DP);
        // inside the view, at/below the card margin (the safe edges
        // live on the root view — the chip never leaves the padded
        // canvas and never rides above the margin line)
        assertTrue(tag + " inside",
                g[0] >= -EPS && g[1] >= -EPS
                        && g[0] + size <= w + EPS
                        && g[1] + size <= h + EPS);
        assertTrue(tag + " margin top", g[1] >= p - EPS);
        // banner clearance: at the content top, below the strip
        assertEquals(tag + " content top", g[1], contentTop(w, h, banner),
                EPS);
        if (banner) {
            assertTrue(tag + " below banner",
                    g[1] >= p + bannerH(u) - EPS);
        }
        // scroll-indicator column clearance: the indicator lives at
        // [w - sbW - 2, w - 2]; the chip's right edge stays left of it
        float sbW = Math.max(2f, 3f * u);
        assertTrue(tag + " clear of indicator",
                g[0] + size <= w - sbW - 2f + EPS);
        // popup panels clearance: the bottom slot the quick panel and
        // the nav pills share (the real resolver, batch K4 floors)
        PopupPanels pp = new PopupPanels();
        pp.compute(w, density, h - p, p, gap(u), new WidthPaint(),
                NAV_MODELS, NAV_STRATA, NAV_SETTINGS, NAV_STATS);
        assertTrue(tag + " above popup panels",
                g[1] + size <= pp.quickPanelY + EPS);
    }

    // ------------------------------------------------------ inRect

    /**
     * K17 (user bug 2026-12-26, after the live test): the gear chip is
     * a waiting-screen affordance only. The shared draw/hit-test gate
     * (MonitorView.gearChipActive) is true exactly when the chip
     * geometry is resolved AND no snapshot is present; on the working
     * dashboard (snapshot present) the predicate is false, so the
     * connected branch neither draws the chip nor lets its rect
     * swallow a tap. Pure predicate — pinned without a View, like
     * gearChipRect.
     */
    @Test
    public void gearChipActiveIsWaitingOnly() {
        // waiting screen (no snapshot), geometry resolved: drawn + hit-testable
        assertTrue(MonitorView.gearChipActive(36f, true));
        // working dashboard (snapshot present): no gear, no hit
        assertFalse(MonitorView.gearChipActive(36f, false));
        // pre-layout frame: nothing resolved yet -> never exposed
        assertFalse(MonitorView.gearChipActive(0f, true));
        assertFalse(MonitorView.gearChipActive(0f, false));
    }

    /**
     * The shared hit-test predicate (the plate hold and the gear tap
     * both feed it): inclusive edges — the banner rect hit region is
     * exactly the rect drawBanner paints.
     */
    @Test
    public void inRectInclusiveEdges() {
        assertTrue(MonitorView.inRect(5f, 5f, 0f, 0f, 10f, 10f));
        assertTrue(MonitorView.inRect(0f, 0f, 0f, 0f, 10f, 10f));
        assertTrue(MonitorView.inRect(10f, 10f, 0f, 0f, 10f, 10f));
        assertTrue(MonitorView.inRect(10f, 0f, 0f, 0f, 10f, 10f));
        assertTrue(MonitorView.inRect(0f, 10f, 0f, 0f, 10f, 10f));
        assertFalse(MonitorView.inRect(-0.1f, 5f, 0f, 0f, 10f, 10f));
        assertFalse(MonitorView.inRect(5f, -0.1f, 0f, 0f, 10f, 10f));
        assertFalse(MonitorView.inRect(10.1f, 5f, 0f, 0f, 10f, 10f));
        assertFalse(MonitorView.inRect(5f, 10.1f, 0f, 0f, 10f, 10f));
        // a zero-height rect (the banner collapsed, bannerH = 0) can
        // only be hit on its top line — the arm test also requires
        // bannerH > 0, so the plate hold never fires on a hidden plate
        assertTrue(MonitorView.inRect(5f, 7f, 0f, 7f, 10f, 7f));
        assertFalse(MonitorView.inRect(5f, 7.1f, 0f, 7f, 10f, 7f));
    }

    // --------------------------------------------- movement gate

    /**
     * The hold movement-gate predicate (#8): squared comparison against
     * the threshold — a displacement AT the threshold does not disarm
     * (strictly-beyond semantics, the swipe arbitration's boundary),
     * beyond it does; the comparison is a DISTANCE (the diagonal case
     * below), so a finger sliding sideways past the arbitration band
     * disarms the hold.
     */
    @Test
    public void moveGateIsStrictlyBeyondThreshold() {
        float t = 36f;   // the arbitration threshold at u = 1
        assertFalse(MonitorView.beyondMoveGate(0f, 0f, t));
        assertFalse(MonitorView.beyondMoveGate(t, 0f, t));       // at: not beyond
        assertFalse(MonitorView.beyondMoveGate(0f, -t, t));      // at: not beyond
        assertTrue(MonitorView.beyondMoveGate(t + 0.5f, 0f, t));
        assertTrue(MonitorView.beyondMoveGate(-40f, 0f, t));     // sign-free
        // diagonal: 25/25 is 35.36 away (below 36), 30/30 is 42.43 (above)
        assertFalse(MonitorView.beyondMoveGate(25f, 25f, t));
        assertTrue(MonitorView.beyondMoveGate(30f, 30f, t));
    }

    // ------------------------------------------------ dictionaries

    /**
     * The BACK exit confirmation strings (K14 #64): present in BOTH
     * strings_settings.xml dictionaries with content (the key-set
     * equality rule the values-ru headers state; the settings set's
     * parity is pinned by NetworkSecurityConfigTest, this one covers
     * the dashboard-side additions), cancel reusing the existing
     * settings_cancel key in each. The gear chip itself carries no
     * string: the canvas glyph controls of this app (the quick panel's
     * theme button, the slider) keep the same pattern — the universal
     * gear metaphor carries the meaning (an unused dictionary key
     * would trip the UnusedResources lint warning).
     */
    @Test
    public void kioskStringsExistInBothDictionaries() throws Exception {
        String en = "src/main/res/values/";
        String ru = "src/main/res/values-ru/";
        for (String dict : new String[]{en, ru}) {
            for (String key : new String[]{"settings_exit_app_title",
                    "settings_exit_app_message", "settings_exit_app_ok",
                    "settings_cancel"}) {
                String value = stringOf(dict + "strings_settings.xml", key);
                assertNotNull(dict + "strings_settings.xml: " + key
                        + " missing", value);
                assertTrue(dict + "strings_settings.xml: " + key + " empty",
                        value.length() > 0);
            }
        }
    }

    /** The text of one &lt;string&gt; by name, or null when the key is
      *  absent (the NetworkSecurityConfigTest DOM pattern). */
    private static String stringOf(String path, String name)
            throws Exception {
        DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
        f.setNamespaceAware(false);
        DocumentBuilder b = f.newDocumentBuilder();
        Document d = b.parse(new File(path));
        NodeList nodes = d.getElementsByTagName("string");
        for (int i = 0; i < nodes.getLength(); i++) {
            Element e = (Element) nodes.item(i);
            if (name.equals(e.getAttribute("name"))) {
                String text = e.getTextContent();
                return text == null ? "" : text.trim();
            }
        }
        return null;
    }
}
