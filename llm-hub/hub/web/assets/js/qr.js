// qr.js — the dependency-free QR encoder of the provisioning QRs
// (plan §17.10 step 6, §11.5): byte mode, error correction level L,
// versions 1–10, canvas rendering. No libraries, no network.
//
// The tables below are transcribed from ISO/IEC 18004 (Table 9 block
// structure, Annex E alignment positions, Table C.1 version bits,
// Table C.2 format bits). A payload longer than the v10-L capacity
// (271 bytes) fails the render with an explicit error — never
// truncation.

window.QR = (function () {
  "use strict";

  // --- tables (versions 1–10, level L) -------------------------------

  // Block structure, level L: [ecPerBlock, group1Blocks, group1Data,
  // group2Blocks?, group2Data?]. Data codewords = group1Blocks *
  // group1Data (+ group2 * group2Data).
  var BLOCKS_L = [
    null,
    [7, 1, 19],
    [10, 1, 34],
    [15, 1, 55],
    [20, 1, 80],
    [26, 1, 108],
    [18, 2, 68],
    [20, 2, 78],
    [24, 2, 97],
    [30, 2, 116],
    [18, 2, 68, 2, 69]
  ];

  // Alignment pattern centers per version (Annex E).
  var ALIGN_POS = [
    null,
    [],
    [6, 18],
    [6, 22],
    [6, 26],
    [6, 30],
    [6, 34],
    [6, 22, 38],
    [6, 24, 42],
    [6, 26, 46],
    [6, 28, 50]
  ];

  // The byte-mode capacity of the largest supported version (v10-L);
  // payloads beyond it fail the render.
  var MAX_PAYLOAD_BYTES = 271;

  // Error correction level L format bits (ISO/IEC 18004 Table 25).
  var LEVEL_L_BITS = 1;

  // --- GF(256) arithmetic (primitive polynomial 0x11d) ---------------

  var GF_EXP = new Uint8Array(512);
  var GF_LOG = new Uint8Array(256);
  (function initGF() {
    var x = 1;
    for (var i = 0; i < 255; i++) {
      GF_EXP[i] = x;
      GF_LOG[x] = i;
      x <<= 1;
      if (x & 0x100) x ^= 0x11d;
    }
    for (var j = 255; j < 512; j++) GF_EXP[j] = GF_EXP[j - 255];
  })();

  function gfMul(a, b) {
    if (a === 0 || b === 0) return 0;
    return GF_EXP[GF_LOG[a] + GF_LOG[b]];
  }

  // The Reed–Solomon generator polynomial of degree n, highest power
  // first: [1, g1, ..., gn]. Cached per degree.
  var genCache = {};
  function rsGenerator(n) {
    if (genCache[n]) return genCache[n];
    var g = [1];
    for (var i = 0; i < n; i++) {
      var next = new Array(g.length + 1).fill(0);
      var a = GF_EXP[i];
      for (var j = 0; j < g.length; j++) {
        next[j] ^= g[j]; // x * g
        next[j + 1] ^= gfMul(g[j], a); // alpha^i * g
      }
      g = next;
    }
    genCache[n] = g;
    return g;
  }

  // The error correction codewords of one data block (synthetic
  // polynomial division over GF(256)).
  function rsEncode(data, ecLen) {
    var g = rsGenerator(ecLen);
    var rem = new Array(ecLen).fill(0);
    for (var i = 0; i < data.length; i++) {
      var coef = data[i] ^ rem[0];
      rem.shift();
      rem.push(0);
      if (coef !== 0) {
        for (var j = 0; j < ecLen; j++) rem[j] ^= gfMul(g[j + 1], coef);
      }
    }
    return rem;
  }

  // --- capacity and version choice -----------------------------------

  function dataCodewords(version) {
    var b = BLOCKS_L[version];
    var n = b[1] * b[2];
    if (b.length > 3) n += b[3] * b[4];
    return n;
  }

  // The byte-mode capacity of one version: the data codeword bits
  // minus the mode indicator (4) and the character count indicator
  // (8 bits for v1–9, 16 bits for v10+).
  function byteCapacity(version) {
    var countBits = version <= 9 ? 8 : 16;
    return Math.floor((dataCodewords(version) * 8 - 4 - countBits) / 8);
  }

  // --- bit buffer and data encoding ----------------------------------

  function BitBuffer() {
    this.bits = [];
  }
  BitBuffer.prototype.push = function (value, width) {
    for (var i = width - 1; i >= 0; i--) this.bits.push((value >>> i) & 1);
  };

  // The data codewords of the payload: mode 0100 (byte), the character
  // count, the UTF-8 bytes, the terminator, the byte-boundary padding
  // and the 0xEC/0x11 pad codewords. Byte mode carries UTF-8 bytes —
  // the de facto standard encoding; the provisioning payloads are
  // ASCII anyway.
  function encodeDataCodewords(bytes, version) {
    var cap = dataCodewords(version) * 8;
    var buf = new BitBuffer();
    buf.push(0b0100, 4); // byte mode
    buf.push(bytes.length, version <= 9 ? 8 : 16);
    for (var i = 0; i < bytes.length; i++) buf.push(bytes[i], 8);
    var term = Math.min(4, cap - buf.bits.length);
    buf.push(0, term); // terminator
    buf.push(0, (8 - (buf.bits.length % 8)) % 8); // byte boundary
    var pad = [0xec, 0x11];
    var pi = 0;
    while (buf.bits.length < cap) {
      buf.push(pad[pi % 2], 8);
      pi++;
    }
    var out = new Uint8Array(dataCodewords(version));
    for (var k = 0; k < buf.bits.length; k += 8) {
      var b = 0;
      for (var j = 0; j < 8; j++) b = (b << 1) | buf.bits[k + j];
      out[k / 8] = b;
    }
    return out;
  }

  // Split the data codewords into the version's blocks, compute the
  // error correction codewords and interleave (data columns first,
  // then the error correction columns).
  function interleave(data, version) {
    var b = BLOCKS_L[version];
    var ecLen = b[0];
    var blocks = [];
    var off = 0;
    function addGroup(count, size) {
      for (var i = 0; i < count; i++) {
        var d = data.subarray(off, off + size);
        off += size;
        blocks.push({ data: d, ec: rsEncode(d, ecLen) });
      }
    }
    addGroup(b[1], b[2]);
    if (b.length > 3) addGroup(b[3], b[4]);

    var out = [];
    var maxData = 0;
    for (var i = 0; i < blocks.length; i++) {
      if (blocks[i].data.length > maxData) maxData = blocks[i].data.length;
    }
    for (var col = 0; col < maxData; col++) {
      for (var blk = 0; blk < blocks.length; blk++) {
        if (col < blocks[blk].data.length) out.push(blocks[blk].data[col]);
      }
    }
    for (var e = 0; e < ecLen; e++) {
      for (var blk2 = 0; blk2 < blocks.length; blk2++) out.push(blocks[blk2].ec[e]);
    }
    return Uint8Array.from(out);
  }

  // --- matrix construction -------------------------------------------

  // The eight mask patterns; the arguments are (column, row) per
  // ISO/IEC 18004 Table 23.
  var MASKS = [
    function (x, y) { return (x + y) % 2 === 0; },
    function (x, y) { return y % 2 === 0; },
    function (x, y) { return x % 3 === 0; },
    function (x, y) { return (x + y) % 3 === 0; },
    function (x, y) { return (Math.floor(x / 3) + Math.floor(y / 2)) % 2 === 0; },
    function (x, y) { return ((x * y) % 2) + ((x * y) % 3) === 0; },
    function (x, y) { return (((x * y) % 2) + ((x * y) % 3)) % 2 === 0; },
    function (x, y) { return (((x + y) % 2) + ((x * y) % 3)) % 2 === 0; }
  ];

  function setMod(modules, isFunc, size, row, col, value) {
    modules[row * size + col] = value ? 1 : 0;
    isFunc[row * size + col] = 1;
  }

  // The finder patterns with their separators (three corners).
  function drawFinders(modules, isFunc, size) {
    var corners = [
      [0, 0],
      [0, size - 7],
      [size - 7, 0]
    ];
    for (var c = 0; c < corners.length; c++) {
      var r0 = corners[c][0];
      var c0 = corners[c][1];
      for (var dr = -1; dr <= 7; dr++) {
        for (var dc = -1; dc <= 7; dc++) {
          var r = r0 + dr;
          var col = c0 + dc;
          if (r < 0 || col < 0 || r >= size || col >= size) continue;
          var ring = Math.max(Math.abs(dr - 3), Math.abs(dc - 3));
          var value = dr >= 0 && dr <= 6 && dc >= 0 && dc <= 6 && ring !== 2 ? 1 : 0;
          setMod(modules, isFunc, size, r, col, value);
        }
      }
    }
  }

  // The timing patterns (row 6 and column 6 between the finders).
  function drawTiming(modules, isFunc, size) {
    for (var i = 8; i < size - 8; i++) {
      var v = i % 2 === 0 ? 1 : 0;
      setMod(modules, isFunc, size, 6, i, v);
      setMod(modules, isFunc, size, i, 6, v);
    }
  }

  // The alignment patterns (5x5), skipping the three centers that
  // overlap the finder patterns.
  function drawAlignments(modules, isFunc, size, version) {
    var pos = ALIGN_POS[version];
    for (var i = 0; i < pos.length; i++) {
      for (var j = 0; j < pos.length; j++) {
        if ((i === 0 && j === 0) || (i === 0 && j === pos.length - 1) ||
            (i === pos.length - 1 && j === 0)) continue;
        var cr = pos[i];
        var cc = pos[j];
        for (var dr = -2; dr <= 2; dr++) {
          for (var dc = -2; dc <= 2; dc++) {
            var ring = Math.max(Math.abs(dr), Math.abs(dc));
            setMod(modules, isFunc, size, cr + dr, cc + dc, ring !== 1 ? 1 : 0);
          }
        }
      }
    }
  }

  // The format information cells (both copies) — reserved before the
  // data placement, filled with the real bits after the mask choice.
  function formatCells(size) {
    var cells = [];
    for (var i = 0; i <= 5; i++) cells.push([i, 8]); // rows 0–5, column 8
    cells.push([7, 8]);
    cells.push([8, 8]);
    cells.push([8, 7]); // between the corner and the timing column
    for (var k = 9; k < 15; k++) cells.push([8, 14 - k]); // row 8, columns 5–0
    for (var m = 0; m < 8; m++) cells.push([8, size - 1 - m]); // second copy
    for (var n = 8; n < 15; n++) cells.push([size - 15 + n, 8]);
    cells.push([size - 8, 8]); // the dark module
    return cells;
  }

  // Reserve the format cells without a value (the dark module gets
  // its fixed value).
  function reserveFormat(modules, isFunc, size) {
    var cells = formatCells(size);
    for (var i = 0; i < cells.length; i++) {
      var r = cells[i][0];
      var c = cells[i][1];
      if (r === size - 8 && c === 8) {
        setMod(modules, isFunc, size, r, c, 1); // always dark
      } else {
        modules[r * size + c] = 0;
        isFunc[r * size + c] = 1;
      }
    }
  }

  // The 15 format bits of (level, mask): BCH(15,5) with the generator
  // 0x537, masked with 0x5412 (ISO/IEC 18004 Table C.1).
  function formatBits(mask) {
    var data = (LEVEL_L_BITS << 3) | mask;
    var rem = data;
    for (var i = 0; i < 10; i++) rem = (rem << 1) ^ ((rem >>> 9) * 0x537);
    return ((data << 10) | rem) ^ 0x5412;
  }

  // Write the format bits into both copies.
  function writeFormat(modules, size, mask) {
    var bits = formatBits(mask);
    var bit = function (i) { return (bits >>> i) & 1; };
    for (var i = 0; i <= 5; i++) modules[i * size + 8] = bit(i);
    modules[7 * size + 8] = bit(6);
    modules[8 * size + 8] = bit(7);
    modules[8 * size + 7] = bit(8);
    for (var k = 9; k < 15; k++) modules[8 * size + (14 - k)] = bit(k);
    for (var m = 0; m < 8; m++) modules[8 * size + (size - 1 - m)] = bit(m);
    for (var n = 8; n < 15; n++) modules[(size - 15 + n) * size + 8] = bit(n);
    modules[(size - 8) * size + 8] = 1; // dark module
  }

  // The 18 version information bits (BCH(18,6), generator 0x1F25) of
  // versions 7–10, written into both 3x6 copies.
  function versionBits(version) {
    var rem = version;
    for (var i = 0; i < 12; i++) rem = (rem << 1) ^ ((rem >>> 11) * 0x1f25);
    return (version << 12) | rem;
  }

  function writeVersion(modules, isFunc, size, version) {
    var bits = versionBits(version);
    for (var i = 0; i < 18; i++) {
      var bit = (bits >>> i) & 1;
      var a = size - 11 + (i % 3);
      var b = Math.floor(i / 3);
      setMod(modules, isFunc, size, b, a, bit); // top-right block
      setMod(modules, isFunc, size, a, b, bit); // bottom-left block
    }
  }

  // Reserve the version information areas (versions 7+).
  function reserveVersion(modules, isFunc, size) {
    for (var i = 0; i < 18; i++) {
      var a = size - 11 + (i % 3);
      var b = Math.floor(i / 3);
      isFunc[b * size + a] = 1;
      isFunc[a * size + b] = 1;
    }
  }

  // The data placement: the two-column zigzag from the bottom-right
  // corner, skipping the vertical timing column and the function
  // modules; positions beyond the bitstream are remainder bits (0).
  function placementPositions(codewords, isFunc, size) {
    var totalBits = codewords.length * 8;
    var positions = [];
    var bitIdx = 0;
    for (var right = size - 1; right >= 1; right -= 2) {
      if (right === 6) right = 5; // skip the vertical timing column
      for (var vert = 0; vert < size; vert++) {
        var upward = ((right + 1) & 2) === 0;
        var row = upward ? size - 1 - vert : vert;
        for (var j = 0; j < 2; j++) {
          var col = right - j;
          if (isFunc[row * size + col]) continue;
          var bit = 0;
          if (bitIdx < totalBits) {
            bit = (codewords[bitIdx >>> 3] >>> (7 - (bitIdx & 7))) & 1;
            bitIdx++;
          }
          positions.push({ row: row, col: col, bit: bit });
        }
      }
    }
    return positions;
  }

  // --- penalty scoring (ISO/IEC 18004 clause 8.8.2) ------------------

  function penalty(modules, size) {
    var score = 0;
    var i, j, run, v;

    // Rule 1: runs of five or more same-colored modules (rows and
    // columns): 3 + (length - 5) each.
    for (i = 0; i < size; i++) {
      run = 1;
      for (j = 1; j < size; j++) {
        v = modules[i * size + j];
        if (v === modules[i * size + j - 1]) {
          run++;
        } else {
          if (run >= 5) score += 3 + (run - 5);
          run = 1;
        }
      }
      if (run >= 5) score += 3 + (run - 5);
      run = 1;
      for (j = 1; j < size; j++) {
        v = modules[j * size + i];
        if (v === modules[(j - 1) * size + i]) {
          run++;
        } else {
          if (run >= 5) score += 3 + (run - 5);
          run = 1;
        }
      }
      if (run >= 5) score += 3 + (run - 5);
    }

    // Rule 2: 2x2 blocks of same-colored modules: 3 each.
    for (i = 0; i < size - 1; i++) {
      for (j = 0; j < size - 1; j++) {
        v = modules[i * size + j];
        if (v === modules[i * size + j + 1] &&
            v === modules[(i + 1) * size + j] &&
            v === modules[(i + 1) * size + j + 1]) {
          score += 3;
        }
      }
    }

    // Rule 3: the finder-like patterns 10111010000 and 00001011101 in
    // every row and column: 40 each.
    var patA = "10111010000";
    var patB = "00001011101";
    function countPatterns(s) {
      var count = 0;
      for (var k = 0; k + 11 <= s.length; k++) {
        if (s.substr(k, 11) === patA || s.substr(k, 11) === patB) count++;
      }
      return count;
    }
    for (i = 0; i < size; i++) {
      var rowStr = "";
      var colStr = "";
      for (j = 0; j < size; j++) {
        rowStr += modules[i * size + j] ? "1" : "0";
        colStr += modules[j * size + i] ? "1" : "0";
      }
      score += 40 * countPatterns(rowStr);
      score += 40 * countPatterns(colStr);
    }

    // Rule 4: the deviation of the dark proportion from 50 percent:
    // 10 points per whole five percent step.
    var dark = 0;
    for (i = 0; i < modules.length; i++) dark += modules[i];
    var percent = Math.floor((dark * 100) / (size * size));
    score += Math.floor(Math.abs(percent - 50) / 5) * 10;

    return score;
  }

  // --- the encoder ----------------------------------------------------

  // Encode the text into the final module matrix: function patterns,
  // data, the best mask (lowest penalty), format and version bits.
  function encode(text) {
    var bytes = new TextEncoder().encode(text);
    if (bytes.length > MAX_PAYLOAD_BYTES) {
      return { ok: false, error: "payload_too_large" };
    }
    var version = 0;
    for (var v = 1; v <= 10; v++) {
      if (byteCapacity(v) >= bytes.length) {
        version = v;
        break;
      }
    }
    if (version === 0) return { ok: false, error: "payload_too_large" };

    var data = encodeDataCodewords(bytes, version);
    var codewords = interleave(data, version);

    var size = 17 + 4 * version;
    var modules = new Uint8Array(size * size);
    var isFunc = new Uint8Array(size * size);
    drawFinders(modules, isFunc, size);
    drawTiming(modules, isFunc, size);
    drawAlignments(modules, isFunc, size, version);
    reserveFormat(modules, isFunc, size);
    if (version >= 7) reserveVersion(modules, isFunc, size);

    var positions = placementPositions(codewords, isFunc, size);

    // Try every mask; keep the one with the lowest penalty.
    var best = null;
    for (var mask = 0; mask < 8; mask++) {
      var m = modules.slice();
      for (var p = 0; p < positions.length; p++) {
        var pos = positions[p];
        m[pos.row * size + pos.col] = pos.bit ^ (MASKS[mask](pos.col, pos.row) ? 1 : 0);
      }
      writeFormat(m, size, mask);
      if (version >= 7) writeVersion(m, isFunc, size, version);
      var pen = penalty(m, size);
      if (best === null || pen < best.pen) best = { mask: mask, pen: pen, modules: m };
    }

    return { ok: true, version: version, size: size, modules: best.modules, mask: best.mask };
  }

  // --- rendering ------------------------------------------------------

  // Render the payload into the canvas with a four-module quiet zone.
  // Returns {ok: true, version, size, pixels} or {ok: false, error}.
  function render(canvas, text, opts) {
    opts = opts || {};
    var enc = encode(text);
    if (!enc.ok) return enc;
    var quiet = 4;
    var total = enc.size + quiet * 2;
    var target = opts.size || 256;
    var scale = Math.max(1, Math.floor(target / total));
    var px = total * scale;
    canvas.width = px;
    canvas.height = px;
    var ctx = canvas.getContext("2d");
    if (!ctx) return { ok: false, error: "no_canvas_context" };
    ctx.fillStyle = opts.lightColor || "#ffffff";
    ctx.fillRect(0, 0, px, px);
    ctx.fillStyle = opts.darkColor || "#000000";
    for (var r = 0; r < enc.size; r++) {
      for (var c = 0; c < enc.size; c++) {
        if (enc.modules[r * enc.size + c]) {
          ctx.fillRect((quiet + c) * scale, (quiet + r) * scale, scale, scale);
        }
      }
    }
    return { ok: true, version: enc.version, size: enc.size, mask: enc.mask, pixels: px };
  }

  // The public surface (the settings page uses render only; the rest
  // is exported for the self-check harness).
  return {
    render: render,
    encode: encode,
    byteCapacity: byteCapacity,
    formatBits: formatBits,
    versionBits: versionBits,
    MAX_PAYLOAD_BYTES: MAX_PAYLOAD_BYTES
  };
})();
