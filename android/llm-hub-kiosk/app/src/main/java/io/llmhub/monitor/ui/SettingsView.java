package io.llmhub.monitor.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.text.InputType;
import android.util.TypedValue;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.SeekBar;

import org.rigweb.android.common.Draw;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import io.llmhub.monitor.R;

/**
 * The settings screen (plan §13.3; entry hidden by a gesture — a long
 * press on the dashboard title) as one custom-canvas view (R2 phase 2,
 * Q35/Q39): the section labels, captions and status lines are drawn
 * with the common Draw primitives in the 4B palette; the five former
 * Spinners are {@link CyclePill} children (tap cycles the values);
 * the action buttons are pill children; the text inputs stay real
 * {@link EditText} children and the brightness stays a real
 * {@link SeekBar} — the rig-web kiosk SettingsView precedent (the
 * widget lifecycle: keyboard, IME actions; user report 2026-12-23 on
 * the API-19 tablet drove the overhang recipe of {@link #layoutInput}).
 * The widget layout (activity_settings.xml) is gone.
 *
 * <p>The view measures itself at its full content height; the activity
 * wraps it in a ScrollView (the kiosk SettingsView pattern). The row
 * walk is built once in the constructor (the form is static); onDraw
 * only draws (zero per-frame allocations, §13.4).</p>
 */
public final class SettingsView extends ViewGroup {

    // ---- row kinds ---------------------------------------------------------------

    private static final int R_SECTION = 0;
    private static final int R_CAPTION = 1;
    private static final int R_CHILD = 2;
    private static final int R_STATUS = 3;

    private static final class Row {
        int kind;
        String text;       // section label / caption (pre-built)
        View child;        // R_CHILD: the pill / input / seekbar
        int statusKind;    // R_STATUS: 0 = connection status, 1 = CA status
        float marginTop;
    }

    private final Palette palette;

    // ---- the children (accessors for the activity) --------------------------------

    private final CyclePill modePill;
    private final CyclePill kindPill;
    private final CyclePill themePill;
    private final CyclePill langPill;
    private final CyclePill orientPill;
    private final EditText editDirect;
    private final EditText editRelay;
    private final EditText editHeader;
    private final EditText editToken;
    private final EditText editProfileOrigin;
    private final EditText editProfileToken;
    private final EditText editProfileHeader;
    private final EditText editPoll;
    private final SeekBar seekBrightness;
    private final Pill savePill;
    private final Pill addProfilePill;
    private final Pill importCaPill;
    private final Pill scanPill;
    // Batch 4C (shell/, §13.7): the system-section controls.
    private final CyclePill autostartPill;
    private final CyclePill kioskPill;
    private final CyclePill policyPill;
    private final Pill wifiPill;
    private final Pill updatePill;

    // ---- dynamic status lines --------------------------------------------------------

    private String statusText = "";
    private String caStatusText = "";

    // ---- paints ------------------------------------------------------------------------

    private final Paint pTitle = paint(18f, true);
    private final Paint pSection = paint(14f, true);
    private final Paint pCaption = paint(12f, false);
    private final Paint pStatus = paint(12f, false);

    private String titleText = "";
    private float titleLineH;
    private float sectionLineH;
    private float captionLineH;
    private float statusLineH;

    // ---- the row walk -------------------------------------------------------------------

    private final List<Row> rows = new ArrayList<Row>();
    private final List<Float> rowY = new ArrayList<Float>();
    private float pad;
    private float cardPad;
    private float gap;
    private float sectionTop;
    private float sectionBottom;
    private float contentW = -1f;

    public SettingsView(Context context, Palette palette) {
        super(context);
        this.palette = palette;
        setWillNotDraw(false);

        pad = px(R.dimen.screen_padding);
        cardPad = px(R.dimen.card_padding);
        gap = px(R.dimen.card_gap);
        sectionTop = px(R.dimen.section_padding_top);
        sectionBottom = px(R.dimen.section_padding_bottom);

        pTitle.setColor(palette.text);
        pSection.setColor(palette.text);
        pCaption.setColor(palette.text3);
        pStatus.setColor(palette.text2);
        titleText = context.getString(R.string.settings_title);
        titleLineH = lineH(pTitle);
        sectionLineH = lineH(pSection);
        captionLineH = lineH(pCaption);
        statusLineH = lineH(pStatus);

        // ---- the cycle pills (the old Spinners) ---------------------------------------
        modePill = new CyclePill(context, palette, 12f, new String[]{
                context.getString(R.string.mode_direct),
                context.getString(R.string.mode_relay),
                context.getString(R.string.mode_auto),
        }, Pill.TONE_NEUTRAL);
        kindPill = new CyclePill(context, palette, 12f, new String[]{
                context.getString(R.string.settings_kind_direct),
                context.getString(R.string.settings_kind_relay),
        }, Pill.TONE_NEUTRAL);
        themePill = new CyclePill(context, palette, 12f, new String[]{
                context.getString(R.string.settings_theme_dark),
                context.getString(R.string.settings_theme_light),
        }, Pill.TONE_NEUTRAL);
        langPill = new CyclePill(context, palette, 12f, new String[]{
                context.getString(R.string.settings_lang_en),
                context.getString(R.string.settings_lang_ru),
        }, Pill.TONE_NEUTRAL);
        orientPill = new CyclePill(context, palette, 12f, new String[]{
                context.getString(R.string.settings_orient_system),
                context.getString(R.string.settings_orient_landscape),
                context.getString(R.string.settings_orient_portrait),
        }, Pill.TONE_NEUTRAL);

        // ---- the text inputs (real EditText children, kiosk precedent) -----------------
        editDirect = newInput(context, InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_VARIATION_URI,
                R.string.settings_origin);
        editRelay = newInput(context, InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_VARIATION_URI,
                R.string.settings_origin);
        editHeader = newInput(context, InputType.TYPE_CLASS_TEXT, 0);
        editToken = newInput(context, InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_VARIATION_PASSWORD,
                R.string.settings_token_hint);
        editProfileOrigin = newInput(context, InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_VARIATION_URI,
                R.string.settings_origin);
        editProfileToken = newInput(context,
                InputType.TYPE_CLASS_TEXT
                        | InputType.TYPE_TEXT_VARIATION_PASSWORD,
                R.string.settings_token);
        editProfileHeader = newInput(context, InputType.TYPE_CLASS_TEXT,
                R.string.settings_header_name);
        editPoll = newInput(context, InputType.TYPE_CLASS_NUMBER, 0);

        seekBrightness = new SeekBar(context);
        seekBrightness.setMax(255);

        // ---- the action pills -------------------------------------------------------------
        savePill = actionPill(context, R.string.settings_save_connection);
        addProfilePill = actionPill(context, R.string.settings_add_profile);
        importCaPill = actionPill(context, R.string.settings_import_ca);
        scanPill = actionPill(context, R.string.btn_scan_qr);

        // ---- the batch 4C system pills (§13.7) ---------------------------------------------
        autostartPill = new CyclePill(context, palette, 12f, new String[]{
                context.getString(R.string.settings_option_off),
                context.getString(R.string.settings_option_on),
        }, Pill.TONE_NEUTRAL);
        kioskPill = new CyclePill(context, palette, 12f, new String[]{
                context.getString(R.string.settings_option_off),
                context.getString(R.string.settings_option_on),
        }, Pill.TONE_NEUTRAL);
        policyPill = new CyclePill(context, palette, 12f, new String[]{
                context.getString(R.string.settings_policy_off),
                context.getString(R.string.settings_policy_dim),
                context.getString(R.string.settings_policy_sleep),
        }, Pill.TONE_NEUTRAL);
        wifiPill = actionPill(context, R.string.btn_wifi_settings);
        updatePill = actionPill(context, R.string.btn_check_update);

        // ---- the row walk (the static form structure) --------------------------------------
        addSection(context.getString(R.string.settings_connection), 0);
        addCaption(context.getString(R.string.settings_profile_mode), 0);
        addChild(modePill, 0);
        addCaption(context.getString(R.string.settings_server_address), gap);
        addChild(editDirect, 0);
        addCaption(context.getString(R.string.settings_relay_origin), gap);
        addChild(editRelay, 0);
        addCaption(context.getString(R.string.settings_header_name), gap);
        addChild(editHeader, 0);
        addCaption(context.getString(R.string.settings_token), gap);
        addChild(editToken, 0);
        addChild(savePill, gap);
        addStatus(0, gap);
        addSection(context.getString(R.string.settings_manual_profile), 0);
        addCaption(context.getString(R.string.settings_manual_profile_hint),
                0);
        addCaption(context.getString(R.string.settings_profile_kind), gap);
        addChild(kindPill, 0);
        addChild(editProfileOrigin, gap);
        addChild(editProfileToken, 0);
        addChild(editProfileHeader, 0);
        addChild(addProfilePill, gap);
        addSection(context.getString(R.string.settings_tls), 0);
        addStatus(1, 0);
        addChild(importCaPill, gap);
        addSection(context.getString(R.string.settings_appearance), 0);
        addCaption(context.getString(R.string.settings_theme), 0);
        addChild(themePill, 0);
        addCaption(context.getString(R.string.settings_language), gap);
        addChild(langPill, 0);
        addCaption(context.getString(R.string.settings_orientation), gap);
        addChild(orientPill, 0);
        addSection(context.getString(R.string.settings_behavior), 0);
        addCaption(context.getString(R.string.settings_poll_seconds), 0);
        addChild(editPoll, 0);
        addCaption(context.getString(R.string.settings_brightness), gap);
        addChild(seekBrightness, 0);
        addChild(scanPill, sectionTop);
        // Batch 4C (shell/, §13.7): the system section — autostart,
        // kiosk mode, the connectivity screen policy, the Wi-Fi button
        // and the self-update button.
        addSection(context.getString(R.string.settings_system), 0);
        addCaption(context.getString(R.string.settings_autostart), 0);
        addChild(autostartPill, 0);
        addCaption(context.getString(R.string.settings_kiosk), gap);
        addChild(kioskPill, 0);
        addCaption(context.getString(R.string.settings_kiosk_hint), 0);
        addCaption(context.getString(R.string.settings_screen_policy), gap);
        addChild(policyPill, 0);
        addChild(wifiPill, sectionTop);
        addChild(updatePill, 0);

        for (int i = 0; i < rows.size(); i++) {
            Row row = rows.get(i);
            if (row.child != null) {
                addView(row.child);
            }
        }
    }

    // ---- accessors (the activity wires the logic, kiosk SettingsView pattern) --------

    public CyclePill modePill() {
        return modePill;
    }

    public CyclePill kindPill() {
        return kindPill;
    }

    public CyclePill themePill() {
        return themePill;
    }

    public CyclePill langPill() {
        return langPill;
    }

    public CyclePill orientPill() {
        return orientPill;
    }

    public EditText editDirect() {
        return editDirect;
    }

    public EditText editRelay() {
        return editRelay;
    }

    public EditText editHeader() {
        return editHeader;
    }

    public EditText editToken() {
        return editToken;
    }

    public EditText editProfileOrigin() {
        return editProfileOrigin;
    }

    public EditText editProfileToken() {
        return editProfileToken;
    }

    public EditText editProfileHeader() {
        return editProfileHeader;
    }

    public EditText editPoll() {
        return editPoll;
    }

    public SeekBar seekBrightness() {
        return seekBrightness;
    }

    public Pill savePill() {
        return savePill;
    }

    public Pill addProfilePill() {
        return addProfilePill;
    }

    public Pill importCaPill() {
        return importCaPill;
    }

    public Pill scanPill() {
        return scanPill;
    }

    // Batch 4C (shell/, §13.7) accessors — the activity wires the logic.

    public CyclePill autostartPill() {
        return autostartPill;
    }

    public CyclePill kioskPill() {
        return kioskPill;
    }

    public CyclePill policyPill() {
        return policyPill;
    }

    public Pill wifiPill() {
        return wifiPill;
    }

    public Pill updatePill() {
        return updatePill;
    }

    /** The connection status line under the save pill. */
    public void setStatusText(String text) {
        statusText = text == null ? "" : text;
        invalidate();
    }

    /** The trusted-CA status line. */
    public void setCaStatusText(String text) {
        caStatusText = text == null ? "" : text;
        invalidate();
    }

    // ---- measurement ---------------------------------------------------------------------

    @Override
    protected void onMeasure(int widthSpec, int heightSpec) {
        int w = MeasureSpec.getSize(widthSpec);
        if (w <= 0) {
            w = getResources().getDisplayMetrics().widthPixels;
        }
        contentW = w - 2f * pad;
        int childW = (int) contentW;
        for (int i = 0; i < rows.size(); i++) {
            Row row = rows.get(i);
            if (row.child == null) {
                continue;
            }
            if (row.child instanceof EditText) {
                // the kiosk recipe: an unmeasured TextView draws from
                // stale metrics — measure before placing
                row.child.measure(MeasureSpec.makeMeasureSpec(childW,
                        MeasureSpec.EXACTLY),
                        MeasureSpec.makeMeasureSpec(0,
                                MeasureSpec.UNSPECIFIED));
            } else if (row.child instanceof Pill) {
                row.child.measure(MeasureSpec.makeMeasureSpec(0,
                        MeasureSpec.UNSPECIFIED),
                        MeasureSpec.makeMeasureSpec(0,
                                MeasureSpec.UNSPECIFIED));
            } else {
                row.child.measure(MeasureSpec.makeMeasureSpec(childW,
                        MeasureSpec.EXACTLY),
                        MeasureSpec.makeMeasureSpec(0,
                                MeasureSpec.UNSPECIFIED));
            }
        }

        float y = cardPad + titleLineH + pad;   // title block + content padding
        rowY.clear();
        for (int i = 0; i < rows.size(); i++) {
            Row row = rows.get(i);
            rowY.add(y);
            float h;
            switch (row.kind) {
                case R_SECTION:
                    h = sectionTop + sectionLineH + sectionBottom;
                    break;
                case R_CAPTION:
                    h = captionLineH;
                    break;
                case R_STATUS:
                    h = statusLineH;
                    break;
                default:
                    h = row.child.getMeasuredHeight();
                    break;
            }
            y += row.marginTop + h;
        }
        y += pad;   // bottom content padding
        setMeasuredDimension(w, Math.max(1, (int) Math.ceil(y)));
    }

    // ---- layout ---------------------------------------------------------------------------

    @Override
    protected void onLayout(boolean changed, int left, int top, int right,
                            int bottom) {
        for (int i = 0; i < rows.size(); i++) {
            Row row = rows.get(i);
            if (row.child == null) {
                continue;
            }
            float y = rowY.get(i) + row.marginTop;
            if (row.child instanceof EditText) {
                layoutInput((EditText) row.child, y);
            } else {
                int cw = row.child.getMeasuredWidth();
                int ch = row.child.getMeasuredHeight();
                row.child.layout((int) pad, (int) y, (int) pad + cw,
                        (int) y + ch);
            }
        }
    }

    /**
     * Places one input child into its row. The kiosk SettingsView
     * recipe (user report 2026-12-23, POCO C51: glyph tops sliced off
     * the fields; API 19 tablet unaffected): measure() first (done in
     * onMeasure), the view overhangs the row symmetrically (`over`) so
     * any internal clip line lands outside the visible box, the text
     * stays centered on the box centre (gravity), and the small field
     * rasterizes on the software layer to remove HWUI text-clip
     * quirks.
     */
    private void layoutInput(EditText e, float y) {
        float over = 4f + 2f;
        int w = (int) contentW;
        int h = e.getMeasuredHeight();
        e.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(h + (int) (2 * over),
                        View.MeasureSpec.EXACTLY));
        e.layout((int) pad, (int) (y - over), (int) (pad + w),
                (int) (y + h + over));
        e.setLayerType(View.LAYER_TYPE_SOFTWARE, null);
    }

    // ---- draw --------------------------------------------------------------------------------

    @Override
    protected void onDraw(Canvas canvas) {
        Draw.text(canvas, pTitle, titleText, pad,
                Draw.baseline(pTitle, cardPad + titleLineH / 2f));
        for (int i = 0; i < rows.size(); i++) {
            Row row = rows.get(i);
            float y = rowY.get(i) + row.marginTop;
            switch (row.kind) {
                case R_SECTION:
                    Draw.text(canvas, pSection, row.text, pad,
                            Draw.baseline(pSection, y + sectionTop
                                    + sectionLineH / 2f));
                    break;
                case R_CAPTION:
                    Draw.text(canvas, pCaption, row.text, pad,
                            Draw.baseline(pCaption, y + captionLineH / 2f));
                    break;
                case R_STATUS:
                    Draw.text(canvas, pStatus,
                            row.statusKind == 0 ? statusText : caStatusText,
                            pad, Draw.baseline(pStatus, y + statusLineH / 2f));
                    break;
                default:
                    break;   // children draw themselves
            }
        }
    }

    // ---- builders ------------------------------------------------------------------------------

    private void addSection(String label, float marginTop) {
        Row row = new Row();
        row.kind = R_SECTION;
        row.text = label;
        row.marginTop = marginTop;
        rows.add(row);
    }

    private void addCaption(String label, float marginTop) {
        Row row = new Row();
        row.kind = R_CAPTION;
        // the caption tier renders small caps (the old CaptionLabel
        // style's textAllCaps): upper-cased once here, not per frame
        row.text = label.toUpperCase(Locale.ROOT);
        row.marginTop = marginTop;
        rows.add(row);
    }

    private void addChild(View child, float marginTop) {
        Row row = new Row();
        row.kind = R_CHILD;
        row.child = child;
        row.marginTop = marginTop;
        rows.add(row);
    }

    private void addStatus(int statusKind, float marginTop) {
        Row row = new Row();
        row.kind = R_STATUS;
        row.statusKind = statusKind;
        row.marginTop = marginTop;
        rows.add(row);
    }

    private EditText newInput(Context context, int inputType, int hintRes) {
        EditText e = new EditText(context);
        e.setInputType(inputType);
        e.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        if (hintRes != 0) {
            e.setHint(hintRes);
        }
        return e;
    }

    private Pill actionPill(Context context, int textRes) {
        return new Pill(context, palette, 12f,
                context.getString(textRes), Pill.TONE_ACCENT);
    }

    private Paint paint(float sizeSp, boolean bold) {
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setTextSize(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_SP, sizeSp,
                getResources().getDisplayMetrics()));
        p.setTypeface(bold ? Fonts.bold() : Fonts.regular());
        return p;
    }

    private static float lineH(Paint p) {
        Paint.FontMetrics fm = p.getFontMetrics();
        return fm.bottom - fm.top;
    }

    private float px(float dp) {
        return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, dp,
                getResources().getDisplayMetrics());
    }
}
