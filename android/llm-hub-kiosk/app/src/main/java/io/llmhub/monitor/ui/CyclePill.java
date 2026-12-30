package io.llmhub.monitor.ui;

import android.content.Context;
import android.view.View;

/**
 * The cycling pill: the canvas replacement of the settings Spinners
 * (R2 phase 2 — the widget-based layouts are gone). One tap advances
 * to the next value (wrapping); the listener fires on user cycles
 * only.
 *
 * <p>Behavior note vs the old Spinners (interpretation in the batch
 * report): a Spinner re-fires its selection listener on the first
 * layout pass, which the theme/language bindings turned into a
 * redundant {@code recreate()} right after the screen opened. The
 * CyclePill notifies exclusively from user taps, so opening settings
 * no longer recreates it; every selection change still goes through
 * the same listener the activity wires.</p>
 */
public final class CyclePill extends Pill {

    /** Notified after the user cycled to the next value. */
    public interface CycleListener {
        void onCycle(CyclePill pill);
    }

    private final String[] values;
    private int index;
    private CycleListener listener;

    public CyclePill(Context ctx, Palette palette, float sizeSp,
                     String[] values, int tone) {
        super(ctx, palette, sizeSp, values[0], tone);
        this.values = values;
        setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                index = index + 1 == values.length ? 0 : index + 1;
                setText(values[index]);
                if (listener != null) {
                    listener.onCycle(CyclePill.this);
                }
            }
        });
    }

    /** The currently selected value index (0-based). */
    public int getSelectedIndex() {
        return index;
    }

    /** The currently selected value. */
    public String getSelectedValue() {
        return values[index];
    }

    /**
     * Sets the initial selection WITHOUT notifying (the screen opens
     * on the stored value; only user cycles fire the listener).
     */
    public void setIndex(int selected) {
        int clamped = selected;
        if (clamped < 0) {
            clamped = 0;
        } else if (clamped >= values.length) {
            clamped = values.length - 1;
        }
        index = clamped;
        setText(values[index]);
    }

    public void setCycleListener(CycleListener cycleListener) {
        listener = cycleListener;
    }
}
