import test, { after } from "node:test";
import assert from "node:assert/strict";
import { loadTs } from "./helpers.mjs";

const { mod, cleanup } = await loadTs("../src/api/ring.ts");
after(cleanup);
const { insertPoint, pointTs } = mod;

const ts = (n) => ({ ts: n });
const list = (buf) => buf.map(pointTs);

test("appends increasing timestamps", () => {
  let buf = [];
  for (const n of [1, 2, 4]) {
    const r = insertPoint(buf, ts(n), 100);
    buf = r.buf;
    assert.equal(r.newest, true);
  }
  assert.deepEqual(list(buf), [1, 2, 4]);
});

test("inserts a slightly old frame in sorted position without driving latest", () => {
  const r = insertPoint([ts(1), ts(2), ts(4)], ts(3), 100);
  assert.deepEqual(list(r.buf), [1, 2, 3, 4]);
  assert.equal(r.newest, false);
});

test("replaces a duplicate ts instead of duplicating x", () => {
  const r = insertPoint([ts(1), ts(2)], { ts: 2, v: "new" }, 100);
  assert.deepEqual(list(r.buf), [1, 2]);
  assert.equal(r.buf[1].v, "new");
  assert.equal(r.newest, true);
});

test("a large backward clock step drops the old future timeline", () => {
  const r = insertPoint([ts(100), ts(200)], ts(50), 100);
  assert.deepEqual(list(r.buf), [50]);
  assert.equal(r.newest, true);
});

test("ts-less frames append and count as newest", () => {
  const r = insertPoint([ts(1)], { kind: "models" }, 100);
  assert.equal(r.buf.length, 2);
  assert.deepEqual(r.buf[1], { kind: "models" });
  assert.equal(r.newest, true);
});

test("capacity trims from the oldest end", () => {
  let buf = [];
  for (let i = 0; i < 10; i++) buf = insertPoint(buf, ts(i), 3).buf;
  assert.deepEqual(list(buf), [7, 8, 9]);
});