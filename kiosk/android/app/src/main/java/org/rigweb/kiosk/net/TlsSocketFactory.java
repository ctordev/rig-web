package org.rigweb.kiosk.net;

import android.util.Log;

import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * Explicit TLS protocol selection for the kiosk's https traffic (kiosk
 * batch K12, 2026-12-26).
 *
 * WHY: the rig serves https through OpenSSL 3.5, which only accepts
 * TLS 1.2+. Android 4.4 (API 19, the SM-T210 kiosk) starts its platform
 * SSLSockets with the old protocols only, so the rig closes the
 * handshake ("Connection closed by peer" in the device logcat) and the
 * kiosk cannot reach the rig at all. Modern phones negotiate TLS 1.2/1.3
 * by default and are healthy — only the old APIs break.
 *
 * WHAT: every socket created through this factory gets the INTERSECTION
 * of the platform-supported protocols with {TLSv1.3, TLSv1.2} enabled,
 * 1.3 preferred over 1.2. On API 19 the platform crypto supports TLS
 * 1.2, so the intersection forces it and the handshake succeeds; on
 * modern APIs the intersection equals the platform default enabled
 * list, so their behaviour stays exactly as before.
 *
 * Trust is UNCHANGED by design: every method delegates to
 * {@link SSLContext#getDefault()}'s socket factory — the platform trust
 * manager over the system + user stores and the APK's network security
 * config anchors. No custom trust manager, no bundled certificate:
 * only the enabled protocol list differs from the platform default.
 *
 * Defensive: the protocol selection runs in a try/catch — an exotic
 * stack that rejects the protocol names (or reports no overlap at all)
 * falls back to the platform defaults, and socket creation never throws
 * because of this wrapper. The delegate's own IOExceptions (unknown
 * host, refused connection) propagate exactly as before.
 */
final class TlsSocketFactory extends SSLSocketFactory {

    private static final String TAG = "TlsSocketFactory";

    /** The preferred protocols, in order: 1.3 first, then 1.2. */
    static final String[] PREFERRED_PROTOCOLS = {"TLSv1.3", "TLSv1.2"};

    private static volatile TlsSocketFactory instance;

    private final SSLSocketFactory delegate;

    TlsSocketFactory(SSLSocketFactory delegate) {
        this.delegate = delegate;
    }

    /**
     * The shared wrapper around the platform default factory, or null
     * when the platform default cannot be obtained (a broken stack):
     * callers then keep the untouched platform behaviour instead of
     * failing the request. The failure is not cached — a later call
     * may still recover.
     */
    static SSLSocketFactory get() {
        TlsSocketFactory f = instance;
        if (f == null) {
            synchronized (TlsSocketFactory.class) {
                f = instance;
                if (f == null) {
                    try {
                        f = new TlsSocketFactory(
                                SSLContext.getDefault().getSocketFactory());
                        instance = f;
                    } catch (Throwable t) {
                        // No default SSL context on this stack: stay on
                        // the platform defaults rather than risk the
                        // connection (never cache the failure).
                        Log.w(TAG, "platform default SSL context "
                                + "unavailable; keeping platform defaults", t);
                        return null;
                    }
                }
            }
        }
        return f;
    }

    /**
     * The intersection of the platform-supported protocols with
     * {@link #PREFERRED_PROTOCOLS}, in the preferred order (1.3 before
     * 1.2). Pure logic, no sockets — the JVM test pins it. Empty when
     * nothing overlaps: the caller then leaves the socket on the
     * platform defaults (the defensive fallback).
     */
    static String[] intersectPreferred(String[] supported, String[] preferred) {
        List<String> out = new ArrayList<String>();
        if (supported == null || preferred == null) {
            return out.toArray(new String[0]);
        }
        for (String want : preferred) {
            for (String have : supported) {
                if (want.equals(have)) {
                    out.add(want);
                    break;
                }
            }
        }
        return out.toArray(new String[0]);
    }

    /**
     * Enables the preferred protocols on an SSLSocket before its
     * handshake starts. Never throws: any failure (unsupported protocol
     * names on an exotic stack, a stack without the protocol API) keeps
     * the platform defaults — the connection attempt proceeds exactly
     * as it would without this wrapper.
     */
    private Socket configure(Socket s) {
        if (!(s instanceof SSLSocket)) {
            return s;
        }
        SSLSocket ssl = (SSLSocket) s;
        try {
            String[] common = intersectPreferred(
                    ssl.getSupportedProtocols(), PREFERRED_PROTOCOLS);
            if (common.length > 0) {
                ssl.setEnabledProtocols(common);
            }
        } catch (Throwable t) {
            Log.w(TAG, "TLS protocol selection failed; "
                    + "keeping the platform defaults", t);
        }
        return s;
    }

    // ------------------------------------------------ factory delegation
    //
    // Every createSocket variant the platform may call is wrapped: the
    // API 19 HttpsURLConnection path uses the plain variants, while the
    // okhttp-based HttpsURLConnection of the modern devices wraps an
    // already connected socket through the 4-argument variant. The
    // cipher-suite getters pass through untouched (suites stay exactly
    // as the platform default selects them).

    @Override
    public String[] getDefaultCipherSuites() {
        return delegate.getDefaultCipherSuites();
    }

    @Override
    public String[] getSupportedCipherSuites() {
        return delegate.getSupportedCipherSuites();
    }

    @Override
    public Socket createSocket() throws IOException {
        return configure(delegate.createSocket());
    }

    @Override
    public Socket createSocket(String host, int port)
            throws IOException, UnknownHostException {
        return configure(delegate.createSocket(host, port));
    }

    @Override
    public Socket createSocket(String host, int port,
                               InetAddress localHost, int localPort)
            throws IOException, UnknownHostException {
        return configure(delegate.createSocket(
                host, port, localHost, localPort));
    }

    @Override
    public Socket createSocket(InetAddress host, int port) throws IOException {
        return configure(delegate.createSocket(host, port));
    }

    @Override
    public Socket createSocket(InetAddress address, int port,
                               InetAddress localAddress, int localPort)
            throws IOException {
        return configure(delegate.createSocket(
                address, port, localAddress, localPort));
    }

    @Override
    public Socket createSocket(Socket s, String host, int port,
                               boolean autoClose) throws IOException {
        return configure(delegate.createSocket(s, host, port, autoClose));
    }
}
