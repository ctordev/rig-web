package org.rigweb.kiosk.net;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;

import org.junit.Test;

/**
 * The TLS protocol-intersection helper of {@link TlsSocketFactory}
 * (kiosk batch K12): the pure logic behind the explicit protocol
 * selection, pinned without any socket or device. The socket-level
 * application (setEnabledProtocols on a live SSLSocket) stays coupled
 * to javax.net.ssl and is not unit-tested here — the gates plus the
 * device handshake evidence cover it.
 */
public class TlsSocketFactoryTest {

    @Test
    public void preferredListIsTls13ThenTls12() {
        // The contract itself: prefer 1.3, then 1.2, with the exact
        // platform names (a rename here would silently empty the
        // intersection on every device).
        assertArrayEquals(new String[]{"TLSv1.3", "TLSv1.2"},
                TlsSocketFactory.PREFERRED_PROTOCOLS);
    }

    @Test
    public void modernStackKeepsBothInPreferredOrder() {
        // A modern platform supports both: the intersection equals the
        // modern default enabled list, so the behaviour is unchanged.
        String[] common = TlsSocketFactory.intersectPreferred(
                new String[]{"TLSv1.3", "TLSv1.2", "TLSv1.1", "TLSv1", "SSLv3"},
                TlsSocketFactory.PREFERRED_PROTOCOLS);
        assertArrayEquals(new String[]{"TLSv1.3", "TLSv1.2"}, common);
    }

    @Test
    public void api19StackForcesTls12() {
        // API 19 supports up to TLS 1.2: the intersection must collapse
        // to exactly {TLSv1.2} — the forced upgrade that fixes the
        // "Connection closed by peer" handshake against the rig.
        String[] common = TlsSocketFactory.intersectPreferred(
                new String[]{"TLSv1.2", "TLSv1.1", "TLSv1"},
                TlsSocketFactory.PREFERRED_PROTOCOLS);
        assertArrayEquals(new String[]{"TLSv1.2"}, common);
    }

    @Test
    public void orderFollowsPreferredNotSupported() {
        // The supported list order must not matter: 1.3 stays before
        // 1.2 even when the platform reports them the other way round.
        String[] common = TlsSocketFactory.intersectPreferred(
                new String[]{"TLSv1.2", "TLSv1.3"},
                TlsSocketFactory.PREFERRED_PROTOCOLS);
        assertArrayEquals(new String[]{"TLSv1.3", "TLSv1.2"}, common);
    }

    @Test
    public void noOverlapYieldsEmptySoTheCallerKeepsPlatformDefaults() {
        // An exotic stack without any preferred protocol: the empty
        // result makes the factory skip setEnabledProtocols entirely
        // (defensive fallback, never a throw).
        String[] common = TlsSocketFactory.intersectPreferred(
                new String[]{"SSLv3", "TLSv1"},
                TlsSocketFactory.PREFERRED_PROTOCOLS);
        assertEquals(0, common.length);
    }

    @Test
    public void nullInputsYieldEmpty() {
        assertEquals(0, TlsSocketFactory.intersectPreferred(
                null, TlsSocketFactory.PREFERRED_PROTOCOLS).length);
        assertEquals(0, TlsSocketFactory.intersectPreferred(
                new String[]{"TLSv1.2"}, null).length);
        assertEquals(0, TlsSocketFactory.intersectPreferred(
                null, null).length);
    }
}
