package io.llmhub.monitor.ui;

import android.content.Context;
import android.graphics.Typeface;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

/**
 * The screen typefaces (plan §13.2 visual language): Noto Sans Regular
 * and Bold bundled in {@code assets/fonts} (SIL OFL 1.1 — the license
 * ships next to the fonts), loaded once per process and applied as the
 * one type set on every screen.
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

    /** Loaded once; never null after {@link #ensure}. */
    private static Typeface regular;
    private static Typeface bold;

    private Fonts() {
    }

    /** Idempotent; falls back to the platform sans when assets are broken. */
    public static synchronized void ensure(Context ctx) {
        if (regular != null) {
            return;
        }
        try {
            regular = Typeface.createFromAsset(ctx.getAssets(),
                    "fonts/NotoSans-Regular.ttf");
            bold = Typeface.createFromAsset(ctx.getAssets(),
                    "fonts/NotoSans-Bold.ttf");
        } catch (RuntimeException e) {
            regular = Typeface.SANS_SERIF;
            bold = Typeface.SANS_SERIF;
        }
    }

    /** The bundled regular face (never null after {@link #ensure}). */
    public static Typeface regular() {
        return regular;
    }

    /** The bundled bold face (never null after {@link #ensure}). */
    public static Typeface bold() {
        return bold;
    }

    /**
     * Applies the bundled faces across a view tree: every TextView that
     * still carries a platform typeface (unset, the platform default,
     * the platform bold) is switched to the matching Noto weight; a
     * face set explicitly is left alone. Call after the tree is
     * populated — views added later set their own typeface. ensure()
     * runs first, so this is safe as the first touch point of a
     * screen.
     */
    public static void apply(View root) {
        if (root == null) {
            return;
        }
        ensure(root.getContext());
        if (root instanceof TextView) {
            TextView tv = (TextView) root;
            Typeface tf = tv.getTypeface();
            if (tf == null || tf == Typeface.DEFAULT
                    || tf == Typeface.SANS_SERIF) {
                tv.setTypeface(regular);
            } else if (tf == Typeface.DEFAULT_BOLD) {
                tv.setTypeface(bold);
            }
        }
        if (root instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) root;
            for (int i = 0; i < g.getChildCount(); i++) {
                apply(g.getChildAt(i));
            }
        }
    }
}
