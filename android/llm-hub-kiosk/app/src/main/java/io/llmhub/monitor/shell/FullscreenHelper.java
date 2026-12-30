package io.llmhub.monitor.shell;

import android.app.Activity;

import org.rigweb.android.common.UiCompat;

/**
 * Fullscreen integration (§13.7; plan §17.14 step 4): immersive
 * fullscreen, safe insets and the forced orientation, all through the
 * shared {@link UiCompat} engine — the API-level branches (API 19
 * SystemUiVisibility flags vs API 30+ WindowInsetsController, the API
 * 27+ show-when-locked) live in common, never here.
 *
 * <p>Safe insets: the hosting activity's root already carries
 * {@code setFitsSystemWindows(true)} (the 4B recipe), so the window
 * insets re-pad the content whenever the immersive bars show or hide
 * transiently; {@link #apply} additionally asks for a fresh inset
 * dispatch on the root so the very first immersive frame lands with
 * the correct padding instead of one frame under the bars.</p>
 *
 * <p>The orientation value is the stored settings string ("system" /
 * "landscape" / "portrait", the Themes vocabulary): "landscape" and
 * "portrait" map onto the UiCompat orientation constants, anything
 * else (including "system") resolves to SCREEN_ORIENTATION_UNSPECIFIED
 * inside {@link UiCompat#orientationValue}.</p>
 */
public final class FullscreenHelper {

    private FullscreenHelper() {
    }

    /**
     * Apply the fullscreen treatment to one activity. Call from
     * onCreate (before the first frame); the immersive mode is sticky,
     * so a resume never needs a re-apply.
     *
     * @param activity         the hosting activity
     * @param orientationMode  the stored orientation setting value
     * @param root             the activity's root view (insets target;
     *                         may be null before setContentView)
     */
    public static void apply(Activity activity, String orientationMode,
                             android.view.View root) {
        if (activity == null) {
            return;
        }
        UiCompat.enterImmersive(activity);
        UiCompat.applyOrientation(activity, orientationMode);
        if (root != null
                && android.os.Build.VERSION.SDK_INT >= 20) {
            // Re-dispatch the insets once so the transient-bar padding
            // lands on the first immersive frame. requestApplyInsets is
            // API 20+ (minSdk 19 falls back to the window's own
            // dispatch — the fitsSystemWindows root receives the insets
            // whenever the system UI visibility changes); the version
            // read is the single API branch of this class.
            root.requestApplyInsets();
        }
    }
}
