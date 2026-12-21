package org.rigweb.kiosk.sys;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.net.ConnectivityManager;
import android.net.NetworkInfo;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;

import org.rigweb.kiosk.net.RigClient;

/**
 * Wi-Fi/connectivity watch (REQUIREMENTS 3.4). A BroadcastReceiver on
 * ConnectivityManager.CONNECTIVITY_ACTION (the API 19 style); the caller
 * (KioskActivity / SettingsActivity) registers and unregisters it with the
 * activity lifecycle. When a network becomes available it triggers an
 * immediate re-poll and lets the caller re-evaluate ScreenPolicy; every
 * connectivity change (including disconnects) reaches the listener first
 * via {@link Listener#onConnectivityChanged}.
 *
 * Note: on modern Android (N+) this broadcast is no longer delivered to
 * manifest-declared receivers; runtime registration still works, and even
 * where it does not fire, RigClient's own polling keeps the dashboard
 * accurate.
 */
public final class WifiMonitor extends BroadcastReceiver {

    /** Notified when a network becomes available. */
    public interface Listener {
        void onNetworkAvailable();

        /** Notified on EVERY connectivity change (connect, disconnect,
         *  network switch) — for screens whose status line must follow
         *  the network itself, not only its return (the Settings Wi-Fi
         *  row, audit S4). Fires before {@link #onNetworkAvailable}. */
        void onConnectivityChanged();
    }

    private Listener listener;

    public void setListener(Listener listener) {
        this.listener = listener;
    }

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null
                || !ConnectivityManager.CONNECTIVITY_ACTION.equals(intent.getAction())) {
            return;
        }
        // Every connectivity change reaches the listener first (the
        // disconnect/switch half of the Settings Wi-Fi row, audit S4);
        // the available-only callback below stays for the screen-policy
        // semantics.
        if (listener != null) {
            listener.onConnectivityChanged();
        }
        ConnectivityManager cm =
                (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null) {
            return;
        }
        NetworkInfo info = cm.getActiveNetworkInfo();
        if (info == null || !info.isConnected()) {
            return;
        }
        // Network is back: re-poll immediately and let the caller re-check
        // the screen policy (waking itself still waits for a successful poll).
        RigClient.get(context).pollNow();
        if (listener != null) {
            listener.onNetworkAvailable();
        }
    }

    /**
     * SSID of the current Wi-Fi connection, or null when unavailable. On
     * API 19 getConnectionInfo() needs no runtime permission; the platform
     * wraps the value in double quotes, which are stripped here.
     */
    public static String currentSsid(Context context) {
        try {
            WifiManager wifi = (WifiManager) context.getSystemService(Context.WIFI_SERVICE);
            if (wifi == null) {
                return null;
            }
            WifiInfo info = wifi.getConnectionInfo();
            if (info == null) {
                return null;
            }
            String ssid = info.getSSID();
            if (ssid == null) {
                return null;
            }
            if (ssid.length() >= 2 && ssid.startsWith("\"") && ssid.endsWith("\"")) {
                ssid = ssid.substring(1, ssid.length() - 1);
            }
            if (ssid.isEmpty() || "<unknown ssid>".equals(ssid)) {
                return null;
            }
            return ssid;
        } catch (Throwable failure) {
            // No Wi-Fi hardware or an odd ROM: report "unknown" instead of
            // failing the settings screen.
            return null;
        }
    }
}
