package io.llmhub.monitor.ui;

import android.content.Context;
import android.graphics.Typeface;
import android.view.View;

import org.rigweb.android.common.ScreenFonts;

/**
 * Thin delegate over the shared screen-typeface loader
 * (org.rigweb.android.common.ScreenFonts, owner decision Q35): the
 * monitor keeps its own facade name so every call site (the activities
 * and Themes) stays unchanged, while the repository has ONE font
 * loader — the bundled Noto Sans faces ship from the common library's
 * assets (identical files to the ones this app used to carry).
 *
 * <p>minSdk 19 has no {@code res/font}, so assets +
 * {@link Typeface#createFromAsset} is the compatible route. Loading
 * never happens in {@code onDraw}; a broken asset falls back to the
 * platform sans.</p>
 *
 * <p>Static XML views are switched by {@link #apply(View)} after
 * {@code setContentView} (every activity calls it; {@link
 * Themes#apply(Activity)} runs {@link #ensure} first so the faces are
 * ready before the views inflate). Views created at runtime set their
 * face explicitly ({@link #regular()} / {@link #bold()}) where they
 * are created.</p>
 */
public final class Fonts {

    private Fonts() {
    }

    /** Idempotent; falls back to the platform sans when assets are broken. */
    public static void ensure(Context ctx) {
        ScreenFonts.ensure(ctx);
    }

    /** The bundled regular face (never null after {@link #ensure}). */
    public static Typeface regular() {
        return ScreenFonts.regular();
    }

    /** The bundled bold face (never null after {@link #ensure}). */
    public static Typeface bold() {
        return ScreenFonts.bold();
    }

    /**
     * Applies the bundled faces across a view tree — delegates to
     * {@link ScreenFonts#apply(View)} (ensure() runs first inside, so
     * this is safe as the first touch point of a screen). Call after
     * the tree is populated; views added later set their own typeface.
     */
    public static void apply(View root) {
        ScreenFonts.apply(root);
    }
}
