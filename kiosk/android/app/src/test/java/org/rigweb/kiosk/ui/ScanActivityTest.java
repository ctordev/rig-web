package org.rigweb.kiosk.ui;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import android.content.pm.ActivityInfo;
import android.hardware.Camera;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;

/**
 * Pure camera-policy helpers of the K18 scan-screen fixes (batch K18,
 * live user reports 2026-12-26):
 *
 * <ul>
 * <li>FOCUS (#1) — pickFocusMode orders the supported focus modes
 *     continuous-first: the legacy Camera defaults to a fixed lens on
 *     most devices («камера для скана кода не фокусируется», POCO), so
 *     a fixed-only device must at least fall through AUTO before it.</li>
 * <li>PREVIEW ASPECT (#2) — pickPreviewIndex picks among the sizes
 *     WITHIN the pixel bounds the one whose aspect is closest to the
 *     viewfinder body (the old pixel-count pick chose a 4:3 frame that
 *     the match-parent SurfaceView stretched — «изображение сплюнуто»,
 *     wide-angle look); letterboxSize is the centered rectangle the
 *     SurfaceView is fitted to, so the camera scaling never stretches.</li>
 * <li>PREVIEW ORIENTATION (#3) — previewRotationDeg is the
 *     setDisplayOrientation table from the live observations (K18,
 *     corrected after the install 2026-12-26): forced landscape reads
 *     0 (the POCO showed «камера верх ногами» at the forced 180),
 *     forced reverse landscape reads 180 (Huawei DUA-L22), portrait
 *     reads 0; the auto branch reads 180 at display rotation 90/270
 *     (the SM-T210). Back camera assumed (comment on the helper).</li>
 * </ul>
 *
 * The android.jar in unit tests is stubbed (isReturnDefaultValues);
 * the helpers are pure statics — the FOCUS_MODE_* and SCREEN_ORIENTATION_*
 * constants are compile-time values inlined by javac — so the whole
 * table is exercised off-device, exactly like the other pure helpers.
 * No new strings: the batch adds none (RU+EN dictionaries untouched).
 */
public class ScanActivityTest {

    // ------------------------------------------------------- focus (#1)

    @Test
    public void focusPrefersContinuousPicture() {
        // continuous-picture first even when the lower modes are
        // offered too (the lens keeps hunting without a tap)
        assertEquals(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE,
                ScanActivity.pickFocusMode(Arrays.asList(
                        Camera.Parameters.FOCUS_MODE_FIXED,
                        Camera.Parameters.FOCUS_MODE_CONTINUOUS_VIDEO,
                        Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE)));
    }

    @Test
    public void focusFallsToContinuousVideoThenAuto() {
        assertEquals(Camera.Parameters.FOCUS_MODE_CONTINUOUS_VIDEO,
                ScanActivity.pickFocusMode(Arrays.asList(
                        Camera.Parameters.FOCUS_MODE_AUTO,
                        Camera.Parameters.FOCUS_MODE_CONTINUOUS_VIDEO)));
        // no continuous mode: on-demand AUTO (the scan screen
        // re-triggers it while the state stays ST_SCANNING)
        assertEquals(Camera.Parameters.FOCUS_MODE_AUTO,
                ScanActivity.pickFocusMode(Arrays.asList(
                        Camera.Parameters.FOCUS_MODE_FIXED,
                        Camera.Parameters.FOCUS_MODE_AUTO)));
    }

    @Test
    public void focusAcceptsFixedOnlyAsLastResort() {
        assertEquals(Camera.Parameters.FOCUS_MODE_FIXED,
                ScanActivity.pickFocusMode(Collections.singletonList(
                        Camera.Parameters.FOCUS_MODE_FIXED)));
    }

    @Test
    public void focusReturnsNullWhenNothingUsable() {
        // null / empty / unknown-only: the caller keeps the device
        // default — a refused mode never kills the scan
        assertNull(ScanActivity.pickFocusMode(null));
        assertNull(ScanActivity.pickFocusMode(
                Collections.<String>emptyList()));
        assertNull(ScanActivity.pickFocusMode(Collections.singletonList(
                "macro")));
    }

    // ------------------------------------------------ preview size (#2)

    @Test
    public void picksTheSizeClosestToTheBodyAspect() {
        // portrait phone body (~9:19.5, aspect 0.46): 4:3 beats 16:9
        assertEquals(0, ScanActivity.pickPreviewIndex(new int[][]{
                {640, 480}, {1280, 720}}, 1080, 2340));
        // landscape tablet body (1024x600-class, ~16:9): the reverse
        assertEquals(1, ScanActivity.pickPreviewIndex(new int[][]{
                {640, 480}, {1280, 720}}, 1024, 576));
    }

    @Test
    public void neverPicksOutsideThePixelBounds() {
        // a 4:3 body prefers 320x240 by aspect (exact match), but it
        // sits below the decode-quality floor; 1920x1080 sits above
        // the API 19 CPU ceiling — both excluded however close the
        // aspect is, leaving the one in-bounds size
        int[][] sizes = {{320, 240}, {640, 480}, {1920, 1080}};
        assertEquals(1, ScanActivity.pickPreviewIndex(sizes, 800, 600));
    }

    @Test
    public void tieOnAspectPrefersTheLargerFrame() {
        // two 4:3 frames, identical aspect distance: more pixels win
        // (deterministic regardless of the HAL list order)
        assertEquals(1, ScanActivity.pickPreviewIndex(new int[][]{
                {640, 480}, {1024, 768}}, 800, 600));
    }

    @Test
    public void unknownBodyDimensionsFallBackTo43() {
        // the first resume can run before the first layout: body 0x0
        // reads as the classic 4:3 target, not as a crash
        assertEquals(0, ScanActivity.pickPreviewIndex(new int[][]{
                {640, 480}, {1280, 720}}, 0, 0));
    }

    @Test
    public void noSizeWithinBoundsReturnsMinusOne() {
        // every size outside the bounds: the wrapper keeps its legacy
        // closest-to-the-floor pick instead
        assertEquals(-1, ScanActivity.pickPreviewIndex(new int[][]{
                {320, 240}, {160, 120}}, 800, 600));
        assertEquals(-1, ScanActivity.pickPreviewIndex(null, 800, 600));
    }

    // ------------------------------------------------------ letterbox (#2)

    @Test
    public void letterboxFitsTheLargestRectangleOfThePreviewAspect() {
        // landscape body, 4:3 frame: height-bound -> 1440x1080
        assertArrayEquals(new int[]{1440, 1080},
                ScanActivity.letterboxSize(1920, 1080, 640, 480));
        // portrait body, 4:3 frame: width-bound -> 1080x810
        assertArrayEquals(new int[]{1080, 810},
                ScanActivity.letterboxSize(1080, 1920, 640, 480));
        // 16:9 frame in a 16:9 body: fills it exactly, no bars
        assertArrayEquals(new int[]{1920, 1080},
                ScanActivity.letterboxSize(1920, 1080, 1280, 720));
    }

    @Test
    public void letterboxDegenerateDimensionsYieldZero() {
        // {0,0}: the caller keeps match-parent until the body has its
        // laid-out size
        assertArrayEquals(new int[]{0, 0},
                ScanActivity.letterboxSize(0, 1080, 640, 480));
        assertArrayEquals(new int[]{0, 0},
                ScanActivity.letterboxSize(1080, 1920, 0, 480));
    }

    // ------------------------------------------------- rotation table (#3)

    @Test
    public void landscapeReads0ReverseLandscapeReads180() {
        // POCO 2305EPCC4G post-K18 observation 2026-12-26: forced
        // landscape with the pre-K18 implicit 0 was upright (the old
        // complaint was only «сплюснуто» — the stretched frame); the
        // forced 180 showed «камера верх ногами» ⇒ 0
        assertEquals(0, ScanActivity.previewRotationDeg(
                ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE, 90));
        // the forced landscape reads 0 whatever the buffer rotation
        assertEquals(0, ScanActivity.previewRotationDeg(
                ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE, 0));
        // Huawei DUA-L22 post-K18 observation 2026-12-26: forced
        // reverse landscape is normal with 180 — the two forced
        // landscape windows are rotated 180° apart, so their
        // compensations differ by exactly 180°
        assertEquals(180, ScanActivity.previewRotationDeg(
                ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE, 270));
    }

    @Test
    public void portraitOrientationReads0() {
        // POCO observation 2026-12-26: natural-portrait phone held
        // upright, no flip reported
        assertEquals(0, ScanActivity.previewRotationDeg(
                ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, 0));
        assertEquals(0, ScanActivity.previewRotationDeg(
                ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT, 180));
    }

    @Test
    public void autoOrientationFollowsTheDisplayRotation() {
        // UNSPECIFIED ("auto"): 0/180 are portrait holds, 90/270 are
        // landscape holds; anything unexpected reads as natural
        assertEquals(0, ScanActivity.previewRotationDeg(
                ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED, 0));
        assertEquals(0, ScanActivity.previewRotationDeg(
                ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED, 180));
        assertEquals(180, ScanActivity.previewRotationDeg(
                ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED, 90));
        assertEquals(180, ScanActivity.previewRotationDeg(
                ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED, 270));
        assertEquals(0, ScanActivity.previewRotationDeg(
                ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED, -720));
        // the sensor constant behaves like auto
        assertEquals(180, ScanActivity.previewRotationDeg(
                ActivityInfo.SCREEN_ORIENTATION_SENSOR, 90));
    }
}
