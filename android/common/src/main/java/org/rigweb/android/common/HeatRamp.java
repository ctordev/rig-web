package org.rigweb.android.common;

/**
 * The 12-step heat / temperature ramp builder shared by both kiosk
 * apps (owner decision Q35, R2 phase 1.4: the ramp MECHANICS live in
 * common, the theme OBJECTS stay per-app). The rig-web kiosk's Theme
 * precomputes its heat / temperature lookup tables from here; the
 * llm-hub monitor consumes the same standard anchors through
 * {@link ChartEngine#heatColor(double, double, boolean)} (the analytic
 * ramp — its view colors one color per series per rebuild, where a
 * quantized LUT would only lose fidelity, the ChartEngine note).
 *
 * <p>The stops are the visual-standard anchors (§1): the load ramp runs
 * 0 % green → 55 % amber → 100 % red; the light theme swaps in deeper
 * stops of the same hue family; the temperature ramp is calibrated
 * between 40 and 80 °C. Both ramps are quantized into {@link
 * #LUT_STEPS} opaque colors so a canvas can color a line segment with
 * a single array index (no per-segment allocation).</p>
 */
public final class HeatRamp {

    /** Buckets of the precomputed heat / temperature ramps. */
    public static final int LUT_STEPS = 12;

    /** Load ramp stop positions, percent (0 / amber knee / 100). */
    public static final float[] LOAD_STOPS = {0f, 55f, 100f};
    /** Load ramp stop colors, dark theme (RGB without the alpha byte). */
    public static final int[] LOAD_RGB_DARK = {0x4ADE80, 0xFBBF24, 0xF87171};
    /** Load ramp stop colors, light theme (deeper stops, same family). */
    public static final int[] LOAD_RGB_LIGHT = {0x15803D, 0xB45309, 0xB91C1C};

    /** Temperature ramp stop positions, °C (calibration range). */
    public static final float[] TEMP_STOPS = {40f, 60f, 80f};
    /** Temperature ramp stop colors, dark theme. */
    public static final int[] TEMP_RGB_DARK = {0x4ADE80, 0xFBBF24, 0xEF4444};
    /** Temperature ramp stop colors, light theme. */
    public static final int[] TEMP_RGB_LIGHT = {0x15803D, 0xB45309, 0xB91C1C};

    /** The temperature ramp calibration range (°C). */
    public static final float TEMP_LO = 40f;
    public static final float TEMP_HI = 80f;

    private HeatRamp() {
    }

    /**
     * Quantize a ramp into {@link #LUT_STEPS} opaque colors: bucket
     * {@code i} covers {@code lo + (hi - lo) * i / (LUT_STEPS - 1)}
     * interpolated across the stop list. Byte-identical to the builder
     * the rig-web kiosk Theme carried before the consolidation.
     */
    public static int[] buildLut(float[] stops, int[] rgb, float lo, float hi) {
        int[] out = new int[LUT_STEPS];
        for (int i = 0; i < LUT_STEPS; i++) {
            float v = lo + (hi - lo) * i / (LUT_STEPS - 1f);
            out[i] = 0xFF000000 | colorAt(stops, rgb, v);
        }
        return out;
    }

    /**
     * Bucket index of a load percent for the heat LUT (clamped to the
     * ramp): 0..100 maps onto {@link #LUT_STEPS} buckets.
     */
    public static int heatBucket(float pct) {
        int b = (int) (pct / 100f * LUT_STEPS);
        return b < 0 ? 0 : (b >= LUT_STEPS ? LUT_STEPS - 1 : b);
    }

    /**
     * Bucket index of a temperature for the temp LUT (the ramp is
     * calibrated {@link #TEMP_LO}..{@link #TEMP_HI} °C; a cold or
     * scorching reading pins to an end stop).
     */
    public static int tempBucket(double c) {
        float v = (float) (c < TEMP_LO ? TEMP_LO : (c > TEMP_HI ? TEMP_HI : c));
        int b = (int) ((v - TEMP_LO) / (TEMP_HI - TEMP_LO) * (LUT_STEPS - 1)
                + 0.5f);
        return b < 0 ? 0 : (b >= LUT_STEPS ? LUT_STEPS - 1 : b);
    }

    /** Linear interpolation across the stop list at {@code v} (clamped). */
    private static int colorAt(float[] stops, int[] rgb, float v) {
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
        int r = (int) Math.round(((a >> 16) & 0xFF)
                + (((b >> 16) & 0xFF) - ((a >> 16) & 0xFF)) * t);
        int g = (int) Math.round(((a >> 8) & 0xFF)
                + (((b >> 8) & 0xFF) - ((a >> 8) & 0xFF)) * t);
        int bl = (int) Math.round((a & 0xFF) + ((b & 0xFF) - (a & 0xFF)) * t);
        return (r << 16) | (g << 8) | bl;
    }
}
