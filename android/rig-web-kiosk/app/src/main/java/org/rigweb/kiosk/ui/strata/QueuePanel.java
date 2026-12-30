package org.rigweb.kiosk.ui.strata;

import android.graphics.Canvas;
import android.graphics.Paint;

import org.rigweb.kiosk.net.Snapshot;
import org.rigweb.android.common.Draw;
import org.rigweb.kiosk.ui.Geometry;
import org.rigweb.android.common.ScreenFonts;
import org.rigweb.kiosk.ui.Theme;

/**
 * The «Очередь» card (web Strata.tsx:371-385) — refactor plan §4.2,
 * wave B step s4, moved verbatim from StrataMonitorView (drawQueueCard +
 * the q* geometry + activeSlotCount). Badge «N в очереди» (warn while the
 * queue is not empty) + nine stat cells in two rows of five (the web
 * .stats flex-wrap lands the same way at the kiosk card width). The
 * 2026-12-20 contract carries the whole monitor.work summary, so every
 * web counter is drawn: waiting, occupied/outside slots, queue timeouts
 * and client disconnect cancels included. «занятых слотов» reads
 * queue.occupied_slots as the wire carries it (the web's own fallback is
 * the non-idle slot count, which the counter already is at the source).
 *
 * The panel owns the card geometry; the Paint/SB pools, the shared
 * Geometry and the badge/stat-cell chrome arrive through the constructor
 * (zero allocations in the draw path). activeSlotCount stays public
 * static: the speed card head badge (facade) reads it too.
 */
public final class QueuePanel {

    private final Paint pCard;
    private final Paint pBorder;
    private final Paint pText;
    private final StringBuilder sb1;
    private final Chrome chrome;
    private final Geometry geo;

    // strata-specific font size (facade refreshes it per layout)
    private float mStatValue;

    // card geometry (panel-owned state)
    private float qX;
    private float qY;
    private float qW;
    private float qH;
    private float qLabelY;
    private float qStatLabelY;
    private float qValueY;
    private float qStatLabel2Y;
    private float qValue2Y;
    private float qCellW;

    // cell labels (resource reads; the facade refreshes them on a
    // language switch — E-2, never in the draw path)
    private String strCardQueue;
    private String badgeInQueue;
    private String lblQueued;
    private String lblActive;
    private String qWaiting;
    private String qOccupied;
    private String qOutside;
    private String qOldest;
    private String qRejected;
    private String qTimeouts;
    private String qCancels;
    private String strUnitS;

    public QueuePanel(Paint pCard, Paint pBorder, Paint pText,
                      StringBuilder sb1, Chrome chrome, Geometry geo,
                      String strCardQueue, String badgeInQueue,
                      String lblQueued, String lblActive, String qWaiting,
                      String qOccupied, String qOutside, String qOldest,
                      String qRejected, String qTimeouts, String qCancels,
                      String strUnitS) {
        this.pCard = pCard;
        this.pBorder = pBorder;
        this.pText = pText;
        this.sb1 = sb1;
        this.chrome = chrome;
        this.geo = geo;
        setStrings(strCardQueue, badgeInQueue, lblQueued, lblActive,
                qWaiting, qOccupied, qOutside, qOldest, qRejected,
                qTimeouts, qCancels, strUnitS);
    }

    /** Language-switch refresh (E-2): the facade re-reads the resources
     *  and pushes them in; the draw path only reads the fields. */
    public void setStrings(String strCardQueue, String badgeInQueue,
                           String lblQueued, String lblActive,
                           String qWaiting, String qOccupied,
                           String qOutside, String qOldest,
                           String qRejected, String qTimeouts,
                           String qCancels, String strUnitS) {
        this.strCardQueue = strCardQueue;
        this.badgeInQueue = badgeInQueue;
        this.lblQueued = lblQueued;
        this.lblActive = lblActive;
        this.qWaiting = qWaiting;
        this.qOccupied = qOccupied;
        this.qOutside = qOutside;
        this.qOldest = qOldest;
        this.qRejected = qRejected;
        this.qTimeouts = qTimeouts;
        this.qCancels = qCancels;
        this.strUnitS = strUnitS;
    }

    /** Layout-time refresh of the strata-specific font size. */
    public void setMetrics(float fStatValue) {
        mStatValue = fStatValue;
    }

    /** Web activeCount (Strata.tsx:281): the non-idle slot count. */
    public static int activeSlotCount(Snapshot s) {
        int n = 0;
        for (int i = 0; i < s.slots.length; i++) {
            String st = s.slots[i].state;
            if (st != null && !"idle".equals(st)) {
                n++;
            }
        }
        return n;
    }

    /**
     * Card geometry at the stacking cursor y (moved verbatim from the
     * facade computeContent); returns the card height.
     */
    public float layout(float y, float cardW) {
        float innerPad = geo.innerPad;
        float u = geo.u;
        qX = geo.pad;
        qW = cardW;
        qY = y;
        qCellW = (qW - 2 * innerPad) / 5f;
        qLabelY = qY + innerPad + geo.fLabel * 0.85f;
        qStatLabelY = qLabelY + Math.max(5f, 8f * u) + geo.fTiny * 0.9f;
        qValueY = qStatLabelY + Math.max(2f, 3f * u) + mStatValue * 0.9f;
        qStatLabel2Y = qValueY + Math.max(6f, 10f * u) + geo.fTiny * 0.9f;
        qValue2Y = qStatLabel2Y + Math.max(2f, 3f * u) + mStatValue * 0.9f;
        qH = (qValue2Y + mStatValue * 0.25f + innerPad) - qY;
        return qH;
    }

    /** Viewport culling gate (wave E E-1 R1): true while the visible
     *  content band [top, bottom) intersects this card's cached rect;
     *  the facade skips a card that sits fully outside the viewport. */
    public boolean visible(float top, float bottom) {
        return qY < bottom && qY + qH > top;
    }

    /** Draws the card (moved verbatim). */
    public void draw(Canvas canvas, Snapshot s, Theme theme) {
        float innerPad = geo.innerPad;
        float borderW = geo.borderW;
        pBorder.setColor(theme.border);
        pBorder.setStrokeWidth(borderW);
        Draw.card(canvas, pCard, pBorder, qX, qY, qW, qH, geo.cardR, borderW);
        float ix = qX + innerPad;

        pText.setColor(theme.textDim);
        pText.setTextSize(geo.fLabel);
        pText.setTypeface(ScreenFonts.bold());
        Draw.text(canvas, pText, strCardQueue, ix, qLabelY);

        Snapshot.QueueInfo q = s.queue;
        sb1.setLength(0);
        sb1.append(q.queued).append(' ').append(badgeInQueue);
        chrome.drawBadge(canvas, sb1, q.queued > 0 ? theme.warn : theme.textDim,
                qX + qW - innerPad, qLabelY);

        // work.active falls back to the non-idle slot count (Strata.tsx
        // workActive = work.active ?? activeCount)
        int active = activeSlotCount(s);
        int inflight = q.active > 0 ? q.active : active;
        // row 1: queued / waiting / active / занятых слотов / вне слотов
        sb1.setLength(0);
        sb1.append(q.queued);
        chrome.drawStatCell(canvas, ix, qStatLabelY, qValueY, lblQueued, sb1);
        sb1.setLength(0);
        sb1.append(q.waiting);
        chrome.drawStatCell(canvas, ix + qCellW, qStatLabelY, qValueY,
                qWaiting, sb1);
        sb1.setLength(0);
        sb1.append(inflight);
        chrome.drawStatCell(canvas, ix + 2 * qCellW, qStatLabelY, qValueY,
                lblActive, sb1);
        sb1.setLength(0);
        sb1.append(q.occupiedSlots);
        chrome.drawStatCell(canvas, ix + 3 * qCellW, qStatLabelY, qValueY,
                qOccupied, sb1);
        sb1.setLength(0);
        sb1.append(q.outsideSlots);
        chrome.drawStatCell(canvas, ix + 4 * qCellW, qStatLabelY, qValueY,
                qOutside, sb1);
        // row 2: старейшее / admission rejected / queue timeouts / client
        // disconnect cancels
        sb1.setLength(0);
        Draw.fmtFixed(sb1, q.oldestQueueS, 1);
        if (!Draw.DASH.contentEquals(sb1)) {
            sb1.append(' ').append(strUnitS);
        }
        chrome.drawStatCell(canvas, ix, qStatLabel2Y, qValue2Y, qOldest, sb1);
        sb1.setLength(0);
        sb1.append(q.admissionRejected);
        chrome.drawStatCell(canvas, ix + qCellW, qStatLabel2Y, qValue2Y,
                qRejected, sb1);
        sb1.setLength(0);
        sb1.append(q.queueTimeouts);
        chrome.drawStatCell(canvas, ix + 2 * qCellW, qStatLabel2Y, qValue2Y,
                qTimeouts, sb1);
        sb1.setLength(0);
        sb1.append(q.clientDisconnectCancels);
        chrome.drawStatCell(canvas, ix + 3 * qCellW, qStatLabel2Y, qValue2Y,
                qCancels, sb1);
    }
}