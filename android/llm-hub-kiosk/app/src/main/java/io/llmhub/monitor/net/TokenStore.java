package io.llmhub.monitor.net;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;

/**
 * Encrypted persistence of the monitor token (§13.5; plan §17.12 step 6).
 *
 * <p>Storage in the app's private storage directory:</p>
 * <ul>
 *   <li>{@code monitor-token.enc} — the ciphertext:
 *       {@code [magic "LHTK"][version 1][vault payload]}, where the vault
 *       payload is {@code [16-byte IV][AES-CBC ciphertext]};</li>
 *   <li>{@code monitor-token.key.wrapped} — the wrapped AES key, API
 *       19–22 path only (see below).</li>
 * </ul>
 *
 * <p>Key management — reconciling §13.5 with minSdk 19 (the
 * AndroidKeyStore generates AES keys only from API 23; this reconciliation
 * is recorded as an interpretation in the batch 4A report):</p>
 * <ul>
 *   <li>API ≥ 23: the AES-256 key is generated directly in
 *       AndroidKeyStore (alias {@code llmhub-monitor-token}) and used in
 *       place; no wrapped blob exists.</li>
 *   <li>API 19–22: a software AES-256 key is generated at first run and
 *       wrapped with RSA/ECB/PKCS1Padding under an AndroidKeyStore RSA
 *       key pair; the wrapped blob lives in private storage; at use time
 *       the AndroidKeyStore RSA private key unwraps it.</li>
 * </ul>
 *
 * <p>The cipher is AES/CBC/PKCS5Padding with a fresh random IV per save —
 * universally available from API 1 on both the software and the
 * AndroidKeyStore providers. §13.5 does not fix an AEAD; CBC keeps the
 * 19–22 path identical to the ≥ 23 path. The token itself never appears
 * in a log or an error message.</p>
 *
 * <p>The keystore work sits behind the {@link Vault} seam so the storage
 * format logic is JVM-testable without a device; {@link AndroidVault} is
 * the production vault.</p>
 */
public final class TokenStore {

    /** Raised for every storage or key failure; the message never carries the token. */
    public static class TokenStoreException extends Exception {
        public TokenStoreException(String message) {
            super(message);
        }

        public TokenStoreException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** The key-material seam: encrypt/decrypt under a managed key. */
    public interface Vault {
        /** Create the managed key at first run; no-op afterwards. */
        void ensureKey() throws TokenStoreException;

        /** {@code [16-byte IV][ciphertext]} of the plaintext under the key. */
        byte[] encrypt(byte[] plaintext) throws TokenStoreException;

        /** The inverse of {@link #encrypt}. */
        byte[] decrypt(byte[] ivAndCiphertext) throws TokenStoreException;
    }

    private static final byte[] MAGIC = {'L', 'H', 'T', 'K'};
    private static final byte VERSION = 1;
    private static final String CIPHER_FILENAME = "monitor-token.enc";
    private static final String WRAPPED_KEY_FILENAME = "monitor-token.key.wrapped";

    private final File ciphertextFile;
    private final Vault vault;

    public TokenStore(File storageDir, Vault vault) {
        if (storageDir == null || vault == null) {
            throw new IllegalArgumentException("storageDir and vault must not be null");
        }
        this.ciphertextFile = new File(storageDir, CIPHER_FILENAME);
        this.vault = vault;
    }

    /** True when a token is stored. */
    public boolean hasToken() {
        return ciphertextFile.isFile();
    }

    /**
     * Store the token encrypted (§13.5). Written atomically: temp file +
     * rename, so a failed write never leaves a half token behind.
     */
    public void saveToken(String token) throws TokenStoreException {
        if (token == null || token.isEmpty()) {
            throw new TokenStoreException("token is empty");
        }
        for (int i = 0; i < token.length(); i++) {
            char ch = token.charAt(i);
            if (ch < 0x21 || ch > 0x7E) {
                // Header safety: the token travels in request headers.
                throw new TokenStoreException("token contains a character that is not "
                        + "printable ASCII");
            }
        }
        vault.ensureKey();
        byte[] sealed = vault.encrypt(token.getBytes(charset()));
        byte[] file = new byte[MAGIC.length + 1 + sealed.length];
        System.arraycopy(MAGIC, 0, file, 0, MAGIC.length);
        file[MAGIC.length] = VERSION;
        System.arraycopy(sealed, 0, file, MAGIC.length + 1, sealed.length);

        File dir = ciphertextFile.getParentFile();
        if (dir != null && !dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory()) {
            throw new TokenStoreException("cannot create the storage directory");
        }
        File temp = new File(dir, CIPHER_FILENAME + ".tmp");
        OutputStream out = null;
        try {
            out = new FileOutputStream(temp);
            out.write(file);
            out.flush();
        } catch (IOException e) {
            throw new TokenStoreException("cannot write the token file", e);
        } finally {
            closeQuietly(out);
        }
        if (!temp.renameTo(ciphertextFile) && !ciphertextFile.isFile()) {
            temp.delete();
            throw new TokenStoreException("cannot finalize the token file");
        }
        if (temp.exists()) {
            temp.delete();
        }
    }

    /**
     * Load and decrypt the stored token.
     *
     * @throws TokenStoreException when nothing is stored or the file is
     *         corrupt (wrong magic/version, truncated, undecryptable)
     */
    public String loadToken() throws TokenStoreException {
        if (!ciphertextFile.isFile()) {
            throw new TokenStoreException("no token stored");
        }
        byte[] file;
        try {
            file = readAll(ciphertextFile);
        } catch (IOException e) {
            throw new TokenStoreException("cannot read the token file", e);
        }
        if (file.length < MAGIC.length + 1) {
            throw new TokenStoreException("token file is truncated");
        }
        for (int i = 0; i < MAGIC.length; i++) {
            if (file[i] != MAGIC[i]) {
                throw new TokenStoreException("token file has the wrong magic");
            }
        }
        if (file[MAGIC.length] != VERSION) {
            throw new TokenStoreException("unsupported token file version: " + file[MAGIC.length]);
        }
        byte[] sealed = new byte[file.length - MAGIC.length - 1];
        System.arraycopy(file, MAGIC.length + 1, sealed, 0, sealed.length);
        byte[] plain;
        try {
            plain = vault.decrypt(sealed);
        } catch (TokenStoreException e) {
            throw new TokenStoreException("the stored token could not be decrypted "
                    + "(re-provision by scanning a fresh QR, §13.5)");
        }
        return new String(plain, charset());
    }

    /** Delete the stored token and the wrapped key blob, if any. */
    public void deleteToken() {
        if (ciphertextFile.isFile() && !ciphertextFile.delete()) {
            // Best-effort: the caller may retry; no exception by design.
        }
        File wrapped = new File(ciphertextFile.getParentFile(), WRAPPED_KEY_FILENAME);
        if (wrapped.isFile()) {
            wrapped.delete();
        }
    }

    // ---- helpers -------------------------------------------------------------

    static java.nio.charset.Charset charset() {
        return java.nio.charset.Charset.forName("UTF-8");
    }

    private static byte[] readAll(File file) throws IOException {
        java.io.FileInputStream in = new java.io.FileInputStream(file);
        try {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        } finally {
            closeQuietly(in);
        }
    }

    private static void closeQuietly(java.io.Closeable c) {
        if (c != null) {
            try {
                c.close();
            } catch (IOException ignored) {
                // best-effort
            }
        }
    }

    // ==== Android-only below this line: the AndroidKeyStore vault (§13.5) ====

    /**
     * The production vault. API ≥ 23 generates the AES-256 key directly in
     * AndroidKeyStore; API 19–22 wraps a software AES key with an
     * AndroidKeyStore RSA key pair (§13.5, plan §17.12 step 6). The
     * version guards keep the lint NewApi gate clean at minSdk 19.
     *
     * <p>Not exercised by the JVM tests (the {@link Vault} seam covers the
     * storage logic); device verification happens with batch 5B.</p>
     */
    public static final class AndroidVault implements Vault {

        private static final String AES_ALIAS = "llmhub-monitor-token";
        private static final String RSA_ALIAS = "llmhub-monitor-token-rsa";
        private static final String TRANSFORMATION = "AES/CBC/PKCS5Padding";
        private static final String RSA_TRANSFORMATION = "RSA/ECB/PKCS1Padding";
        private static final int IV_LENGTH = 16;
        private static final int KEY_LENGTH_BITS = 256;

        private final android.content.Context context;
        private final File wrappedKeyFile;

        public AndroidVault(android.content.Context context, File storageDir) {
            if (context == null || storageDir == null) {
                throw new IllegalArgumentException("context and storageDir must not be null");
            }
            this.context = context.getApplicationContext();
            this.wrappedKeyFile = new File(storageDir, WRAPPED_KEY_FILENAME);
        }

        @Override
        public void ensureKey() throws TokenStoreException {
            if (android.os.Build.VERSION.SDK_INT >= 23) {
                // API ≥ 23: the AES-256 key is generated directly in
                // AndroidKeyStore (KeyGenParameterSpec is API 23 — the
                // guard below keeps the lint NewApi gate clean).
                try {
                    java.security.KeyStore keyStore =
                            java.security.KeyStore.getInstance("AndroidKeyStore");
                    keyStore.load(null, null);
                    if (!keyStore.containsAlias(AES_ALIAS)) {
                        android.security.keystore.KeyGenParameterSpec spec =
                                new android.security.keystore.KeyGenParameterSpec.Builder(
                                        AES_ALIAS,
                                        android.security.keystore.KeyProperties.PURPOSE_ENCRYPT
                                                | android.security.keystore.KeyProperties
                                                        .PURPOSE_DECRYPT)
                                        .setBlockModes(
                                                android.security.keystore.KeyProperties
                                                        .BLOCK_MODE_CBC)
                                        .setEncryptionPaddings(
                                                android.security.keystore.KeyProperties
                                                        .ENCRYPTION_PADDING_PKCS7)
                                        .setKeySize(KEY_LENGTH_BITS)
                                        .build();
                        javax.crypto.KeyGenerator generator =
                                javax.crypto.KeyGenerator.getInstance("AES", "AndroidKeyStore");
                        generator.init(spec);
                        generator.generateKey();
                    }
                } catch (Exception e) {
                    throw new TokenStoreException(
                            "the keystore AES key could not be created", e);
                }
            } else {
                // API 19–22: AndroidKeyStore cannot generate AES keys there;
                // the software key is wrapped by an AndroidKeyStore RSA key.
                ensureWrappedSoftwareKey();
            }
        }

        @SuppressWarnings("deprecation") // KeyPairGeneratorSpec: the API 19–22 path only
        private void ensureWrappedSoftwareKey() throws TokenStoreException {
            try {
                java.security.KeyStore keyStore =
                        java.security.KeyStore.getInstance("AndroidKeyStore");
                keyStore.load(null, null);
                if (!keyStore.containsAlias(RSA_ALIAS)) {
                    android.security.KeyPairGeneratorSpec spec =
                            new android.security.KeyPairGeneratorSpec.Builder(context)
                                    .setAlias(RSA_ALIAS)
                                    .setSubject(new javax.security.auth.x500.X500Principal(
                                            "CN=llm-hub monitor token wrap"))
                                    .build();
                    java.security.KeyPairGenerator generator =
                            java.security.KeyPairGenerator.getInstance("RSA", "AndroidKeyStore");
                    generator.initialize(spec, new java.security.SecureRandom());
                    generator.generateKeyPair();
                }
                if (!wrappedKeyFile.isFile()) {
                    java.security.KeyStore ks =
                            java.security.KeyStore.getInstance("AndroidKeyStore");
                    ks.load(null, null);
                    java.security.KeyStore.Entry entry = ks.getEntry(RSA_ALIAS, null);
                    if (!(entry instanceof java.security.KeyStore.PrivateKeyEntry)) {
                        throw new TokenStoreException("the wrap key is not available");
                    }
                    java.security.PublicKey publicKey =
                            ((java.security.KeyStore.PrivateKeyEntry) entry).getCertificate()
                                    .getPublicKey();
                    javax.crypto.KeyGenerator generator =
                            javax.crypto.KeyGenerator.getInstance("AES");
                    generator.init(KEY_LENGTH_BITS, new java.security.SecureRandom());
                    javax.crypto.SecretKey aesKey = generator.generateKey();
                    javax.crypto.Cipher cipher =
                            javax.crypto.Cipher.getInstance(RSA_TRANSFORMATION);
                    cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, publicKey);
                    byte[] wrapped = cipher.doFinal(aesKey.getEncoded());
                    writeFile(wrappedKeyFile, wrapped);
                }
            } catch (TokenStoreException e) {
                throw e;
            } catch (Exception e) {
                throw new TokenStoreException("the wrap key could not be created", e);
            }
        }

        @Override
        public byte[] encrypt(byte[] plaintext) throws TokenStoreException {
            try {
                javax.crypto.SecretKey key = activeKey();
                byte[] iv = new byte[IV_LENGTH];
                new java.security.SecureRandom().nextBytes(iv);
                javax.crypto.Cipher cipher = javax.crypto.Cipher.getInstance(TRANSFORMATION);
                cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, key,
                        new javax.crypto.spec.IvParameterSpec(iv));
                byte[] ciphertext = cipher.doFinal(plaintext);
                byte[] out = new byte[IV_LENGTH + ciphertext.length];
                System.arraycopy(iv, 0, out, 0, IV_LENGTH);
                System.arraycopy(ciphertext, 0, out, IV_LENGTH, ciphertext.length);
                return out;
            } catch (Exception e) {
                throw new TokenStoreException("the token could not be encrypted", e);
            }
        }

        @Override
        public byte[] decrypt(byte[] ivAndCiphertext) throws TokenStoreException {
            if (ivAndCiphertext.length <= IV_LENGTH) {
                throw new TokenStoreException("the sealed token is truncated");
            }
            try {
                javax.crypto.SecretKey key = activeKey();
                byte[] iv = new byte[IV_LENGTH];
                System.arraycopy(ivAndCiphertext, 0, iv, 0, IV_LENGTH);
                byte[] ciphertext = new byte[ivAndCiphertext.length - IV_LENGTH];
                System.arraycopy(ivAndCiphertext, IV_LENGTH, ciphertext, 0, ciphertext.length);
                javax.crypto.Cipher cipher = javax.crypto.Cipher.getInstance(TRANSFORMATION);
                cipher.init(javax.crypto.Cipher.DECRYPT_MODE, key,
                        new javax.crypto.spec.IvParameterSpec(iv));
                return cipher.doFinal(ciphertext);
            } catch (TokenStoreException e) {
                throw e;
            } catch (Exception e) {
                throw new TokenStoreException("the stored token could not be decrypted", e);
            }
        }

        /** The active AES key: the AndroidKeyStore key (≥ 23) or the unwrapped software key. */
        private javax.crypto.SecretKey activeKey() throws Exception {
            if (android.os.Build.VERSION.SDK_INT >= 23) {
                java.security.KeyStore keyStore =
                        java.security.KeyStore.getInstance("AndroidKeyStore");
                keyStore.load(null, null);
                java.security.Key key = keyStore.getKey(AES_ALIAS, null);
                if (!(key instanceof javax.crypto.SecretKey)) {
                    throw new TokenStoreException("the keystore AES key is not available");
                }
                return (javax.crypto.SecretKey) key;
            }
            // API 19–22: unwrap the software key with the AndroidKeyStore RSA private key.
            java.security.KeyStore keyStore =
                    java.security.KeyStore.getInstance("AndroidKeyStore");
            keyStore.load(null, null);
            java.security.KeyStore.Entry entry = keyStore.getEntry(RSA_ALIAS, null);
            if (!(entry instanceof java.security.KeyStore.PrivateKeyEntry)) {
                throw new TokenStoreException("the wrap key is not available");
            }
            if (!wrappedKeyFile.isFile()) {
                throw new TokenStoreException("the wrapped key file is missing");
            }
            byte[] wrapped = readAllBytes(wrappedKeyFile);
            javax.crypto.Cipher cipher =
                    javax.crypto.Cipher.getInstance(RSA_TRANSFORMATION);
            cipher.init(javax.crypto.Cipher.DECRYPT_MODE,
                    ((java.security.KeyStore.PrivateKeyEntry) entry).getPrivateKey());
            byte[] aesBytes = cipher.doFinal(wrapped);
            return new javax.crypto.spec.SecretKeySpec(aesBytes, "AES");
        }

        private static void writeFile(File file, byte[] data)
                throws IOException, TokenStoreException {
            FileOutputStream out = new FileOutputStream(file);
            try {
                out.write(data);
                out.flush();
            } finally {
                try {
                    out.close();
                } catch (IOException ignored) {
                    // best-effort
                }
            }
        }

        private static byte[] readAllBytes(File file) throws IOException {
            java.io.FileInputStream in = new java.io.FileInputStream(file);
            try {
                java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
                byte[] buf = new byte[4096];
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                }
                return out.toByteArray();
            } finally {
                try {
                    in.close();
                } catch (IOException ignored) {
                    // best-effort
                }
            }
        }
    }
}
