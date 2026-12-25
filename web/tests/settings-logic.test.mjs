// settingsLogic tests: the client-side mirror of the server validation
// (server/settings_api.py spec table + server/config.py validators), the
// dirty-state computation and the category grouping. No DOM, no React —
// esbuild bundles the real source through loadTs.
import test, { after } from "node:test";
import assert from "node:assert/strict";
import { loadTs } from "./helpers.mjs";

const { mod, cleanup } = await loadTs("../src/views/settingsLogic.ts");
after(cleanup);
const {
  CATEGORY_ORDER,
  collectChanges,
  groupSettings,
  isRowDirty,
  validateSettingValue,
} = mod;

// a SettingsItem factory: every field of the contract, overridable per case
const item = (over = {}) => ({
  key: "RIG_WEB_TEST",
  category: "engine",
  type: "str",
  value: "",
  default: "",
  source: "default",
  editable: true,
  apply: "runtime",
  choices: null,
  min: null,
  max: null,
  locked_reason: null,
  ...over,
});

const port = () => item({ key: "RIG_WEB_ENGINE_PORT", type: "int", value: "8080", min: 1, max: 65535 });
const cap = () => item({ key: "RIG_WEB_RETENTION_DAYS", type: "int", min: 1 });
const rate = () => item({ key: "RIG_WEB_USD_RUB", type: "float" });
const backend = () => item({
  key: "RIG_WEB_GPU_BACKEND",
  type: "enum",
  value: "auto",
  choices: ["auto", "nvidia", "amd", "off"],
});

// ---------------------------------------------------------------------------
// str: non-empty after trim (config.validate_text)
// ---------------------------------------------------------------------------

test("str accepts a non-empty value and rejects blank ones", () => {
  const s = item({ key: "RIG_WEB_ENGINE_HOST", value: "127.0.0.1" });
  assert.equal(validateSettingValue(s, "127.0.0.1"), null);
  assert.equal(validateSettingValue(s, " 10.0.0.1 "), null);
  assert.equal(validateSettingValue(s, ""), "empty");
  assert.equal(validateSettingValue(s, "   "), "empty");
  assert.equal(validateSettingValue(s, "\t "), "empty");
});

// ---------------------------------------------------------------------------
// int: integer within the inclusive min..max (validate_port / validate_int_min)
// ---------------------------------------------------------------------------

test("port accepts 1..65535 and trims like Python int()", () => {
  const p = port();
  assert.equal(validateSettingValue(p, "8080"), null);
  assert.equal(validateSettingValue(p, " 8080 "), null);
  assert.equal(validateSettingValue(p, "+8080"), null);
  assert.equal(validateSettingValue(p, "1"), null);
  assert.equal(validateSettingValue(p, "65535"), null);
});

test("port boundaries: 0 below, 65536 above, negatives below", () => {
  const p = port();
  assert.equal(validateSettingValue(p, "0"), "belowMin");
  assert.equal(validateSettingValue(p, "65536"), "aboveMax");
  assert.equal(validateSettingValue(p, "-1"), "belowMin");
  assert.equal(validateSettingValue(p, "100000"), "aboveMax");
});

test("int rejects anything that is not an integer literal", () => {
  const p = port();
  assert.equal(validateSettingValue(p, "abc"), "notInteger");
  assert.equal(validateSettingValue(p, "1.5"), "notInteger");
  assert.equal(validateSettingValue(p, "1e3"), "notInteger");
  assert.equal(validateSettingValue(p, "0x10"), "notInteger");
  assert.equal(validateSettingValue(p, ""), "notInteger");
  assert.equal(validateSettingValue(p, "12px"), "notInteger");
});

test("a min-only integer cap (retention days) has no ceiling", () => {
  const c = cap();
  assert.equal(validateSettingValue(c, "90"), null);
  assert.equal(validateSettingValue(c, "3650"), null);
  assert.equal(validateSettingValue(c, "0"), "belowMin");
  assert.equal(validateSettingValue(c, "-5"), "belowMin");
  assert.equal(validateSettingValue(c, "2.5"), "notInteger");
});

test("an unbounded integer only needs to parse (defensive: no such row yet)", () => {
  const n = item({ type: "int", min: null, max: null });
  assert.equal(validateSettingValue(n, "42"), null);
  assert.equal(validateSettingValue(n, "-7"), null);
  assert.equal(validateSettingValue(n, "4.2"), "notInteger");
});

// ---------------------------------------------------------------------------
// float: finite and above zero (validate_positive_float)
// ---------------------------------------------------------------------------

test("float accepts positive finite decimals", () => {
  const f = rate();
  assert.equal(validateSettingValue(f, "0.5"), null);
  assert.equal(validateSettingValue(f, "1200"), null);
  assert.equal(validateSettingValue(f, ".5"), null);
  assert.equal(validateSettingValue(f, "92.5"), null);
  assert.equal(validateSettingValue(f, "1e3"), null);
  assert.equal(validateSettingValue(f, " 6.0 "), null);
});

test("float rejects <= 0, non-finite and unparseable literals", () => {
  const f = rate();
  assert.equal(validateSettingValue(f, "0"), "notPositive");
  assert.equal(validateSettingValue(f, "-2.5"), "notPositive");
  assert.equal(validateSettingValue(f, "0.0"), "notPositive");
  // 1e999 parses but overflows to Infinity — the server's isfinite guard
  // rejects it too, so the code matches the outcome
  assert.equal(validateSettingValue(f, "1e999"), "notPositive");
  assert.equal(validateSettingValue(f, "abc"), "notNumber");
  assert.equal(validateSettingValue(f, ""), "notNumber");
  // hex is a number in JS but not in Python float(): the mirror must reject
  assert.equal(validateSettingValue(f, "0x10"), "notNumber");
  assert.equal(validateSettingValue(f, "1,5"), "notNumber");
});

// ---------------------------------------------------------------------------
// enum: exact membership, no trim (validate_choice)
// ---------------------------------------------------------------------------

test("enum accepts only exact choices members", () => {
  const e = backend();
  assert.equal(validateSettingValue(e, "auto"), null);
  assert.equal(validateSettingValue(e, "nvidia"), null);
  assert.equal(validateSettingValue(e, "off"), null);
  assert.equal(validateSettingValue(e, "cuda"), "notInChoices");
  // case-sensitive and no trim: the server compares the raw string
  assert.equal(validateSettingValue(e, "NVIDIA"), "notInChoices");
  assert.equal(validateSettingValue(e, " nvidia"), "notInChoices");
  assert.equal(validateSettingValue(e, ""), "notInChoices");
});

test("an enum without choices carries no constraint (contract always sends one)", () => {
  const e = item({ type: "enum", choices: null });
  assert.equal(validateSettingValue(e, "anything"), null);
});

test("an unknown type is refused, never passed through", () => {
  const weird = item({ type: "blob" });
  assert.equal(validateSettingValue(weird, "x"), "unsupported");
});

// ---------------------------------------------------------------------------
// dirty state: exact string comparison, editable rows only
// ---------------------------------------------------------------------------

test("isRowDirty marks changed editable rows only", () => {
  const s = item({ key: "A", value: "127.0.0.1" });
  assert.equal(isRowDirty(s, "127.0.0.1"), false);
  assert.equal(isRowDirty(s, "10.0.0.1"), true);
  assert.equal(isRowDirty(s, undefined), false);
  // the server persists the submitted string as-is: "05" differs from "5"
  const p = port();
  assert.equal(isRowDirty(p, "8080"), false);
  assert.equal(isRowDirty(p, "08080"), true);
  // a locked row never becomes dirty
  const locked = item({ key: "B", editable: false, value: "x" });
  assert.equal(isRowDirty(locked, "y"), false);
});

test("collectChanges sends only the dirty editable keys, as strings", () => {
  const items = [
    item({ key: "A", type: "str", value: "127.0.0.1" }),
    port(),
    item({ key: "C", type: "str", value: "locked", editable: false, apply: "static" }),
  ];
  const changes = collectChanges(items, {
    A: "10.0.0.1",     // dirty str
    RIG_WEB_ENGINE_PORT: "8081", // dirty int (draft differs from "" value)
    C: "sneaky",       // locked: dropped, the server would answer 400
    UNKNOWN: "x",      // not in the list: dropped
  });
  assert.deepEqual(changes, { A: "10.0.0.1", RIG_WEB_ENGINE_PORT: "8081" });
  // an unchanged draft is not a change
  assert.deepEqual(collectChanges(items, { A: "127.0.0.1" }), {});
  assert.deepEqual(collectChanges(items, {}), {});
});

// ---------------------------------------------------------------------------
// grouping: contract order, stable within a category
// ---------------------------------------------------------------------------

test("groupSettings follows the contract category order", () => {
  const items = [
    item({ key: "K1", category: "meta" }),
    item({ key: "K2", category: "engine" }),
    item({ key: "K3", category: "engine" }),
    item({ key: "K4", category: "security" }),
  ];
  const groups = groupSettings(items);
  // the incoming order is NOT the contract order; the groups must be
  assert.deepEqual(
    groups.map((g) => g.category),
    ["engine", "security", "meta"],
  );
  // items keep their incoming order inside a group
  assert.deepEqual(groups[0].items.map((i) => i.key), ["K2", "K3"]);
});

test("groupSettings keeps the full contract order when items arrive ordered", () => {
  const cats = ["engine", "paths", "timing", "usage", "features", "security", "meta"];
  const items = cats.map((category, i) => item({ key: `K${i}`, category }));
  const groups = groupSettings(items);
  assert.deepEqual(groups.map((g) => g.category), [...CATEGORY_ORDER]);
  assert.deepEqual([...CATEGORY_ORDER], cats);
});

test("unknown categories render after the known ones, alphabetical", () => {
  const items = [
    item({ key: "Z", category: "zzz" }),
    item({ key: "A", category: "aaa" }),
    item({ key: "E", category: "engine" }),
    item({ key: "M", category: "meta" }),
  ];
  const groups = groupSettings(items);
  assert.deepEqual(
    groups.map((g) => g.category),
    ["engine", "meta", "aaa", "zzz"],
  );
});

test("groupSettings of an empty list is empty", () => {
  assert.deepEqual(groupSettings([]), []);
});
