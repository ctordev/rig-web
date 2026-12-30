// Display-format contracts of the web UI (plan §12.1 parity): the vanilla
// number/time/status strings, byte-identical.
import test from "node:test";
import assert from "node:assert/strict";
import { loadTs } from "./helpers.mjs";

const { mod, cleanup } = await loadTs("../src/format.ts");
test.after(cleanup);
const { fmtNum, fmtInt, fmtBytes, statusText, sseStateText, lastValue, STATUS_RU, SSE_STATE_RU } = mod;

test("fmtNum strips trailing zeros (the vanilla display convention)", () => {
  assert.equal(fmtNum(1.0, 1), "1");
  assert.equal(fmtNum(1.24, 1), "1.2");
  assert.equal(fmtNum(12, 0), "12");
  assert.equal(fmtNum(0.5, 2), "0.5");
});

test("fmtNum: non-finite and absent values read the no-data dash", () => {
  assert.equal(fmtNum(null), "—");
  assert.equal(fmtNum(undefined), "—");
  assert.equal(fmtNum(NaN), "—");
  assert.equal(fmtNum(Infinity), "—");
});

test("fmtInt passes integers through and the no-data dash otherwise", () => {
  assert.equal(fmtInt(1234), "1234");
  assert.equal(fmtInt(0), "0");
  assert.equal(fmtInt(null), "—");
});

test("fmtBytes scales to KiB/MiB with the stripped-decimal formatter", () => {
  assert.equal(fmtBytes(512), "512 Б");
  assert.equal(fmtBytes(2048), "2 КиБ");
  assert.equal(fmtBytes(1048576), "1 МиБ");
  assert.equal(fmtBytes(1572864), "1.5 МиБ");
  assert.equal(fmtBytes(null), "—");
});

test("statusText carries the vanilla Russian status names", () => {
  assert.equal(statusText("up"), "работает");
  assert.equal(statusText("degraded"), "деградация");
  assert.equal(statusText("down"), "недоступен");
  assert.equal(statusText("misconfigured"), "настроен неверно");
  assert.equal(statusText("whatever"), "whatever");
  assert.equal(statusText(null), "—");
  // the full dictionary is the vanilla one
  assert.deepEqual(STATUS_RU, {
    up: "работает",
    degraded: "деградация",
    down: "недоступен",
    misconfigured: "настроен неверно",
  });
});

test("sseStateText carries the SSE state pill texts", () => {
  assert.equal(sseStateText("connecting"), "поток: подключение");
  assert.equal(sseStateText("live"), "поток: активен");
  assert.equal(sseStateText("reconnecting"), "поток: переподключение");
  assert.equal(sseStateText("closed"), "поток: отключён");
  assert.deepEqual(SSE_STATE_RU, {
    connecting: "поток: подключение",
    live: "поток: активен",
    reconnecting: "поток: переподключение",
    closed: "поток: отключён",
  });
});

test("lastValue reads the newest REAL sample only", () => {
  assert.equal(lastValue([1, 2, 3]), 3);
  // a trailing null means «no reading now», not «resurrect the last value»
  assert.equal(lastValue([1, 2, null]), null);
  assert.equal(lastValue([]), null);
  assert.equal(lastValue(null), null);
  assert.equal(lastValue([NaN]), null);
});
