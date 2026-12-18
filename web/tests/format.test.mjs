import test, { after } from "node:test";
import assert from "node:assert/strict";
import { loadTs } from "./helpers.mjs";

const { mod, cleanup } = await loadTs("../src/api/format.ts");
after(cleanup);
const { bucketLabel, fromYmd, setRigTzOffset, ymd } = mod;

after(() => setRigTzOffset(null));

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