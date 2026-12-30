// C3 y-scale hysteresis, llm-hub half (audit N145): the ceiling must rise
// immediately on a spike and fall at the bounded rate — the same invariant
// the rig-web charts and the kiosk batch carry. The constants are pinned
// IDENTICAL to rig-web's web/src/components/Chart.tsx (twin test:
// web/tests/chart-hysteresis.test.mjs) and to the kiosk SpeedCharts:
// HYST_FALL_K = 0.35 and the 1/2/5 niceStep ladder — keep the three in step,
// a constant change on one side must fail here too.
//
// The pure scaling helpers live in Chart.tsx next to their only consumer;
// the test bundles the real source through esbuild (the helpers.mjs pattern,
// plus the empty CSS loader for the uPlot stylesheet the tests never paint)
// and exercises the formulas. No DOM, no renderer: every DOM touch in the
// import graph is typeof-guarded, so the bundle loads in node as-is.
import test, { after } from "node:test";
import assert from "node:assert/strict";
import { existsSync } from "node:fs";
import { mkdtemp, rm } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";
import { build } from "esbuild";

const tempBase = existsSync("/tmp/opencode") ? "/tmp/opencode" : tmpdir();
const dir = await mkdtemp(join(tempBase, "llm-hub-hyst-test-"));
const outfile = join(dir, "mod.mjs");
await build({
  entryPoints: [
    fileURLToPath(new URL("../src/components/Chart.tsx", import.meta.url)),
  ],
  outfile,
  bundle: true,
  format: "esm",
  platform: "node",
  target: "node18",
  // the uPlot stylesheet is a browser build asset the tests never paint:
  // the import resolves to nothing
  loader: { ".css": "empty" },
  logLevel: "silent",
});
after(() => {
  rm(dir, { recursive: true, force: true });
});

const mod = await import(pathToFileURL(outfile).href);
const { HYST_FALL_K, niceStep, yMaxTarget, adjustYMax, stepYMax, installYHysteresis } = mod;

test("HYST_FALL_K is the shared constant (0.35, identical to rig-web and the kiosk batch)", () => {
  assert.equal(HYST_FALL_K, 0.35);
});

test("niceStep lands on the 1/2/5 grid (rig-web and kiosk boundaries included)", () => {
  assert.equal(niceStep(0), 1);
  assert.equal(niceStep(-3), 1);
  assert.equal(niceStep(14), 10); // err 1.4 < 1.5 -> 1
  assert.equal(niceStep(26.7), 20); // err 2.67 < 3 -> 2
  assert.equal(niceStep(30), 50); // err 3 is NOT < 3 -> 5 (the kiosk boundary)
  assert.equal(niceStep(33.3), 50);
  assert.equal(niceStep(0.5), 0.5);
  assert.equal(niceStep(7), 10); // err 7 is NOT < 7 -> 10
});

test("yMaxTarget quantizes onto the same grid (rig-web and kiosk parity)", () => {
  assert.equal(yMaxTarget(100), 100); // step 50 -> ceil(2)*50
  assert.equal(yMaxTarget(90), 100); // step 50 -> ceil(1.8)*50
  assert.equal(yMaxTarget(80), 80); // step 20 -> ceil(4)*20
  assert.equal(yMaxTarget(137), 150); // step 50 -> ceil(2.74)*50
  // an empty or all-zero window gets the shared floor of 1
  assert.equal(yMaxTarget(0), 1);
  assert.equal(yMaxTarget(NaN), 1);
  assert.equal(yMaxTarget(-5), 1);
});

test("a rise lands immediately", () => {
  assert.equal(adjustYMax(null, 42, 10, 0), 42);
  assert.equal(adjustYMax(30, 42, 10, 0), 42);
  // an equal target: the rise rule makes dt irrelevant
  assert.equal(adjustYMax(42, 42, 10, 5), 42);
});

test("a fall decays at the contract rate and never crosses the target", () => {
  // displayed=100, target=10, step=5, dt=0.5 -> 100 - 0.5*(0.35*100 + 5) = 80
  assert.equal(adjustYMax(100, 10, 5, 0.5), 80);
  // the decay is clamped AT the target, never below it
  assert.equal(adjustYMax(20, 10, 5, 10), 10);
  // dt=0 is a no-op: repeated calls within one frame change nothing (uPlot
  // may re-invoke a range function within a frame — the decay must depend on
  // wall time, not on the call count)
  assert.equal(adjustYMax(80, 10, 5, 0), 80);
});

test("stepYMax keeps the displayed ceiling and the adjust stamp in state", () => {
  const s = { displayed: null, at: 0 };
  // first adjustment: rise at once; dt never runs before the first stamp
  assert.equal(stepYMax(s, 100, 50, 1000), 100);
  assert.equal(s.at, 1000);
  // 200 ms later the target dropped: decay by dt*(0.35*displayed + step)
  // 100 - 0.2*(0.35*100 + 50) = 100 - 17 = 83
  assert.equal(stepYMax(s, 10, 50, 1200), 83);
  // a clock that steps backwards cannot add negative decay
  assert.equal(stepYMax(s, 10, 50, 900), 83);
});

test("a stable low target settles within a few seconds of render ticks", () => {
  const s = { displayed: null, at: 0 };
  stepYMax(s, 100, 50, 1000); // the spike: ceiling 100 at once
  let now = 1000;
  let ticks = 0;
  // the spike leaves the window: the 10 Hz render tick keeps stepping the
  // ceiling down toward the idle target
  for (; ticks < 100 && s.displayed > 10; ticks++) {
    now += 100;
    stepYMax(s, 10, 5, now);
  }
  assert.equal(s.displayed, 10, "the ceiling lands exactly on the target");
  assert.ok(ticks <= 50, `settled in ${ticks} ticks (<= 5 s at 10 Hz)`);
});

test("no per-spike oscillation: between turns the ceiling is monotone", () => {
  const s = { displayed: null, at: 0 };
  stepYMax(s, 100, 50, 1000); // spike up: immediate
  stepYMax(s, 20, 10, 1100); // spike gone: decays, never below 20
  const a = s.displayed;
  assert.ok(a < 100 && a > 20, `decaying between the bounds, got ${a}`);
  stepYMax(s, 20, 10, 1200);
  assert.ok(s.displayed <= a, "monotone while the target holds");
  stepYMax(s, 100, 50, 1300); // spike back: immediate rise
  assert.equal(s.displayed, 100);
});

test("the wrapper damps the ceiling and keeps the floor buildScales computed", () => {
  // a yMinFixed-like inner: floor pinned, ceiling whatever the data says
  const state = { current: { displayed: null, at: 0 } };
  const scales = { y: { range: (_self, mn, mx) => [0, mx * 1.1] } };
  installYHysteresis(scales, null, state);
  const [lo, hi] = scales.y.range(null, 5, 100, "y");
  assert.equal(lo, 0, "the floor stays the inner range's floor");
  assert.equal(hi, 100, "the first ceiling rises at once, quantized");
  // an empty window passes through without touching the state
  const [elo, ehi] = scales.y.range(null, null, null, "y");
  assert.equal(elo, null);
  assert.equal(ehi, null);
});

test("the yMaxAtLeast clamp survives the quantization", () => {
  const state = { current: { displayed: null, at: 0 } };
  const scales = {}; // a fully dynamic axis: no inner range at all
  installYHysteresis(scales, 75, state);
  const [lo, hi] = scales.y.range(null, 20, 50, "y");
  assert.equal(lo, 20, "a fully dynamic axis floors at the data min");
  assert.equal(hi, 75, "the target never dips below yMaxAtLeast");
  // above the clamp the data rules again: the rise is immediate
  const [lo2, hi2] = scales.y.range(null, 20, 90, "y");
  assert.equal(lo2, 20);
  assert.equal(hi2, 100);
});
