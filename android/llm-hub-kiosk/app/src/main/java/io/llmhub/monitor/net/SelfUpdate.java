package io.llmhub.monitor.net;

import java.io.InputStream;
import java.security.MessageDigest;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The self-update flow (§13.8; plan §17.12 step 9): manifest fetch,
 * sha256 verification, signing-certificate equality check, download over
 * the pinned TLS of the active profile.
 *
 * <p>The flow: GET /api/monitor/version (the manifest) → GET
 * /api/monitor/apk (the APK body, over the profile TLS — pinned CA for
 * DIRECT, system trust for RELAY, §13.5) → verify size + sha256 against
 * the manifest → verify the APK signing certificate equals the installed
 * app's. Installation itself runs through the shell helper process
 * (install intents, batch 4C); this class never installs.</p>
 *
 * <p>The verification core (manifest parsing, sha256, size, certificate
 * equality) is pure JVM and tested; the PackageManager-based signature
 * extraction sits below the Android-only marker.</p>
 */
public final class SelfUpdate {

    /** Raised for every self-update failure; the message never carries a secret. */
    public static class UpdateException extends Exception {
        public UpdateException(String message) {
            super(message);
        }

        public UpdateException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** The manifest of GET /api/monitor/version (docs/API.md). */
    public static final class Manifest {
        public final int versionCode;
        public final String versionName;
        /** Lowercase hex, 64 characters. */
        public final String sha256;
        public final long sizeBytes;

        Manifest(int versionCode, String versionName, String sha256, long sizeBytes) {
            this.versionCode = versionCode;
            this.versionName = versionName;
            this.sha256 = sha256;
            this.sizeBytes = sizeBytes;
        }
    }

    /** Seam: the signing-certificate check against the installed app. */
    public interface SignatureChecker {
        /** True when the candidate APK's signing certificate equals the installed app's. */
        boolean matchesInstalledApp(byte[] apkBytes) throws UpdateException;
    }

    private SelfUpdate() {
    }

    // ---- manifest -----------------------------------------------------------

    /**
     * Parse and validate the manifest of docs/API.md.
     *
     * @throws UpdateException when a field is missing or malformed
     */
    public static Manifest parseManifest(String json) throws UpdateException {
        JSONObject o;
        try {
            o = new JSONObject(json);
        } catch (JSONException e) {
            throw new UpdateException("the version manifest is not a JSON object");
        }
        int versionCode;
        try {
            versionCode = o.getInt("version_code");
        } catch (JSONException e) {
            throw new UpdateException("manifest version_code is missing or not an integer");
        }
        if (versionCode <= 0) {
            throw new UpdateException("manifest version_code must be positive");
        }
        String versionName;
        try {
            versionName = o.getString("version_name");
        } catch (JSONException e) {
            throw new UpdateException("manifest version_name is missing");
        }
        if (versionName.isEmpty()) {
            throw new UpdateException("manifest version_name is empty");
        }
        String sha256;
        try {
            sha256 = o.getString("sha256");
        } catch (JSONException e) {
            throw new UpdateException("manifest sha256 is missing");
        }
        sha256 = sha256.toLowerCase(java.util.Locale.ROOT);
        if (sha256.length() != 64 || !isHex(sha256)) {
            throw new UpdateException("manifest sha256 is not 64 hex characters");
        }
        long sizeBytes;
        try {
            sizeBytes = o.getLong("size_bytes");
        } catch (JSONException e) {
            throw new UpdateException("manifest size_bytes is missing or not an integer");
        }
        if (sizeBytes <= 0) {
            throw new UpdateException("manifest size_bytes must be positive");
        }
        return new Manifest(versionCode, versionName, sha256, sizeBytes);
    }

    private static boolean isHex(String s) {
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (!((ch >= '0' && ch <= '9') || (ch >= 'a' && ch <= 'f'))) {
                return false;
            }
        }
        return true;
    }

    // ---- verification (§13.8) ------------------------------------------------

    /** The sha256 of the bytes, lowercase hex. */
    public static String sha256Hex(byte[] data) throws UpdateException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(data);
            StringBuilder sb = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16));
                sb.append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new UpdateException("SHA-256 is unavailable");
        }
    }

    /**
     * Verify a downloaded APK against the manifest: the size and the
     * sha256 must both match (§13.8: install only when both match).
     */
    public static void verifyDownload(byte[] apkBytes, Manifest manifest) throws UpdateException {
        if (apkBytes == null) {
            throw new UpdateException("the downloaded APK is empty");
        }
        if (apkBytes.length != manifest.sizeBytes) {
            throw new UpdateException("the downloaded APK size " + apkBytes.length
                    + " does not match the manifest size " + manifest.sizeBytes);
        }
        String actual = sha256Hex(apkBytes);
        if (!actual.equals(manifest.sha256)) {
            throw new UpdateException("the downloaded APK sha256 does not match the manifest");
        }
    }

    /** Signing-certificate equality: constant-time comparison of the DER encodings. */
    public static boolean certificatesEqual(byte[] a, byte[] b) {
        if (a == null || b == null) {
            return false;
        }
        return MessageDigest.isEqual(a, b);
    }

    // ---- the flow -------------------------------------------------------------

    /**
     * Download the APK over the pinned TLS of the given profile and verify
     * it: manifest → body → size + sha256 → signing certificate. The
     * caller decides what to do with the verified bytes — the install
     * intent runs in the shell helper process (batch 4C).
     *
     * @param checker the signing-certificate check; null skips it (tests)
     */
    public static byte[] downloadAndVerify(ApiClient client, ApiClient.ProfileKind profile,
                                           SignatureChecker checker) throws Exception {
        String manifestJson = client.getVersionManifest(profile);
        Manifest manifest = parseManifest(manifestJson);
        byte[] apk = readCapped(client.openApkStream(profile), manifest.sizeBytes);
        verifyDownload(apk, manifest);
        if (checker != null && !checker.matchesInstalledApp(apk)) {
            throw new UpdateException("the APK signing certificate does not equal the "
                    + "installed app's certificate (§13.8)");
        }
        return apk;
    }

    /** Read the stream, failing when more than {@code limit} bytes arrive. */
    static byte[] readCapped(InputStream in, long limit) throws Exception {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) {
            if (out.size() + n > limit) {
                throw new UpdateException("the APK stream exceeds the manifest size");
            }
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    // ==== Android-only below this line: the installed-signature check (§13.8) ====

    /**
     * The production {@link SignatureChecker}: parses the candidate APK
     * with PackageManager.getPackageArchiveInfo and compares its signing
     * certificate with the installed app's. The API-level branches keep
     * the lint NewApi gate clean at minSdk 19. Device verification
     * happens with batch 5B.
     */
    public static final class InstalledSignatureChecker implements SignatureChecker {

        private final android.content.Context context;
        private final java.io.File cacheDir;

        public InstalledSignatureChecker(android.content.Context context) {
            if (context == null) {
                throw new IllegalArgumentException("context must not be null");
            }
            this.context = context.getApplicationContext();
            this.cacheDir = context.getCacheDir();
        }

        @Override
        public boolean matchesInstalledApp(byte[] apkBytes) throws UpdateException {
            if (apkBytes == null || apkBytes.length == 0) {
                throw new UpdateException("the candidate APK is empty");
            }
            java.io.File candidate = new java.io.File(cacheDir, "update-candidate.apk");
            java.io.FileOutputStream out = null;
            try {
                out = new java.io.FileOutputStream(candidate);
                out.write(apkBytes);
                out.flush();
            } catch (java.io.IOException e) {
                throw new UpdateException("the candidate APK could not be staged", e);
            } finally {
                if (out != null) {
                    try {
                        out.close();
                    } catch (java.io.IOException ignored) {
                        // best-effort
                    }
                }
            }
            try {
                byte[] candidateCert = signingCertificateOf(candidate);
                byte[] installedCert = signingCertificateOfInstalled();
                return certificatesEqual(candidateCert, installedCert);
            } finally {
                candidate.delete();
            }
        }

        @SuppressWarnings("deprecation") // GET_SIGNATURES: the API < 28 path
        private byte[] signingCertificateOf(java.io.File apk) throws UpdateException {
            android.content.pm.PackageInfo info;
            if (android.os.Build.VERSION.SDK_INT >= 28) {
                info = context.getPackageManager().getPackageArchiveInfo(apk.getAbsolutePath(),
                        android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES);
            } else {
                info = context.getPackageManager().getPackageArchiveInfo(apk.getAbsolutePath(),
                        android.content.pm.PackageManager.GET_SIGNATURES);
            }
            if (info == null) {
                throw new UpdateException("the candidate APK could not be parsed");
            }
            return certificateBytes(info);
        }

        @SuppressWarnings("deprecation") // GET_SIGNATURES: the API < 28 path
        private byte[] signingCertificateOfInstalled() throws UpdateException {
            android.content.pm.PackageInfo info;
            try {
                if (android.os.Build.VERSION.SDK_INT >= 28) {
                    info = context.getPackageManager().getPackageInfo(context.getPackageName(),
                            android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES);
                } else {
                    info = context.getPackageManager().getPackageInfo(context.getPackageName(),
                            android.content.pm.PackageManager.GET_SIGNATURES);
                }
            } catch (android.content.pm.PackageManager.NameNotFoundException e) {
                throw new UpdateException("the installed package info is unavailable", e);
            }
            return certificateBytes(info);
        }

        @SuppressWarnings("deprecation") // PackageInfo.signatures: API < 28 path
        private static byte[] certificateBytes(android.content.pm.PackageInfo info)
                throws UpdateException {
            if (android.os.Build.VERSION.SDK_INT >= 28
                    && info.signingInfo != null
                    && info.signingInfo.getApkContentsSigners() != null
                    && info.signingInfo.getApkContentsSigners().length > 0) {
                return info.signingInfo.getApkContentsSigners()[0].toByteArray();
            }
            if (info.signatures != null && info.signatures.length > 0) {
                return info.signatures[0].toByteArray();
            }
            throw new UpdateException("the APK carries no signing certificate");
        }
    }
}
