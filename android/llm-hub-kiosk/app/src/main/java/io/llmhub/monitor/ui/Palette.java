package io.llmhub.monitor.ui;

import io.llmhub.monitor.R;

/**
 * The resolved color snapshot of the active theme (owner decision Q35,
 * R2 phase 2: the theme MECHANICS live in common — HeatRamp, Draw,
 * LocaleSupport — while the theme OBJECTS stay per-app). One instance
 * is built per screen configuration and handed to every canvas view and
 * pill; the colors are resolved once here, never per frame.
 *
 * <p>The tokens are the 4B palette of {@code values/colors.xml} read
 * through {@link Themes} (the per-theme resolvers): the window
 * background, the panel/card surfaces, the three text tiers, the
 * accent, the status hues, the gateway badge chips and the chart
 * series set. Token names and values are unchanged by the canvas port
 * (visual-standard §1 parity, R2 gate 6).</p>
 */
public final class Palette {

    // ---- window and surfaces ------------------------------------------------

    /** The window background (llmhub_window_*). */
    public final int bg;
    /** The raised card surface (llmhub_panel_*). */
    public final int panel;
    /** The secondary surface: idle bar tracks, dim chips (llmhub_card2_*). */
    public final int card2;
    /** The 1px card border (llmhub_border_*). */
    public final int border;
    /** The soft border: chart grid / hairlines (llmhubBorderSoft attr). */
    public final int borderSoft;
    /** The idle bar track grey (llmhub_track_bg_*). */
    public final int trackBg;

    // ---- text tiers ------------------------------------------------------------

    /** Primary text (android:textColorPrimary). */
    public final int text;
    /** Secondary text: captions' body tier (android:textColorSecondary). */
    public final int text2;
    /** The faintest tier: small caps + axis ticks (llmhubTextFaint attr). */
    public final int text3;

    // ---- accent and error -------------------------------------------------------

    /** The accent hue (llmhub_accent_*). */
    public final int accent;
    /** Readable text on the accent tint (llmhub_accent_text_*). */
    public final int accentText;
    /** The accent tint background (llmhub_accent_tint_*). */
    public final int accentTint;
    /** The error hue: the down status solid (llmhub_status_down). */
    public final int err;
    /** The error tint fill (llmhub_status_down_tint). */
    public final int errTint;

    // ---- status hues (§8.3 vocabulary, shared across themes) --------------------

    public final int statusUp;
    public final int statusDegraded;
    public final int statusDown;
    public final int statusMisconfigured;

    // ---- gateway badges (§13.3): per-theme ink + shared chip tints --------------

    public final int badgePaidInk;
    public final int badgePaidTint;
    public final int badgePaidBorder;
    public final int badgeExternalInk;
    public final int badgeExternalTint;
    public final int badgeExternalBorder;

    // ---- QR overlay (theme-invariant plate ink) ----------------------------------

    /** The fixed light ink of the scanner plate (llmhub_overlay_ink). */
    public final int overlayInk;

    // ---- chart series (§13.4: the standard eight) --------------------------------

    private final int[] series;

    /**
     * Resolves every token of the active theme. Call on the main thread
     * after {@link Themes#apply}; a theme switch recreates the screens,
     * so the snapshot never goes stale within one screen lifetime.
     */
    public Palette(android.content.Context context) {
        bg = Themes.color(context, Themes.isLight(context)
                ? R.color.llmhub_window_light : R.color.llmhub_window_dark);
        panel = Themes.color(context, Themes.isLight(context)
                ? R.color.llmhub_panel_light : R.color.llmhub_panel_dark);
        card2 = Themes.color(context, Themes.isLight(context)
                ? R.color.llmhub_card2_light : R.color.llmhub_card2_dark);
        border = Themes.color(context, Themes.isLight(context)
                ? R.color.llmhub_border_light : R.color.llmhub_border_dark);
        borderSoft = Themes.themeAttr(context, R.attr.llmhubBorderSoft);
        trackBg = Themes.color(context, Themes.isLight(context)
                ? R.color.llmhub_track_bg_light : R.color.llmhub_track_bg_dark);
        text = Themes.themeAttr(context, android.R.attr.textColorPrimary);
        text2 = Themes.themeAttr(context, android.R.attr.textColorSecondary);
        text3 = Themes.themeAttr(context, R.attr.llmhubTextFaint);
        accent = Themes.color(context, Themes.isLight(context)
                ? R.color.llmhub_accent_light : R.color.llmhub_accent_dark);
        accentText = Themes.color(context, Themes.isLight(context)
                ? R.color.llmhub_accent_text_light
                : R.color.llmhub_accent_text_dark);
        accentTint = Themes.color(context, Themes.isLight(context)
                ? R.color.llmhub_accent_tint_light
                : R.color.llmhub_accent_tint_dark);
        err = Themes.color(context, R.color.llmhub_status_down);
        errTint = Themes.color(context, R.color.llmhub_status_down_tint);
        statusUp = Themes.color(context, R.color.llmhub_status_up);
        statusDegraded = Themes.color(context, R.color.llmhub_status_degraded);
        statusDown = Themes.color(context, R.color.llmhub_status_down);
        statusMisconfigured =
                Themes.color(context, R.color.llmhub_status_misconfigured);
        badgePaidInk = Themes.badgeInk(context, true);
        badgePaidTint = Themes.color(context, R.color.llmhub_badge_paid_tint);
        badgePaidBorder =
                Themes.color(context, R.color.llmhub_badge_paid_border);
        badgeExternalInk = Themes.badgeInk(context, false);
        badgeExternalTint =
                Themes.color(context, R.color.llmhub_badge_external_tint);
        badgeExternalBorder =
                Themes.color(context, R.color.llmhub_badge_external_border);
        overlayInk = Themes.color(context, R.color.llmhub_overlay_ink);
        series = Themes.seriesPalette(context);
    }

    /** The health color of a §8.3 status string (shared with Themes). */
    public int statusColor(String status) {
        if ("up".equals(status)) {
            return statusUp;
        }
        if ("degraded".equals(status)) {
            return statusDegraded;
        }
        if ("down".equals(status)) {
            return statusDown;
        }
        return statusMisconfigured;
    }

    /** The eight chart series colors of the active theme. */
    public int[] seriesPalette() {
        return series;
    }
}
