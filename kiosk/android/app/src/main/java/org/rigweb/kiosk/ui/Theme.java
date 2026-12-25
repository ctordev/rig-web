package org.rigweb.kiosk.ui;

/**
 * Two immutable palettes for the kiosk UI (REQUIREMENTS 1.4, ARCHITECTURE
 * «Визуальный дизайн и темы»). Every color on screen comes from the active
 * Theme object; switching themes swaps the palette and calls invalidate() —
 * no view recreation, no per-frame allocation.
 *
 * Token source (authoritative for this screen, 2026-12-20 restructure):
 * web/src/styles.css — the rig-web dashboard tokens (dark :root and the
 * [data-theme="light"] block) plus web/src/components/heat.ts for the load /
 * temperature ramps. The kiosk dashboard is a port of the rig-web dashboard,
 * so its series palette (C.blue/cyan/violet/pink/green/amber/dim and the
 * FILL softs) follows styles.css exactly; surfaces and inks match in both
 * sources.
 *
 * The heat / temperature ramps are precomputed here as 12-step lookup tables
 * (heat.ts DARK_STOPS / LIGHT_STOPS) so the canvas can color a line segment
 * without allocating a gradient per rebuild.
 *
 * Dark is the default (kiosk wall display). The visual language: dark bg,
 * raised panels, thin borders, soft-tinted state pills, no shadows (HW-canvas
 * constraint — shadows would force a software layer).
 */
public final class Theme {

    /** Buckets of the precomputed heat / temperature ramps. */
    public static final int LUT_STEPS = 12;

    // ------------------------------------------------------------- surfaces

    /** Whole-screen background (--bg). */
    public final int bg;
    /** Raised card surface (--card). */
    public final int panel;
    /** Secondary surface: bar tracks, badge-dim bg, idle pill (--card-2). */
    public final int card2;
    /** Card border (--border). */
    public final int border;
    /** Soft border: chart gridlines, table hairlines (--border-soft). */
    public final int borderSoft;
    /** Bar tracks — ONE identical gray for every orientation (user
     *  decision 2026-12-21, supersedes the web split --track-bg /
     *  --bg-soft): horizontal bars (CPU, context, disk, progress,
     *  sliders) and the vertical GPU grooves. Dark #24282C (a touch
     *  darker than the old --track-bg grey, a touch lighter than the
     *  old --bg-soft black), light #EBEDEF (the midpoint of the two
     *  old greys, visible over the white panel). card2 is NOT a
     *  substitute: on the dark palette it sits ~3 % above the panel
     *  and the track reads as no track at all (user bug 2026-12-21,
     *  BOARD D-1). */
    public final int trackBg;

    // ----------------------------------------------------------------- inks

    /** Primary text (--text). */
    public final int text;
    /** Dimmed labels and secondary text (--text-dim). */
    public final int textDim;
    /** Faintest text: axis tick labels, small captions (--text-faint). */
    public final int textFaint;

    // -------------------------------------------------------------- accent

    /** Accent green: running state, answer line, progress fill (--accent). */
    public final int accent;
    /** Accent as readable text on a tint (--accent-hover). */
    public final int accentText;
    /** Accent tint bg for pills/chips (--accent-soft, rgba .12). */
    public final int accentTint;

    // ------------------------------------------------------- state colors

    /** Online / healthy / running (same hue as accent, --green). */
    public final int ok;
    /** Warning: loading, queued, stale data (--amber). */
    public final int warn;
    /** Warning text on a warn tint (badge-warn reads the amber itself). */
    public final int warnText;
    /** Warning tint bg (--amber-soft, rgba .13). */
    public final int warnTint;
    /** Error: offline, stopped engine, failures (--red). */
    public final int err;
    /** Error text on a danger tint (badge-err reads the red itself). */
    public final int errText;
    /** Error tint bg (--red-soft, rgba .12). */
    public final int errTint;

    // ------------------------------------------------------- chart series

    /** Cyan: prefill / pcie io / load 1 (--cyan). */
    public final int cyan;
    /** Blue: загрузка / занято / tx (--blue). */
    public final int blue;
    /** Slot-reading blue (--slot-read): the slot plate state and its legend
     *  chip; distinct from --blue on both palettes. */
    public final int slotRead;
    /** Violet: load 5 / hugepages / the memory side bar (--violet). */
    public final int violet;
    /** Pink: запись / the power side bar (--pink). */
    public final int pink;
    /** Dim grey: load 15 (--dim). */
    public final int dim;

    // ---------------------------------------------- solid status hues

    /** fs bar fill at warn level (--warn-solid). */
    public final int warnSolid;
    /** fs bar fill at crit level (--danger-solid). */
    public final int errSolid;

    // --------------------------------------------- cpu core grid palette

    /** Per-core cell background (CpuCores CELL_*.bg). */
    public final int coreBg;
    /** Cell border when the core has no history (CELL_*.idle). */
    public final int coreIdle;
    /** Cell label ink (CELL_*.label). */
    public final int coreLabel;

    // ------------------------------------------------------ heat ramps

    /** Load % -> color, LUT_STEPS buckets (heat.ts load ramp). */
    public final int[] heatLut;
    /** Temperature C -> color, LUT_STEPS buckets over 40..80 (heat.ts temp ramp). */
    public final int[] tempLut;
    /** Area-fill alpha under a heat line: .22 dark, .1 light (layers.ts). */
    public final int heatFillAlpha;

    private Theme(int bg, int panel, int card2, int border, int borderSoft,
                  int trackBg,
                  int text, int textDim, int textFaint,
                  int accent, int accentText, int accentTint,
                  int ok, int warn, int warnText, int warnTint,
                  int err, int errText, int errTint,
                  int cyan, int blue, int slotRead, int violet, int pink,
                  int dim,
                  int warnSolid, int errSolid,
                  int coreBg, int coreIdle, int coreLabel,
                  int[] heatLut, int[] tempLut, int heatFillAlpha) {
        this.bg = bg;
        this.panel = panel;
        this.card2 = card2;
        this.border = border;
        this.borderSoft = borderSoft;
        this.trackBg = trackBg;
        this.text = text;
        this.textDim = textDim;
        this.textFaint = textFaint;
        this.accent = accent;
        this.accentText = accentText;
        this.accentTint = accentTint;
        this.ok = ok;
        this.warn = warn;
        this.warnText = warnText;
        this.warnTint = warnTint;
        this.err = err;
        this.errText = errText;
        this.errTint = errTint;
        this.cyan = cyan;
        this.blue = blue;
        this.slotRead = slotRead;
        this.violet = violet;
        this.pink = pink;
        this.dim = dim;
        this.warnSolid = warnSolid;
        this.errSolid = errSolid;
        this.coreBg = coreBg;
        this.coreIdle = coreIdle;
        this.coreLabel = coreLabel;
        this.heatLut = heatLut;
        this.tempLut = tempLut;
        this.heatFillAlpha = heatFillAlpha;
    }

    /**
     * Default palette — styles.css :root (dark); the soft tints are the
     * rgba(hue, alpha) values precomputed over the dark surface. The
     * screen background diverges from the web --bg (#0E1113): pure
     * black, user decision 2026-12-24 (the kiosk is a wall display;
     * the raised panels stay on their own surface). themes.xml mirrors
     * both values (its windowBackground flashes before the first canvas
     * draw).
     */
    public static final Theme DARK = new Theme(
            0xFF000000, 0xFF161A1D, 0xFF1D2226, 0xFF2A3036, 0xFF22272C,
            0xFF24282C,
            0xFFEEF1F3, 0xFFC7CDD3, 0xFF8E979F,
            0xFF34D399, 0xFF4ADE80, 0x1F34D399,
            0xFF34D399, 0xFFF5B53D, 0xFFF5B53D, 0x21F5B53D,
            0xFFFF5A6E, 0xFFFF5A6E, 0x1FFF5A6E,
            0xFF22D3EE, 0xFF3AA9FF, 0xFF5B9DFF, 0xFFA78BFA, 0xFFF472B6,
            0xFF7C8698,
            0xFFE5C07B, 0xFFE06C75,
            0xFF0D131F, 0xFF1F2735, 0xFF98A2B3,
            rampLut(new float[]{0f, 55f, 100f},
                    new int[]{0x4ADE80, 0xFBBF24, 0xF87171}, 0f, 100f),
            rampLut(new float[]{40f, 60f, 80f},
                    new int[]{0x4ADE80, 0xFBBF24, 0xEF4444}, 40f, 80f),
            0x38);

    /**
     * Light palette — styles.css [data-theme="light"]; the soft tints are
     * the rgba(hue, alpha) values precomputed over the light surface.
     */
    public static final Theme LIGHT = new Theme(
            0xFFF9FAFB, 0xFFFFFFFF, 0xFFF4F6F8, 0xFFDEE5EE, 0xFFE8ECF1,
            0xFFEBEDEF,
            0xFF221E1F, 0xFF454E59, 0xFF6F6F6F,
            0xFF10B981, 0xFF0C8A60, 0xFFECFDF5,
            0xFF10B981, 0xFFD97706, 0xFFD97706, 0x24D97706,
            0xFFDC2626, 0xFFDC2626, 0x1FDC2626,
            0xFF0891B2, 0xFF0284C7, 0xFF0284C7, 0xFF7C3AED, 0xFFDB2777,
            0xFF6B7280,
            0xFFB45309, 0xFFDC2626,
            0xFFF7F9FB, 0xFFD8E0E8, 0xFF5B6472,
            rampLut(new float[]{0f, 55f, 100f},
                    new int[]{0x15803D, 0xB45309, 0xB91C1C}, 0f, 100f),
            rampLut(new float[]{40f, 60f, 80f},
                    new int[]{0x15803D, 0xB45309, 0xB91C1C}, 40f, 80f),
            0x1A);

    private static final Theme DEFAULT = DARK;

    /** Returns the palette for a theme mode ("light" selects LIGHT, anything else DARK). */
    public static Theme get(String mode) {
        return "light".equals(mode) ? LIGHT : DEFAULT;
    }

    // ------------------------------------------------------------ ramps

    // heat.ts: the load ramp runs 0 % green -> 55 % amber -> 100 % red and
    // the light theme swaps in deeper stops of the same hue family; the
    // temperature ramp is calibrated between 40 and 80 °C. Both are
    // quantized here into LUT_STEPS opaque colors so a canvas segment can
    // pick its color with a single array index (no per-segment allocation).

    private static int[] rampLut(float[] stops, int[] rgb, float lo, float hi) {
        int[] out = new int[LUT_STEPS];
        for (int i = 0; i < LUT_STEPS; i++) {
            float v = lo + (hi - lo) * i / (LUT_STEPS - 1f);
            out[i] = 0xFF000000 | rampColor(stops, rgb, v);
        }
        return out;
    }

    /** Linear interpolation across the stop list at {@code v} (clamped). */
    private static int rampColor(float[] stops, int[] rgb, float v) {
        if (v <= stops[0]) {
            return rgb[0] & 0xFFFFFF;
        }
        int last = stops.length - 1;
        if (v >= stops[last]) {
            return rgb[last] & 0xFFFFFF;
        }
        int i = 0;
        for (; i < last; i++) {
            if (v <= stops[i + 1]) {
                break;
            }
        }
        float t = (v - stops[i]) / (stops[i + 1] - stops[i]);
        int a = rgb[i];
        int b = rgb[i + 1];
        int r = (int) Math.round(((a >> 16) & 0xFF) + (((b >> 16) & 0xFF) - ((a >> 16) & 0xFF)) * t);
        int g = (int) Math.round(((a >> 8) & 0xFF) + (((b >> 8) & 0xFF) - ((a >> 8) & 0xFF)) * t);
        int bl = (int) Math.round((a & 0xFF) + ((b & 0xFF) - (a & 0xFF)) * t);
        return (r << 16) | (g << 8) | bl;
    }

    /**
     * Bucket index of a load percent for the heat LUT (clamped to the ramp).
     */
    public static int heatBucket(float pct) {
        int b = (int) (pct / 100f * LUT_STEPS);
        return b < 0 ? 0 : (b >= LUT_STEPS ? LUT_STEPS - 1 : b);
    }

    /**
     * Bucket index of a temperature for the temp LUT (the ramp is calibrated
     * 40..80 °C; a cold or scorching reading pins to an end stop).
     */
    public static int tempBucket(double c) {
        float v = (float) (c < 40 ? 40 : (c > 80 ? 80 : c));
        int b = (int) ((v - 40f) / 40f * (LUT_STEPS - 1) + 0.5f);
        return b < 0 ? 0 : (b >= LUT_STEPS ? LUT_STEPS - 1 : b);
    }
}