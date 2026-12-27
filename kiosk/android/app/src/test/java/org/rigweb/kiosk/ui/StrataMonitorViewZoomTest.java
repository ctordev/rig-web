package org.rigweb.kiosk.ui;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/**
 * Zoom-math regression for the Strata page pinch zoom (user feature
 * 2026-12-27: «увеличить масштаб, чтобы прочитать текст» — two fingers
 * spread/pinch to enlarge the text): the pure helpers StrataMonitorView
 * composes in applyPinch — the [1x, 4x] bound, the focal-point pan
 * compensation (the content point under the fingers stays put while the
 * canvas transform scales around it) and the per-axis pan clamp for the
 * zoomed band. Same pattern as ScrollClampTest and the MonitorView
 * static gates: pure math, no Android runtime — the canvas transform
 * itself, the ScaleGestureDetector wiring and the double-tap pairing
 * stay the device check (the detector contract is pinned by
 * DoubleTapDetectorTest).
 */
public class StrataMonitorViewZoomTest {

    private static final float EPS = 0.001f;
    /** The tablet reference grid the layout scales against (u = the
     *  min(w/1024, h/600) baseline of computeLayout). */
    private static final float VIEW_W = 1024f;
    private static final float VIEW_H = 600f;
    private static final float CONTENT_H = 2000f;

    // ------------------------------------------------------------ clampZoom

    @Test
    public void zoomBelowTheFloorClampsToFit() {
        assertEquals(1f, StrataMonitorView.clampZoom(0.5f), EPS);
        assertEquals(1f, StrataMonitorView.clampZoom(0f), EPS);
        assertEquals(1f, StrataMonitorView.clampZoom(-2f), EPS);
    }

    @Test
    public void zoomAboveTheCeilingClampsToMax() {
        assertEquals(4f, StrataMonitorView.clampZoom(4.5f), EPS);
        assertEquals(4f, StrataMonitorView.clampZoom(100f), EPS);
    }

    @Test
    public void zoomInsideTheBoundsSurvives() {
        assertEquals(2.5f, StrataMonitorView.clampZoom(2.5f), EPS);
        // the bounds themselves are exact (the view compares against
        // them to decide a no-op step)
        assertEquals(1f, StrataMonitorView.clampZoom(1f), 0f);
        assertEquals(4f, StrataMonitorView.clampZoom(4f), 0f);
    }

    @Test
    public void nanZoomCollapsesToFit() {
        // total function: the fitted 1x, never NaN (a NaN zoom would
        // poison the pan arithmetic downstream)
        assertEquals(1f, StrataMonitorView.clampZoom(Float.NaN), EPS);
    }

    // ------------------------------------------------------------- clampPan

    @Test
    public void panInsideTheRangeSurvives() {
        assertEquals(500f,
                StrataMonitorView.clampPan(500f, VIEW_H, CONTENT_H, 1f), EPS);
    }

    @Test
    public void panAboveTheBottomClampsToBottom() {
        assertEquals(1400f,
                StrataMonitorView.clampPan(5000f, VIEW_H, CONTENT_H, 1f), EPS);
    }

    @Test
    public void panAtTheExactBottomSurvives() {
        assertEquals(1400f,
                StrataMonitorView.clampPan(1400f, VIEW_H, CONTENT_H, 1f), EPS);
    }

    @Test
    public void negativeAndZeroPanStayAtTheStart() {
        assertEquals(0f,
                StrataMonitorView.clampPan(-50f, VIEW_H, CONTENT_H, 1f), EPS);
        assertEquals(0f,
                StrataMonitorView.clampPan(0f, VIEW_H, CONTENT_H, 1f), EPS);
    }

    @Test
    public void fittedContentCollapsesToTheStart() {
        // content shorter than the viewport: nothing to pan
        assertEquals(0f,
                StrataMonitorView.clampPan(500f, VIEW_H, 300f, 1f), EPS);
        // the exact fit collapses as well (the ScrollClamp regime)
        assertEquals(0f,
                StrataMonitorView.clampPan(500f, VIEW_H, VIEW_H, 1f), EPS);
    }

    @Test
    public void zoomedBandIsViewportOverZoom() {
        // the visible band is viewport/zoom content px: 600/2 = 300, so
        // the 2000 px content pans within [0, 1700]
        assertEquals(1700f,
                StrataMonitorView.clampPan(1800f, VIEW_H, CONTENT_H, 2f), EPS);
        assertEquals(500f,
                StrataMonitorView.clampPan(500f, VIEW_H, CONTENT_H, 2f), EPS);
        // at 4x the band shrinks further: 600/4 = 150, range [0, 1850]
        assertEquals(1850f,
                StrataMonitorView.clampPan(1900f, VIEW_H, CONTENT_H, 4f), EPS);
    }

    @Test
    public void fitZoomCollapsesTheContentFitsViewportAxis() {
        // the horizontal axis at 1x: the content width equals the
        // viewport width, the pan range collapses to [0, 0] — the
        // fitted view cannot pan (the exact pre-zoom behaviour the
        // single-finger drag keeps at 1x)
        assertEquals(0f,
                StrataMonitorView.clampPan(300f, VIEW_W, VIEW_W, 1f), EPS);
        // while zoomed the same axis opens up: 1024 - 1024/2 = 512
        assertEquals(512f,
                StrataMonitorView.clampPan(600f, VIEW_W, VIEW_W, 2f), EPS);
    }

    // ---------------------------------------------------------- panForFocus

    @Test
    public void focusPointStaysFixedAcrossTheScale() {
        // the identity the whole gesture rests on: the content point
        // under the focal point maps to the focal point at BOTH scales
        // (screen = (content - pan) * zoom)
        float z0 = 1.6f;
        float z1 = 3.4f;
        float focus = 733f;
        float pan = 212f;
        float pan1 = StrataMonitorView.panForFocus(pan, z0, z1, focus);
        float contentUnderFocus = focus / z0 + pan;
        assertEquals(focus, (contentUnderFocus - pan1) * z1, 0.01f);
    }

    @Test
    public void spreadPushesThePanTowardTheFocusSide() {
        // 1x -> 2x spreading at the right edge of a 1024 px viewport:
        // pan 0 -> 512, the content edge stays under the fingers
        assertEquals(512f,
                StrataMonitorView.panForFocus(0f, 1f, 2f, VIEW_W), EPS);
    }

    @Test
    public void pinchInPullsThePanBack() {
        // the inverse of the spread above: 2x -> 1x at the same focus
        assertEquals(0f,
                StrataMonitorView.panForFocus(512f, 2f, 1f, VIEW_W), EPS);
    }

    @Test
    public void focusAtTheOriginNeverMovesThePan() {
        assertEquals(250f,
                StrataMonitorView.panForFocus(250f, 1f, 4f, 0f), EPS);
    }

    @Test
    public void equalZoomsNeverMoveThePan() {
        assertEquals(250f,
                StrataMonitorView.panForFocus(250f, 2.5f, 2.5f, 512f), EPS);
    }

    @Test
    public void unclampedZoomInputsAreDefensive() {
        // the helper clamps both zooms itself (total function): a
        // sub-1x input behaves exactly like the fitted floor
        assertEquals(StrataMonitorView.panForFocus(0f, 1f, 2f, VIEW_W),
                StrataMonitorView.panForFocus(0f, 0.5f, 2f, VIEW_W), EPS);
    }

    // ------------------------------------------------- the composed step

    @Test
    public void composedZoomStepKeepsBothFociAnchored() {
        // applyPinch on the reference grid, one frame 1x -> 2x spreading
        // at (512, 300): the composed pans stay inside the clamped bands
        // and BOTH focal points keep their content point anchored
        float focusX = 512f;
        float focusY = 300f;
        float zoom0 = 1f;
        float zoom1 = 2f;
        float panX = StrataMonitorView.clampPan(
                StrataMonitorView.panForFocus(0f, zoom0, zoom1, focusX),
                VIEW_W, VIEW_W, zoom1);
        float panY = StrataMonitorView.clampPan(
                StrataMonitorView.panForFocus(0f, zoom0, zoom1, focusY),
                VIEW_H, CONTENT_H, zoom1);
        assertEquals(256f, panX, EPS);
        assertEquals(150f, panY, EPS);
        // content under each focus before == after (the anchoring)
        assertEquals(focusX, (focusX / zoom0 - panX) * zoom1, 0.01f);
        assertEquals(focusY, (focusY / zoom0 - panY) * zoom1, 0.01f);
    }

    @Test
    public void composedStepAtTheCeilingMovesNothing() {
        // the bound gate of applyPinch: 4x * 1.5 clamps back to 4x, so
        // the step is a no-op (target == zoom) — the pin is the clamp
        // half; the gate itself reads the same constants
        assertEquals(4f, StrataMonitorView.clampZoom(4f * 1.5f), 0f);
        // and the floor gate: 1x * 0.5 clamps back to 1x
        assertEquals(1f, StrataMonitorView.clampZoom(1f * 0.5f), 0f);
    }
}
