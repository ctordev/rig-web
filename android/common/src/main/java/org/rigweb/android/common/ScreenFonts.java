package org.rigweb.android.common;

import android.content.Context;
import android.graphics.Typeface;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

/**
 * Screen typefaces for EVERY screen (user decision 2026-12-20, unified
 * wave: «использовать набор шрифтов везде такой как на дашборде» — the
 * dashboard is the reference, the other screens must use the same faces).
 *
 * <p>Shared loader (owner decision Q35): both kiosk apps use this class
 * and the Noto Sans files ship from the common library's assets — one
 * copy, one loader. The rig-web kiosk assigns regular()/bold() to its
 * canvas Paints; the llm-hub monitor reaches the same faces through its
 * {@code io.llmhub.monitor.ui.Fonts} facade.</p>
 *
 * The web dashboard renders in the system stack (styles.css --font:
 * system-ui, …, Roboto, …) which on the reference box resolves to Noto
 * Sans; a stock API 19 tablet ships the old bundled Roboto, which reads
 * muddy next to the web (user: «шрифты отличаются, на планшете хуже»).
 * Noto Sans is SIL OFL 1.1 (free to bundle), so both weights are shipped
 * in assets/fonts and loaded once per process: res/font does not exist on
 * API 19, so assets + Typeface.createFromAsset is the compatible route.
 * Loading never happens in onDraw.
 *
 * The canvas views assign regular()/bold() to their Paints directly. The
 * TextView screens (Strata/Models headers, rows, buttons) set the face
 * explicitly where a view is created; dialogs go through
 * {@link ThemedDialogs} (themed panel cards, no Holo chrome) which apply
 * the same two weights — one type set everywhere, matching the dashboard.
 */
public final class ScreenFonts {

    /** Loaded once; never null after {@link #ensure}. */
    private static Typeface regular;
    private static Typeface bold;

    private ScreenFonts() {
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

    public static Typeface regular() {
        return regular;
    }

    public static Typeface bold() {
        return bold;
    }

    /**
     * Applies the bundled faces across a view tree: every TextView that
     * still carries a platform typeface (unset, the platform default, the
     * platform bold, or a theme-derived sans) is switched to the matching
     * Noto weight; a face set explicitly (already ScreenFonts) is left
     * alone. Call after the tree is populated — views added later need
     * their own setTypeface. ensure() runs first, so this is safe as the
     * first touch point of a screen.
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