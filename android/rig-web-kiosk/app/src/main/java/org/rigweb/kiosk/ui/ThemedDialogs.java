package org.rigweb.kiosk.ui;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import org.rigweb.android.common.ScreenFonts;

/**
 * Themed dialogs shared by every screen. User rule (2026-12-20): the app
 * must not show a single Holo element — no system title bars, no stock
 * buttons, no gray dialog chrome. Both dialogs here are plain
 * {@link Dialog}s whose content is a Theme-painted panel card (the canvas
 * card language: panel fill, 1u border stroke, card radius), Noto Sans text
 * (bold title, regular message) and flat {@link Pill} buttons; the window
 * background is transparent so the panel's rounded corners show against the
 * dimmed backdrop.
 */
public final class ThemedDialogs {

    /** Runs when the user confirms with the positive pill. */
    public interface OnConfirm {
        void run();
    }

    /** Runs when the user saves the input dialog (the input text). */
    public interface OnSave {
        void save(String value);
    }

    private ThemedDialogs() {
    }

    /**
     * Resolution unit for programmatic sizing, the same clamp the canvas
     * screens use (REQUIREMENTS 1.5): u = min(w/1024, h/600) in [0.9, 2.4].
     * K35: measured in dp, not raw pixels. The 1024x600 reference grid is
     * the SM-T210 at density 1.0 where px == dp; on any other density the
     * old pixel formula inflated u (a high-res phone in landscape hits the
     * 2.4 clamp), and because dialog text is SP and widths are DP — both
     * already density-scaled — the compounding made the panel physically
     * huge and overflowed the screen (Redmi Note 14 landscape). w/density
     * IS the dpi-aware px-to-dp conversion (density = dpi/160), so the
     * physical size stays constant across densities.
     */
    public static float unit(Activity a) {
        android.view.Display display =
                a.getWindowManager().getDefaultDisplay();
        float density = a.getResources().getDisplayMetrics().density;
        return unitFor(display.getWidth(), display.getHeight(), density);
    }

    /** Pure core of {@link #unit} — see there for the K35 rationale. */
    static float unitFor(int widthPx, int heightPx, float density) {
        float u = Math.min(widthPx / density / 1024f,
                           heightPx / density / 600f);
        if (u < 0.9f) {
            u = 0.9f;
        } else if (u > 2.4f) {
            u = 2.4f;
        }
        return u;
    }

    /**
     * Confirmation dialog in app style: bold title, regular message and a
     * Cancel + positive pill row. Returns the shown dialog so the activity
     * can dismiss it in onDestroy (window-leak guard).
     */
    public static Dialog confirm(Activity a, Theme theme, float u,
                                 String title, String message,
                                 CharSequence cancel, CharSequence positive,
                                 int tone, final OnConfirm onConfirm) {
        final Dialog d = newDialog(a, u);
        LinearLayout box = panel(a, theme, u, 14f);
        box.addView(titleView(a, theme, u, title));
        if (message != null && message.length() > 0) {
            LinearLayout.LayoutParams lp = rowLp(a, 8f * u);
            box.addView(messageView(a, theme, u, message), lp);
        }
        LinearLayout btns = buttonRow(a, theme, u, cancel, d);
        Pill ok = new Pill(a, theme, u, positive, tone, 12.5f);
        ok.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                d.dismiss();
                onConfirm.run();
            }
        });
        LinearLayout.LayoutParams okLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        okLp.leftMargin = dp(a, 8f * u);
        btns.addView(ok, okLp);
        box.addView(btns, rowLp(a, 14f * u));
        d.setContentView(box);
        d.show();
        return d;
    }

    /**
     * First-launch backend address input: same panel chrome as
     * {@link #confirm}, a themed single-line {@link EditText} (card2 fill,
     * 1u border, Noto regular) and a Cancel + Save pill row. Returns the
     * shown dialog so the activity can dismiss it in onDestroy.
     */
    public static Dialog edit(Activity a, Theme theme, float u,
                              String title, String message, String hint,
                              int inputType, CharSequence cancel,
                              CharSequence positive, int tone,
                              final OnSave onSave) {
        final Dialog d = newDialog(a, u);
        LinearLayout box = panel(a, theme, u, 14f);
        box.addView(titleView(a, theme, u, title));
        if (message != null && message.length() > 0) {
            box.addView(messageView(a, theme, u, message),
                    rowLp(a, 8f * u));
        }
        EditText input = themedInput(a, theme, u, hint, inputType);
        LinearLayout.LayoutParams inLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        inLp.topMargin = dp(a, 10f * u);
        box.addView(input, inLp);

        LinearLayout btns = buttonRow(a, theme, u, cancel, d);
        Pill ok = new Pill(a, theme, u, positive, tone, 12.5f);
        ok.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                d.dismiss();
                onSave.save(input.getText().toString());
            }
        });
        LinearLayout.LayoutParams okLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        okLp.leftMargin = dp(a, 8f * u);
        btns.addView(ok, okLp);
        box.addView(btns, rowLp(a, 14f * u));
        d.setContentView(box);
        d.show();
        return d;
    }

    // ------------------------------------------------------------ internals

    private static Dialog newDialog(Activity a, float u) {
        Dialog d = new Dialog(a);
        d.requestWindowFeature(Window.FEATURE_NO_TITLE);
        int maxW = a.getWindowManager().getDefaultDisplay().getWidth()
                - dp(a, 24f);
        WindowManager.LayoutParams lp = d.getWindow().getAttributes();
        lp.width = Math.min(maxW, dp(a, 560f * u));
        d.getWindow().setAttributes(lp);
        d.getWindow().setBackgroundDrawable(new ColorDrawable(0));
        return d;
    }

    private static LinearLayout panel(Activity a, Theme theme, float u,
                                      float padU) {
        int pad = dp(a, padU * u);
        LinearLayout box = new LinearLayout(a);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(pad, pad, pad, pad - dp(a, 4f * u));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(theme.panel);
        bg.setStroke((int) Math.max(1f, u), theme.border);
        bg.setCornerRadius(dp(a, Math.max(6f, 14f * u)));
        box.setBackground(bg);
        return box;
    }

    private static TextView titleView(Activity a, Theme t, float u,
                                      String title) {
        TextView tv = new TextView(a);
        tv.setText(title);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f * u);
        tv.setTypeface(ScreenFonts.bold());
        tv.setTextColor(t.text);
        return tv;
    }

    private static TextView messageView(Activity a, Theme t, float u,
                                        String message) {
        TextView tv = new TextView(a);
        tv.setText(message);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f * u);
        tv.setTypeface(ScreenFonts.regular());
        tv.setTextColor(t.textDim);
        return tv;
    }

    private static LinearLayout buttonRow(Activity a, Theme t, float u,
                                          CharSequence cancel,
                                          final Dialog d) {
        LinearLayout btns = new LinearLayout(a);
        btns.setOrientation(LinearLayout.HORIZONTAL);
        btns.setGravity(Gravity.END);
        Pill no = new Pill(a, t, u, cancel, Pill.TONE_NEUTRAL, 12.5f);
        no.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                d.dismiss();
            }
        });
        btns.addView(no, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));
        return btns;
    }

    private static LinearLayout.LayoutParams rowLp(Activity a, float topU) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(a, topU);
        return lp;
    }

    static int dp(Activity a, float v) {
        return Pill.dp(a, v);
    }

    static EditText themedInput(Activity a, Theme t, float u, String hint,
                                int inputType) {
        EditText e = new EditText(a);
        e.setHint(hint);
        e.setInputType(inputType);
        e.setSingleLine(true);
        e.setTypeface(ScreenFonts.regular());
        e.setTextColor(t.text);
        e.setHintTextColor(t.textFaint);
        e.setPadding(dp(a, 10f * u), dp(a, 8f * u),
                dp(a, 10f * u), dp(a, 8f * u));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(t.card2);
        bg.setStroke((int) Math.max(1f, u), t.border);
        bg.setCornerRadius(dp(a, Math.max(4f, 8f * u)));
        e.setBackground(bg);
        return e;
    }
}
