// Token-rename gate (owner decision Q36/Q38): the React rewrite consumes
// the canonical web-common token names — --green/--amber/--red, --card/
// --card-2, the named series hues — and never the old vanilla names
// (--ok/--warn/--err, --bg-card/--bg-input, the numbered --chart-N slots).
// A hit here means the stylesheet or a canvas consumer drifted off the
// shared palette.
//
// The same file guards the Russian-text hygiene rule: no CJK glyphs and no
// half-Latin letters inside Cyrillic words anywhere in the app sources.
import test from "node:test";
import assert from "node:assert/strict";
import { readdirSync, readFileSync, statSync } from "node:fs";
import { join } from "node:path";
import { fileURLToPath } from "node:url";

const webRoot = fileURLToPath(new URL("..", import.meta.url));

/** every source file of the app (the built dist/ is generated, not source) */
function sourceFiles(dir) {
  const out = [];
  for (const entry of readdirSync(dir)) {
    if (entry === "node_modules" || entry === "dist") continue;
    const full = join(dir, entry);
    if (statSync(full).isDirectory()) out.push(...sourceFiles(full));
    else if (/\.(ts|tsx|css|js|html|mjs)$/.test(entry)) out.push(full);
  }
  return out;
}

const files = [...sourceFiles(join(webRoot, "src")), ...sourceFiles(join(webRoot, "public"))];
files.push(join(webRoot, "index.html"));

// the old vanilla names, with their -soft/-border variants; the lookahead
// keeps the canonical compounds (--ok-text, --warn-solid, --err-text,
// --danger-solid — defined by web-common/tokens.css) off the list
const FORBIDDEN = [
  ["--ok", /--ok(?:-soft|-border)?(?![\w-])/],
  ["--warn", /--warn(?:-soft|-border)?(?![\w-])/],
  ["--err", /--err(?:-soft|-border)?(?![\w-])/],
  ["--bg-card", /--bg-card(?![\w-])/],
  ["--bg-input", /--bg-input(?![\w-])/],
  ["--chart-<number>", /--chart-[0-9]/],
];

test("no old token names in the app sources", () => {
  const hits = [];
  for (const file of files) {
    const text = readFileSync(file, "utf8");
    const lines = text.split("\n");
    lines.forEach((line, i) => {
      for (const [name, re] of FORBIDDEN) {
        if (re.test(line)) hits.push(`${file}:${i + 1}: ${name} — ${line.trim()}`);
      }
    });
  }
  assert.deepEqual(hits, [], "old token names must not appear:\n" + hits.join("\n"));
});

test("the canonical tokens are the ones the styles actually consume", () => {
  // the smoke side of the gate: the app stylesheet must really use the
  // canonical status hues and surfaces (a rename that dropped every usage
  // would pass the test above vacuously)
  const css = readFileSync(join(webRoot, "src", "styles.css"), "utf8");
  for (const token of ["--green-soft", "--green-border", "--red", "--card-2", "--violet-soft"]) {
    assert.ok(css.includes(token), `styles.css should consume ${token}`);
  }
});

test("no CJK glyphs and no half-Latin letters inside Cyrillic words", () => {
  const cjk = /[\u3040-\u30ff\u3400-\u4dbf\u4e00-\u9fff\uac00-\ud7af\uf900-\ufaff]/;
  // a Latin letter directly glued to a Cyrillic one (both orders) is the
  // half-Latin defect; punctuation, digits and spaces are legal neighbours
  const mixed = /[A-Za-z][А-Яа-яЁё]|[А-Яа-яЁё][A-Za-z]/;
  const hits = [];
  for (const file of files) {
    const lines = readFileSync(file, "utf8").split("\n");
    lines.forEach((line, i) => {
      if (cjk.test(line)) hits.push(`${file}:${i + 1}: CJK — ${line.trim()}`);
      else if (mixed.test(line)) hits.push(`${file}:${i + 1}: mixed script — ${line.trim()}`);
    });
  }
  assert.deepEqual(hits, [], "russian hygiene violations:\n" + hits.join("\n"));
});
