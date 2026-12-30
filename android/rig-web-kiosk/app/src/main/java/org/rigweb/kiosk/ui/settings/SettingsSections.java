package org.rigweb.kiosk.ui.settings;

import android.graphics.Paint;

import org.rigweb.android.common.Draw;
import org.rigweb.android.common.ScreenFonts;

/**
 * Section/row model of the settings screen (refactor plan §1.5/§3.4,
 * track S): the control IDs, the resolved hit rects, the card tops and
 * heights, and the layout math that fills them all. Moved out of
 * {@link org.rigweb.kiosk.ui.SettingsView} as-is; the facade keeps the
 * ticker-free orchestration (draw order, input dispatch, theme swap) and
 * reads this model for geometry.
 *
 * <p>computeLayout is the only place geometry is resolved (onMeasure
 * path); onDraw and the touch hit-test read the same cache. Allocation
 * happens once per width here, never in the draw path. API ≤ 19.
 *
 * <p>Scale (user report 2026-12-25, phone portrait; variant A of the
 * 2026-12-25 user decision — dpi-proportional controls first, the
 * explicit -30% variant deferred): two scales. The TEXT scale is
 * density-normalised — {@code u = max(density, w/1024)} — so every
 * glyph renders at least at its reference-grid physical (dp) size (the
 * K1 legibility floor). The CONTROL geometry follows the physical
 * screen width in dp — {@code uC = clamp((w/density)/1024,
 * CONTROL_FLOOR, 1)} — because {@code w/density} IS the dpi-aware
 * px-to-dp conversion (density = dpi/160): a 360-dp phone screen
 * renders the controls at 0.7 of the reference physical size (the
 * -30% for the big controls, the floor binding), a 1024-dp tablet at
 * 1.0 (identity pinned by SettingsSectionsTest). The touch floors
 * scale with {@code uC} but keep an absolute 24 dp minimum, and
 * fixed-count pill rows whose group no longer fits beside their label
 * stack (label on its own line, pills wrap below) instead of
 * overflowing the card. The resolved constants are public fields: the
 * draw path reads them and never re-derives sizes from {@code u} or
 * {@code uC}.
 */
public final class SettingsSections {

    /** Control ids; every pill/slot/slider maps to exactly one. */
    public static final int ID_URL = 0;
    public static final int ID_SAVE = 1;
    public static final int ID_POLL = 2;
    public static final int ID_WIFI_OPEN = 3;
    public static final int ID_SLIDER = 4;
    public static final int ID_THEME_DARK = 5;
    public static final int ID_THEME_LIGHT = 6;
    public static final int ID_WIN_0 = 7;
    public static final int ID_WIN_1 = 8;
    public static final int ID_WIN_2 = 9;
    public static final int ID_POWER_REBOOT = 10;
    public static final int ID_POWER_SHUTDOWN = 11;
    public static final int ID_NAV_STRATA = 12;
    public static final int ID_NAV_MODELS = 13;
    public static final int ID_KIOSK = 14;
    public static final int ID_SOFF_0 = 15;
    public static final int ID_SOFF_1 = 16;
    public static final int ID_SOFF_2 = 17;
    public static final int ID_SOFF_3 = 18;
    public static final int ID_SOFF_4 = 19;
    public static final int ID_IDLE_DIM_ON = 20;
    public static final int ID_IDLE_DIM_OFF = 21;
    /** Language row pills (E-2): the pair picks the UI dictionary. */
    public static final int ID_LANG_EN = 22;
    public static final int ID_LANG_RU = 23;
    /** Engine-idle dim level pills (user request 2026-12-23): the
     *  quint picks Prefs.IDLE_DIM_CHOICES[idx]. */
    public static final int ID_IDIM_0 = 24;
    public static final int ID_IDIM_1 = 25;
    public static final int ID_IDIM_2 = 26;
    public static final int ID_IDIM_3 = 27;
    public static final int ID_IDIM_4 = 28;
    /** Orientation row pills (user request 2026-12-23): auto / landscape
     *  / portrait; the picked value carries the accent tint. */
    public static final int ID_ORIENT_AUTO = 29;
    public static final int ID_ORIENT_LANDSCAPE = 30;
    public static final int ID_ORIENT_PORTRAIT = 31;
    /** Safe-edge margin row pills (user request 2026-12-23): the quint
     *  picks Prefs.SAFE_MARGIN_CHOICES_DP[idx] (0 = off). */
    public static final int ID_SAFE_0 = 32;
    public static final int ID_SAFE_1 = 33;
    public static final int ID_SAFE_2 = 34;
    public static final int ID_SAFE_3 = 35;
    public static final int ID_SAFE_4 = 36;
    /** Safe-edge sides row pills (user request 2026-12-23, POCO C51):
     *  four independent check pills, each toggles one Prefs.SIDE_* bit —
     *  the margin applies only to the checked sides. */
    public static final int ID_SAFE_TOP = 37;
    public static final int ID_SAFE_BOTTOM = 38;
    public static final int ID_SAFE_LEFT = 39;
    public static final int ID_SAFE_RIGHT = 40;
    /** Second landscape direction (user request 2026-12-23): the
     *  orientation row offers auto plus the four forced directions —
     *  both landscape and both portrait (the cable side on a mounted
     *  phone is a choice in both axes). */
    public static final int ID_ORIENT_LANDSCAPE_REV = 41;
    public static final int ID_ORIENT_PORTRAIT_REV = 42;
    /** Update row pill (user decision 2026-12-23): "check and install"
     *  — a manual check that opens the installer when the user-mode
     *  path has an update. */
    public static final int ID_UPDATE = 43;
    /** Draw-rate row pills (kiosk-perf 0.7.1): auto / 10 Hz / 30 Hz. */
    public static final int ID_DRAW_AUTO = 44;
    public static final int ID_DRAW_10 = 45;
    public static final int ID_DRAW_30 = 46;
    /** Series draw row pills (kiosk-perf 0.7.1): auto / vector / bitmap. */
    public static final int ID_SERIES_AUTO = 47;
    public static final int ID_SERIES_VECTOR = 48;
    public static final int ID_SERIES_BLIT = 49;
    /** Device-account secret slot (Auth + TLS milestone): the connection
     *  card's third input — a password field the user fills with the
     *  secret the rig-web UI handed out once; never prefilled (hint
     *  only), saved by the same Save pill as the URL. */
    public static final int ID_AUTH_SECRET = 50;
    /** QR provisioning entry (K13b, user requirement 2026-12-26): the
     *  «Сканировать QR» pill under the device-secret slot — the second
     *  way into the connection card next to the manual fields; opens
     *  the scan screen (ui.ScanActivity). */
    public static final int ID_SCAN_QR = 51;
    /** Relay token slot (plan 2026-12-27, rig-web relay via the hub
     *  section 8.1): the connection card's manual fallback for the
     *  token the provisioning answer delivers — a password field, never
     *  prefilled; saved by the same Save pill as the URL and the device
     *  secret, an empty save clears it. */
    public static final int ID_RELAY_TOKEN = 52;
    /** K34 wake-permission pill (user decision 2026-12-28): the kiosk
      *  card's second pill — the system «Display over other apps»
      *  grant the screen wake needs on Android 10+; actionable accent
      *  while missing, neutral status tone once granted. */
    public static final int ID_WAKE_PERM = 53;
    public static final int ID_COUNT = 54;

    /** Checkmark prefix of an enabled side pill (the user asked for
     *  checkmarks); measured with the prefix so the pill widths stay
     *  stable across toggles. */
    public static final String CHECK_PREFIX = "✓ ";

    /** Control-scale floor (variant A, user decision 2026-12-25): the
     *  proportional control scale never drops below this fraction of
     *  the reference grid. On the 360-dp phones 360/1024 = 0.35 binds
     *  to it — which is exactly the -30% for the big controls the user
     *  asked for (the two variants converge at 0.7 on 360-dp devices).
     *  The floor and the 1024-dp reference are the two tuning knobs if
     *  the user later wants a stronger/weaker reduction. */
    public static final float CONTROL_FLOOR = 0.7f;

    /** Absolute touch-target minimum (the WCAG minimum target size):
     *  the 40 dp floors scale with the control scale but never below
     *  this — the trade-off the user accepted with the -30% request:
     *  the biggest controls land at 40 x 0.7 = 28 dp on the reference
     *  phones, still tappable. The reference path keeps its 40 dp. */
    public static final float TOUCH_MIN_DP = 24f;

    /** One resolved rectangle; filled in computeLayout, read in onDraw. */
    public static final class Rect4 {
        public float x;
        public float y;
        public float w;
        public float h;
    }

    /**
     * The strings and flags computeLayout measures against. Owned by the
     * facade (loaded once from resources, refreshed on state change);
     * the facade reads the same holders back when it draws, so there is
     * one source of truth per string.
     */
    public static final class In {
        public CharSequence sMsUnit;
        public CharSequence sBrightLabel;
        public CharSequence sBrightValue;
        public CharSequence sThemeDark;
        public CharSequence sThemeLight;
        public CharSequence sLangEn;
        public CharSequence sLangRu;
        public CharSequence sWin0;
        public CharSequence sWin1;
        public CharSequence sWin2;
        public CharSequence sSoff0;
        public CharSequence sSoff1;
        public CharSequence sSoff2;
        public CharSequence sSoff3;
        public CharSequence sSoff4;
        public CharSequence sIdleDimOn;
        public CharSequence sIdleDimOff;
        public CharSequence sIdim0;
        public CharSequence sIdim1;
        public CharSequence sIdim2;
        public CharSequence sIdim3;
        public CharSequence sIdim4;
        public CharSequence sOrient0;
        public CharSequence sOrient1;
        public CharSequence sOrient2;
        public CharSequence sOrient3;
        public CharSequence sOrient4;
        public CharSequence sSafe0;
        public CharSequence sSafe1;
        public CharSequence sSafe2;
        public CharSequence sSafe3;
        public CharSequence sSafe4;
        /** Draw-rate row pills (kiosk-perf 0.7.1). */
        public CharSequence sDraw0;
        public CharSequence sDraw1;
        public CharSequence sDraw2;
        /** Series draw row pills (kiosk-perf 0.7.1). */
        public CharSequence sSeries0;
        public CharSequence sSeries1;
        public CharSequence sSeries2;
        public CharSequence sSidesLabel;
        /** Row labels the stacking decision measures against (user
         *  request 2026-12-25): computeLayout measures them, the draw
         *  path reads the same holders back — one source per string. */
        public CharSequence sThemeLabel;
        public CharSequence sLangLabel;
        public CharSequence sWinLabel;
        public CharSequence sScreenOffLabel;
        public CharSequence sIdleDimLabel;
        public CharSequence sIdleDimLevelLabel;
        public CharSequence sOrientLabel;
        public CharSequence sDrawLabel;
        public CharSequence sSeriesLabel;
        public CharSequence sSafeLabel;
        public CharSequence sSide0;
        public CharSequence sSide1;
        public CharSequence sSide2;
        public CharSequence sSide3;
        public CharSequence sSave;
        public CharSequence sOpenWifi;
        /** QR provisioning pill label (K13b): the connection card's
         *  «Сканировать QR» entry next to the manual fields. */
        public CharSequence sScanQr;
        /** Update row pill label (manual check + install). */
        public CharSequence sUpdateCheck;
        public CharSequence sKioskEnable;
        public CharSequence sKioskExit;
        /** K34 wake-permission pill labels (user decision 2026-12-28):
          *  the neutral status line once the overlay grant is held,
          *  the actionable ask while it is missing. */
        public CharSequence sWakePermOk;
        public CharSequence sWakePermNeed;
        public boolean kioskActive;
        public boolean powerVisible;
        /** K34: the overlay-permission grant answer the wake pill draws
          *  from (below API 29 the permission is not needed — the
          *  facade sets it true there). */
        public boolean wakePermGranted;
        /** K22 A: the transient «connection changed» marker (a
         *  successful QR scan waits for the first Save) — the
         *  connection card grows by one status band while it is
         *  pending; the facade pushes the flag and requestLayouts. */
        public boolean connChanged;
    }

    private final Rect4[] rects = new Rect4[ID_COUNT];
    private final float[] cardTop = new float[6];
    private final float[] cardH = new float[6];

    // scale and row geometry, resolved once per width in computeLayout —
    // the draw path (SettingsChrome/SettingsView) and the touch path
    // (SettingsInput) read these fields and never re-derive sizes from
    // u or the raw width (drift hazard, user report 2026-12-25)
    public float u;
    /** Control scale (variant A): clamp((w/density)/1024, CONTROL_FLOOR,
     *  1) — the dpi-proportional fraction of the reference grid the
     *  control geometry carries. Resolved in computeLayout; the draw
     *  path reads the resolved constants, never uC itself. */
    public float uC;
    public float fTitle;
    public float fLabel;
    public float x0;
    public float innerW;
    public float sliderX;
    public float sliderW;
    public float sliderCy;
    public float wifiRowY;
    /** K22 A: the transient «connection changed» hint band (between
     *  the URL row and the secret slot); drawn only while the marker
     *  is pending (In.connChanged). */
    public float connMarkerRowY;
    /** K22 B: the «Режим» row (the polled auth state, always visible;
     *  the value text and its color come from AuthModeModel). */
    public float authModeRowY;
    public float kioskRowY;
    public float buildRowY;
    public float verRowY;
    /** Update row top (status text left, check pill right). */
    public float updRowY;
    public int sectionCount;
    public int contentH;
    // the design constants computeLayout resolves (the facade used to
    // re-derive the same literals inside onDraw — pad/titleH/pillH/
    // statusH — so draw and layout could diverge)
    public float margin;
    public float gap;
    public float pad;
    public float titleH;
    public float inputH;
    public float pillH;
    public float rowGap;
    public float statusH;
    public float sliderRowH;
    // chrome primitives (SettingsChrome draws from these)
    public float cardR;
    public float borderW;
    public float slotR;
    public float statusDotR;
    public float statusTextGap;
    public float pollLabelGap;
    public float sliderTrackH;
    public float thumbR;
    public float thumbRingW;
    /** Slider hit band: half-extents around the track (SettingsInput). */
    public float sliderHitH;
    public float sliderHitV;
    /** Height of the label's own line when a row stacks (pillRow). */
    public float labelRowH;

    /** Label centre y per row anchor (labelCyArr[anchorId]). */
    private final float[] labelCyArr = new float[ID_COUNT];
    /** Reused id buffer for pillRow; keeps the per-measure allocation
     *  at zero (computeLayout runs on every measure pass). */
    private final int[] rowBuf = new int[5];

    public SettingsSections() {
        for (int i = 0; i < ID_COUNT; i++) {
            rects[i] = new Rect4();
        }
    }

    /**
     * Resolves every rect from the width and the display density; the
     * only place geometry is computed, so onDraw and the touch hit-test
     * read the same cache. The paint fields are the facade's shared
     * caches (measurements happen here, drawing later) — mutated in the
     * same order as before.
     */
    public void computeLayout(int w, float density, Paint pPillTx, Paint pTx,
                              In in) {
        // Text scale (K1, user report 2026-12-25, phone portrait): the
        // reference grid is 1024x600 at density 1.0, where design px ==
        // dp. The old width-only u = w/1024 shrank every glyph below
        // physical legibility on a portrait phone (720 px at density
        // 2.0 gave u=0.70 — a 13 px label at 4.6 dp). The text scale is
        // the LARGER of the density — the physical floor: design px x
        // density keeps every glyph at its reference-grid dp size on
        // any display — and the width ratio (the reference proportion
        // on wider screens). It never shrinks a layout: on the
        // reference tablet u = 1 as before, and on any density-1
        // display u >= w/1024 (the old value). The 1024x600@160 tablet
        // identity is pinned by SettingsSectionsTest.
        u = Math.max(density, w / 1024f);
        fTitle = 12f * u;
        fLabel = 13f * u;
        // Control scale (variant A, user decision 2026-12-25 — dpi-
        // proportional controls first, the explicit -30% variant
        // deferred): the control geometry follows the PHYSICAL screen
        // width in dp instead of copying the tablet's physical sizes
        // through the density floor. w/density IS the dpi-aware
        // conversion (density = dpi/160), so
        // uC = clamp((w/density)/1024, CONTROL_FLOOR, 1): the 1024-dp
        // reference grid (SM-T210: 1024 px at density 1.0) gives uC =
        // 1.0 — the tablet identity stays bit-identical — while a
        // 360-dp phone screen gives 360/1024 = 0.35, clamped up to
        // CONTROL_FLOOR = 0.7: exactly the -30% for the big controls
        // (the two variants converge at 0.7 on 360-dp devices; the
        // floor and the 1024 reference are the tuning knobs). uC never
        // exceeds 1.0 — wider screens keep the reference proportions —
        // and never drops below the floor.
        uC = Math.min(Math.max(w / density / 1024f, CONTROL_FLOOR), 1f);
        // Touch floors: the K1 40 dp floors scale WITH the controls
        // (40 x uC) but keep an ABSOLUTE minimum of TOUCH_MIN_DP (the
        // WCAG minimum target size) — the trade-off the user accepted
        // with the -30% request: on the reference phones the biggest
        // controls land at 40 x 0.7 = 28 dp, still tappable. The floors
        // stay gated on density > 1 exactly as in K1: on a density-1
        // display px == dp and the reference design stays authoritative
        // (the pinned tablet test keeps inputH at 34 px, below any
        // physical floor); on phones the floors lift the controls.
        float touch = density > 1f ? density : 0f;
        float touchFloor = Math.max(40f * uC, TOUCH_MIN_DP) * touch;
        // Page rhythm (margins, gaps, text bands) stays on the text
        // scale; the control geometry (card padding, row gaps, control
        // heights, thumb and hit band) carries uC.
        margin = 12f * u;
        gap = 10f * u;
        pad = 12f * u * uC;
        titleH = 22f * u;
        inputH = Math.max(34f * u * uC, touchFloor);
        pPillTx.setTextSize(fLabel);
        pPillTx.setTypeface(ScreenFonts.bold());
        pillH = Math.max(Math.max(30f * u * uC,
                Draw.chipH(pPillTx, Math.max(3f * u, 3f), 0f)), touchFloor);
        rowGap = 8f * u * uC;
        statusH = 24f * u;
        sliderRowH = Math.max(30f * u * uC, touchFloor);
        cardR = 10f * u;
        borderW = 1f * u;
        slotR = 8f * u;
        statusDotR = 3f * u;
        statusTextGap = 12f * u;
        pollLabelGap = 10f * u;
        sliderTrackH = 5f * u * uC;
        thumbR = Math.max(7f * u * uC, 10f * uC * touch);
        thumbRingW = 2f * u * uC;
        // slider hit band: the vertical half covers the reduced row;
        // the horizontal slack never falls inside the thumb overhang
        sliderHitV = Math.max(12f * u * uC, 20f * uC * touch);
        sliderHitH = Math.max(8f * u * uC, thumbR);
        labelRowH = 1.4f * fLabel;
        // label-to-pill gutter of a single-line row (the slider row's
        // label gutter — one rhythm for every labelled row); the gutter
        // is control geometry, so it carries uC
        float labelGutter = 12f * u * uC;
        x0 = margin + pad;
        innerW = w - 2f * x0;
        pTx.setTypeface(ScreenFonts.regular());
        pTx.setTextSize(fLabel);
        float msW = pTx.measureText(in.sMsUnit, 0, in.sMsUnit.length());

        // pill widths at their draw sizes (they feed the row layouts)
        pPillTx.setTypeface(ScreenFonts.bold());
        pPillTx.setTextSize(fLabel);
        float saveW = pillWidth(pPillTx, in.sSave);
        float wifiOpenW = pillWidth(pPillTx, in.sOpenWifi);
        // QR provisioning pill (K13b): measured with the other pills so
        // the connection card's row fits at every scale
        float scanQrW = pillWidth(pPillTx, in.sScanQr);
        float themeW = Math.max(pillWidth(pPillTx, in.sThemeDark),
                pillWidth(pPillTx, in.sThemeLight));
        // language row (E-2): uniform pill width = the wider of the two
        // autonyms (English / Русский)
        float langW = Math.max(pillWidth(pPillTx, in.sLangEn),
                pillWidth(pPillTx, in.sLangRu));
        float winW = Math.max(pillWidth(pPillTx, in.sWin0),
                Math.max(pillWidth(pPillTx, in.sWin1),
                        pillWidth(pPillTx, in.sWin2)));
        // screen-off row: uniform pill width = the widest of the five
        // labels (Выкл / 30 с / 1 мин / 2 мин / 5 мин)
        float soffW = Math.max(pillWidth(pPillTx, in.sSoff0),
                Math.max(pillWidth(pPillTx, in.sSoff1),
                        Math.max(pillWidth(pPillTx, in.sSoff2),
                                Math.max(pillWidth(pPillTx, in.sSoff3),
                                        pillWidth(pPillTx, in.sSoff4)))));
        // engine-idle dim row: uniform pill width = the wider of the two
        // labels (Вкл / Выкл)
        float idleW = Math.max(pillWidth(pPillTx, in.sIdleDimOn),
                pillWidth(pPillTx, in.sIdleDimOff));
        // engine-idle dim level row (user request 2026-12-23): uniform
        // pill width = the widest of the five percentage labels
        float dimW = Math.max(pillWidth(pPillTx, in.sIdim0),
                Math.max(pillWidth(pPillTx, in.sIdim1),
                        Math.max(pillWidth(pPillTx, in.sIdim2),
                                Math.max(pillWidth(pPillTx, in.sIdim3),
                                        pillWidth(pPillTx, in.sIdim4)))));
        // orientation row (user request 2026-12-23): uniform pill width =
        // the widest of the five choices (auto + the four forced
        // directions, the 180° pair per axis for the cable side)
        float orientW = Math.max(pillWidth(pPillTx, in.sOrient0),
                Math.max(pillWidth(pPillTx, in.sOrient1),
                        Math.max(pillWidth(pPillTx, in.sOrient2),
                                Math.max(pillWidth(pPillTx, in.sOrient3),
                                        pillWidth(pPillTx, in.sOrient4)))));
        // draw-rate row (kiosk-perf 0.7.1): uniform pill width = the
        // widest of the three choices (auto / 10 Hz / 30 Hz)
        float drawW = Math.max(pillWidth(pPillTx, in.sDraw0),
                Math.max(pillWidth(pPillTx, in.sDraw1),
                        pillWidth(pPillTx, in.sDraw2)));
        // series draw row (kiosk-perf 0.7.1): uniform pill width = the
        // widest of the three choices (auto / vector / bitmap)
        float seriesW = Math.max(pillWidth(pPillTx, in.sSeries0),
                Math.max(pillWidth(pPillTx, in.sSeries1),
                        pillWidth(pPillTx, in.sSeries2)));
        // safe-edge margin row (user request 2026-12-23): uniform pill
        // width = the widest of the five dp labels (Выкл / 12 / 24 / 36 / 48)
        float safeW = Math.max(pillWidth(pPillTx, in.sSafe0),
                Math.max(pillWidth(pPillTx, in.sSafe1),
                        Math.max(pillWidth(pPillTx, in.sSafe2),
                                Math.max(pillWidth(pPillTx, in.sSafe3),
                                        pillWidth(pPillTx, in.sSafe4)))));
        // safe-edge sides row (user request 2026-12-23): uniform pill
        // width = the widest of the four side labels WITH the check
        // prefix, so toggling a pill never shifts its neighbours
        float sideW = Math.max(pillWidth(pPillTx, CHECK_PREFIX + in.sSide0),
                Math.max(pillWidth(pPillTx, CHECK_PREFIX + in.sSide1),
                        Math.max(pillWidth(pPillTx, CHECK_PREFIX + in.sSide2),
                                pillWidth(pPillTx, CHECK_PREFIX
                                        + in.sSide3))));

        int n = 0;
        float y = margin;

        // ------------------------------------------------- connection card
        // rows: URL + Save pill, the transient «connection changed»
        // marker (K22 A, only while pending), device secret slot (Auth +
        // TLS milestone: third input, full width — password field, never
        // prefilled), relay token slot (hub relay 2026-12-27 section
        // 8.1: the manual fallback for the token the provisioning answer
        // delivers, same shape), the «Режим» row (K22 B: the polled auth
        // state, always visible), QR provisioning pill (K13b: the
        // scan-screen entry next to the manual fields), poll slot,
        // Wi-Fi status row, open-Wi-Fi pill
        float h = pad + titleH + inputH + rowGap
                + (in.connChanged ? statusH + rowGap : 0f)
                + inputH + rowGap + inputH + rowGap + statusH + rowGap
                + pillH + rowGap
                + inputH + rowGap + statusH + rowGap + pillH + pad;
        cardTop[n] = y;
        cardH[n] = h;
        float ry = y + pad + titleH;
        float slotW = innerW - saveW - 8f * u;
        setRect(ID_URL, x0, ry, slotW, inputH);
        setRect(ID_SAVE, x0 + slotW + 8f * u, ry, saveW, inputH);
        ry += inputH + rowGap;
        // K22 A: the marker band between the URL row and the secret
        // slot — reserved only while the scan flag is pending (the
        // anchor stays valid for the draw guard either way)
        connMarkerRowY = ry;
        if (in.connChanged) {
            ry += statusH + rowGap;
        }
        // device secret: full-width slot under the URL row (the secret is
        // entered once and stored; the field shows a hint instead of the
        // value — see SettingsView)
        setRect(ID_AUTH_SECRET, x0, ry, innerW, inputH);
        ry += inputH + rowGap;
        // relay token (hub relay 2026-12-27 section 8.1): full-width
        // slot under the device secret — the manual fallback of the
        // token the provisioning answer delivers; never prefilled, an
        // empty save clears the stored token and its origin pin
        // (SettingsActivity.saveRelayToken)
        setRect(ID_RELAY_TOKEN, x0, ry, innerW, inputH);
        ry += inputH + rowGap;
        // K22 B: the «Режим» row — always visible, one status band;
        // the activity pushes the localized value, the view draws it in
        // the AuthModeModel color of the resolved kind
        authModeRowY = ry;
        ry += statusH + rowGap;
        // QR provisioning pill (K13b): right-aligned under the «Режим»
        // row, the same rhythm as the open-Wi-Fi pill below
        setRect(ID_SCAN_QR, x0 + innerW - scanQrW, ry, scanQrW, pillH);
        ry += pillH + rowGap;
        float pollSlotW = 110f * u;
        // the «мс» unit keeps its own gutter at the card edge so the slot
        // and the unit never clip against each other
        setRect(ID_POLL, x0 + innerW - msW - 8f * u - pollSlotW, ry,
                pollSlotW, inputH);
        ry += inputH + rowGap;
        wifiRowY = ry;
        ry += statusH + rowGap;
        setRect(ID_WIFI_OPEN, x0, ry, wifiOpenW, pillH);
        n++;
        y += h + gap;

        // ----------------------------------------------------- display card
        // rows: brightness slider, theme pair, language pair (E-2),
        // chart-window trio, screen-off quint, engine-idle dim pair,
        // engine-idle dim level quint (user request 2026-12-23),
        // orientation quint, safe-edge sides quart and safe-edge quint
        // (user request 2026-12-23), draw-rate trio and series-draw
        // trio (kiosk-perf 0.7.1) — eleven pill rows under the slider.
        // The row heights ACCUMULATE instead of a fixed formula: a
        // stacked narrow-portrait row (pillRow) is taller than a
        // single-line one, and the card frame follows the accumulation
        // (user request 2026-12-25).
        cardTop[n] = y;
        ry = y + pad + titleH;
        sliderCy = ry + sliderRowH / 2f;
        ry += sliderRowH + rowGap;
        // theme pair
        rowBuf[0] = ID_THEME_DARK;
        rowBuf[1] = ID_THEME_LIGHT;
        ry += pillRow(pTx, rowBuf, 2, themeW, ry, in.sThemeLabel,
                labelGutter) + rowGap;
        // language row (E-2, user decision 2026-12-21): the same
        // right-aligned pill pair shape as the theme row; the selected
        // language carries the accent tint (drawn below)
        rowBuf[0] = ID_LANG_EN;
        rowBuf[1] = ID_LANG_RU;
        ry += pillRow(pTx, rowBuf, 2, langW, ry, in.sLangLabel,
                labelGutter) + rowGap;
        // chart-window trio
        rowBuf[0] = ID_WIN_0;
        rowBuf[1] = ID_WIN_1;
        rowBuf[2] = ID_WIN_2;
        ry += pillRow(pTx, rowBuf, 3, winW, ry, in.sWinLabel,
                labelGutter) + rowGap;
        // screen-off row (REQUIREMENTS 3.2 stage 2): five pills, the
        // selected delay carries the accent tint (drawn below)
        rowBuf[0] = ID_SOFF_0;
        rowBuf[1] = ID_SOFF_1;
        rowBuf[2] = ID_SOFF_2;
        rowBuf[3] = ID_SOFF_3;
        rowBuf[4] = ID_SOFF_4;
        ry += pillRow(pTx, rowBuf, 5, soffW, ry, in.sScreenOffLabel,
                labelGutter) + rowGap;
        // engine-idle dim row (user feature 2026-12-21): the same
        // right-aligned pill pair shape as the theme row; the selected
        // state carries the accent tint (drawn below)
        rowBuf[0] = ID_IDLE_DIM_ON;
        rowBuf[1] = ID_IDLE_DIM_OFF;
        ry += pillRow(pTx, rowBuf, 2, idleW, ry, in.sIdleDimLabel,
                labelGutter) + rowGap;
        // engine-idle dim level row (user request 2026-12-23): five
        // pills like the screen-off row; the selected level carries the
        // accent tint (drawn below)
        rowBuf[0] = ID_IDIM_0;
        rowBuf[1] = ID_IDIM_1;
        rowBuf[2] = ID_IDIM_2;
        rowBuf[3] = ID_IDIM_3;
        rowBuf[4] = ID_IDIM_4;
        ry += pillRow(pTx, rowBuf, 5, dimW, ry, in.sIdleDimLevelLabel,
                labelGutter) + rowGap;
        // orientation row (user request 2026-12-23): five pills like the
        // chart-window row; the picked orientation carries the accent
        // tint (the id order is the visual order: auto leftmost, the
        // two 180° pairs per axis completing the four directions)
        rowBuf[0] = ID_ORIENT_AUTO;
        rowBuf[1] = ID_ORIENT_LANDSCAPE;
        rowBuf[2] = ID_ORIENT_LANDSCAPE_REV;
        rowBuf[3] = ID_ORIENT_PORTRAIT;
        rowBuf[4] = ID_ORIENT_PORTRAIT_REV;
        ry += pillRow(pTx, rowBuf, 5, orientW, ry, in.sOrientLabel,
                labelGutter) + rowGap;
        // draw-rate row (kiosk-perf 0.7.1): auto / 10 Hz / 30 Hz — the
        // glide-rate override; the picked pill carries the accent tint
        rowBuf[0] = ID_DRAW_AUTO;
        rowBuf[1] = ID_DRAW_10;
        rowBuf[2] = ID_DRAW_30;
        ry += pillRow(pTx, rowBuf, 3, drawW, ry, in.sDrawLabel,
                labelGutter) + rowGap;
        // series draw row (kiosk-perf 0.7.1): auto / vector / bitmap —
        // the series channel override; the picked pill carries the
        // accent tint
        rowBuf[0] = ID_SERIES_AUTO;
        rowBuf[1] = ID_SERIES_VECTOR;
        rowBuf[2] = ID_SERIES_BLIT;
        ry += pillRow(pTx, rowBuf, 3, seriesW, ry, in.sSeriesLabel,
                labelGutter) + rowGap;
        // safe-edge sides row (user request 2026-12-23): four check
        // pills like the other right-aligned groups; the enabled sides
        // carry the accent tint and the ✓ prefix (drawn below)
        rowBuf[0] = ID_SAFE_TOP;
        rowBuf[1] = ID_SAFE_BOTTOM;
        rowBuf[2] = ID_SAFE_LEFT;
        rowBuf[3] = ID_SAFE_RIGHT;
        ry += pillRow(pTx, rowBuf, 4, sideW, ry, in.sSidesLabel,
                labelGutter) + rowGap;
        // safe-edge margin row (user request 2026-12-23): five pills like
        // the screen-off row; the picked margin carries the accent tint
        rowBuf[0] = ID_SAFE_0;
        rowBuf[1] = ID_SAFE_1;
        rowBuf[2] = ID_SAFE_2;
        rowBuf[3] = ID_SAFE_3;
        rowBuf[4] = ID_SAFE_4;
        ry += pillRow(pTx, rowBuf, 5, safeW, ry, in.sSafeLabel,
                labelGutter) + rowGap;
        float displayH = ry - y - rowGap + pad;
        cardH[n] = displayH;
        n++;
        y += displayH + gap;

        // slider span: between the «Яркость» label and its value
        pTx.setTypeface(ScreenFonts.regular());
        pTx.setTextSize(fLabel);
        float labelW = pTx.measureText(in.sBrightLabel, 0,
                in.sBrightLabel.length());
        float valueW = pTx.measureText(in.sBrightValue, 0,
                in.sBrightValue.length());
        sliderX = x0 + labelW + 12f * u;
        // the 40u floor keeps the track positive (and grabbable) on the
        // narrowest layouts; at the reference grid the design value
        // dominates and nothing changes
        sliderW = Math.max(40f * u, innerW - labelW - valueW - 24f * u);

        // ------------------------------------------------------ kiosk card
        // K34: the card carries a second pill row — the wake-permission
        // entry under the toggle pill (rowGap + pillH taller than the
        // single-pill card).
        h = pad + titleH + statusH + rowGap + pillH + rowGap + pillH + pad;
        cardTop[n] = y;
        cardH[n] = h;
        kioskRowY = y + pad + titleH;
        // toggle pill under the status line (user bug 2026-12-20: the
        // canvas redesign left the card status-only); its width follows
        // the state's label through the pillWidth +2u rule
        setRect(ID_KIOSK, x0, kioskRowY + statusH + rowGap,
                pillWidth(pPillTx, in.kioskActive ? in.sKioskExit
                        : in.sKioskEnable), pillH);
        // K34 wake-permission pill under the toggle pill (user decision
        // 2026-12-28); its width follows the grant state's label the
        // same way
        setRect(ID_WAKE_PERM, x0,
                kioskRowY + statusH + 2f * rowGap + pillH,
                pillWidth(pPillTx, in.wakePermGranted ? in.sWakePermOk
                        : in.sWakePermNeed),
                pillH);
        n++;
        y += h + gap;

        // ------------------------------------------ power card (optional)
        if (in.powerVisible) {
            h = pad + titleH + pillH + pad;
            cardTop[n] = y;
            cardH[n] = h;
            ry = y + pad + titleH;
            float half = (innerW - 8f * u) / 2f;
            setRect(ID_POWER_REBOOT, x0, ry, half, pillH);
            setRect(ID_POWER_SHUTDOWN, x0 + half + 8f * u, ry, half, pillH);
            n++;
            y += h + gap;
        }

        // ------------------------------------------------- navigation card
        h = pad + titleH + pillH + pad;
        cardTop[n] = y;
        cardH[n] = h;
        ry = y + pad + titleH;
        float navHalf = (innerW - 8f * u) / 2f;
        setRect(ID_NAV_STRATA, x0, ry, navHalf, pillH);
        setRect(ID_NAV_MODELS, x0 + navHalf + 8f * u, ry, navHalf, pillH);
        n++;
        y += h + gap;

        // ------------------------------------------------------ about card
        // rows: build, app version and the update row (user decision
        // 2026-12-23): status text left, the manual check pill right
        float updW = pillWidth(pPillTx, in.sUpdateCheck);
        h = pad + titleH + statusH + rowGap + statusH + rowGap + pillH + pad;
        cardTop[n] = y;
        cardH[n] = h;
        buildRowY = y + pad + titleH;
        verRowY = buildRowY + statusH + rowGap;
        updRowY = verRowY + statusH + rowGap;
        setRect(ID_UPDATE, x0 + innerW - updW, updRowY, updW, pillH);
        n++;
        y += h + gap;

        sectionCount = n;
        contentH = (int) Math.ceil(y - gap + margin);
    }

    private float pillWidth(Paint pPillTx, CharSequence s) {
        // +2u rule (user decision 2026-12-20): 10u padding per side plus
        // one extra unit, so pill text keeps clear of the pill edge.
        // The padding is control geometry (variant A): it carries uC
        // like the control heights; the text itself stays at the text
        // scale u, so the glyphs never shrink.
        return pPillTx.measureText(s, 0, s.length()) + 22f * u * uC;
    }

    /**
     * One labelled pill row: n uniform pills of width pw, ids filled
     * left-to-right (ids[0] is the row anchor the draw path reads the
     * label position from). When the group fits beside the label
     * (gutter {@code gutter} clear), everything stays on the label's
     * line — the shape every row had before the phone-portrait fix;
     * otherwise the label takes its own line and the pills wrap into
     * as many right-aligned rows as they need (user request
     * 2026-12-25, the dashboard portrait-stack precedent — the
     * ScrollView absorbs the taller card). The label centre is stored
     * in labelCyArr[ids[0]] so draw and layout cannot diverge; the
     * single-line placement is bit-identical to the old per-row
     * right-aligned formulas. Returns the row height WITHOUT the
     * trailing rowGap.
     */
    private float pillRow(Paint pTx, int[] ids, int n, float pw, float ry,
                          CharSequence label, float gutter) {
        pTx.setTypeface(ScreenFonts.regular());
        pTx.setTextSize(fLabel);
        float labelW = pTx.measureText(label, 0, label.length());
        float groupW = n * pw + (n - 1) * rowGap;
        if (labelW + gutter + groupW <= innerW) {
            // single line: right-aligned group, label shares the line
            labelCyArr[ids[0]] = ry + pillH / 2f;
            for (int i = 0; i < n; i++) {
                setRect(ids[i],
                        x0 + innerW - (n - i) * pw - (n - 1 - i) * rowGap,
                        ry, pw, pillH);
            }
            return pillH;
        }
        // stacked: the label on its own line, the pills wrap below it
        labelCyArr[ids[0]] = ry + labelRowH / 2f;
        int perRow = (int) ((innerW + rowGap) / (pw + rowGap));
        if (perRow < 1) {
            perRow = 1;
        }
        int rows = (n + perRow - 1) / perRow;
        int placed = 0;
        for (int r = 0; r < rows; r++) {
            int cnt = Math.min(perRow, n - placed);
            float y = ry + labelRowH + rowGap + r * (pillH + rowGap);
            for (int i = 0; i < cnt; i++) {
                setRect(ids[placed + i],
                        x0 + innerW - (cnt - i) * pw - (cnt - 1 - i)
                                * rowGap,
                        y, pw, pillH);
            }
            placed += cnt;
        }
        return labelRowH + rowGap + rows * pillH + (rows - 1) * rowGap;
    }

    private void setRect(int id, float x, float y, float w, float h) {
        Rect4 r = rects[id];
        r.x = x;
        r.y = y;
        r.w = w;
        r.h = h;
    }

    /** The resolved rect of one control (hit-test and draw read it). */
    public Rect4 rect(int id) {
        return rects[id];
    }

    /**
     * Label centre y of the row anchored at a pill id: the pill-row
     * centre when the row is single-line (what the draw path used to
     * derive from the rect), the label's own line when the row stacks
     * (narrow portrait). Resolved in computeLayout — draw reads it.
     */
    public float labelCy(int id) {
        return labelCyArr[id];
    }

    /** Card top edge (section i) — the chrome titles align to it. */
    public float cardTop(int i) {
        return cardTop[i];
    }

    /** Card height (section i) — the chrome card frames use it. */
    public float cardH(int i) {
        return cardH[i];
    }
}
