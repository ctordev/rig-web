// T-M-WEB: the gray rig line on the model-card charts (owner directive
// 2026-12-31, the second chart series). The server publishes an OPTIONAL
// additive rig_tok_s on each history/SSE model row (absent when the rig
// has no matching loaded model or the fetch is stale); the web draws it
// AS RECEIVED — these tests pin the sample builder (rig value carried when
// present, undefined when absent, NEVER 0), the gap-vs-zero chart values
// and the two-series wiring of the card chart. ASCII test names only —
// the node 18.13 TAP lexer breaks on non-ASCII names.
import test from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { fileURLToPath } from "node:url";
import { loadTs } from "./helpers.mjs";

const { mod, cleanup } = await loadTs("../src/logic.ts");
test.after(cleanup);
const {
  appendSample,
  buildModelSeries,
  modelCardValues,
  modelCardSpecs,
  RIG_SERIES_COLOR,
} = mod;

// ------------------------------------------------------------------ sample builder

test("appendSample carries the rig value when the point has one", () => {
  const arr = appendSample([], 10, 5, 12.5, 10, 60);
  assert.deepEqual(arr, [{ t: 10, v: 5, rig: 12.5 }]);
  // a newer ts appends with its own rig value
  appendSample(arr, 11, 6, 13.25, 11, 60);
  assert.deepEqual(arr[1], { t: 11, v: 6, rig: 13.25 });
});

test("appendSample keeps the rig value absent when the point has none (never 0)", () => {
  const arr = appendSample([], 10, 5, undefined, 10, 60);
  // undefined stays undefined: no rig key at all, and certainly no 0
  assert.deepEqual(arr, [{ t: 10, v: 5 }]);
  assert.equal(arr[0].rig, undefined);
  assert.equal("rig" in arr[0], false);
});

test("appendSample: the same-ts replacement swaps the rig value with the newest publish", () => {
  // a same-ts publish carrying a rig value replaces it
  const arr = appendSample([], 10, 5, 7, 10, 60);
  appendSample(arr, 10, 6, 8, 10, 60);
  assert.deepEqual(arr[0], { t: 10, v: 6, rig: 8 });
  // a same-ts publish WITHOUT rig_tok_s clears it: the newest publish of
  // that second wins for both numbers, so an expired rig field never
  // survives as a stale dot (and never degrades to 0)
  appendSample(arr, 10, 7, undefined, 10, 60);
  assert.deepEqual(arr[0], { t: 10, v: 7 });
  assert.equal("rig" in arr[0], false);
});

test("buildModelSeries carries rig_tok_s when present, absent when not", () => {
  const points = [
    {
      ts: 1,
      models: [
        { id: "m1", tok_s_agg: 5, rig_tok_s: 9.5 },
        { id: "m2", tok_s_agg: 7 }, // no rig field on the wire
      ],
    },
    { ts: 2, models: [{ id: "m1", tok_s_agg: 6, rig_tok_s: 10.25 }] },
  ];
  const series = buildModelSeries(points);
  assert.deepEqual(series.get("m1"), [
    { t: 1, v: 5, rig: 9.5 },
    { t: 2, v: 6, rig: 10.25 },
  ]);
  assert.deepEqual(series.get("m2"), [{ t: 1, v: 7 }]);
  assert.equal(series.get("m2")[0].rig, undefined);
});

// ------------------------------------------------------------------ chart values

test("modelCardValues maps an absent rig value to a null gap, never a zero segment", () => {
  // the gap-vs-zero pin: samples without a rig value produce null entries
  // (the chart splits the line at every null slot) — a 0 here would draw
  // the gray line diving to the axis for every sample the server omits
  const values = modelCardValues([
    { t: 1, v: 5 },
    { t: 2, v: 6 },
  ]);
  assert.deepEqual(values, [
    [5, 6], // the hub series stays complete
    [null, null], // the rig series is all gap
  ]);
  // mixed: the gap sits exactly where the field is absent
  const mixed = modelCardValues([
    { t: 1, v: 5, rig: 9 },
    { t: 2, v: 6 },
    { t: 3, v: 7, rig: 11 },
  ]);
  assert.deepEqual(mixed, [
    [5, 6, 7],
    [9, null, 11],
  ]);
});

test("modelCardValues keeps a genuine rig zero as zero (absent is not zero)", () => {
  // a rig reporting 0 tok/s (model loaded, nothing generating) is a real
  // measurement: it must survive as 0, not collapse into the gap
  const values = modelCardValues([{ t: 1, v: 5, rig: 0 }]);
  assert.deepEqual(values, [
    [5],
    [0],
  ]);
  // and the empty ring produces two empty arrays (the chart's no-data path)
  assert.deepEqual(modelCardValues([]), [[], []]);
});

// ------------------------------------------------------------------ spec wiring

test("modelCardSpecs wires two series: the card hue plus the gray rig line", () => {
  const specs = modelCardSpecs("local-rig/model-a", "var(--cyan)");
  assert.equal(specs.length, 2); // two specs = two series = two legend chips
  // the hub series keeps the pre-existing shape (card hue + area fill)
  assert.deepEqual(specs[0], { label: "local-rig/model-a", color: "var(--cyan)", fill: "var(--cyan)" });
  // the rig series: plain gray line, no fill (the comparison line stays
  // visually lighter than the card's own series), same y scale (no y2)
  assert.deepEqual(specs[1], { label: "риг", color: RIG_SERIES_COLOR });
  assert.equal(specs[1].fill, undefined);
  assert.equal(specs[1].scale, undefined);
});

test("the rig line hue is the existing web-common --dim token", () => {
  // owner default decision 2026-12-31: reuse --dim (#7c8698 dark,
  // #6b7280 light — the var() follows the theme), never a new shared token
  assert.equal(RIG_SERIES_COLOR, "var(--dim)");
});

// ------------------------------------------------------------------ constants pin

test("the y-hysteresis constants are untouched and mirrored across both web trees", () => {
  // grep-level pin for T-M-WEB: the second series is series-count
  // independent (scout T-M section 5), so the shared hysteresis block
  // must not move — the same HYST_FALL_K literal and the same three
  // exported helpers in both web trees (the third mirror is the kiosk
  // SpeedCharts, pinned by its own tests)
  const hub = readFileSync(fileURLToPath(new URL("../src/components/Chart.tsx", import.meta.url)), "utf8");
  const rigWeb = readFileSync(
    fileURLToPath(new URL("../../../../web/src/components/Chart.tsx", import.meta.url)),
    "utf8",
  );
  for (const [name, text] of [["llm-hub", hub], ["rig-web", rigWeb]]) {
    assert.match(text, /export const HYST_FALL_K = 0\.35;/, `${name}: HYST_FALL_K must stay 0.35`);
    assert.match(text, /export function niceStep/, name);
    assert.match(text, /export function yMaxTarget/, name);
    assert.match(text, /export function adjustYMax/, name);
  }
});
