package org.rigweb.kiosk.ui.dash;

import android.graphics.Canvas;
import android.graphics.Paint;

import org.rigweb.android.common.Draw;
import org.rigweb.android.common.ScreenFonts;

/**
 * The shared card head + badge pill drawing (styles.css .card-head /
 * .badge), parameterised by the draw context (kiosk-perf 0.6.27 design
 * §3.2): the facade's drawCardHead/drawCardHeadTail/drawBadge delegate
 * here with the main-thread context, and the bake worker's context
 * draws the same pixels onto the body canvas through its own Paint
 * clones and captured scalars — ONE implementation for both threads,
 * so the budget/ellipsis logic cannot diverge between them.
 *
 * The head budgets the title (plus the optional colored tail) against
 * the badge pill and ellipsises together instead of sliding under the
 * badge (E-4 3.4); the badge is the tint-bg pill of the chip family,
 * right-aligned on the head line.
 */
public final class CardHead {

    /** Ellipsis glyph for the head-line truncation (shared convention:
     *  GpuPanel head, strata legend chips). */
    private static final String strEllipsis = "…";

    private CardHead() {
    }

    /**
     * Card head: title left, optional colored tail, badge right. The
     * title plus tail share one budget against the badge pill (the badge
     * metrics: tw + 2*padX + 2u) and ellipsis together instead of sliding
     * under the badge. When the tail does not fit it gives way first (the
     * title keeps its full width); the title ellipsis only when it alone
     * exceeds the budget, so a card title survives narrow cards. An empty
     * tail draws the title alone.
     */
    public static void head(Canvas canvas, PanelCtx ctx, float cardX,
                            float cardW, float headY, CharSequence title,
                            CharSequence tail, int tailColor,
                            CharSequence badge, int tone) {
        Paint pText = ctx.pText();
        float fLabel = ctx.fLabel();
        float fBadge = ctx.fBadge();
        float innerPad = ctx.innerPad();
        float u = ctx.u();
        pText.setColor(ctx.theme().text);
        pText.setTextSize(fLabel);
        pText.setTypeface(ScreenFonts.bold());
        boolean hasBadge = badge != null && badge.length() > 0;
        float budget = cardW - 2f * innerPad;
        if (hasBadge) {
            // the pill width with the badge metrics (fBadge bold);
            // the measure switches back to the title size below
            pText.setTextSize(fBadge);
            float badgeW = pText.measureText(badge, 0, badge.length())
                    + 2f * (fBadge * 0.95f) + 2f * u;
            pText.setTextSize(fLabel);
            budget -= badgeW + Math.max(6f, 8f * u);
        }
        budget = Math.max(1f, budget);
        float x = cardX + innerPad;
        float titleW = pText.measureText(title, 0, title.length());
        if (titleW <= budget) {
            Draw.text(canvas, pText, title, x, headY);
            x += titleW;
            if (tail != null && tail.length() > 0) {
                float rem = budget - titleW;
                pText.setColor(tailColor);
                if (pText.measureText(tail, 0, tail.length()) <= rem) {
                    Draw.text(canvas, pText, tail, x, headY);
                } else {
                    // tail ellipsis first: breakText measures the prefix,
                    // no substring allocation (same pattern as the GPU
                    // head / legend chips)
                    float ellW = pText.measureText(strEllipsis, 0, 1);
                    if (rem >= ellW + 1f) {
                        int fit = pText.breakText(tail, 0, tail.length(),
                                true, Math.max(1f, rem - ellW), null);
                        if (fit < 1) {
                            fit = 1;
                        }
                        canvas.drawText(tail, 0, fit, x, headY, pText);
                        canvas.drawText(strEllipsis, 0, 1,
                                x + pText.measureText(tail, 0, fit),
                                headY, pText);
                    }
                    // rem < ellW + 1: no room for even one char plus the
                    // ellipsis — drop the tail entirely
                }
            }
        } else {
            // the title alone exceeds the budget: ellipsis it, no tail
            float ellW = pText.measureText(strEllipsis, 0, 1);
            int fit = pText.breakText(title, 0, title.length(), true,
                    Math.max(1f, budget - ellW), null);
            if (fit < 1) {
                fit = 1;
            }
            canvas.drawText(title, 0, fit, x, headY, pText);
            canvas.drawText(strEllipsis, 0, 1,
                    x + pText.measureText(title, 0, fit), headY, pText);
        }
        if (hasBadge) {
            badge(canvas, ctx, badge, tone, cardX + cardW - innerPad,
                    headY - fLabel * 0.30f);
        }
    }

    /**
     * Badge pill (styles.css .badge): tint bg + hue text + tint border,
     * right-aligned at {@code rightX}, vertically centered on the head
     * line. The tone colors come from the context (the bake context
     * captures them strictly by value).
     */
    public static void badge(Canvas canvas, PanelCtx ctx, CharSequence text,
                             int tone, float rightX, float cy) {
        Paint pText = ctx.pText();
        Paint pFill = ctx.pFill();
        Paint pBorder = ctx.pBorder();
        float fBadge = ctx.fBadge();
        float u = ctx.u();
        float borderW = ctx.borderW();
        int bg = ctx.badgeBg(tone);
        int fg = ctx.badgeFg(tone);
        int bd = ctx.badgeBd(tone);
        pText.setTextSize(fBadge);
        pText.setTypeface(ScreenFonts.bold());
        float tw = pText.measureText(text, 0, text.length());
        float padX = fBadge * 0.95f;
        // +2u pill width (user 2026-12-20: the text must not ride onto the
        // border), split symmetrically: the right-aligned pill grows 1u to
        // the left, the text sits 1u further right
        float w = tw + 2 * padX + 2f * u;
        float h = Math.max(fBadge * 1.75f,
                Draw.chipH(pText, Math.max(3f * u, 3f), borderW));
        float x = rightX - w;
        float r = Draw.chipRadius(h, u);
        pFill.setColor(bg);
        Draw.roundRect(canvas, pFill, x, cy - h / 2f, x + w, cy + h / 2f,
                r, r);
        pBorder.setColor(bd);
        pBorder.setStrokeWidth(borderW);
        Draw.roundRect(canvas, pBorder, x + borderW / 2f, cy - h / 2f + borderW / 2f,
                x + w - borderW / 2f, cy + h / 2f - borderW / 2f, r, r);
        pBorder.setColor(ctx.theme().border);
        pBorder.setStrokeWidth(borderW);
        pText.setColor(fg);
        Draw.text(canvas, pText, text, x + padX + u,
                Draw.baselineOptical(pText, cy));
    }
}
