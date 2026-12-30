package org.rigweb.kiosk.net;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.json.JSONException;
import org.junit.Test;

import java.io.IOException;
import java.io.InputStream;

/**
 * JVM unit tests for the incremental history parser (E-5 phase 2).
 *
 * The seam is the InputStream itself: {@link ChunkStream} hands out at
 * most N bytes per read(), so every fixture can be re-parsed at arbitrary
 * chunk splits — including splits inside multibyte UTF-8 sequences. The
 * oracle is {@link SnapshotParser#parseHistory(String)} (the phase 1
 * whole-body path): parity rule is (both accept with identical rings and
 * char counts) OR (both reject with JSONException). Reject message texts
 * differ by design (org.json carries source positions); the error-VALUE
 * path ({"error": ...}) carries identical server texts on both sides and
 * is asserted as such below.
 *
 * Cap discipline (acceptance E-5p2 rec. 2): the mid-stream abort test
 * proves the parser stops reading near the cap instead of accumulating
 * the body, and the boundary tests pin the phase 1 acceptance rule — a
 * body of exactly maxChars is fine, one char more is refused.
 */
public class HistoryStreamParserTest {

    private static final double EPS = 1e-9;
    /** The production history cap (RigClient.MAX_BODY_CHARS_HISTORY). */
    private static final int CAP = 8 * 1024 * 1024;
    private static final int[] CHUNKS =
            {1, 2, 3, 7, 63, 64, 255, 4095, 65536, 1 << 20};

    // ------------------------------------------------------------- fixtures

    /** Rich point: multibyte UTF-8 (Cyrillic + 4-byte emoji), escaped
     *  quotes/braces/backslash inside strings, nested blocks, rates means,
     *  junk in sensor arrays, and an extra root key with nested data. */
    private static final String RICH = "{"
            + "\"points\": ["
            + "  {\"ts\": 1734690000.0,"
            + "   \"cpu\": {\"load1\": 0.5, \"load5\": 0.4, \"load15\": 0.3,"
            + "     \"temp_c\": 55.0, \"cores_pct\": [12.5, 8.0, \"junk\", null]},"
            + "   \"gpus\": ["
            + "     {\"idx\": 0, \"name\": \"Видеокарта \\\"A\\\" {braces} \\\\ back\","
            + "      \"util_pct\": 55.0, \"mem_used_mib\": 16000,"
            + "      \"mem_total_mib\": 32768, \"temp_c\": 65.0,"
            + "      \"power_w\": 180.0, \"power_limit\": 300,"
            + "      \"pcie_rx_mib_s\": 100.0, \"pcie_tx_mib_s\": 50.0},"
            + "     {\"idx\": 1, \"util_pct\": 48.0, \"temp_c\": 62.0,"
            + "      \"pcie_rx_mib_s\": 10.0, \"emoji\": \"\ud83d\ude00 tail \\\"\"}"
            + "   ],"
            + "   \"mem\": {\"used_gib\": 8.0, \"avail_gib\": 4.0,"
            + "     \"total_gib\": 16.0, \"hugepages_mib\": 2048.0},"
            + "   \"disk\": {\"read_mib_s\": 1.5, \"write_mib_s\": 2.5, \"io_pct\": 3.0},"
            + "   \"net\": {\"rx_mib_s\": 10.0, \"tx_mib_s\": 20.0},"
            + "   \"strata\": {\"engine\": {\"up\": true},"
            + "     \"monitor\": {\"engine_devs\": [0, 1],"
            + "       \"rates\": {\"answer_tok_s\": 30.0, \"prefill_tok_s\": 200.0,"
            + "         \"answer_mean_30s\": 12.5, \"pcie_mean_30s\": 3.5}}}},"
            + "  {\"ts\": 1734690060.0, \"cpu\": {\"load1\": 1.5}, \"gpus\": [],"
            + "   \"mem\": null, \"disk\": {\"io_pct\": 0},"
            + "   \"strata\": {\"monitor\": null}}"
            + " ],"
            + " \"extra\": {\"nested\": [1, 2, {\"deep\": \"value\"}]}}";

    private static final String EMPTY_ARRAY = "{\"points\": []}";
    private static final String MISSING_POINTS = "{\"build\": \"x\"}";
    private static final String POINTS_OBJECT = "{\"points\": {\"a\": 1}}";
    private static final String POINTS_NULL = "{\"points\": null}";
    private static final String MIXED_ELEMENTS =
            "{\"points\": [{\"ts\": 1.0}, 42, \"str\", null, [1, 2],"
            + " {\"ts\": 2.0}, true, {}, {\"ts\": 3.0, \"cpu\": null}]}";
    private static final String ERROR_TEXT = "{\"error\": \"boom\"}";
    private static final String ERROR_NULL =
            "{\"error\": null, \"points\": [{\"ts\": 5.0}]}";
    private static final String ERROR_NUMBER = "{\"error\": 42}";
    private static final String ERROR_AFTER_POINTS =
            "{\"points\": [{\"ts\": 1.0}], \"error\": \"late\"}";
    private static final String ERROR_OBJECT = "{\"error\": {\"msg\": \"deep\"}}";
    // org.json rejects duplicate keys, so these are reject-parity cases.
    private static final String DUP_ERROR_NULL =
            "{\"error\": \"first\", \"error\": null, \"points\": [{\"ts\": 1.0}]}";
    private static final String DUP_ERROR_SET =
            "{\"error\": null, \"error\": \"x\"}";
    private static final String DUP_POINTS =
            "{\"points\": [{\"ts\": 1.0}], \"points\": [{\"ts\": 2.0}, {\"ts\": 3.0}]}";
    private static final String DUP_KEY_IN_POINT =
            "{\"points\": [{\"ts\": 1.0, \"ts\": 2.0}]}";
    private static final String TRAILING_GARBAGE =
            "{\"points\": [{\"ts\": 1.0}]} trailing junk";
    private static final String TRAILING_COMMA = "{\"points\": [1, ]}";
    private static final String TRUNCATED_OBJECT = "{\"points\": [{\"ts\": 1.0}";
    private static final String TRUNCATED_STRING =
            "{\"points\": [{\"ts\": 1.0, \"name\": \"abc}";
    private static final String EMPTY_BODY = "";
    private static final String WS_ONLY = "   ";
    private static final String ROOT_ARRAY = "[1, 2]";
    private static final String SCALAR_ROOT = "42";
    private static final String NO_COLON = "{\"points\" []}";
    private static final String EMPTY_VALUE = "{\"points\":,}";
    private static final String MISSING_COMMA =
            "{\"points\": [{\"ts\": 1.0} {\"ts\": 2.0}]}";
    private static final String ESCAPED_KEY_I =
            "{\"po\\u0069nts\": [{\"ts\": 1.0}]}";
    private static final String ESCAPED_KEY_P =
            "{\"\\u0070oints\": [{\"ts\": 2.0}]}";
    private static final String ILLEGAL_ESCAPE = "{\"po\\qints\": [1]}";

    /** Every fixture the identity sweep runs through. */
    private static final String[] ALL_FIXTURES = {
        RICH, EMPTY_ARRAY, MISSING_POINTS, POINTS_OBJECT, POINTS_NULL,
        MIXED_ELEMENTS, ERROR_TEXT, ERROR_NULL, ERROR_NUMBER,
        ERROR_AFTER_POINTS, ERROR_OBJECT, DUP_ERROR_NULL, DUP_ERROR_SET,
        DUP_POINTS, DUP_KEY_IN_POINT, TRAILING_GARBAGE, TRAILING_COMMA,
        TRUNCATED_OBJECT, TRUNCATED_STRING, EMPTY_BODY, WS_ONLY, ROOT_ARRAY,
        SCALAR_ROOT, NO_COLON, EMPTY_VALUE, MISSING_COMMA, ESCAPED_KEY_I,
        ESCAPED_KEY_P, ILLEGAL_ESCAPE,
    };

    // ---------------------------------------------------------- identity tests

    /**
     * The core requirement: every fixture re-parsed at every chunk size
     * gives exactly the phase 1 whole-parse outcome — same ring field by
     * field (NaN-aware), same accept/reject decision, same consumed char
     * count. Chunk sizes include 1..7 (splitting every multibyte UTF-8
     * sequence) and boundaries around the 64 KiB read window.
     */
    @Test
    public void chunkSplitsAreIdenticalToWholeParse() throws Exception {
        for (String body : ALL_FIXTURES) {
            String whole;
            try {
                whole = "OK:" + dumpAll(SnapshotParser.parseHistory(body));
            } catch (JSONException expected) {
                whole = "JE";
            }
            for (int chunk : CHUNKS) {
                String streamed;
                try {
                    HistoryStreamParser.Result r =
                            HistoryStreamParser.parse(stream(body, chunk), CAP);
                    streamed = "OK:" + dumpAll(r.points);
                    assertEquals("consumed chars must count the whole body",
                            body.length(), r.chars);
                } catch (JSONException expected) {
                    // Parity is at the decision level: both sides reject.
                    // (Message texts differ by design.)
                    streamed = "JE";
                }
                assertEquals("fixture diverged at chunk size " + chunk
                        + ":\n  whole:    " + whole
                        + "\n  streamed: " + streamed,
                        whole, streamed);
            }
        }
    }

    /**
     * "Any chunk size": sweep every size 1..128 through the multibyte
     * fixture — each size splits the Cyrillic/emoji sequences at least
     * once, so the decoder carry-over is exercised at every offset.
     */
    @Test
    public void chunkSizeSweep() throws Exception {
        String whole = dumpAll(SnapshotParser.parseHistory(RICH));
        for (int chunk = 1; chunk <= 128; chunk++) {
            HistoryStreamParser.Result r =
                    HistoryStreamParser.parse(stream(RICH, chunk), CAP);
            assertEquals("chunk size " + chunk, whole, dumpAll(r.points));
        }
    }

    // ------------------------------------------------------ semantics tests

    /**
     * Golden values for the rich fixture, pinned independently of the
     * oracle: the streamed ring must carry exactly the phase 1 contract
     * semantics (kiosk projection, NaN gaps, rx+tx PCIe sum, rates means).
     */
    @Test
    public void goldenRichPoint() throws Exception {
        HistoryPoint[] p = HistoryStreamParser
                .parse(stream(RICH, 64), CAP).points;
        assertEquals(2, p.length);

        HistoryPoint h = p[0];
        assertEquals(1734690000.0, h.ts, EPS);
        assertEquals(0.5, h.cpuLoad1, EPS);
        assertEquals(0.4, h.cpuLoad5, EPS);
        assertEquals(0.3, h.cpuLoad15, EPS);
        assertEquals(55.0, h.cpuTemp, EPS);
        // junk in cores_pct is a NaN gap, never a shift
        assertArrayEquals(new float[]{12.5f, 8.0f, Float.NaN, Float.NaN},
                h.coresPct, 1e-6f);
        // per-GPU series aligned by index; entry 1 has rx only -> PCIe gap
        assertArrayEquals(new double[]{55.0, 48.0}, h.gpuUtil, EPS);
        assertArrayEquals(new double[]{65.0, 62.0}, h.gpuTemp, EPS);
        assertArrayEquals(new double[]{150.0, Double.NaN}, h.gpuPcie, EPS);
        assertArrayEquals(new int[]{0, 1}, h.gpuIdx);
        // strata.monitor.rates carries the 30 s means + throughputs
        assertEquals(30.0, h.ansTokS, EPS);
        assertEquals(200.0, h.prefillTokS, EPS);
        assertEquals(12.5, h.answerMean30s, EPS);
        assertEquals(3.5, h.pcieMean30s, EPS);
        assertTrue(h.engineUp);
        assertTrue(h.hasMonitor);
        assertArrayEquals(new int[]{0, 1}, h.engineDevs);
        assertEquals(8.0, h.memUsedGiB, EPS);
        assertEquals(4.0, h.memAvailGiB, EPS);
        assertEquals(16.0, h.memTotalGiB, EPS);
        assertEquals(2048.0, h.memHugepagesMib, EPS);
        assertEquals(1.5, h.diskReadMibS, EPS);
        assertEquals(2.5, h.diskWriteMibS, EPS);
        assertEquals(3.0, h.diskIoPct, EPS);
        assertEquals(10.0, h.netRxMiBs, EPS);
        assertEquals(20.0, h.netTxMiB, EPS);

        // second point: sparse — null blocks are gaps, no engine/monitor
        HistoryPoint h2 = p[1];
        assertEquals(1734690060.0, h2.ts, EPS);
        assertEquals(1.5, h2.cpuLoad1, EPS);
        assertTrue(Double.isNaN(h2.cpuLoad5));
        assertTrue(Double.isNaN(h2.memUsedGiB));
        assertTrue(Double.isNaN(h2.diskWriteMibS));
        assertEquals(0.0, h2.diskIoPct, EPS);
        assertEquals(0, h2.gpuUtil.length);
        assertTrue(!h2.engineUp);
        assertTrue(!h2.hasMonitor);
        assertEquals(0, h2.engineDevs.length);
    }

    /** Missing / null / non-array "points" all yield the empty ring. */
    @Test
    public void emptyRings() throws Exception {
        assertEquals(0, ring(EMPTY_ARRAY).length);
        assertEquals(0, ring(MISSING_POINTS).length);
        assertEquals(0, ring(POINTS_OBJECT).length);
        assertEquals(0, ring(POINTS_NULL).length);
    }

    /** Non-object array elements become the empty point (phase 1's
     *  optJSONObject(i) == null fallback), positions preserved. */
    @Test
    public void mixedElementsBecomeEmptyPoints() throws Exception {
        HistoryPoint[] p = ring(MIXED_ELEMENTS);
        assertEquals(9, p.length);
        assertEquals(1.0, p[0].ts, EPS);
        assertTrue(isEmptyPoint(p[1]));
        assertTrue(isEmptyPoint(p[2]));
        assertTrue(isEmptyPoint(p[3]));
        assertTrue(isEmptyPoint(p[4]));
        assertEquals(2.0, p[5].ts, EPS);
        assertTrue(isEmptyPoint(p[6]));
        assertTrue(isEmptyPoint(p[7]));
        assertEquals(3.0, p[8].ts, EPS);
    }

    /** A non-null "error" rejects with the decoded server text — the one
     *  error message that reaches the UI, identical to phase 1. */
    @Test
    public void errorObjectRejectsWithServerText() throws Exception {
        assertRejects(ERROR_TEXT, "boom");
        assertRejects(ERROR_NUMBER, "42");
        assertRejects(ERROR_AFTER_POINTS, "late");
        // an error value that is a container: rejected, text is whatever
        // org.json stringifies it to (version-stable assertion skipped)
        try {
            HistoryStreamParser.parse(stream(ERROR_OBJECT, 1 << 20), CAP);
            fail("error object must reject");
        } catch (JSONException expected) {
            // ok
        }
    }

    /** A JSON-null "error" is NOT an error (phase 1: isNull check). */
    @Test
    public void errorNullDoesNotReject() throws Exception {
        HistoryPoint[] p = ring(ERROR_NULL);
        assertEquals(1, p.length);
        assertEquals(5.0, p[0].ts, EPS);
    }

    /** Duplicate keys reject like org.json does (root level and inside
     *  point objects alike). */
    @Test
    public void duplicateKeysRejected() throws Exception {
        assertRejectsType(DUP_ERROR_NULL);
        assertRejectsType(DUP_ERROR_SET);
        assertRejectsType(DUP_POINTS);
        assertRejectsType(DUP_KEY_IN_POINT);
    }

    /** Truncation anywhere rejects. */
    @Test
    public void truncatedBodiesRejected() throws Exception {
        assertRejectsType(TRUNCATED_OBJECT);
        assertRejectsType(TRUNCATED_STRING);
        assertRejectsType(EMPTY_BODY);
        assertRejectsType(WS_ONLY);
    }

    /** Structural garbage rejects (same decisions as phase 1; the exact
     *  org.json message texts are not part of the contract). */
    @Test
    public void structuralGarbageRejected() throws Exception {
        assertRejectsType(ROOT_ARRAY);
        assertRejectsType(SCALAR_ROOT);
        assertRejectsType(NO_COLON);
        assertRejectsType(EMPTY_VALUE);
        assertRejectsType(MISSING_COMMA);
        assertRejectsType(ILLEGAL_ESCAPE);
    }

    /** Trailing data after the root object is ignored — org.json's
     *  JSONObject(String) accepts it too (verified against the test
     *  dependency), and the server emits exactly one document. */
    @Test
    public void trailingDataIgnored() throws Exception {
        HistoryPoint[] p = ring(TRAILING_GARBAGE);
        assertEquals(1, p.length);
        assertEquals(1.0, p[0].ts, EPS);
        // a trailing comma inside the array also parses (org.json parity),
        // yielding the one non-object element as the empty point
        assertEquals(1, ring(TRAILING_COMMA).length);
    }

    /** Unicode escapes in root keys decode like org.json's map does. */
    @Test
    public void escapedKeysRecognized() throws Exception {
        assertEquals(1.0, ring(ESCAPED_KEY_I)[0].ts, EPS);
        assertEquals(2.0, ring(ESCAPED_KEY_P)[0].ts, EPS);
    }

    // ----------------------------------------------------------- cap tests

    /**
     * Mid-stream cap exceedance: the parser aborts with the phase 1
     * IOException text near the cap and STOPS READING — it never pulls
     * the rest of the body (the counting stream proves it: at most one
     * read window past the cap was handed out of a much longer body).
     */
    @Test
    public void capAbortMidStream() throws Exception {
        StringBuilder sb = new StringBuilder("{\"points\":[");
        for (int i = 0; i < 400; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append("{\"ts\":").append(i)
              .append(".0,\"cpu\":{\"load1\":0.5}}");
        }
        sb.append("]}");
        String body = sb.toString();
        ChunkStream cs = new ChunkStream(body.getBytes("UTF-8"), 64);
        try {
            HistoryStreamParser.parse(cs, 1000);
            fail("cap exceedance must abort");
        } catch (IOException expected) {
            assertEquals("response body exceeds 1000 chars",
                    expected.getMessage());
        }
        assertTrue("parser must stop reading near the cap, handed="
                + cs.handed, cs.handed < body.length());
        assertTrue("at most one read window past the cap, handed="
                + cs.handed, cs.handed <= 1000 + 64);
    }

    /** Phase 1 acceptance boundary: a body of exactly maxChars is fine;
     *  one char more is refused. (Trailing whitespace counts toward the
     *  cap and is otherwise ignored after the root close.) */
    @Test
    public void capBoundaryIsExactlyMaxChars() throws Exception {
        String base = "{\"points\": [{\"ts\": 1.0}]}";
        HistoryStreamParser.Result r = HistoryStreamParser.parse(
                stream(base + spaces(1000 - base.length()), 64), 1000);
        assertEquals(1000, r.chars);
        assertEquals(1, r.points.length);
        try {
            HistoryStreamParser.parse(stream(base + " ", 64), base.length());
            fail("one char over the cap must abort");
        } catch (IOException expected) {
            assertEquals("response body exceeds " + base.length() + " chars",
                    expected.getMessage());
        }
    }

    // --------------------------------------------------------- UTF-8 tests

    /**
     * Phase 1 parity on malformed UTF-8: readStream's InputStreamReader
     * defaulted to REPLACE — garbage became U+FFFD characters instead of
     * failing. The streamed decoder uses the same policy, so an invalid
     * sequence in the trailing-garbage region parses (the replacement
     * char is ignored after the root close), and a truncated sequence as
     * the whole body rejects as a JSONException (the replacement char is
     * not '{').
     */
    @Test
    public void malformedUtf8ReplacedLikePhase1() throws Exception {
        byte[] bad = "{\"points\": []}".getBytes("UTF-8");
        byte[] bad2 = new byte[bad.length + 2];
        System.arraycopy(bad, 0, bad2, 0, bad.length);
        bad2[bad.length] = (byte) 0xC3;
        bad2[bad.length + 1] = (byte) 0x28;   // invalid continuation
        HistoryStreamParser.Result r = HistoryStreamParser.parse(
                new ChunkStream(bad2, 1 << 20), CAP);
        assertEquals(0, r.points.length);

        byte[] emoji = "\ud83d\ude00".getBytes("UTF-8");   // 4 bytes
        byte[] trunc = new byte[emoji.length - 1];
        System.arraycopy(emoji, 0, trunc, 0, trunc.length);
        try {
            HistoryStreamParser.parse(new ChunkStream(trunc, 1), CAP);
            fail("truncated sequence without a root must reject");
        } catch (JSONException expected) {
            // ok
        }
    }

    // ------------------------------------------------------------- helpers

    /** An InputStream handing out at most {@code chunk} bytes per read —
     *  the chunk-split seam; {@code handed} counts the bytes actually
     *  pulled from the stream (the cap-abort proof). */
    private static final class ChunkStream extends InputStream {
        private final byte[] data;
        private final int chunk;
        private int pos;
        long handed;

        ChunkStream(byte[] data, int chunk) {
            this.data = data;
            this.chunk = chunk;
        }

        @Override
        public int read() {
            if (pos >= data.length) {
                return -1;
            }
            return data[pos++] & 0xff;
        }

        @Override
        public int read(byte[] buf, int off, int len) {
            if (pos >= data.length) {
                return -1;
            }
            int n = Math.min(Math.min(len, chunk), data.length - pos);
            System.arraycopy(data, pos, buf, off, n);
            pos += n;
            handed += n;
            return n;
        }
    }

    private static ChunkStream stream(String body, int chunk)
            throws IOException {
        return new ChunkStream(body.getBytes("UTF-8"), chunk);
    }

    private static HistoryPoint[] ring(String body) throws Exception {
        return HistoryStreamParser.parse(stream(body, 1 << 20), CAP).points;
    }

    private static void assertRejects(String body, String message) {
        try {
            HistoryStreamParser.parse(stream(body, 1 << 20), CAP);
            fail("must reject: " + body);
        } catch (JSONException e) {
            assertEquals(message, e.getMessage());
        } catch (IOException e) {
            fail("must be a JSONException, not: " + e);
        }
    }

    private static void assertRejectsType(String body) {
        try {
            HistoryStreamParser.parse(stream(body, 1 << 20), CAP);
            fail("must reject: " + body);
        } catch (JSONException expected) {
            // ok
        } catch (IOException e) {
            fail("must be a JSONException, not: " + e);
        }
    }

    private static String spaces(int n) {
        StringBuilder sb = new StringBuilder(n);
        for (int i = 0; i < n; i++) {
            sb.append(' ');
        }
        return sb.toString();
    }

    /** The empty-point shape of phase 1's emptyHistoryPoint(). */
    private static boolean isEmptyPoint(HistoryPoint p) {
        return p.ts == 0.0
                && Double.isNaN(p.cpuLoad1) && Double.isNaN(p.cpuLoad5)
                && Double.isNaN(p.cpuLoad15) && Double.isNaN(p.cpuTemp)
                && p.coresPct.length == 0 && p.gpuUtil.length == 0
                && p.gpuTemp.length == 0 && p.gpuPcie.length == 0
                && p.gpuIdx.length == 0 && p.engineDevs.length == 0
                && Double.isNaN(p.ansTokS) && Double.isNaN(p.prefillTokS)
                && Double.isNaN(p.answerMean30s)
                && Double.isNaN(p.pcieMean30s)
                && !p.engineUp && !p.hasMonitor
                && Double.isNaN(p.memUsedGiB)
                && Double.isNaN(p.memAvailGiB)
                && Double.isNaN(p.memTotalGiB)
                && Double.isNaN(p.memHugepagesMib)
                && Double.isNaN(p.diskReadMibS)
                && Double.isNaN(p.diskWriteMibS)
                && Double.isNaN(p.diskIoPct)
                && Double.isNaN(p.netRxMiBs) && Double.isNaN(p.netTxMiB);
    }

    /** Full field dump of a ring: the identity oracle (HistoryPoint has
     *  no equals(); NaN renders as "NaN" and compares equal as text). */
    private static String dumpAll(HistoryPoint[] ps) {
        StringBuilder sb = new StringBuilder();
        for (HistoryPoint p : ps) {
            sb.append(p.ts).append('|')
              .append(p.cpuLoad1).append('|').append(p.cpuLoad5).append('|')
              .append(p.cpuLoad15).append('|').append(p.cpuTemp).append('|')
              .append(java.util.Arrays.toString(p.coresPct)).append('|')
              .append(java.util.Arrays.toString(p.gpuUtil)).append('|')
              .append(java.util.Arrays.toString(p.gpuTemp)).append('|')
              .append(java.util.Arrays.toString(p.gpuPcie)).append('|')
              .append(java.util.Arrays.toString(p.gpuIdx)).append('|')
              .append(p.ansTokS).append('|').append(p.prefillTokS).append('|')
              .append(p.answerMean30s).append('|').append(p.pcieMean30s).append('|')
              .append(p.engineUp).append('|').append(p.hasMonitor).append('|')
              .append(java.util.Arrays.toString(p.engineDevs)).append('|')
              .append(p.memUsedGiB).append('|').append(p.memAvailGiB).append('|')
              .append(p.memTotalGiB).append('|').append(p.memHugepagesMib).append('|')
              .append(p.diskReadMibS).append('|').append(p.diskWriteMibS).append('|')
              .append(p.diskIoPct).append('|').append(p.netRxMiBs).append('|')
              .append(p.netTxMiB).append('\n');
        }
        return sb.toString();
    }
}
