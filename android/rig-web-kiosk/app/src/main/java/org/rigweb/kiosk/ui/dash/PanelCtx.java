package org.rigweb.kiosk.ui.dash;

import android.graphics.Paint;

import org.rigweb.kiosk.net.HistoryPoint;
import org.rigweb.kiosk.ui.Theme;

/**
 * The explicit draw context the dashboard panel code draws through
 * (kiosk-perf 0.6.27 design §3.2): the single source of the mutable
 * draw resources (Paint and StringBuilder), the theme reference and the
 * scalars the baked chrome needs, on top of the facade host services
 * (the SpeedHost / GpuHost / Chrome surfaces the panels already draw
 * through).
 *
 * Two implementations:
 *
 *  - the facade itself on the main thread (MonitorView implements this
 *    interface): the getters wrap the injected fields, so behaviour and
 *    the zero-allocation draw path are preserved exactly;
 *
 *  - the bake worker's context (0.6.27 step 1б): own Paint and
 *    StringBuilder clones plus the scalars captured in the BakeRequest;
 *    the host services route to the bake stubs and the captured values,
 *    the head and badge drawing is real, onto the body canvas.
 *
 * The rule the context enforces (design §6): the worker never touches a
 * main-thread resource — every Paint, StringBuilder, theme colour and
 * host call the panel code makes goes through this context, so the same
 * panel draw code is safe on either thread.
 *
 * API 19 compatible: plain interface, no default/static methods, no
 * allocation in any getter.
 */
public interface PanelCtx extends SpeedHost, GpuHost, Chrome {

    // -------------------------------------------------------------
    // mutable draw resources (the main thread owns the originals)
    // -------------------------------------------------------------

    Paint pText();

    Paint pBorder();

    Paint pFill();

    Paint pCard();

    /** Horizontal bar track (CPU strip, ctx bar, footer). */
    Paint pTrack();

    /** Vertical bar groove (GPU side bars). */
    Paint pGpuTrack();

    Paint pSoftFill();

    Paint pDot();

    StringBuilder sb1();

    StringBuilder sb2();

    StringBuilder sb3();

    // -------------------------------------------------------------
    // theme + layout scalars the baked chrome reads
    // -------------------------------------------------------------

    /** The immutable theme (the same reference in both contexts). */
    Theme theme();

    float fLabel();

    float fBadge();

    float innerPad();

    float u();

    float borderW();

    // -------------------------------------------------------------
    // badge pill tones (captured strictly by value in the bake ctx)
    // -------------------------------------------------------------

    int badgeBg(int tone);

    int badgeFg(int tone);

    int badgeBd(int tone);

    // -------------------------------------------------------------
    // banner state (captured; the draw decision never re-reads clocks)
    // -------------------------------------------------------------

    boolean bannerActive();

    /** 1 = no connection, 2 = stale data (the banner is up). */
    int bannerType();

    int bannerErrBg();

    int bannerWarnBg();

    // -------------------------------------------------------------
    // speed badge (the dash state; a captured copy in the bake ctx)
    // -------------------------------------------------------------

    String speedBadgeText();

    int speedBadgeTone();

    // -------------------------------------------------------------
    // server ring (batch-K2: the header readouts follow the ring's
    // newest point — one value for every device; a captured reference
    // in the bake ctx, null before the first ring answer)
    // -------------------------------------------------------------

    /** The newest server ring point, or null before the first ring
     *  answer (the readouts fall back to the live poll then). */
    HistoryPoint ringLatest();

    // -------------------------------------------------------------
    // battery scalars (the live BatteryMonitor is main-thread only)
    // -------------------------------------------------------------

    int batteryLevel();

    int batteryDir();

    int batteryMa();

    boolean batteryHasCurrent();
}