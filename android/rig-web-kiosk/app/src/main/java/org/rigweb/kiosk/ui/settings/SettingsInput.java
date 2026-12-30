package org.rigweb.kiosk.ui.settings;

import android.view.MotionEvent;

import org.rigweb.kiosk.Prefs;
import org.rigweb.kiosk.ui.SettingsView;

/**
 * Touch handling of the settings screen (refactor plan §1.5/§3.4,
 * track S): press bookkeeping, the hit-test over the resolved rects,
 * the slider drag and the ID → listener mapping. Moved out of
 * {@link org.rigweb.kiosk.ui.SettingsView} as-is; the facade keeps the
 * view lifecycle (the EditText children, focus sink) and the state the
 * slider writes through {@link Host}.
 *
 * <p>API ≤ 19; no allocations on the touch path.
 */
public final class SettingsInput {

    /**
     * Facade services the touch path needs across packages: the live
     * brightness (drag comparison), the power-card flag (hidden pills
     * are not hittable) and the drag apply (state + label + listener).
     */
    public interface Host {
        int brightnessPct();

        boolean powerShown();

        void applyBrightnessDrag(int pct);
    }

    private final SettingsView view;
    private final SettingsSections sections;
    private final Host host;
    private SettingsView.Listener listener;
    private int pressId = -1;
    private boolean sliderDrag;

    public SettingsInput(SettingsView view, SettingsSections sections,
                         Host host) {
        this.view = view;
        this.sections = sections;
        this.host = host;
    }

    /** The facade forwards its listener here on every setListener. */
    public void setListener(SettingsView.Listener l) {
        listener = l;
    }

    /** The whole touch stream of the screen (was onTouchEvent). */
    public boolean onTouch(MotionEvent ev) {
        int action = ev.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            int id = hitTest(ev.getX(), ev.getY());
            pressId = id;
            if (id == SettingsSections.ID_SLIDER) {
                sliderDrag = true;
                applySlider(ev.getX());
            }
            return true;
        }
        if (action == MotionEvent.ACTION_MOVE) {
            if (sliderDrag) {
                applySlider(ev.getX());
                return true;
            }
            return pressId >= 0;
        }
        if (action == MotionEvent.ACTION_UP) {
            int id = hitTest(ev.getX(), ev.getY());
            boolean wasDrag = sliderDrag;
            sliderDrag = false;
            int fired = pressId;
            pressId = -1;
            if (id == fired && fired >= 0 && !wasDrag) {
                // Button presses take the keyboard down: fields show the
                // IME on tap only (user report 2026-12-20).
                view.urlEdit().clearFocus();
                view.pollEdit().clearFocus();
                view.authEdit().clearFocus();
                view.relayEdit().clearFocus();
                view.requestFocus();
                fire(fired);
            }
            return true;
        }
        if (action == MotionEvent.ACTION_CANCEL) {
            pressId = -1;
            sliderDrag = false;
        }
        return true;
    }

    private void applySlider(float x) {
        float frac = (x - sections.sliderX) / sections.sliderW;
        if (frac < 0f) {
            frac = 0f;
        } else if (frac > 1f) {
            frac = 1f;
        }
        int pct = clampPct(Math.round(5f + frac * 95f));
        if (pct != host.brightnessPct()) {
            host.applyBrightnessDrag(pct);
        }
    }

    private int hitTest(float x, float y) {
        // the hit band reads the resolved half-extents (computeLayout):
        // >= 40 dp tall wherever the touch floors are active, and never
        // inside the thumb overhang horizontally
        if (x >= sections.sliderX - sections.sliderHitH
                && x <= sections.sliderX + sections.sliderW + sections.sliderHitH
                && y >= sections.sliderCy - sections.sliderHitV
                && y <= sections.sliderCy + sections.sliderHitV) {
            return SettingsSections.ID_SLIDER;
        }
        for (int i = 0; i < SettingsSections.ID_COUNT; i++) {
            if (i == SettingsSections.ID_URL
                    || i == SettingsSections.ID_POLL
                    || i == SettingsSections.ID_AUTH_SECRET
                    || i == SettingsSections.ID_RELAY_TOKEN
                    || i == SettingsSections.ID_SLIDER) {
                continue;   // real EditText children take their own taps
            }
            if ((i == SettingsSections.ID_POWER_REBOOT
                    || i == SettingsSections.ID_POWER_SHUTDOWN)
                    && !host.powerShown()) {
                continue;
            }
            SettingsSections.Rect4 r = sections.rect(i);
            if (x >= r.x && x <= r.x + r.w && y >= r.y && y <= r.y + r.h) {
                return i;
            }
        }
        return -1;
    }

    private void fire(int id) {
        if (listener == null) {
            return;
        }
        switch (id) {
            case SettingsSections.ID_SAVE:
                listener.onSaveUrl();
                break;
            case SettingsSections.ID_WIFI_OPEN:
                listener.onOpenWifi();
                break;
            case SettingsSections.ID_SCAN_QR:
                listener.onScanQr();
                break;
            case SettingsSections.ID_THEME_DARK:
                listener.onThemePick(Prefs.THEME_DARK);
                break;
            case SettingsSections.ID_THEME_LIGHT:
                listener.onThemePick(Prefs.THEME_LIGHT);
                break;
            case SettingsSections.ID_LANG_EN:
                listener.onLanguagePick(Prefs.LANG_EN);
                break;
            case SettingsSections.ID_LANG_RU:
                listener.onLanguagePick(Prefs.LANG_RU);
                break;
            case SettingsSections.ID_WIN_0:
                listener.onChartWindow(0);
                break;
            case SettingsSections.ID_WIN_1:
                listener.onChartWindow(1);
                break;
            case SettingsSections.ID_WIN_2:
                listener.onChartWindow(2);
                break;
            case SettingsSections.ID_POWER_REBOOT:
                listener.onPower("reboot");
                break;
            case SettingsSections.ID_POWER_SHUTDOWN:
                listener.onPower("shutdown");
                break;
            case SettingsSections.ID_NAV_STRATA:
                listener.onOpenStrata();
                break;
            case SettingsSections.ID_NAV_MODELS:
                listener.onOpenModels();
                break;
            case SettingsSections.ID_KIOSK:
                listener.onKioskToggle();
                break;
            case SettingsSections.ID_WAKE_PERM:
                listener.onWakePerm();
                break;
            case SettingsSections.ID_SOFF_0:
                listener.onScreenOff(0);
                break;
            case SettingsSections.ID_SOFF_1:
                listener.onScreenOff(1);
                break;
            case SettingsSections.ID_SOFF_2:
                listener.onScreenOff(2);
                break;
            case SettingsSections.ID_SOFF_3:
                listener.onScreenOff(3);
                break;
            case SettingsSections.ID_SOFF_4:
                listener.onScreenOff(4);
                break;
            case SettingsSections.ID_IDLE_DIM_ON:
                listener.onIdleDimPick(true);
                break;
            case SettingsSections.ID_IDLE_DIM_OFF:
                listener.onIdleDimPick(false);
                break;
            case SettingsSections.ID_IDIM_0:
                listener.onIdleDimLevel(0);
                break;
            case SettingsSections.ID_IDIM_1:
                listener.onIdleDimLevel(1);
                break;
            case SettingsSections.ID_IDIM_2:
                listener.onIdleDimLevel(2);
                break;
            case SettingsSections.ID_IDIM_3:
                listener.onIdleDimLevel(3);
                break;
            case SettingsSections.ID_IDIM_4:
                listener.onIdleDimLevel(4);
                break;
            case SettingsSections.ID_ORIENT_AUTO:
                listener.onOrientationPick(Prefs.ORIENT_AUTO);
                break;
            case SettingsSections.ID_ORIENT_LANDSCAPE:
                listener.onOrientationPick(Prefs.ORIENT_LANDSCAPE);
                break;
            case SettingsSections.ID_ORIENT_LANDSCAPE_REV:
                listener.onOrientationPick(Prefs.ORIENT_LANDSCAPE_REV);
                break;
            case SettingsSections.ID_ORIENT_PORTRAIT:
                listener.onOrientationPick(Prefs.ORIENT_PORTRAIT);
                break;
            case SettingsSections.ID_ORIENT_PORTRAIT_REV:
                listener.onOrientationPick(Prefs.ORIENT_PORTRAIT_REV);
                break;
            case SettingsSections.ID_DRAW_AUTO:
                listener.onDrawRatePick(Prefs.DRAW_RATE_AUTO);
                break;
            case SettingsSections.ID_DRAW_10:
                listener.onDrawRatePick(Prefs.DRAW_RATE_10);
                break;
            case SettingsSections.ID_DRAW_30:
                listener.onDrawRatePick(Prefs.DRAW_RATE_30);
                break;
            case SettingsSections.ID_SERIES_AUTO:
                listener.onSeriesModePick(Prefs.SERIES_MODE_AUTO);
                break;
            case SettingsSections.ID_SERIES_VECTOR:
                listener.onSeriesModePick(Prefs.SERIES_MODE_VECTOR);
                break;
            case SettingsSections.ID_SERIES_BLIT:
                listener.onSeriesModePick(Prefs.SERIES_MODE_BLIT);
                break;
            case SettingsSections.ID_SAFE_0:
                listener.onSafeMargin(0);
                break;
            case SettingsSections.ID_SAFE_1:
                listener.onSafeMargin(1);
                break;
            case SettingsSections.ID_SAFE_2:
                listener.onSafeMargin(2);
                break;
            case SettingsSections.ID_SAFE_3:
                listener.onSafeMargin(3);
                break;
            case SettingsSections.ID_SAFE_4:
                listener.onSafeMargin(4);
                break;
            case SettingsSections.ID_SAFE_TOP:
                listener.onSafeSideToggled(Prefs.SIDE_TOP);
                break;
            case SettingsSections.ID_SAFE_BOTTOM:
                listener.onSafeSideToggled(Prefs.SIDE_BOTTOM);
                break;
            case SettingsSections.ID_SAFE_LEFT:
                listener.onSafeSideToggled(Prefs.SIDE_LEFT);
                break;
            case SettingsSections.ID_SAFE_RIGHT:
                listener.onSafeSideToggled(Prefs.SIDE_RIGHT);
                break;
            case SettingsSections.ID_UPDATE:
                listener.onUpdateCheck();
                break;
            default:
                break;
        }
    }

    /** Brightness percent clamp (5..100); shared with the facade setters. */
    public static int clampPct(int pct) {
        if (pct < 5) {
            pct = 5;
        } else if (pct > 100) {
            pct = 100;
        }
        return pct;
    }
}
