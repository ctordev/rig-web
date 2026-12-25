import test, { after } from "node:test";
import assert from "node:assert/strict";
import { loadTs } from "./helpers.mjs";

const { mod, cleanup } = await loadTs("../src/api/format.ts");
after(cleanup);
const { bucketLabel, fmtWh, fmtWhParts, fromYmd, setLocale, setRigTzOffset, ymd } = mod;

after(() => {
  setRigTzOffset(null);
  setLocale("ru");
});

test("ymd/fromYmd use the rig offset", () => {
  setRigTzOffset(3 * 3600);
  assert.equal(ymd(0), "1970-01-01");
  assert.equal(fromYmd("1970-01-01"), -3 * 3600);
  // round-trip
  assert.equal(ymd(fromYmd("2026-12-18")), "2026-12-18");
});

test("bucketLabel formats in the rig zone", () => {
  setRigTzOffset(3 * 3600);
  assert.match(bucketLabel(0, 3600), /03/);
  setRigTzOffset(-5 * 3600);
  assert.match(bucketLabel(0, 3600), /19/);
});

test("invalid dates are rejected", () => {
  setRigTzOffset(0);
  assert.equal(fromYmd("2026-02-31"), null);
  assert.equal(fromYmd("not-a-date"), null);
});

test("null offset restores the local-zone fallback", () => {
  setRigTzOffset(null);
  assert.equal(ymd(fromYmd("2026-12-18")), "2026-12-18");
});

test("fmtWhParts keeps the fmtWh ladder, split into value and unit", () => {
  setLocale("ru");
  // the 1000 Wh boundary and above: kWh with two decimals
  assert.deepEqual(fmtWhParts(1000), { value: "1.00", unit: "кВт·ч" });
  assert.deepEqual(fmtWhParts(8000), { value: "8.00", unit: "кВт·ч" });
  // below 10 Wh: one decimal
  assert.deepEqual(fmtWhParts(4.56), { value: "4.6", unit: "Вт·ч" });
  // 10..999 Wh: whole watt-hours
  assert.deepEqual(fmtWhParts(350), { value: "350", unit: "Вт·ч" });
  // the two parts join back into fmtWh's single line
  for (const wh of [0.5, 9.99, 10, 999, 1000, 12345]) {
    const p = fmtWhParts(wh);
    assert.equal(`${p.value} ${p.unit}`, fmtWh(wh));
  }
});

test("fmtWhParts follows the locale like fmtWh", () => {
  setLocale("en");
  assert.deepEqual(fmtWhParts(8000), { value: "8.00", unit: "kWh" });
  assert.deepEqual(fmtWhParts(4.56), { value: "4.6", unit: "Wh" });
  assert.deepEqual(fmtWhParts(350), { value: "350", unit: "Wh" });
  setLocale("ru");
  assert.deepEqual(fmtWhParts(8000), { value: "8.00", unit: "кВт·ч" });
});

test("fmtWhParts marks a no-data read the way fmtWh does", () => {
  for (const bad of [undefined, 0, -5, NaN]) {
    assert.deepEqual(fmtWhParts(bad), { value: "—", unit: "" });
  }
});