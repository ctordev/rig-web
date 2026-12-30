package org.rigweb.kiosk.ui;

/**
 * The pinch-zoom math shared by the two zoomable screens — the Strata
 * monitor (user feature 2026-12-27: «увеличить масштаб, чтобы
 * прочитать текст») and the Stats screen (user feature 2026-12-28:
 * «зум свайпом как на странице страта»). Extracted from
 * StrataMonitorView when Stats adopted the gesture: one contract, one
 * source of truth — both views compose the three helpers in their
 * applyPinch, and both transforms are screen = (content - pan) *
 * zoom.
 *
 * <p>Pure math on purpose (no View, no Android runtime): pinned by
 * ZoomMathTest, the same pattern as ScrollClamp.
 */
final class ZoomMath {

    /** Pinch-zoom bounds (user feature 2026-12-27): 1x is the fitted
     *  layout (no transform), 4x the ceiling where the smallest face
     *  stays comfortably readable. Pinned by ZoomMathTest. */
    static final float ZOOM_MIN = 1f;
    static final float ZOOM_MAX = 4f;

    private ZoomMath() {
    }

    /**
     * The zoom clamped into [ZOOM_MIN, ZOOM_MAX]; NaN collapses to the
     * fitted 1x (the bound the whole view assumes). Pure math, pinned by
     * ZoomMathTest — the same pattern as ScrollClamp.
     */
    static float clampZoom(float zoom) {
        if (Float.isNaN(zoom)) {
            return ZOOM_MIN;
        }
        return zoom < ZOOM_MIN ? ZOOM_MIN : (zoom > ZOOM_MAX ? ZOOM_MAX : zoom);
    }

    /**
     * The pan that keeps the content point under {@code focus} (view px)
     * fixed across a scale change. The transform is screen = (content -
     * pan) * zoom, so the content point under the focus is
     * c = focus / zoomFrom + pan; requiring c to map back to focus at
     * zoomTo gives pan' = pan + focus * (1/zoomFrom - 1/zoomTo). A
     * spread (zoomTo > zoomFrom) grows the pan toward the focus side.
     * Both zooms clamp defensively, so the helper stays total.
     */
    static float panForFocus(float pan, float zoomFrom, float zoomTo,
                             float focus) {
        float z0 = clampZoom(zoomFrom);
        float z1 = clampZoom(zoomTo);
        return pan + focus * (1f / z0 - 1f / z1);
    }

    /**
     * The pan clamped into [0, max(0, content - viewport / zoom)]: the
     * visible band is viewport / zoom content px wide, so zooming in
     * grows the range (a zoomed-in page pans further) — and at 1x an
     * axis whose content fits the viewport collapses to [0, 0] (the
     * fitted view cannot pan: the exact pre-zoom behaviour). Mirrors
     * ScrollClamp.clamp's regimes; pinned by ZoomMathTest.
     */
    static float clampPan(float pan, float viewport, float content,
                          float zoom) {
        if (pan <= 0f) {
            return 0f;
        }
        float max = content - viewport / clampZoom(zoom);
        if (max < 0f) {
            return 0f;
        }
        return pan < max ? pan : max;
    }
}