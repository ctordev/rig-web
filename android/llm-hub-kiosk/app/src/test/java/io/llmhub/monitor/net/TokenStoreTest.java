package io.llmhub.monitor.net;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * TokenStore: encrypted persistence format, atomic save, corrupt-file
 * rejection and the Vault seam (plan §17.12 step 6/10). The AndroidKeyStore
 * vault itself is device-only (batch 5B); the storage logic runs against a
 * fake reversible Vault here.
 */
public class TokenStoreTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    /** A test Vault: XOR "encryption" with a marker + length, fully reversible. */
    private static final class FakeVault implements TokenStore.Vault {
        int ensureCalls;
        boolean failDecrypt;

        @Override
        public void ensureKey() {
            ensureCalls++;
        }

        @Override
        public byte[] encrypt(byte[] plaintext) {
            byte[] out = new byte[20 + plaintext.length];
            out[0] = (byte) 0xA1;
            out[1] = (byte) 0xB2;
            out[2] = (byte) 0xC3;
            out[3] = (byte) 0xD4;
            for (int i = 0; i < 16; i++) {
                out[4 + i] = (byte) (0x5A ^ i);
            }
            for (int i = 0; i < plaintext.length; i++) {
                out[20 + i] = (byte) (plaintext[i] ^ 0x3C);
            }
            return out;
        }

        @Override
        public byte[] decrypt(byte[] ivAndCiphertext) throws TokenStore.TokenStoreException {
            if (failDecrypt) {
                throw new TokenStore.TokenStoreException("fake decrypt failure");
            }
            if (ivAndCiphertext.length < 20
                    || ivAndCiphertext[0] != (byte) 0xA1
                    || ivAndCiphertext[1] != (byte) 0xB2) {
                throw new TokenStore.TokenStoreException("bad sealed blob");
            }
            byte[] plain = new byte[ivAndCiphertext.length - 20];
            for (int i = 0; i < plain.length; i++) {
                plain[i] = (byte) (ivAndCiphertext[20 + i] ^ 0x3C);
            }
            return plain;
        }
    }

    @Test
    public void saveLoadRoundTripAndNoPlaintextOnDisk() throws Exception {
        File dir = tmp.newFolder("store");
        FakeVault vault = new FakeVault();
        TokenStore store = new TokenStore(dir, vault);

        assertFalse(store.hasToken());
        store.saveToken("example-monitor-token");
        assertTrue(store.hasToken());
        assertEquals(1, vault.ensureCalls);
        assertEquals("example-monitor-token", store.loadToken());

        File encFile = new File(dir, "monitor-token.enc");
        byte[] bytes = Files.readAllBytes(encFile.toPath());
        assertEquals('L', bytes[0]);
        assertEquals('H', bytes[1]);
        assertEquals('T', bytes[2]);
        assertEquals('K', bytes[3]);
        assertEquals(1, bytes[4]); // version 1
        String raw = new String(bytes, StandardCharsets.ISO_8859_1);
        assertFalse(raw.contains("example-monitor-token"));
    }

    @Test
    public void saveOverwritesAndLoadReturnsLatest() throws Exception {
        File dir = tmp.newFolder("store");
        TokenStore store = new TokenStore(dir, new FakeVault());
        store.saveToken("first-token");
        store.saveToken("second-token");
        assertEquals("second-token", store.loadToken());
        File[] temps = dir.listFiles((d, name) -> name.endsWith(".tmp"));
        assertTrue(temps == null || temps.length == 0);
    }

    @Test
    public void deleteTokenRemovesStorage() throws Exception {
        File dir = tmp.newFolder("store");
        TokenStore store = new TokenStore(dir, new FakeVault());
        store.saveToken("example-monitor-token");
        assertTrue(store.hasToken());
        store.deleteToken();
        assertFalse(store.hasToken());
        assertEquals(0, dir.listFiles().length);
        try {
            store.loadToken();
            fail("load after delete must fail");
        } catch (TokenStore.TokenStoreException expected) {
            assertTrue(expected.getMessage().contains("no token stored"));
        }
    }

    @Test
    public void invalidTokensAreRejected() throws Exception {
        File dir = tmp.newFolder("store");
        FakeVault vault = new FakeVault();
        TokenStore store = new TokenStore(dir, vault);
        String[] bad = {"", "has space", "line\nbreak", "tab\there"};
        for (String token : bad) {
            try {
                store.saveToken(token);
                fail("token must be rejected: " + token);
            } catch (TokenStore.TokenStoreException expected) {
                // expected
            }
        }
        assertEquals(0, vault.ensureCalls);
    }

    @Test
    public void corruptFilesAreRejected() throws Exception {
        File dir = tmp.newFolder("store");
        TokenStore store = new TokenStore(dir, new FakeVault());
        store.saveToken("example-monitor-token");
        File encFile = new File(dir, "monitor-token.enc");

        // Wrong magic.
        byte[] good = Files.readAllBytes(encFile.toPath());
        byte[] badMagic = good.clone();
        badMagic[0] = 'X';
        Files.write(encFile.toPath(), badMagic);
        try {
            store.loadToken();
            fail("wrong magic must fail");
        } catch (TokenStore.TokenStoreException expected) {
            assertTrue(expected.getMessage().contains("magic"));
        }

        // Wrong version.
        byte[] badVersion = good.clone();
        badVersion[4] = 2;
        Files.write(encFile.toPath(), badVersion);
        try {
            store.loadToken();
            fail("unknown version must fail");
        } catch (TokenStore.TokenStoreException expected) {
            assertTrue(expected.getMessage().contains("version"));
        }

        // Truncated file.
        Files.write(encFile.toPath(), new byte[]{'L', 'H', 'T', 'K'});
        try {
            store.loadToken();
            fail("truncated file must fail");
        } catch (TokenStore.TokenStoreException expected) {
            assertTrue(expected.getMessage().contains("truncated"));
        }

        // Undecryptable vault.
        Files.write(encFile.toPath(), good);
        FakeVault failing = new FakeVault();
        failing.failDecrypt = true;
        TokenStore store2 = new TokenStore(dir, failing);
        try {
            store2.loadToken();
            fail("vault decrypt failure must fail");
        } catch (TokenStore.TokenStoreException expected) {
            assertTrue(expected.getMessage().contains("decrypted"));
        }
    }

    @Test
    public void constructorRejectsNulls() {
        try {
            new TokenStore(null, new FakeVault());
            fail("null storageDir must be rejected");
        } catch (IllegalArgumentException expected) {
            // expected
        }
        try {
            new TokenStore(tmp.getRoot(), null);
            fail("null vault must be rejected");
        } catch (IllegalArgumentException expected) {
            // expected
        }
    }
}
