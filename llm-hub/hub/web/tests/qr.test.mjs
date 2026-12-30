// QR provisioning contract tests (plan §11.5, §13.10, owner decision Q40):
// the npm `qrcode` package replaces the dependency-free qr.js, and the
// Android decoder contract must survive the swap — one BYTE-mode segment
// per payload (the decoder rejects numeric/alphanumeric segments as decode
// errors), error correction level L pinned, versions 1–10 only, and a real
// decode round trip (jsqr reads back the exact JSON payload from the
// rendered matrix). The tests use the production input form: the explicit
// `{ data, mode: "byte" }` segment QrImage passes.
import test from "node:test";
import assert from "node:assert/strict";
import QRCode from "qrcode";
import jsQR from "jsqr";

/** the two provisioning payloads of the API (GET /api/qr/lan, /api/qr/relay) */
const LAN_PAYLOAD = { v: 1, server: "http://192.168.1.6:8095", token: "d41d8cd98f00b204e9800998ecf8427e" };
const RELAY_PAYLOAD = {
  v: 1,
  relay: "wss://hub.example.invalid:443/ws",
  token: "0123456789abcdef0123456789abcdef",
  header: "X-Hub-Monitor",
};

/** the production input form: one pinned byte-mode segment (QrImage) */
function byteSegments(json) {
  return [{ data: json, mode: "byte" }];
}

/** rasterize the module matrix to RGBA (white field, dark modules) with the
 *  vanilla quiet zone; the decoder reads it back exactly as a browser would */
function rasterize(qr, scale = 4, quiet = 4) {
  const n = qr.modules.size;
  const size = (n + quiet * 2) * scale;
  const data = new Uint8ClampedArray(size * size * 4).fill(255);
  for (let row = 0; row < n; row++) {
    for (let col = 0; col < n; col++) {
      if (!qr.modules.data[row * n + col]) continue;
      for (let dy = 0; dy < scale; dy++) {
        for (let dx = 0; dx < scale; dx++) {
          const x = (col + quiet) * scale + dx;
          const y = (row + quiet) * scale + dy;
          const i = (y * size + x) * 4;
          data[i] = 0;
          data[i + 1] = 0;
          data[i + 2] = 0;
        }
      }
    }
  }
  return { data, size };
}

test("the pinned byte segment encodes the JSON payload as ONE byte-mode QR", () => {
  const json = JSON.stringify(LAN_PAYLOAD);
  const qr = QRCode.create(byteSegments(json), { errorCorrectionLevel: "L" });
  // one byte segment — the string optimizer would split this payload into
  // mixed Numeric/Alphanumeric/Byte runs, which the decoder rejects
  assert.equal(qr.segments.length, 1);
  assert.equal(qr.segments[0].mode.id, "Byte");
  // EC level L, pinned at every call site (the Android decoder contract)
  assert.equal(qr.errorCorrectionLevel.bit, 1);
  // versions 1–10 only
  assert.ok(qr.version >= 1 && qr.version <= 10);
  // the module matrix size is the version identity: 17 + 4*v
  assert.equal(qr.modules.size, 17 + 4 * qr.version);
});

test("the relay payload (digits + an uppercase header) stays byte mode", () => {
  const json = JSON.stringify(RELAY_PAYLOAD);
  const qr = QRCode.create(byteSegments(json), { errorCorrectionLevel: "L" });
  assert.equal(qr.segments.length, 1);
  assert.equal(qr.segments[0].mode.id, "Byte");
  assert.equal(qr.errorCorrectionLevel.bit, 1);
  assert.ok(qr.version <= 10);
});

test("the version guard: 271 bytes fit v10, the next byte needs v11", () => {
  // byte mode capacity of v10-L is exactly 271 bytes — the message the
  // vanilla qr.js used («максимум 271 байт»); beyond it the package picks
  // v11 and the view's version guard fails with that message (no truncation)
  const fits = QRCode.create(byteSegments("x".repeat(271)), { errorCorrectionLevel: "L" });
  assert.equal(fits.version, 10);

  const over = QRCode.create(byteSegments("x".repeat(272)), { errorCorrectionLevel: "L" });
  assert.ok(over.version > 10, "272 bytes must leave the v1–10 window");
});

test("round trip: jsqr decodes the rendered matrix back to the exact JSON", () => {
  for (const payload of [LAN_PAYLOAD, RELAY_PAYLOAD]) {
    const json = JSON.stringify(payload);
    const qr = QRCode.create(byteSegments(json), { errorCorrectionLevel: "L" });
    const img = rasterize(qr);
    const decoded = jsQR(img.data, img.size, img.size);
    assert.ok(decoded, "the decoder must read the code back");
    assert.equal(decoded.data, json);
  }
});

test("round trip survives the quiet zone of the vanilla renderer (4 modules)", () => {
  // margin 4 is what QrImage passes to toDataURL; the rasterization above
  // mirrors it — a smaller quiet zone would prove nothing about the image
  const json = JSON.stringify(LAN_PAYLOAD);
  const qr = QRCode.create(byteSegments(json), { errorCorrectionLevel: "L" });
  const img = rasterize(qr, 4, 4);
  assert.ok(jsQR(img.data, img.size, img.size));
  // and the no-quiet-zone edge: the decoder contract still holds when the
  // image carries the full matrix (defensive — the real render always has 4)
  const tight = rasterize(qr, 4, 0);
  assert.ok(jsQR(tight.data, tight.size, tight.size));
});
