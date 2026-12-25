package org.rigweb.kiosk.ui;

/**
 * Pure scroll-offset clamp for the Models list rebuild (K5 P1 extraction,
 * unit-tested without a device): the stock {@link android.widget.ScrollView}
 * does NOT clamp a programmatic {@code scrollTo} against the post-layout
 * content height, so restoring a captured offset across a list teardown can
 * over-scroll into blank space when the rebuilt list is shorter (the old
 * code assumed a clamp AOSP does not guarantee). This helper resolves the
 * offset that is safe to apply AFTER the next layout pass: the wanted offset
 * clamped into [0, contentHeight - viewportHeight].
 *
 * <p>Pure math on purpose (no View, no Android runtime): the bounds, the
 * zero-content case and the exact fit are pinned by ScrollClampTest.
 */
public final class ScrollClamp {

    private ScrollClamp() {
    }

    /**
     * The scroll offset to apply after layout: {@code wanted} clamped into
     * [0, contentHeight - viewportHeight]. A negative or zero wanted offset
     * stays at the top; content shorter than the viewport (max &lt; 0)
     * collapses to 0 (nothing to scroll, never a negative offset).
     */
    public static int clamp(int wanted, int contentHeight, int viewportHeight) {
        if (wanted <= 0) {
            return 0;
        }
        int max = contentHeight - viewportHeight;
        if (max < 0) {
            return 0;
        }
        return wanted < max ? wanted : max;
    }
}