package org.rigweb.kiosk;

import static org.junit.Assert.assertEquals;

import android.content.pm.ActivityInfo;

import org.junit.Test;
import org.rigweb.android.common.UiCompat;

/**
 * UiCompat.orientationValue (user request 2026-12-23): the pure mapping
 * from the settings value to the ActivityInfo constant the activities
 * apply. The constants are compile-time ints, so the mapping is testable
 * off-device like the other pure helpers.
 */
public class UiCompatTest {

    @Test
    public void mapsForcedOrientations() {
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE,
                UiCompat.orientationValue(Prefs.ORIENT_LANDSCAPE));
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT,
                UiCompat.orientationValue(Prefs.ORIENT_PORTRAIT));
    }

    @Test
    public void mapsTheSecondLandscapeDirection() {
        // the cable-side choice (user request 2026-12-23): the two
        // landscape values are the two rotation directions
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE,
                UiCompat.orientationValue(Prefs.ORIENT_LANDSCAPE_REV));
    }

    @Test
    public void mapsTheSecondPortraitDirection() {
        // «портрет 180» (user request 2026-12-23): the four forced
        // rotations are complete
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT,
                UiCompat.orientationValue(Prefs.ORIENT_PORTRAIT_REV));
    }

    @Test
    public void autoAndGarbageFallBackToUnspecified() {
        // "auto" keeps the pre-setting behaviour: the sensor decides
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED,
                UiCompat.orientationValue(Prefs.ORIENT_AUTO));
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED,
                UiCompat.orientationValue(null));
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED,
                UiCompat.orientationValue("sideways"));
    }
}
