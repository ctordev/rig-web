package io.llmhub.monitor.tools;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONObject;

/**
 * The dependency-free QR decoder of plan §13.10: byte mode, versions
 * 1–10, error-correction levels L and M, all 8 mask patterns. It decodes
 * exactly what this project's provisioning QRs need — the web encoder
 * (§17.10 step 6, qr.js) emits byte mode + EC L + versions 1–10, and the
 * decoder additionally accepts EC M for robustness. Numeric, alphanumeric
 * and kanji segments are a decode error.
 *
 * <p>The ten phases of §13.10, in order:</p>
 * <ol>
 *   <li>binarization at the midpoint of the image luminance range;</li>
 *   <li>finder-pattern detection (1:1:3:1:1 row runs, column confirmation,
 *       three-corner assignment);</li>
 *   <li>module-size and version estimation from the finder centers;
 *       the version information blocks confirm it for versions ≥ 7;</li>
 *   <li>the affine transform from the three finder centers to the module
 *       grid, refined by the alignment pattern for versions with one;</li>
 *   <li>grid sampling into a bit matrix;</li>
 *   <li>format information (both copies, BCH check) — the EC level and
 *       the mask pattern;</li>
 *   <li>unmasking the data area;</li>
 *   <li>Reed–Solomon: deinterleave + error correction per the version/EC
 *       tables the web encoder uses (the same L tables verbatim, the M
 *       tables derived and validated by the total-codeword counts);</li>
 *   <li>segment reading: exactly one byte-mode segment plus the
 *       terminator;</li>
 *   <li>payload: bytes → UTF-8 string → JSON object parse; the object must
 *       carry the QR envelope fields (§11.5) or the decode fails.</li>
 * </ol>
 *
 * <p>Any phase failure returns {@code null} — the camera loop (§17.13)
 * tries the next frame and decoder failures never block manual entry
 * (§13.3). The core above the Android-only marker is pure JVM (no Android
 * classes), so every phase except {@code decodeBitmap} is unit-testable
 * without a device.</p>
 *
 * <p>Table note for the v1 golden fixture: the v1-L byte-mode capacity is
 * 17 bytes, smaller than the smallest valid §11.5 envelope (40 bytes), so
 * the v1 golden PNG exercises phases 1–9 and its phase-10 result is null;
 * {@link #decodePayloadString(byte[], int, int)} exposes the phase-9
 * payload for that test (interpretation recorded in the batch 4A report).</p>
 */
public final class QrDecoder {

    private QrDecoder() {
    }

    // ---- tables (versions 1–10) ------------------------------------------

    /**
     * Block structure, level L: {ecPerBlock, group1Blocks, group1Data,
     * group2Blocks?, group2Data?}. Transcribed verbatim from qr.js (the
     * normative table source, §17.10 step 6).
     */
    static final int[][] BLOCKS_L = {
        null,
        {7, 1, 19},
        {10, 1, 34},
        {15, 1, 55},
        {20, 1, 80},
        {26, 1, 108},
        {18, 2, 68},
        {20, 2, 78},
        {24, 2, 97},
        {30, 2, 116},
        {18, 2, 68, 2, 69},
    };

    /**
     * Block structure, level M — transcribed from ISO/IEC 18004 Table 9 and
     * validated by the total-codeword counts (data + blocks*ec must equal
     * the version's total: 26, 44, 70, 100, 134, 172, 196, 242, 292, 346).
     */
    static final int[][] BLOCKS_M = {
        null,
        {10, 1, 16},
        {16, 1, 28},
        {26, 1, 44},
        {18, 2, 32},
        {24, 2, 43},
        {16, 4, 27},
        {18, 4, 31},
        {22, 2, 38, 2, 39},
        {22, 3, 36, 2, 37},
        {26, 4, 43, 1, 44},
    };

    /** Total codewords per version (versions 1–10). */
    private static final int[] TOTAL_CODEWORDS = {
        0, 26, 44, 70, 100, 134, 172, 196, 242, 292, 346
    };

    /** Alignment pattern centers per version (Annex E, as qr.js). */
    static final int[][] ALIGN_POS = {
        null,
        {},
        {6, 18},
        {6, 22},
        {6, 26},
        {6, 30},
        {6, 34},
        {6, 22, 38},
        {6, 24, 42},
        {6, 26, 46},
        {6, 28, 50},
    };

    /** Format-info EC level bits (ISO/IEC 18004 Table 25). */
    static final int EC_BITS_L = 1;
    static final int EC_BITS_M = 0;

    /** The BCH(15,5) generator and mask of the format information. */
    static final int FORMAT_GEN = 0x537;
    static final int FORMAT_MASK = 0x5412;

    /** The BCH(18,6) generator of the version information. */
    static final int VERSION_GEN = 0x1F25;

    // ---- GF(256) arithmetic (primitive polynomial 0x11d) ------------------

    static final int[] GF_EXP = new int[512];
    static final int[] GF_LOG = new int[256];

    static {
        int x = 1;
        for (int i = 0; i < 255; i++) {
            GF_EXP[i] = x;
            GF_LOG[x] = i;
            x <<= 1;
            if ((x & 0x100) != 0) {
                x ^= 0x11d;
            }
        }
        for (int j = 255; j < 512; j++) {
            GF_EXP[j] = GF_EXP[j - 255];
        }
    }

    static int gfMul(int a, int b) {
        if (a == 0 || b == 0) {
            return 0;
        }
        return GF_EXP[GF_LOG[a] + GF_LOG[b]];
    }

    static int gfInv(int a) {
        if (a == 0) {
            throw new ArithmeticException("GF inverse of zero");
        }
        return GF_EXP[255 - GF_LOG[a]];
    }

    /** The BCH remainder of the 5 format-data bits, 10 bits wide. */
    static int formatBch(int data) {
        int rem = data;
        for (int i = 0; i < 10; i++) {
            rem = (rem << 1) ^ ((rem >>> 9) * FORMAT_GEN);
        }
        return rem & 0x3FF;
    }

    /** The 15 format bits of (ecBits, mask), as qr.js writes them. */
    static int formatBits(int ecBits, int mask) {
        int data = (ecBits << 3) | mask;
        return ((data << 10) | formatBch(data)) ^ FORMAT_MASK;
    }

    /** The 18 version information bits of a version (BCH(18,6)). */
    static int versionBits(int version) {
        int rem = version;
        for (int i = 0; i < 12; i++) {
            rem = (rem << 1) ^ ((rem >>> 11) * VERSION_GEN);
        }
        return (version << 12) | rem;
    }

    // ---- the eight mask patterns (x = column, y = row, as qr.js) ----------

    static boolean maskFlips(int mask, int x, int y) {
        switch (mask) {
            case 0:
                return (x + y) % 2 == 0;
            case 1:
                return y % 2 == 0;
            case 2:
                return x % 3 == 0;
            case 3:
                return (x + y) % 3 == 0;
            case 4:
                return ((x / 3) + (y / 2)) % 2 == 0;
            case 5:
                return ((x * y) % 2) + ((x * y) % 3) == 0;
            case 6:
                return (((x * y) % 2) + ((x * y) % 3)) % 2 == 0;
            case 7:
                return (((x + y) % 2) + ((x * y) % 3)) % 2 == 0;
            default:
                return false;
        }
    }

    // ---- the public entry points ------------------------------------------

    /**
     * Decode a row-major luminance raster (one byte per pixel) into the
     * payload string, or {@code null} on any failure (§13.10): all ten
     * phases, including the JSON envelope check of phase 10.
     */
    public static String decode(byte[] luma, int width, int height) {
        String payload = decodePayloadString(luma, width, height);
        if (payload == null || !isValidEnvelope(payload)) {
            return null;
        }
        return payload;
    }

    /**
     * Phases 1–9 of the image pipeline: the payload string before the
     * phase-10 envelope check. Package-private seam for the v1 golden
     * fixture, whose 17-byte capacity cannot hold a §11.5 envelope; every
     * production caller uses {@link #decode(byte[], int, int)}.
     */
    static String decodePayloadString(byte[] luma, int width, int height) {
        if (luma == null || width <= 0 || height <= 0
                || luma.length < width * height) {
            return null;
        }
        try {
            return decodeImage(luma, width, height);
        } catch (Throwable t) {
            // Any phase failure is a null decode — the camera loop tries
            // the next frame; manual entry stays available (§13.10).
            return null;
        }
    }

    /**
     * The test seam of §13.10: the phase-5 output (a sampled bit matrix,
     * non-zero = dark, indexed [row][col]) of a known version. Runs
     * phases 6–9 without imaging and returns the payload string, or
     * {@code null}.
     */
    static String decodeModules(byte[][] modules, int version) {
        if (modules == null || version < 1 || version > 10) {
            return null;
        }
        int size = 17 + 4 * version;
        if (modules.length != size) {
            return null;
        }
        for (int r = 0; r < size; r++) {
            if (modules[r] == null || modules[r].length != size) {
                return null;
            }
        }
        try {
            return phases6To9(modules, version);
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * Phase 10: the payload must be a JSON object carrying one of the two
     * §11.5 envelope shapes ({@code v/server/token} or
     * {@code v/relay/token/header}), version 1.
     */
    static boolean isValidEnvelope(String payload) {
        if (payload == null) {
            return false;
        }
        try {
            JSONObject o = new JSONObject(payload);
            if (!o.has("v")) {
                return false;
            }
            int version = o.getInt("v");
            if (version != 1) {
                return false;
            }
            boolean hasServer = o.has("server");
            boolean hasRelay = o.has("relay");
            if (hasServer == hasRelay) {
                return false; // neither or both: not one of the two shapes
            }
            Object token = o.opt("token");
            if (!(token instanceof String) || ((String) token).isEmpty()) {
                return false;
            }
            if (hasServer) {
                Object server = o.opt("server");
                return server instanceof String && !((String) server).isEmpty();
            }
            Object relay = o.opt("relay");
            Object header = o.opt("header");
            return relay instanceof String && !((String) relay).isEmpty()
                    && header instanceof String && !((String) header).isEmpty();
        } catch (Exception e) {
            return false;
        }
    }

    // ==== phases 1–5: image → bit matrix ====================================

    private static String decodeImage(byte[] luma, int width, int height) {
        boolean[][] bin = binarize(luma, width, height);
        if (bin == null) {
            return null;
        }
        Finder[] found = findFinders(bin, width, height);
        if (found == null) {
            return null;
        }
        double moduleSize = (found[0].module + found[1].module + found[2].module) / 3.0;
        if (moduleSize <= 0) {
            return null;
        }
        double legTR = dist(found[0].x, found[0].y, found[1].x, found[1].y);
        double legBL = dist(found[0].x, found[0].y, found[2].x, found[2].y);
        double sizeF = ((legTR + legBL) / 2.0) / moduleSize + 7.0;
        int vEst = (int) Math.round((sizeF - 17.0) / 4.0);
        int[] candidates = {vEst, vEst - 1, vEst + 1};
        for (int v : candidates) {
            if (v < 1 || v > 10) {
                continue;
            }
            String payload = tryVersion(found, bin, width, height, moduleSize, v);
            if (payload != null) {
                return payload;
            }
        }
        return null;
    }

    /** One candidate version: affine, alignment refinement, sampling, check. */
    private static String tryVersion(Finder[] f, boolean[][] bin, int width, int height,
                                     double moduleSize, int version) {
        int size = 17 + 4 * version;
        double[] affine = solveAffine(f, size);
        if (affine == null) {
            return null;
        }
        if (version >= 2) {
            double[] refined = refineWithAlignment(affine, f, bin, width, height,
                    moduleSize, version, size);
            if (refined != null) {
                affine = refined;
            }
        }
        byte[][] grid = sampleGrid(affine, size, bin, width, height);
        if (version >= 7 && !versionInfoConfirms(grid, size, version)) {
            return null;
        }
        return phases6To9(grid, version);
    }

    /** Phase 1: one global threshold at the midpoint of the range. */
    private static boolean[][] binarize(byte[] luma, int width, int height) {
        int min = 255;
        int max = 0;
        for (int i = 0; i < width * height; i++) {
            int v = luma[i] & 0xFF;
            if (v < min) {
                min = v;
            }
            if (v > max) {
                max = v;
            }
        }
        if (min == max) {
            return null; // a uniform image carries no QR
        }
        int threshold = (min + max + 1) / 2;
        boolean[][] bin = new boolean[height][width];
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                bin[y][x] = (luma[y * width + x] & 0xFF) < threshold;
            }
        }
        return bin;
    }

    // ---- phase 2: finder detection ----------------------------------------

    /** A confirmed finder pattern: its center and module-size estimate. */
    private static final class Finder {
        double x;
        double y;
        double module;
        int hits;

        Finder(double x, double y, double module) {
            this.x = x;
            this.y = y;
            this.module = module;
            this.hits = 1;
        }

        void merge(double nx, double ny, double nmodule) {
            hits++;
            x += (nx - x) / hits;
            y += (ny - y) / hits;
            module += (nmodule - module) / hits;
        }
    }

    /** A 1:1:3:1:1 run match along a scan line. */
    private static final class Hit {
        final double center;
        final double module;

        Hit(double center, double module) {
            this.center = center;
            this.module = module;
        }
    }

    /**
     * Phase 2: scan rows, then columns, for the 1:1:3:1:1 dark:light run
     * ratio; confirm each hit on the perpendicular line; dedup; then
     * assign the three corners {TL, TR, BL}.
     */
    private static Finder[] findFinders(boolean[][] bin, int width, int height) {
        List<Finder> raw = new ArrayList<Finder>();

        // Row scan, confirmed on the column through the hit.
        for (int y = 0; y < height; y++) {
            for (Hit h : scanLine(bin[y], width)) {
                int x = (int) Math.round(h.center);
                if (x < 0 || x >= width) {
                    continue;
                }
                Hit vBest = closest(scanColumn(bin, width, height, x), y,
                        3.0 * h.module + 2.0);
                if (vBest == null) {
                    continue;
                }
                int rowY = (int) Math.round(vBest.center);
                if (rowY < 0 || rowY >= height) {
                    continue;
                }
                Hit hBest = closest(scanLine(bin[rowY], width), h.center,
                        3.0 * ((h.module + vBest.module) / 2.0) + 2.0);
                double xFinal = hBest != null ? hBest.center : h.center;
                raw.add(new Finder(xFinal, vBest.center, (h.module + vBest.module) / 2.0));
            }
        }

        // Column scan, confirmed on the row through the hit.
        boolean[] column = new boolean[height];
        for (int x = 0; x < width; x++) {
            for (int y = 0; y < height; y++) {
                column[y] = bin[y][x];
            }
            for (Hit h : scanLine(column, height)) {
                int y = (int) Math.round(h.center);
                if (y < 0 || y >= height) {
                    continue;
                }
                Hit hBest = closest(scanLine(bin[y], width), x, 3.0 * h.module + 2.0);
                if (hBest == null) {
                    continue;
                }
                int colX = (int) Math.round(hBest.center);
                if (colX < 0 || colX >= width) {
                    continue;
                }
                Hit vBest = closest(scanColumn(bin, width, height, colX), h.center,
                        3.0 * ((h.module + hBest.module) / 2.0) + 2.0);
                double yFinal = vBest != null ? vBest.center : h.center;
                raw.add(new Finder(hBest.center, yFinal, (h.module + hBest.module) / 2.0));
            }
        }

        List<Finder> deduped = dedupFinders(raw);
        if (deduped.size() < 3) {
            return null;
        }
        return assignCorners(deduped);
    }

    /** The hit nearest to {@code target} within {@code radius}, or null. */
    private static Hit closest(List<Hit> hits, double target, double radius) {
        Hit best = null;
        double bestD = radius;
        for (Hit h : hits) {
            double d = Math.abs(h.center - target);
            if (d <= bestD) {
                best = h;
                bestD = d;
            }
        }
        return best;
    }

    /**
     * Scan one line for 1:1:3:1:1 dark:light runs (dark, light, dark×3,
     * light, dark). The tolerance is half a module on the single-module
     * runs (the center run is the reference, so it is exact by definition).
     */
    static List<Hit> scanLine(boolean[] line, int length) {
        List<Hit> out = new ArrayList<Hit>();
        if (length < 7) {
            return out;
        }
        int[] colors = new int[5];
        int[] lens = new int[5];
        int[] starts = new int[5];
        int count = 0;
        int runColor = line[0] ? 1 : 0;
        int runLen = 1;
        int runStart = 0;
        for (int i = 1; i <= length; i++) {
            int color = i < length ? (line[i] ? 1 : 0) : -1;
            if (i < length && color == runColor) {
                runLen++;
                continue;
            }
            // The run [runStart, i) just ended.
            if (count < 5) {
                colors[count] = runColor;
                lens[count] = runLen;
                starts[count] = runStart;
                count++;
            } else {
                System.arraycopy(colors, 1, colors, 0, 4);
                System.arraycopy(lens, 1, lens, 0, 4);
                System.arraycopy(starts, 1, starts, 0, 4);
                colors[4] = runColor;
                lens[4] = runLen;
                starts[4] = runStart;
            }
            if (count == 5 && colors[0] == 1 && colors[1] == 0 && colors[2] == 1
                    && colors[3] == 0 && colors[4] == 1) {
                double m = lens[2] / 3.0;
                double tol = Math.max(0.5, m * 0.5);
                if (Math.abs(lens[0] - m) <= tol
                        && Math.abs(lens[1] - m) <= tol
                        && Math.abs(lens[3] - m) <= tol
                        && Math.abs(lens[4] - m) <= tol) {
                    double center = starts[2] + lens[2] / 2.0;
                    out.add(new Hit(center, m));
                }
            }
            runColor = color;
            runLen = 1;
            runStart = i;
        }
        return out;
    }

    /** All 1:1:3:1:1 hits along the column {@code x}. */
    private static List<Hit> scanColumn(boolean[][] bin, int width, int height, int x) {
        if (x < 0 || x >= width) {
            return new ArrayList<Hit>();
        }
        boolean[] col = new boolean[height];
        for (int y = 0; y < height; y++) {
            col[y] = bin[y][x];
        }
        return scanLine(col, height);
    }

    /** Merge candidates closer than 2.5 modules; return the cluster centers. */
    private static List<Finder> dedupFinders(List<Finder> raw) {
        List<Finder> out = new ArrayList<Finder>();
        for (Finder c : raw) {
            Finder merged = null;
            for (Finder f : out) {
                double radius = Math.max(2.5 * Math.max(c.module, f.module), 3.0);
                if (dist(c.x, c.y, f.x, f.y) <= radius) {
                    merged = f;
                    break;
                }
            }
            if (merged != null) {
                merged.merge(c.x, c.y, c.module);
            } else {
                out.add(new Finder(c.x, c.y, c.module));
            }
        }
        return out;
    }

    /**
     * The three-corner assignment: of every candidate triple pick the
     * geometrically best one (right angle at TL, similar leg lengths,
     * long legs); TR/BL are oriented by the cross product in image
     * coordinates (y down).
     */
    private static Finder[] assignCorners(List<Finder> candidates) {
        int n = candidates.size();
        Finder[] best = null;
        double bestScore = -1;
        for (int i = 0; i < n; i++) {
            for (int j = i + 1; j < n; j++) {
                for (int k = j + 1; k < n; k++) {
                    Finder[] triple = {candidates.get(i), candidates.get(j), candidates.get(k)};
                    Finder[] ordered = orderTriple(triple);
                    if (ordered == null) {
                        continue;
                    }
                    double ax = ordered[1].x - ordered[0].x;
                    double ay = ordered[1].y - ordered[0].y;
                    double bx = ordered[2].x - ordered[0].x;
                    double by = ordered[2].y - ordered[0].y;
                    double la = Math.sqrt(ax * ax + ay * ay);
                    double lb = Math.sqrt(bx * bx + by * by);
                    if (la <= 0 || lb <= 0) {
                        continue;
                    }
                    double cos = Math.abs(ax * bx + ay * by) / (la * lb);
                    if (cos > 0.35) {
                        continue; // not a right angle at TL
                    }
                    double ratio = 1.0 - Math.abs(la - lb) / Math.max(la, lb);
                    double score = Math.min(la, lb) * (1.0 - cos) * ratio;
                    if (score > bestScore) {
                        bestScore = score;
                        best = ordered;
                    }
                }
            }
        }
        return best;
    }

    /** Order one triple as {TL, TR, BL}, or null when inconsistent. */
    private static Finder[] orderTriple(Finder[] triple) {
        double d01 = dist(triple[0].x, triple[0].y, triple[1].x, triple[1].y);
        double d02 = dist(triple[0].x, triple[0].y, triple[2].x, triple[2].y);
        double d12 = dist(triple[1].x, triple[1].y, triple[2].x, triple[2].y);
        // TL is the vertex opposite the longest side (the hypotenuse).
        Finder tl;
        Finder a;
        Finder b;
        if (d12 >= d01 && d12 >= d02) {
            tl = triple[0];
            a = triple[1];
            b = triple[2];
        } else if (d02 >= d01 && d02 >= d12) {
            tl = triple[1];
            a = triple[0];
            b = triple[2];
        } else {
            tl = triple[2];
            a = triple[0];
            b = triple[1];
        }
        double mAvg = (tl.module + a.module + b.module) / 3.0;
        if (mAvg <= 0) {
            return null;
        }
        // Orient: cross(TL→a, TL→b) > 0 means a = TR, b = BL (y down).
        Finder tr;
        Finder bl;
        double cross = (a.x - tl.x) * (b.y - tl.y) - (a.y - tl.y) * (b.x - tl.x);
        if (cross > 0) {
            tr = a;
            bl = b;
        } else if (cross < 0) {
            tr = b;
            bl = a;
        } else {
            return null;
        }
        double legTR = dist(tl.x, tl.y, tr.x, tr.y);
        double legBL = dist(tl.x, tl.y, bl.x, bl.y);
        if (legTR < 6.0 * mAvg || legBL < 6.0 * mAvg) {
            return null; // finders too close — not three corners of one QR
        }
        double maxLeg = Math.max(legTR, legBL);
        if (maxLeg - Math.min(legTR, legBL) > 0.5 * maxLeg) {
            return null; // legs of a square QR cannot differ this much
        }
        return new Finder[]{tl, tr, bl};
    }

    private static double dist(double x1, double y1, double x2, double y2) {
        double dx = x2 - x1;
        double dy = y2 - y1;
        return Math.sqrt(dx * dx + dy * dy);
    }

    // ---- phase 4: the affine transform -------------------------------------

    /**
     * The exact 3-point affine solve: the finder centers map to the module
     * coordinates (3.5, 3.5), (size-3.5, 3.5), (3.5, size-3.5). Returns
     * {a, b, c, d, e, f} with px = a*u + b*v + c, py = d*u + e*v + f, or
     * {@code null} when the system is singular.
     */
    static double[] solveAffine(Finder[] f, int size) {
        double[] u = {3.5, size - 3.5, 3.5};
        double[] v = {3.5, 3.5, size - 3.5};
        double[] xs = {f[0].x, f[1].x, f[2].x};
        double[] ys = {f[0].y, f[1].y, f[2].y};
        double[] cx = leastSquaresAffine(u, v, xs);
        double[] cy = leastSquaresAffine(u, v, ys);
        if (cx == null || cy == null) {
            return null;
        }
        return new double[]{cx[0], cx[1], cx[2], cy[0], cy[1], cy[2]};
    }

    /**
     * Least-squares affine fit px = a*u + b*v + c (or py) through all the
     * given point pairs; returns {a, b, c} or null when singular.
     */
    private static double[] leastSquaresAffine(double[] us, double[] vs, double[] targets) {
        int n = us.length;
        if (n < 3 || vs.length != n || targets.length != n) {
            return null;
        }
        double suu = 0;
        double suv = 0;
        double su = 0;
        double svv = 0;
        double sv = 0;
        double suT = 0;
        double svT = 0;
        double sT = 0;
        for (int i = 0; i < n; i++) {
            double u = us[i];
            double v = vs[i];
            double t = targets[i];
            suu += u * u;
            suv += u * v;
            su += u;
            svv += v * v;
            sv += v;
            suT += u * t;
            svT += v * t;
            sT += t;
        }
        double[][] m = {{suu, suv, su}, {suv, svv, sv}, {su, sv, n}};
        double[] rhs = {suT, svT, sT};
        return solve3(m, rhs);
    }

    /** Solve a 3x3 linear system by Gauss-Jordan; null when singular. */
    static double[] solve3(double[][] matrix, double[] rhs) {
        double[][] a = new double[3][3];
        double[] b = new double[3];
        for (int i = 0; i < 3; i++) {
            System.arraycopy(matrix[i], 0, a[i], 0, 3);
            b[i] = rhs[i];
        }
        for (int col = 0; col < 3; col++) {
            int pivot = col;
            for (int row = col + 1; row < 3; row++) {
                if (Math.abs(a[row][col]) > Math.abs(a[pivot][col])) {
                    pivot = row;
                }
            }
            if (Math.abs(a[pivot][col]) < 1e-12) {
                return null;
            }
            if (pivot != col) {
                double[] tmpRow = a[pivot];
                a[pivot] = a[col];
                a[col] = tmpRow;
                double tmpB = b[pivot];
                b[pivot] = b[col];
                b[col] = tmpB;
            }
            for (int row = col + 1; row < 3; row++) {
                double factor = a[row][col] / a[col][col];
                for (int k = col; k < 3; k++) {
                    a[row][k] -= factor * a[col][k];
                }
                b[row] -= factor * b[col];
            }
        }
        double[] x = new double[3];
        for (int row = 2; row >= 0; row--) {
            double sum = b[row];
            for (int k = row + 1; k < 3; k++) {
                sum -= a[row][k] * x[k];
            }
            x[row] = sum / a[row][row];
        }
        return x;
    }

    /**
     * The alignment refinement (§13.10 phase 4): the last alignment pattern
     * of versions ≥ 2 sits at the module center (A+0.5, A+0.5), A =
     * ALIGN_POS[v][last]. When the searched pattern deviates from the
     * predicted pixel by more than 0.75 modules, the affine is re-fit by
     * 4-point least squares (the three finders plus the alignment center).
     * Returns the refined coefficients, or {@code null} to keep the base.
     */
    private static double[] refineWithAlignment(double[] affine, Finder[] f,
                                                boolean[][] bin, int width, int height,
                                                double moduleSize, int version, int size) {
        int a = ALIGN_POS[version][ALIGN_POS[version].length - 1];
        double u = a + 0.5;
        double v = a + 0.5;
        double ex = affine[0] * u + affine[1] * v + affine[2];
        double ey = affine[3] * u + affine[4] * v + affine[5];
        int reach = Math.max(3, (int) Math.ceil(2.0 * moduleSize));
        int step = Math.max(1, (int) Math.round(moduleSize));
        double bestDist = Double.MAX_VALUE;
        double bestX = 0;
        double bestY = 0;
        int cx0 = (int) Math.round(ex);
        int cy0 = (int) Math.round(ey);
        for (int dy = -reach; dy <= reach; dy += step) {
            for (int dx = -reach; dx <= reach; dx += step) {
                int px = cx0 + dx;
                int py = cy0 + dy;
                if (px < 0 || py < 0 || px >= width || py >= height) {
                    continue;
                }
                if (!bin[py][px]) {
                    continue; // the alignment center is dark
                }
                // The 8 neighbours one module away are the light inner ring.
                boolean ringLight = true;
                for (int oy = -step; oy <= step && ringLight; oy += step) {
                    for (int ox = -step; ox <= step; ox += step) {
                        if (ox == 0 && oy == 0) {
                            continue;
                        }
                        int qx = px + ox;
                        int qy = py + oy;
                        if (qx < 0 || qy < 0 || qx >= width || qy >= height
                                || bin[qy][qx]) {
                            ringLight = false;
                            break;
                        }
                    }
                }
                if (!ringLight) {
                    continue;
                }
                double d = dist(px, py, ex, ey);
                if (d < bestDist) {
                    bestDist = d;
                    bestX = px;
                    bestY = py;
                }
            }
        }
        if (bestDist == Double.MAX_VALUE) {
            return null; // no alignment pattern found: keep the base affine
        }
        if (bestDist <= 0.75 * moduleSize) {
            return null; // already aligned: the base affine stands
        }
        double[] uu = {3.5, size - 3.5, 3.5, u};
        double[] vv = {3.5, 3.5, size - 3.5, v};
        double[] pxs = {f[0].x, f[1].x, f[2].x, bestX};
        double[] pys = {f[0].y, f[1].y, f[2].y, bestY};
        double[] nx = leastSquaresAffine(uu, vv, pxs);
        double[] ny = leastSquaresAffine(uu, vv, pys);
        if (nx == null || ny == null) {
            return null;
        }
        return new double[]{nx[0], nx[1], nx[2], ny[0], ny[1], ny[2]};
    }

    // ---- phase 5: grid sampling --------------------------------------------

    /**
     * Sample every module center (forward-mapped through the affine) into
     * the bit matrix; out-of-bounds samples are light.
     */
    static byte[][] sampleGrid(double[] affine, int size, boolean[][] bin,
                               int width, int height) {
        byte[][] grid = new byte[size][size];
        double a = affine[0];
        double b = affine[1];
        double c = affine[2];
        double d = affine[3];
        double e = affine[4];
        double f = affine[5];
        for (int r = 0; r < size; r++) {
            for (int col = 0; col < size; col++) {
                double u = col + 0.5;
                double v = r + 0.5;
                int px = (int) Math.round(a * u + b * v + c);
                int py = (int) Math.round(d * u + e * v + f);
                if (px >= 0 && py >= 0 && px < width && py < height) {
                    grid[r][col] = bin[py][px] ? (byte) 1 : 0;
                }
            }
        }
        return grid;
    }

    /**
     * The version information check for versions ≥ 7 (§13.10 phase 3):
     * both 3x6 copies are read and BCH-corrected; at least one copy must
     * decode to the candidate version.
     */
    private static boolean versionInfoConfirms(byte[][] grid, int size, int version) {
        int blockA = 0;
        int blockB = 0;
        for (int i = 0; i < 18; i++) {
            int col = size - 11 + (i % 3);
            int row = i / 3;
            blockA |= (grid[row][col] & 1) << i;
            blockB |= (grid[col][row] & 1) << i;
        }
        return versionInfoDecode(blockA) == version
                || versionInfoDecode(blockB) == version;
    }

    /** Nearest valid version 7..10 for an 18-bit version-info word, or -1. */
    static int versionInfoDecode(int bits) {
        int bestVersion = -1;
        int bestDist = 4; // BCH(18,6) corrects up to 3 errors
        for (int v = 7; v <= 10; v++) {
            int d = Integer.bitCount(bits ^ versionBits(v));
            if (d < bestDist) {
                bestDist = d;
                bestVersion = v;
            }
        }
        return bestVersion;
    }

    // ==== phases 6–9: bit matrix → payload string ===========================

    /**
     * Phases 6–9 in order: format information, unmask + data read,
     * deinterleave + Reed–Solomon correction, byte-mode segment reading.
     * Returns the payload string or {@code null}.
     */
    private static String phases6To9(byte[][] modules, int version) {
        int size = 17 + 4 * version;

        // Phase 6: format information (both copies, BCH).
        int format = readFormat(modules, size);
        if (format < 0) {
            return null;
        }
        int ecBits = (format >>> 3) & 3;
        int mask = format & 7;
        int[][] table;
        if (ecBits == EC_BITS_L) {
            table = BLOCKS_L;
        } else if (ecBits == EC_BITS_M) {
            table = BLOCKS_M;
        } else {
            return null; // Q/H are outside the decoder scope
        }

        // Phases 7 + data read: unmask the data area and collect codewords.
        boolean[][] isFunc = buildFunctionMap(version, size);
        int[] info = table[version];
        int ecLen = info[0];
        int group1Blocks = info[1];
        int group1Data = info[2];
        int group2Blocks = info.length > 3 ? info[3] : 0;
        int group2Data = info.length > 3 ? info[4] : 0;
        int blocks = group1Blocks + group2Blocks;
        int dataTotal = group1Blocks * group1Data + group2Blocks * group2Data;
        int totalCw = dataTotal + blocks * ecLen;
        if (totalCw != TOTAL_CODEWORDS[version]) {
            return null; // table inconsistency (never expected)
        }
        int totalBits = totalCw * 8;
        int[] codewords = new int[totalCw];
        int bitIndex = 0;
        for (int right = size - 1; right >= 1; right -= 2) {
            if (right == 6) {
                right = 5; // skip the vertical timing column
            }
            boolean upward = ((right + 1) & 2) == 0;
            for (int vert = 0; vert < size; vert++) {
                int row = upward ? size - 1 - vert : vert;
                for (int j = 0; j < 2; j++) {
                    int col = right - j;
                    if (isFunc[row][col]) {
                        continue;
                    }
                    if (bitIndex < totalBits) {
                        int bit = (modules[row][col] & 1)
                                ^ (maskFlips(mask, col, row) ? 1 : 0);
                        if (bit != 0) {
                            codewords[bitIndex >>> 3] |= 1 << (7 - (bitIndex & 7));
                        }
                        bitIndex++;
                    }
                }
            }
        }
        if (bitIndex < totalBits) {
            return null;
        }

        // Phase 8: deinterleave per the version/EC block table + RS correct.
        int[] dataLens = new int[blocks];
        int bIdx = 0;
        for (int i = 0; i < group1Blocks; i++) {
            dataLens[bIdx++] = group1Data;
        }
        for (int i = 0; i < group2Blocks; i++) {
            dataLens[bIdx++] = group2Data;
        }
        int[][] blockCw = new int[blocks][];
        for (int b = 0; b < blocks; b++) {
            blockCw[b] = new int[dataLens[b] + ecLen];
        }
        int pos = 0;
        int maxData = Math.max(group1Data, group2Data);
        for (int i = 0; i < maxData; i++) {
            for (int b = 0; b < blocks; b++) {
                if (i < dataLens[b]) {
                    blockCw[b][i] = codewords[pos++];
                }
            }
        }
        for (int i = 0; i < ecLen; i++) {
            for (int b = 0; b < blocks; b++) {
                blockCw[b][dataLens[b] + i] = codewords[pos++];
            }
        }
        if (pos != totalCw) {
            return null;
        }
        int[] data = new int[dataTotal];
        int dPos = 0;
        for (int b = 0; b < blocks; b++) {
            if (!rsCorrect(blockCw[b], ecLen)) {
                return null; // correction failure → null (§13.10)
            }
            for (int i = 0; i < dataLens[b]; i++) {
                data[dPos++] = blockCw[b][i];
            }
        }

        // Phase 9: exactly one byte-mode segment plus the terminator.
        return readByteSegment(data, version);
    }

    /** Read both format-info copies and BCH-correct them; -1 on failure. */
    static int readFormat(byte[][] modules, int size) {
        int copy1 = 0;
        int copy2 = 0;
        for (int i = 0; i <= 5; i++) {
            copy1 |= (modules[i][8] & 1) << i;
        }
        copy1 |= (modules[7][8] & 1) << 6;
        copy1 |= (modules[8][8] & 1) << 7;
        copy1 |= (modules[8][7] & 1) << 8;
        for (int k = 9; k < 15; k++) {
            copy1 |= (modules[8][14 - k] & 1) << k;
        }
        for (int m = 0; m < 8; m++) {
            copy2 |= (modules[8][size - 1 - m] & 1) << m;
        }
        for (int n = 8; n < 15; n++) {
            copy2 |= (modules[size - 15 + n][8] & 1) << n;
        }
        int bestData = -1;
        int bestDist = 4; // BCH(15,5) corrects up to 3 errors
        for (int ecBits : new int[]{EC_BITS_L, EC_BITS_M}) {
            for (int mask = 0; mask < 8; mask++) {
                int code = formatBits(ecBits, mask);
                int d1 = Integer.bitCount(copy1 ^ code);
                int d2 = Integer.bitCount(copy2 ^ code);
                int d = Math.min(d1, d2);
                if (d < bestDist) {
                    bestDist = d;
                    bestData = (ecBits << 3) | mask;
                }
            }
        }
        return bestData;
    }

    /** The function-module map of a version (non-data cells). */
    static boolean[][] buildFunctionMap(int version, int size) {
        boolean[][] f = new boolean[size][size];
        // Finders and their separators.
        int[][] corners = {{0, 0}, {0, size - 7}, {size - 7, 0}};
        for (int[] c : corners) {
            for (int dr = -1; dr <= 7; dr++) {
                for (int dc = -1; dc <= 7; dc++) {
                    int r = c[0] + dr;
                    int col = c[1] + dc;
                    if (r >= 0 && col >= 0 && r < size && col < size) {
                        f[r][col] = true;
                    }
                }
            }
        }
        // Timing patterns.
        for (int i = 8; i < size - 8; i++) {
            f[6][i] = true;
            f[i][6] = true;
        }
        // Alignment patterns.
        int[] pos = ALIGN_POS[version];
        for (int i = 0; i < pos.length; i++) {
            for (int j = 0; j < pos.length; j++) {
                if ((i == 0 && j == 0)
                        || (i == 0 && j == pos.length - 1)
                        || (i == pos.length - 1 && j == 0)) {
                    continue;
                }
                int cr = pos[i];
                int cc = pos[j];
                for (int dr = -2; dr <= 2; dr++) {
                    for (int dc = -2; dc <= 2; dc++) {
                        f[cr + dr][cc + dc] = true;
                    }
                }
            }
        }
        // Format information cells and the fixed dark module.
        for (int i = 0; i <= 5; i++) {
            f[i][8] = true;
        }
        f[7][8] = true;
        f[8][8] = true;
        f[8][7] = true;
        for (int k = 9; k < 15; k++) {
            f[8][14 - k] = true;
        }
        for (int m = 0; m < 8; m++) {
            f[8][size - 1 - m] = true;
        }
        for (int n = 8; n < 15; n++) {
            f[size - 15 + n][8] = true;
        }
        f[size - 8][8] = true;
        // Version information blocks (versions ≥ 7).
        if (version >= 7) {
            for (int i = 0; i < 18; i++) {
                int col = size - 11 + (i % 3);
                int row = i / 3;
                f[row][col] = true;
                f[col][row] = true;
            }
        }
        return f;
    }

    /**
     * Reed–Solomon error correction of one block over GF(256), primitive
     * polynomial 0x11d, generator roots α^0..α^(nsym-1). Returns false
     * when the block has more errors than the code can correct or when
     * the syndromes do not clear.
     */
    static boolean rsCorrect(int[] r, int nsym) {
        int n = r.length;
        int[] synd = new int[nsym];
        boolean any = false;
        for (int i = 0; i < nsym; i++) {
            int x = GF_EXP[i];
            int val = 0;
            for (int j = 0; j < n; j++) {
                val = gfMul(val, x) ^ r[j];
            }
            synd[i] = val;
            if (val != 0) {
                any = true;
            }
        }
        if (!any) {
            return true;
        }
        // Berlekamp–Massey: error locator C(x) = 1 + C[1]x + ... .
        int[] c = new int[nsym + 1];
        int[] bPoly = new int[nsym + 1];
        c[0] = 1;
        bPoly[0] = 1;
        int locatorDegree = 0;
        int m = 1;
        int b = 1;
        for (int idx = 0; idx < nsym; idx++) {
            int d = synd[idx];
            for (int i = 1; i <= locatorDegree; i++) {
                d ^= gfMul(c[i], synd[idx - i]);
            }
            if (d == 0) {
                m++;
                continue;
            }
            int[] previous = c.clone();
            int coef = gfMul(d, gfInv(b));
            for (int i = 0; i + m <= nsym; i++) {
                c[i + m] ^= gfMul(coef, bPoly[i]);
            }
            if (2 * locatorDegree <= idx) {
                locatorDegree = idx + 1 - locatorDegree;
                bPoly = previous;
                b = d;
                m = 1;
            } else {
                m++;
            }
        }
        if (locatorDegree == 0 || 2 * locatorDegree > nsym) {
            return false;
        }
        // Chien search: positions i where C(X_i^-1) = 0, X_i = α^(n-1-i).
        int[] errIndex = new int[locatorDegree];
        int[] errX = new int[locatorDegree];
        int found = 0;
        for (int i = 0; i < n; i++) {
            int posExp = n - 1 - i;
            int x = GF_EXP[posExp % 255];
            int xInv = gfInv(x);
            int val = 0;
            int power = 1;
            for (int k = 0; k <= locatorDegree; k++) {
                val ^= gfMul(c[k], power);
                power = gfMul(power, xInv);
            }
            if (val == 0) {
                if (found >= locatorDegree) {
                    return false;
                }
                errIndex[found] = i;
                errX[found] = x;
                found++;
            }
        }
        if (found != locatorDegree) {
            return false;
        }
        // Error evaluator Ω(x) = S(x) * C(x) mod x^nsym.
        int[] omega = new int[nsym];
        for (int t = 0; t < nsym; t++) {
            int val = 0;
            for (int i = 0; i <= t && i <= locatorDegree; i++) {
                val ^= gfMul(synd[t - i], c[i]);
            }
            omega[t] = val;
        }
        for (int k = 0; k < locatorDegree; k++) {
            int x = errX[k];
            int xInv = gfInv(x);
            int om = 0;
            int power = 1;
            for (int t = 0; t < nsym; t++) {
                om ^= gfMul(omega[t], power);
                power = gfMul(power, xInv);
            }
            int deriv = 0;
            int power2 = 1; // xInv^(k-1) for odd k: starts xInv^0
            int xInv2 = gfMul(xInv, xInv);
            for (int kk = 1; kk <= locatorDegree; kk += 2) {
                deriv ^= gfMul(c[kk], power2);
                power2 = gfMul(power2, xInv2);
            }
            if (deriv == 0) {
                return false;
            }
            int magnitude = gfMul(x, gfMul(om, gfInv(deriv)));
            r[errIndex[k]] ^= magnitude;
        }
        // The syndromes must now vanish.
        for (int i = 0; i < nsym; i++) {
            int x = GF_EXP[i];
            int val = 0;
            for (int j = 0; j < n; j++) {
                val = gfMul(val, x) ^ r[j];
            }
            if (val != 0) {
                return false;
            }
        }
        return true;
    }

    /**
     * Phase 9: the corrected data bitstream must hold exactly one byte
     * mode segment (mode 0100) followed by the 0000 terminator, then the
     * payload bytes. Returns the UTF-8 string, or null on any violation.
     */
    private static String readByteSegment(int[] data, int version) {
        int totalBits = data.length * 8;
        int bitPos = 0;
        if (totalBits < 12) {
            return null;
        }
        int mode = readBits(data, bitPos, 4);
        if (mode != 4) {
            return null; // not byte mode
        }
        bitPos += 4;
        int countBits = version <= 9 ? 8 : 16;
        if (bitPos + countBits > totalBits) {
            return null;
        }
        int length = readBits(data, bitPos, countBits);
        bitPos += countBits;
        if (length < 0 || bitPos + length * 8 + 4 > totalBits) {
            return null;
        }
        byte[] payload = new byte[length];
        for (int i = 0; i < length; i++) {
            payload[i] = (byte) readBits(data, bitPos, 8);
            bitPos += 8;
        }
        int terminator = readBits(data, bitPos, 4);
        if (terminator != 0) {
            return null;
        }
        try {
            CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT);
            return decoder.decode(ByteBuffer.wrap(payload)).toString();
        } catch (CharacterCodingException e) {
            return null;
        }
    }

    /** Read {@code count} bits (MSB first) from a byte array at bitPos. */
    private static int readBits(int[] data, int bitPos, int count) {
        int value = 0;
        for (int i = 0; i < count; i++) {
            int p = bitPos + i;
            if (p >= data.length * 8) {
                return -1;
            }
            int bit = (data[p >>> 3] >>> (7 - (p & 7))) & 1;
            value = (value << 1) | bit;
        }
        return value;
    }

    // ==== Android-only below this line: Bitmap helpers =======================

    /**
     * The BT.601 luminance byte of one ARGB pixel: (77 R + 150 G + 29 B)
     * >> 8. Shared by {@link #decodeBitmap(android.graphics.Bitmap)} and
     * the golden PNG tests, so both use the exact same formula.
     */
    static byte lumaFromArgb(int argb) {
        int r = (argb >>> 16) & 0xFF;
        int g = (argb >>> 8) & 0xFF;
        int b = argb & 0xFF;
        return (byte) ((77 * r + 150 * g + 29 * b) >> 8);
    }

    /**
     * Convert an ARGB bitmap to the luminance raster and call {@link
     * #decode(byte[], int, int)} (§13.10). Android-only.
     */
    public static String decodeBitmap(android.graphics.Bitmap bmp) {
        if (bmp == null) {
            return null;
        }
        int width = bmp.getWidth();
        int height = bmp.getHeight();
        if (width <= 0 || height <= 0) {
            return null;
        }
        int[] pixels = new int[width * height];
        bmp.getPixels(pixels, 0, width, 0, 0, width, height);
        byte[] luma = new byte[width * height];
        for (int i = 0; i < luma.length; i++) {
            luma[i] = lumaFromArgb(pixels[i]);
        }
        return decode(luma, width, height);
    }
}
