package org.rigweb.kiosk.ui.settings;

import android.graphics.Canvas;
import android.graphics.Paint;

import org.rigweb.android.common.Draw;
import org.rigweb.android.common.ScreenFonts;
import org.rigweb.kiosk.ui.Theme;

/**
 * Canvas primitives of the settings screen (refactor plan §1.5/§3.4,
 * track S): the card background, section titles, input slots, pills,
 * status rows and the brightness slider. Moved out of
 * {@link org.rigweb.kiosk.ui.SettingsView} as-is; the facade keeps the
 * draw order and the per-row paint setup around these calls.
 *
 * <p>The paints are the facade's shared caches, passed by reference:
 * every method sets all the attributes it depends on before drawing, so
 * no cross-method paint state leaks. Zero allocations in the draw path.
 * API ≤ 19.
 */
public final class SettingsChrome {

    private final Paint pBg;
    private final Paint pCard;
    private final Paint pBorder;
    private final Paint pSlot;
    private final Paint pPillBg;
    private final Paint pPillTx;
    private final Paint pTx;
    private final Paint pTxTitle;
    private final Paint pDot;
    private final Paint pTrack;
    private final Paint pFill;
    private final Paint pThumb;
    private final Paint pThumbRing;
    private final SettingsSections sections;

    public SettingsChrome(Paint pBg, Paint pCard, Paint pBorder, Paint pSlot,
                          Paint pPillBg, Paint pPillTx, Paint pTx,
                          Paint pTxTitle, Paint pDot, Paint pTrack,
                          Paint pFill, Paint pThumb, Paint pThumbRing,
                          SettingsSections sections) {
        this.pBg = pBg;
        this.pCard = pCard;
        this.pBorder = pBorder;
        this.pSlot = pSlot;
        this.pPillBg = pPillBg;
        this.pPillTx = pPillTx;
        this.pTx = pTx;
        this.pTxTitle = pTxTitle;
        this.pDot = pDot;
        this.pTrack = pTrack;
        this.pFill = pFill;
        this.pThumb = pThumb;
        this.pThumbRing = pThumbRing;
        this.sections = sections;
    }

    /** Screen background plus one card frame per visible section. */
    public void drawBackground(Canvas canvas, Theme theme, float w) {
        pBg.setColor(theme.bg);
        canvas.drawColor(theme.bg);
        for (int i = 0; i < sections.sectionCount; i++) {
            pCard.setColor(theme.panel);
            pBorder.setColor(theme.border);
            Draw.card(canvas, pCard, pBorder, sections.margin,
                    sections.cardTop(i), w - 2f * sections.margin,
                    sections.cardH(i), sections.cardR, sections.borderW);
        }
    }

    public void drawTitle(Canvas canvas, Theme theme, int cardIdx,
                          CharSequence s) {
        pTxTitle.setColor(theme.textDim);
        pTxTitle.setTextSize(sections.fTitle);
        pTxTitle.setTypeface(ScreenFonts.bold());
        Draw.text(canvas, pTxTitle, s, sections.x0,
                Draw.baseline(pTxTitle, sections.cardTop(cardIdx)
                        + sections.pad + sections.titleH / 2f));
    }

    public void drawSlot(Canvas canvas, Theme theme, int id) {
        SettingsSections.Rect4 r = sections.rect(id);
        pSlot.setColor(theme.card2);
        pBorder.setColor(theme.border);
        Draw.card(canvas, pSlot, pBorder, r.x, r.y, r.w, r.h,
                sections.slotR, sections.borderW);
    }

    /**
     * One pill button: soft tone bg, bold centered text, softly rounded
     * (user 2026-12-20: less pill-like — the shared Draw.chipRadius
     * rhythm). The rect width carries the +2u rule (see pillWidth), so
     * the text keeps clear of the pill edge — same rhythm as the
     * dashboard and Strata chip fix.
     */
    public void drawPill(Canvas canvas, Theme theme, int id, CharSequence s,
                         int bg, int fg) {
        SettingsSections.Rect4 r = sections.rect(id);
        float rad = Draw.chipRadius(r.h, sections.u);
        pPillBg.setColor(bg);
        Draw.roundRect(canvas, pPillBg, r.x, r.y, r.x + r.w, r.y + r.h,
                rad, rad);
        pPillTx.setColor(fg);
        pPillTx.setTextSize(sections.fLabel);
        pPillTx.setTypeface(ScreenFonts.bold());
        Draw.textCenter(canvas, pPillTx, s, r.x + r.w / 2f,
                Draw.baselineOptical(pPillTx, r.y + r.h / 2f));
    }

    public void drawStatusRow(Canvas canvas, Theme theme, float rowY,
                              boolean ok, boolean known, CharSequence s) {
        float cy = rowY + sections.statusH / 2f;
        if (known) {
            pDot.setColor(ok ? theme.ok : theme.err);
            canvas.drawCircle(sections.x0 + sections.statusDotR, cy,
                    sections.statusDotR, pDot);
        }
        pTx.setColor(theme.textDim);
        pTx.setTextSize(sections.fLabel);
        pTx.setTypeface(ScreenFonts.regular());
        Draw.text(canvas, pTx, s,
                known ? sections.x0 + sections.statusTextGap : sections.x0,
                Draw.baseline(pTx, cy));
    }

    /**
     * The brightness slider: track, filled part, thumb and its ring.
     * `frac` (0..1) is computed by the facade from the live brightness;
     * the ring style is reset to FILL at the end, as before.
     */
    public void drawSlider(Canvas canvas, Theme theme, float frac) {
        float sliderCy = sections.sliderCy;
        float trackH = sections.sliderTrackH;
        pTrack.setColor(theme.trackBg);
        pFill.setColor(theme.accent);
        Draw.bar(canvas, pTrack, pFill, sections.sliderX,
                sliderCy - trackH / 2f, sections.sliderW, trackH, frac,
                trackH / 2f, theme.border);
        float thumbCx = sections.sliderX + sections.sliderW * frac;
        pThumb.setColor(theme.accent);
        canvas.drawCircle(thumbCx, sliderCy, sections.thumbR, pThumb);
        pThumbRing.setColor(theme.panel);
        pThumbRing.setStrokeWidth(sections.thumbRingW);
        pThumbRing.setStyle(Paint.Style.STROKE);
        canvas.drawCircle(thumbCx, sliderCy, sections.thumbR, pThumbRing);
        pThumbRing.setStyle(Paint.Style.FILL);
    }
}
