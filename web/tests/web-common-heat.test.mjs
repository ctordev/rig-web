// Heat parity gate (Q37/W2): the shared ramp (web-common/heat.js, consumed by
// the app via src/components/heat.ts) must produce byte-identical colours to
// the pre-delegation heat.ts constants, in both themes. The reference below
// is a frozen copy of the original heat.ts algorithm + stop tables — it is
// the regression anchor the delegation is checked against. The frozen
// constants are a migration/regression anchor, not a colour spec: a
// deliberate retune of the shared ramp WILL fail this gate, and that failure
// is the conscious-update signal — retune the reference stops below in the
// same commit; never weaken the gate itself.
import test, { after } from "node:test";
import assert from "node:assert/strict";
import { loadTs } from "./helpers.mjs";

// --- reference: the original heat.ts constants and ramp --------------------
const DARK_STOPS = [
  [0, [74, 222, 128]], // #4ade80 — idle
  [55, [251, 191, 36]], // #fbbf24 — busy
  [100, [248, 113, 113]], // #f87171 — hot
];
const LIGHT_STOPS = [
  [0, [21, 128, 61]], // #15803d — idle
  [55, [180, 83, 9]], // #b45309 — busy
  [100, [185, 28, 28]], // #b91c1c — hot
];
const DARK_TEMP_STOPS = [
  [40, [74, 222, 128]], // #4ade80 — cool
  [60, [251, 191, 36]], // #fbbf24 — warm
  [80, [239, 68, 68]], // #ef4444 — hot
];
const LIGHT_TEMP_STOPS = [
  [40, [21, 128, 61]], // #15803d — cool
  [60, [180, 83, 9]], // #b45309 — warm
  [80, [185, 28, 28]], // #b91c1c — hot
];

function rampIn(stops, pct) {
  const p = Math.max(0, Math.min(100, pct));
  let a = stops[0];
  let b = stops[stops.length - 1];
  for (let i = 0; i < stops.length - 1; i++) {
    if (p >= stops[i][0] && p <= stops[i + 1][0]) {
      a = stops[i];
      b = stops[i + 1];
      break;
    }
  }
  const t = b[0] === a[0] ? 0 : (p - a[0]) / (b[0] - a[0]);
  return [
    Math.round(a[1][0] + (b[1][0] - a[1][0]) * t),
    Math.round(a[1][1] + (b[1][1] - a[1][1]) * t),
    Math.round(a[1][2] + (b[1][2] - a[1][2]) * t),
  ];
}
const refRgb = (stops, pct) => {
  const [r, g, b] = rampIn(stops, pct);
  return `rgb(${r},${g},${b})`;
};

// --- the shared core, both themes ------------------------------------------
const core = await loadTs("../../web-common/heat.js");
after(core.cleanup);
const { heatColor, heatRgba, heatGradient, tempColor } = core.mod;

test("core: heat ramp matches the reference stops in both themes", () => {
  for (const [theme, stops] of [["dark", DARK_STOPS], ["light", LIGHT_STOPS]]) {
    core.mod.setThemeGetter(() => theme);
    for (let pct = -10; pct <= 110; pct += 1) {
      assert.equal(heatColor(pct), refRgb(stops, pct), `heatColor(${pct}) ${theme}`);
      assert.equal(
        heatRgba(pct, 0.35),
        `rgba(${refRgb(stops, pct).slice(4, -1)},0.35)`,
        `heatRgba(${pct}) ${theme}`,
      );
    }
  }
});

test("core: exact stop values (the anchors of the original heat.ts)", () => {
  core.mod.setThemeGetter(() => "dark");
  assert.equal(heatColor(0), "rgb(74,222,128)");
  assert.equal(heatColor(55), "rgb(251,191,36)");
  assert.equal(heatColor(100), "rgb(248,113,113)");
  core.mod.setThemeGetter(() => "light");
  assert.equal(heatColor(0), "rgb(21,128,61)");
  assert.equal(heatColor(55), "rgb(180,83,9)");
  assert.equal(heatColor(100), "rgb(185,28,28)");
});

test("core: temperature ramp matches the reference in both themes", () => {
  for (const [theme, stops] of [["dark", DARK_TEMP_STOPS], ["light", LIGHT_TEMP_STOPS]]) {
    core.mod.setThemeGetter(() => theme);
    for (let v = 0; v <= 100; v += 1) {
      // the reference reproduces tempColor's 40-80 °C calibration clamp
      assert.equal(
        tempColor(v),
        refRgb(stops, Math.max(40, Math.min(80, v))),
        `tempColor(${v}) ${theme}`,
      );
    }
  }
});

test("core: heatGradient derives from the stops (legend chips cannot drift)", () => {
  core.mod.setThemeGetter(() => "dark");
  assert.equal(
    heatGradient(),
    "linear-gradient(90deg,rgb(74,222,128) 0%,rgb(251,191,36) 55%,rgb(248,113,113) 100%)",
  );
  core.mod.setThemeGetter(() => "light");
  assert.equal(
    heatGradient(),
    "linear-gradient(90deg,rgb(21,128,61) 0%,rgb(180,83,9) 55%,rgb(185,28,28) 100%)",
  );
});

// --- the app module (src/components/heat.ts): same API, dark in node -------
const app = await loadTs("../src/components/heat.ts");
after(app.cleanup);

test("app module: re-exports the full API, bound to the app theme (dark in node)", () => {
  for (const fn of ["heatColor", "heatRgba", "heatGradient", "tempColor"]) {
    assert.equal(typeof app.mod[fn], "function", `${fn} is not exported`);
  }
  // no DOM in node: the app theme store stays at its dark default
  assert.equal(app.mod.heatColor(0), "rgb(74,222,128)");
  assert.equal(app.mod.heatColor(55), "rgb(251,191,36)");
  assert.equal(app.mod.heatColor(100), "rgb(248,113,113)");
  assert.equal(app.mod.tempColor(40), "rgb(74,222,128)");
  assert.equal(app.mod.tempColor(80), "rgb(239,68,68)");
  assert.equal(app.mod.heatRgba(0, 0.3), "rgba(74,222,128,0.3)");
  assert.equal(
    app.mod.heatGradient(),
    "linear-gradient(90deg,rgb(74,222,128) 0%,rgb(251,191,36) 55%,rgb(248,113,113) 100%)",
  );
});
