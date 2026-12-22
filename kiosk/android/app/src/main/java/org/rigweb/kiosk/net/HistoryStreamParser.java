package org.rigweb.kiosk.net;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CoderResult;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;

/**
 * Incremental parser for GET /api/kiosk/history (E-5 phase 2, research
 * §5.2 F6): consumes the response body in fixed-size read chunks and
 * decodes it straight into the {@link HistoryPoint} ring — the ~6 MB
 * body is never materialized as a String and the full org.json DOM is
 * never built. The live peak per selection drops from ~45-55 MB (phase
 * 1: body String + full DOM) to the ring itself plus one point's
 * transient DOM and the fixed read window; the largest single
 * allocation drops from 12-16 MB char[] blocks to ~20 KB.
 *
 * The parser is hand-written for the FIXED contract shape (API.md «GET
 * /api/kiosk/history»): a root object whose "points" key holds an array
 * of point objects, or a top-level {"error": ...} rejection. It is
 * deliberately NOT a general JSON framework. Semantics mirror {@link
 * SnapshotParser#parseHistory(String)} point-for-point: every point
 * object goes through the very same {@link
 * SnapshotParser#historyPoint(JSONObject)} conversion, non-object array
 * elements become the empty point (the optJSONObject(i) == null
 * fallback), a missing/non-array "points" yields the empty ring, and a
 * non-null "error" value rejects the selection with its decoded text —
 * checked at the root close, exactly like phase 1's post-parse check.
 *
 * Strictness policy (documented edges, all outside the server contract):
 * - structural positions are strict: the root must open with '{', keys
 *   need their colon, elements need their comma, point objects must
 *   balance, and truncation anywhere throws JSONException;
 * - duplicate root keys are rejected (org.json rejects duplicates in
 *   any object; point objects get the same treatment from org.json
 *   itself when their text is parsed); duplicates nested inside skipped
 *   unknown-key values pass through — those regions carry no data;
 * - each point object is validated by org.json itself (JSONObject(text))
 *   and each error value is decoded by org.json — identical field,
 *   escape and NaN semantics to phase 1;
 * - trailing data after the root object is IGNORED: org.json's
 *   JSONObject(String) accepts it too (verified against the test
 *   dependency org.json:20231013);
 * - garbage inside irrelevant scalar positions (unknown root keys,
 *   non-object elements) may pass through: those regions carry no data
 *   (phase 1 ignored the region or rejected the whole body; the kiosk
 *   outcome is equivalent degradation).
 *
 * Cap discipline (acceptance E-5p2 rec. 2): the consumed-char counter
 * is checked BEFORE each char is fed anywhere — a body above maxChars
 * aborts with IOException at the offending char, never past it (same
 * acceptance boundary as phase 1: a body of exactly maxChars is fine).
 *
 * Pure JVM (no android.* imports): unit-testable on chunk-split
 * fixtures (HistoryStreamParserTest).
 */
public final class HistoryStreamParser {

    /** Read window: 64 KiB bytes decode to at most 64 KiB chars (UTF-8
     *  maps every byte sequence to at most one char). */
    private static final int CHUNK_BYTES = 64 * 1024;

    // State machine states (the contract shape is described in the class
    // doc; the transitions live in feedChar).
    private static final int S_ROOT_OPEN = 0;
    private static final int S_ROOT_INNER = 1;
    private static final int S_ROOT_KEY = 2;
    private static final int S_ROOT_COLON = 3;
    private static final int S_ROOT_VALUE = 4;
    private static final int S_POINTS_ARRAY = 5;
    private static final int S_POINT_OBJECT = 6;
    private static final int S_POINTS_NEXT = 7;
    private static final int S_VALUE_SKIP = 8;
    private static final int S_ELEMENT_SKIP = 9;
    private static final int S_ERR_VALUE = 10;
    private static final int S_DONE = 11;

    /** One selection outcome: the parsed ring and the consumed char count
     *  (the F5 log reports both; the phase 2 acceptance compares them). */
    public static final class Result {
        /** The parsed ring: never null, empty when the payload carried no
         *  points array. */
        public final HistoryPoint[] points;
        /** Decoded chars consumed from the body (the cap counter). */
        public final int chars;

        Result(HistoryPoint[] points, int chars) {
            this.points = points;
            this.chars = chars;
        }
    }

    /**
     * Parses one history body from {@code in} into the ring.
     *
     * @throws IOException    the stream failed, or the body exceeded
     *                        {@code maxChars} (the cap aborts before the
     *                        excess is consumed). Malformed UTF-8 does
     *                        NOT fail: it is replaced with U+FFFD, phase
     *                        1's InputStreamReader parity.
     * @throws JSONException  the body is not the contracted history
     *                        document, or it carried a non-null "error"
     *                        value (the decoded server text is the
     *                        message)
     */
    public static Result parse(InputStream in, int maxChars)
            throws IOException, JSONException {
        return new HistoryStreamParser(in, maxChars).run();
    }

    private final InputStream in;
    private final int maxChars;

    private final CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder();
    private final byte[] bytes = new byte[CHUNK_BYTES];
    /** decode() does NOT buffer across calls: a partial multibyte sequence
     *  at the end of its input is left UNCONSUMED in the input buffer.
     *  The tail is carried over explicitly between rounds (a UTF-8
     *  partial prefix is at most 3 bytes — the head of a 4-byte sequence
     *  without its last byte; invalid bytes fail fast instead). */
    private static final int MAX_PARTIAL_BYTES = 3;
    private final byte[] leftover = new byte[MAX_PARTIAL_BYTES + 1];
    private int leftoverLen;
    private final ByteBuffer bb =
            ByteBuffer.allocate(CHUNK_BYTES + MAX_PARTIAL_BYTES + 1);
    private final CharBuffer cb = CharBuffer.allocate(CHUNK_BYTES);

    private int state = S_ROOT_OPEN;
    /** Decoded chars consumed so far: the cap counter (phase 1 parity). */
    private int consumed;
    private boolean eof;

    private final StringBuilder key = new StringBuilder(32);
    private boolean keyEscaped;
    /** Unicode-escape decoding state for the current key: hex digits
     *  still to collect (0 = not collecting). org.json decodes escapes
     *  in keys (a key written with a hex escape for "i" IS the "points"
     *  key) and refuses illegal escapes — mirrored here so key
     *  recognition and the duplicate-key check see decoded keys like
     *  the full-DOM path. */
    private int keyHex;
    private int keyHexRemain;
    /** Root keys already seen: org.json rejects duplicate keys anywhere
     *  in an object, so a repeated root key is a JSONException here too.
     *  Bounded by the body cap like any other per-selection structure. */
    private final HashSet<String> rootKeys = new HashSet<String>();
    private final StringBuilder obj = new StringBuilder(4096);
    private final StringBuilder errRaw = new StringBuilder(64);
    private final ArrayList<HistoryPoint> points =
            new ArrayList<HistoryPoint>();

    /** Root-key bookkeeping for the "error" key (duplicates are rejected
     *  at key close, so at most one occurrence reaches here); checked at
     *  the root close like phase 1's post-parse isNull check. */
    private boolean errorSeen;
    private String errorDetail;   // null = the error value was JSON null

    // Point-object scan state (string- and escape-aware brace tracking).
    private boolean objInString;
    private boolean objEscaped;
    private int objDepth;

    // Generic value skip/capture state (skipped root values, non-object
    // array elements, the error value).
    private boolean skipInString;
    private boolean skipEscaped;
    private boolean skipStarted;
    private int skipDepth;        // combined {/[ nesting depth

    private HistoryStreamParser(InputStream in, int maxChars) {
        this.in = in;
        this.maxChars = maxChars;
        // Phase 1 parity: readStream's InputStreamReader defaults to
        // REPLACE — malformed UTF-8 became U+FFFD characters, never an
        // exception. CharsetDecoder defaults to REPORT, so set REPLACE
        // explicitly: the decoded char stream then matches phase 1's, and
        // every downstream rule (org.json on the point text, the state
        // machine) behaves identically on garbage bodies.
        decoder.onMalformedInput(CodingErrorAction.REPLACE);
        decoder.onUnmappableCharacter(CodingErrorAction.REPLACE);
    }

    private Result run() throws IOException, JSONException {
        while (!eof) {
            fillAndDecode();
        }
        if (state != S_DONE) {
            // Truncation anywhere but the root close: phase 1's org.json
            // throws on the same bodies.
            throw new JSONException(
                    "malformed history payload: unexpected end of input");
        }
        return new Result(
                points.toArray(new HistoryPoint[points.size()]), consumed);
    }

    // ------------------------------------------------------------ decoding

    /**
     * Reads one chunk, decodes it (incremental UTF-8, handling split
     * multibyte sequences across chunks) and feeds the produced chars to
     * the state machine. Sets eof after the final flush. Malformed UTF-8
     * never fails the read: the decoder replaces it with U+FFFD (phase
     * 1 parity — readStream's InputStreamReader defaulted to REPLACE).
     *
     * The incremental-decoding contract: decode() leaves a partial
     * multibyte sequence at the end of its input UNCONSUMED in the input
     * buffer (it does not buffer internally). The tail is extracted into
     * {@link #leftover} and prepended to the next round — resetting the
     * buffer instead would feed the continuation bytes as fresh sequence
     * starts (malformed).
     */
    private void fillAndDecode() throws IOException, JSONException {
        int n = in.read(bytes);
        boolean last = n < 0;
        bb.clear();
        if (leftoverLen > 0) {
            bb.put(leftover, 0, leftoverLen);
        }
        if (n > 0) {
            bb.put(bytes, 0, n);
        }
        bb.flip();
        while (true) {
            CoderResult cr = decoder.decode(bb, cb, last);
            if (cr.isOverflow()) {
                drainChars();          // cb full: feed it, keep decoding
                continue;
            }
            if (!cr.isUnderflow()) {
                cr.throwException();   // malformed/unmappable input
            }
            if (!last) {
                // Everything decodable was decoded; the trailing partial
                // sequence (if any) stays in bb — carry it over. Feed the
                // produced chars right away: the state machine must never
                // lag the stream, or the cap check would run late against
                // already-decoded chars.
                leftoverLen = bb.remaining();
                bb.get(leftover, 0, leftoverLen);
                drainChars();          // wait for more bytes, cb empty
                return;
            }
            // EOF: decode(endOfInput=true) resolves a trailing partial
            // sequence per the action policy (REPLACE: one U+FFFD); flush
            // only releases state the decoder may still hold.
            cr = decoder.flush(cb);
            if (cr.isOverflow()) {
                drainChars();
                continue;              // flush again until it underflows
            }
            if (!cr.isUnderflow()) {
                cr.throwException();
            }
            drainChars();              // feed the flush leftovers
            eof = true;
            return;
        }
    }

    /**
     * Feeds the decoded chars to the state machine. The cap is checked
     * BEFORE each char is fed (acceptance E-5p2 rec. 2): a body above
     * the cap aborts at the offending char and never accumulates past it
     * — stricter than phase 1's per-4K-chunk check, same acceptance
     * boundary.
     */
    private void drainChars() throws IOException, JSONException {
        cb.flip();
        while (cb.hasRemaining()) {
            if (consumed >= maxChars) {
                throw new IOException("response body exceeds "
                        + maxChars + " chars");
            }
            feedChar(cb.get());
            consumed++;
        }
        cb.clear();
    }

    // ------------------------------------------------------- state machine

    private void feedChar(int ch) throws IOException, JSONException {
        switch (state) {
            case S_ROOT_OPEN:
                if (isWs(ch)) {
                    return;
                }
                if (ch == '{') {
                    state = S_ROOT_INNER;
                    return;
                }
                throw new JSONException(
                        "malformed history payload: root object expected");

            case S_ROOT_INNER:
                if (isWs(ch)) {
                    return;
                }
                if (ch == '}') {
                    finishRoot();
                    return;
                }
                if (ch == ',') {
                    return;   // separator before the next key: tolerate
                }
                if (ch == '"') {
                    key.setLength(0);
                    keyEscaped = false;
                    keyHexRemain = 0;
                    state = S_ROOT_KEY;
                    return;
                }
                throw new JSONException(
                        "malformed history payload: object key expected");

            case S_ROOT_KEY:
                feedKeyChar(ch);
                return;

            case S_ROOT_COLON:
                if (isWs(ch)) {
                    return;
                }
                if (ch == ':') {
                    state = S_ROOT_VALUE;
                    return;
                }
                throw new JSONException(
                        "malformed history payload: colon expected");

            case S_ROOT_VALUE:
                feedRootValue(ch);
                return;

            case S_POINTS_ARRAY:
                feedPointsArray(ch);
                return;

            case S_POINT_OBJECT:
                feedPointObject(ch);
                return;

            case S_POINTS_NEXT:
                if (isWs(ch)) {
                    return;
                }
                if (ch == ',') {
                    state = S_POINTS_ARRAY;
                    return;
                }
                if (ch == ']') {
                    state = S_ROOT_INNER;
                    return;
                }
                throw new JSONException(
                        "malformed history payload: comma or ] expected "
                                + "after a point object");

            case S_VALUE_SKIP:
            case S_ELEMENT_SKIP:
            case S_ERR_VALUE:
                feedGenericValue(ch);
                return;

            case S_DONE:
            default:
                // Trailing data after the root object: org.json's
                // JSONObject(String) ignores it too (verified against
                // org.json:20231013); the chars still count against the
                // cap (drainChars), nothing else looks at them.
                return;
        }
    }

    /**
     * Key-string scan with full escape decoding (quote- and escape-aware:
     * an embedded escaped quote cannot end the key). The decoded key is
     * what org.json would have stored in its map: unicode escapes
     * decode, simple escapes map to their characters, illegal escapes
     * throw — so key recognition ("points"/"error") and the
     * duplicate-key check behave exactly like the full-DOM path.
     */
    private void feedKeyChar(int ch) throws JSONException {
        if (keyHexRemain > 0) {
            int digit = hexDigit(ch);
            if (digit < 0) {
                throw new JSONException(
                        "malformed history payload: bad \\u escape in key");
            }
            keyHex = (keyHex << 4) | digit;
            if (--keyHexRemain == 0) {
                key.append((char) keyHex);
            }
            return;
        }
        if (keyEscaped) {
            keyEscaped = false;
            switch (ch) {
                case '"':  key.append('"');  break;
                case '\\': key.append('\\'); break;
                case '/':  key.append('/');  break;
                case 'b':  key.append('\b'); break;
                case 'f':  key.append('\f'); break;
                case 'n':  key.append('\n'); break;
                case 'r':  key.append('\r'); break;
                case 't':  key.append('\t'); break;
                case 'u':
                    keyHex = 0;
                    keyHexRemain = 4;
                    break;
                default:
                    throw new JSONException(
                            "malformed history payload: illegal escape "
                                    + "in key");
            }
            return;
        }
        if (ch == '\\') {
            keyEscaped = true;
            return;
        }
        if (ch == '"') {
            if (!rootKeys.add(key.toString())) {
                throw new JSONException("malformed history payload: "
                        + "duplicate key \"" + key + "\"");
            }
            state = S_ROOT_COLON;
            return;
        }
        key.append((char) ch);
    }

    /** Hex digit value, -1 when ch is not a hex digit. */
    private static int hexDigit(int ch) {
        if (ch >= '0' && ch <= '9') {
            return ch - '0';
        }
        if (ch >= 'a' && ch <= 'f') {
            return ch - 'a' + 10;
        }
        if (ch >= 'A' && ch <= 'F') {
            return ch - 'A' + 10;
        }
        return -1;
    }

    /**
     * Dispatches the root value on the (literal) key: the "points" array
     * feeds the ring, a non-array "points" leaves the ring empty, "error"
     * captures its raw value for the root-close check, anything else is
     * discarded. (Duplicate keys never reach here — feedKeyChar rejects
     * them like org.json does.)
     */
    private void feedRootValue(int ch) throws IOException, JSONException {
        if (isWs(ch)) {
            return;
        }
        boolean isPoints = "points".contentEquals(key);
        skipInString = false;
        skipEscaped = false;
        skipStarted = false;
        skipDepth = 0;
        if (isPoints) {
            points.clear();          // defensive: one occurrence max
            if (ch == '[') {
                state = S_POINTS_ARRAY;   // '[' consumed as the array opener
                return;
            }
        } else if ("error".contentEquals(key)) {
            errRaw.setLength(0);
            state = S_ERR_VALUE;
            feedGenericValue(ch);
            return;
        }
        // Discard the value (unknown key, non-array points, null points).
        state = S_VALUE_SKIP;
        feedGenericValue(ch);
    }

    /**
     * Inside the points array: an element, or the array close (which
     * returns control to the root object — more keys may follow).
     */
    private void feedPointsArray(int ch) throws IOException, JSONException {
        if (isWs(ch)) {
            return;
        }
        if (ch == ']') {
            state = S_ROOT_INNER;
            return;
        }
        if (ch == '{') {
            obj.setLength(0);
            obj.append('{');
            objInString = false;
            objEscaped = false;
            objDepth = 1;               // the opening brace is consumed
            state = S_POINT_OBJECT;
            return;
        }
        // Non-object element (number/string/literal/container): phase 1
        // maps optJSONObject(i) == null to the empty point — mirror it.
        skipInString = false;
        skipEscaped = false;
        skipStarted = false;
        skipDepth = 0;
        state = S_ELEMENT_SKIP;
        feedGenericValue(ch);
    }

    /**
     * Accumulates one point object (string- and escape-aware brace
     * tracking; a '}' inside a string cannot close it). On the matching
     * close brace the object text goes through the very same
     * SnapshotParser.historyPoint conversion as phase 1 — per-point
     * org.json parse (identical field/NaN semantics) with a per-point
     * transient instead of one full-body DOM.
     */
    private void feedPointObject(int ch) throws JSONException {
        obj.append((char) ch);
        if (objInString) {
            if (objEscaped) {
                objEscaped = false;
            } else if (ch == '\\') {
                objEscaped = true;
            } else if (ch == '"') {
                objInString = false;
            }
            return;
        }
        if (ch == '"') {
            objInString = true;
        } else if (ch == '{') {
            objDepth++;
        } else if (ch == '}') {
            objDepth--;
            if (objDepth == 0) {
                points.add(SnapshotParser.historyPoint(
                        new JSONObject(obj.toString())));
                obj.setLength(0);       // reuse the buffer for the next point
                state = S_POINTS_NEXT;
            }
        }
    }

    /**
     * Generic value scanner shared by the three skip/capture states:
     * strings are escape-aware, containers are depth-tracked (braces and
     * brackets counted together — JSON containers are balanced), scalars
     * run until a context terminator at depth 0. The terminator belongs
     * to the enclosing container, not to the value: it ends the value
     * and is re-fed to the completion state.
     */
    private void feedGenericValue(int ch) throws IOException, JSONException {
        if (!skipStarted) {
            skipStarted = true;
            if (skipDepth == 0 && (ch == ',' || ch == ']' || ch == '}')) {
                throw new JSONException(
                        "malformed history payload: empty value");
            }
        }
        if (skipInString) {
            if (state == S_ERR_VALUE) {
                errRaw.append((char) ch);
            }
            if (skipEscaped) {
                skipEscaped = false;
            } else if (ch == '\\') {
                skipEscaped = true;
            } else if (ch == '"') {
                skipInString = false;
                if (skipDepth == 0) {
                    // A top-level string IS the whole value. Inside a
                    // container (depth > 0) the string is only part of
                    // the value — its closing quote must not complete
                    // anything; only the container's closing delimiter
                    // at depth 0 does.
                    completeGenericValue();
                }
            }
            return;
        }
        if (ch == '"') {
            skipInString = true;
            if (state == S_ERR_VALUE) {
                errRaw.append('"');
            }
            return;
        }
        if (ch == '{' || ch == '[') {
            skipDepth++;
            if (state == S_ERR_VALUE) {
                errRaw.append((char) ch);
            }
            return;
        }
        if (ch == '}' || ch == ']') {
            if (skipDepth > 0) {
                skipDepth--;
                if (state == S_ERR_VALUE) {
                    errRaw.append((char) ch);
                }
                if (skipDepth == 0) {
                    completeGenericValue();
                }
                return;
            }
            // Depth 0: the char closes the enclosing container — it ends
            // a scalar value without being part of it.
            completeGenericValue();
            feedChar(ch);
            return;
        }
        if (ch == ',' && skipDepth == 0) {
            completeGenericValue();
            feedChar(ch);
            return;
        }
        // Any other char: scalar content (or garbage inside a skipped
        // region — documented in the class doc).
        if (state == S_ERR_VALUE) {
            errRaw.append((char) ch);
        }
    }

    /**
     * Ends the generic value scan; the current state decides the outcome:
     * the error value is captured for the root-close check, an array
     * element adds the empty point (the phase 1 fallback), a skipped root
     * value is discarded.
     */
    private void completeGenericValue() throws JSONException {
        if (state == S_ERR_VALUE) {
            errorSeen = true;
            String raw = errRaw.toString();
            errorDetail = "null".equals(raw) ? null : decodeErrorValue(raw);
            state = S_ROOT_INNER;
        } else if (state == S_ELEMENT_SKIP) {
            points.add(SnapshotParser.emptyHistoryPoint());
            state = S_POINTS_NEXT;
        } else {
            state = S_ROOT_INNER;   // S_VALUE_SKIP: discard
        }
    }

    /**
     * Decodes a captured raw error value exactly like phase 1's
     * SnapshotParser.str(root, "error") would: org.json does the
     * unescaping (the error text is small and this path is rare).
     */
    private String decodeErrorValue(String raw) throws JSONException {
        Object v = new JSONObject("{\"error\":" + raw + "}").opt("error");
        return v == null ? null : String.valueOf(v);
    }

    /**
     * The root object closed: mirror phase 1's post-parse check — a
     * non-null "error" value rejects the selection with its decoded
     * text; otherwise the ring (empty when no "points" array was
     * present) is the result.
     */
    private void finishRoot() throws JSONException {
        state = S_DONE;
        if (errorSeen && errorDetail != null) {
            throw new JSONException(errorDetail);
        }
    }

    /** The JSON whitespace set (the same four chars the org.json tokener
     *  skips). */
    private static boolean isWs(int ch) {
        return ch == ' ' || ch == '\t' || ch == '\n' || ch == '\r';
    }
}
