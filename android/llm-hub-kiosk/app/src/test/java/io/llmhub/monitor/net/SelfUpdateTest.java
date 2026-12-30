package io.llmhub.monitor.net;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import org.junit.Test;

/**
 * SelfUpdate: manifest parsing, sha256 verification, size check,
 * certificate equality and the capped stream reader (§13.8; plan §17.12
 * step 9/10).
 */
public class SelfUpdateTest {

    /** The docs/API.md GET /api/monitor/version example, verbatim. */
    static final String MANIFEST_JSON = ""
            + "{\n"
            + "  \"version_code\": 3,\n"
            + "  \"version_name\": \"1.2.0\",\n"
            + "  \"sha256\": \"e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855\",\n"
            + "  \"size_bytes\": 2048000\n"
            + "}";

    @Test
    public void parseManifestMatchesDocsExample() throws Exception {
        SelfUpdate.Manifest m = SelfUpdate.parseManifest(MANIFEST_JSON);
        assertEquals(3, m.versionCode);
        assertEquals("1.2.0", m.versionName);
        assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
                m.sha256);
        assertEquals(2048000L, m.sizeBytes);
    }

    @Test
    public void parseManifestUppercaseHashIsNormalized() throws Exception {
        String upper = MANIFEST_JSON.replace(
                "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
                "E3B0C44298FC1C149AFBF4C8996FB92427AE41E4649B934CA495991B7852B855");
        SelfUpdate.Manifest m = SelfUpdate.parseManifest(upper);
        assertTrue(m.sha256.matches("[0-9a-f]{64}"));
    }

    @Test
    public void parseManifestRejectsMalformedBodies() {
        String[] bad = {
            "[]",
            "{\"version_name\":\"1.0\",\"sha256\":\""
                    + "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855\","
                    + "\"size_bytes\":1}",
            "{\"version_code\":0,\"version_name\":\"1.0\",\"sha256\":\""
                    + "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855\","
                    + "\"size_bytes\":1}",
            "{\"version_code\":1,\"version_name\":\"\",\"sha256\":\""
                    + "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855\","
                    + "\"size_bytes\":1}",
            "{\"version_code\":1,\"version_name\":\"1.0\",\"sha256\":\"abc\","
                    + "\"size_bytes\":1}",
            "{\"version_code\":1,\"version_name\":\"1.0\",\"sha256\":\""
                    + "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855\","
                    + "\"size_bytes\":0}",
        };
        for (String json : bad) {
            try {
                SelfUpdate.parseManifest(json);
                fail("malformed manifest must fail: " + json);
            } catch (SelfUpdate.UpdateException expected) {
                // expected
            }
        }
    }

    @Test
    public void sha256HexKnownVector() throws Exception {
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                SelfUpdate.sha256Hex("abc".getBytes(StandardCharsets.US_ASCII)));
        assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
                SelfUpdate.sha256Hex(new byte[0]));
    }

    @Test
    public void verifyDownloadChecksSizeAndHash() throws Exception {
        byte[] apk = "fake apk bytes".getBytes(StandardCharsets.US_ASCII);
        String hash = SelfUpdate.sha256Hex(apk);
        String manifestJson = "{\"version_code\":1,\"version_name\":\"1.0\","
                + "\"sha256\":\"" + hash + "\",\"size_bytes\":" + apk.length + "}";
        SelfUpdate.Manifest m = SelfUpdate.parseManifest(manifestJson);
        SelfUpdate.verifyDownload(apk, m); // matches

        try {
            SelfUpdate.verifyDownload("other bytes".getBytes(StandardCharsets.US_ASCII), m);
            fail("a different body must fail");
        } catch (SelfUpdate.UpdateException expected) {
            assertTrue(expected.getMessage().contains("size")
                    || expected.getMessage().contains("sha256"));
        }

        byte[] sameSizeDifferent = "fake apk bytez".getBytes(StandardCharsets.US_ASCII);
        try {
            SelfUpdate.verifyDownload(sameSizeDifferent, m);
            fail("a same-size different hash must fail");
        } catch (SelfUpdate.UpdateException expected) {
            assertTrue(expected.getMessage().contains("sha256"));
        }

        try {
            SelfUpdate.verifyDownload(null, m);
            fail("null body must fail");
        } catch (SelfUpdate.UpdateException expected) {
            // expected
        }
    }

    @Test
    public void certificatesEqualComparesBytes() {
        byte[] a = {1, 2, 3};
        byte[] b = {1, 2, 3};
        byte[] c = {1, 2, 4};
        assertTrue(SelfUpdate.certificatesEqual(a, b));
        assertFalse(SelfUpdate.certificatesEqual(a, c));
        assertFalse(SelfUpdate.certificatesEqual(a, null));
        assertFalse(SelfUpdate.certificatesEqual(null, a));
    }

    @Test
    public void readCappedRejectsOversizedStream() throws Exception {
        byte[] data = new byte[32];
        assertTrue(SelfUpdate.readCapped(new ByteArrayInputStream(data), 32).length == 32);
        assertTrue(SelfUpdate.readCapped(new ByteArrayInputStream(data), 33).length == 32);
        try {
            SelfUpdate.readCapped(new ByteArrayInputStream(data), 31);
            fail("a stream larger than the cap must fail");
        } catch (SelfUpdate.UpdateException expected) {
            assertTrue(expected.getMessage().contains("exceeds"));
        }
    }
}
