// Status-pill contrast gate (owner QA round 2): every status pill must keep
// WCAG AA 4.5:1 text-vs-background contrast in BOTH themes. The pairs are
// resolved from the canonical tokens (web-common/tokens.css — the -soft tints
// feed the badge/pill background, the text hues --ok-text/--warn-solid/
// --err-text feed the color) with the llm-hub light-theme overrides from
// src/styles.css applied on top; a token change on either side that drops a
// pair under the line fails here.
//
// The rendered background is the soft tint alpha-composited over the surface
// the element sits on: the card badges over --card (:where(.badge-*) in
// base.css + the app color rules), the SSE pills over the page --bg. Both
// bases are asserted for every pair, so the six ratios below cover the two
// components; the report table quotes the on-card ones (the QA method).
import test from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { join } from "node:path";
import { fileURLToPath } from "node:url";

const webRoot = fileURLToPath(new URL("..", import.meta.url));
const tokensCss = readFileSync(
  fileURLToPath(new URL("../../../../web-common/tokens.css", import.meta.url)),
  "utf8",
);
const appCss = readFileSync(join(webRoot, "src", "styles.css"), "utf8");

/** the declaration block of one selector (the token blocks carry no nesting).
 *  The selector must be immediately followed by the opening brace: the
 *  tokens.css header comment mentions both selectors inside prose, so a bare
 *  indexOf would land in the comment and slice the wrong block. */
function blockOf(css, selector) {
  const re = new RegExp(selector.replace(/[.*+?^${}()|[\]\\]/g, "\\$&") + "\\s*\\{");
  const m = css.match(re);
  assert.ok(m, `selector not found: ${selector}`);
  const open = m.index + m[0].length - 1;
  const close = css.indexOf("}", open);
  assert.ok(close > open, `unterminated block: ${selector}`);
  return css.slice(open + 1, close);
}

/** the value of one custom property inside a block */
function token(block, name) {
  const m = block.match(new RegExp(name.replace(/[-]/g, "\\-") + "\\s*:\\s*([^;]+);"));
  assert.ok(m, `token not found: ${name}`);
  return m[1].trim();
}

function parseHex(value) {
  const m = value.match(/^#([0-9a-f]{6})$/i);
  assert.ok(m, `expected a #rrggbb value, got: ${value}`);
  const n = parseInt(m[1], 16);
  return [(n >> 16) & 255, (n >> 8) & 255, n & 255];
}

function parseRgba(value) {
  const m = value.match(/^rgba\(\s*(\d+),\s*(\d+),\s*(\d+),\s*([\d.]+)\s*\)$/);
  assert.ok(m, `expected an rgba() value, got: ${value}`);
  return [+m[1], +m[2], +m[3], +m[4]];
}

// ---- WCAG 2.x relative luminance + contrast ratio ----
function channelLin(c) {
  const v = c / 255;
  return v <= 0.03928 ? v / 12.92 : Math.pow((v + 0.055) / 1.055, 2.4);
}

function luminance([r, g, b]) {
  return 0.2126 * channelLin(r) + 0.7152 * channelLin(g) + 0.0722 * channelLin(b);
}

function contrastRatio(fg, bg) {
  const l1 = luminance(fg);
  const l2 = luminance(bg);
  const [hi, lo] = l1 >= l2 ? [l1, l2] : [l2, l1];
  return (hi + 0.05) / (lo + 0.05);
}

/** alpha-composite the tint over the base surface (the rendered pill bg) */
function blendOver(tint, base) {
  const [r, g, b, a] = tint;
  return [
    r * a + base[0] * (1 - a),
    g * a + base[1] * (1 - a),
    b * a + base[2] * (1 - a),
  ];
}

// ---- the resolved token sets, per theme ----
const darkBlock = blockOf(tokensCss, ":root");
const lightBlock = blockOf(tokensCss, '[data-theme="light"]');

function themeTokens(block) {
  return {
    card: parseHex(token(block, "--card")),
    bg: parseHex(token(block, "--bg")),
    ok: { tint: parseRgba(token(block, "--green-soft")), text: parseHex(token(block, "--ok-text")) },
    warn: { tint: parseRgba(token(block, "--amber-soft")), text: parseHex(token(block, "--warn-solid")) },
    err: { tint: parseRgba(token(block, "--red-soft")), text: parseHex(token(block, "--err-text")) },
  };
}

const themes = { dark: themeTokens(darkBlock), light: themeTokens(lightBlock) };

// the app-side light-theme contrast floor (src/styles.css): whatever it
// overrides on top of the canonical light tokens
const appLight = appCss.match(/\[data-theme="light"\]\s*\{([^}]*)\}/);
assert.ok(appLight, "src/styles.css must carry the [data-theme=light] contrast override block");
for (const name of ["--ok-text", "--warn-solid", "--err-text"]) {
  const m = appLight[1].match(new RegExp(name + "\\s*:\\s*([^;]+);"));
  if (m) themes.light[{ "--ok-text": "ok", "--warn-solid": "warn", "--err-text": "err" }[name]].text = parseHex(m[1].trim());
}

const AA = 4.5;

test("the status pill pairs reach WCAG AA 4.5:1 in both themes", () => {
  const rows = [];
  for (const themeName of ["dark", "light"]) {
    const theme = themes[themeName];
    for (const [status, tokens] of Object.entries(theme)) {
      if (status === "card" || status === "bg") continue;
      const fg = tokens.text;
      const onCard = contrastRatio(fg, blendOver(tokens.tint, theme.card));
      const onBg = contrastRatio(fg, blendOver(tokens.tint, theme.bg));
      rows.push({ theme: themeName, status, onCard, onBg });
      assert.ok(
        onCard >= AA && onBg >= AA,
        `${themeName}/${status}: ${onCard.toFixed(2)}:1 on card, ${onBg.toFixed(2)}:1 on bg — below AA ${AA}:1`,
      );
    }
  }
  // no leading indent on the table lines: node:test's TAP capture truncates
  // captured lines that start with whitespace (verified on Node 18.13)
  process.stdout.write("status pill contrast (text vs rendered tint, WCAG ratios):\n");
  for (const r of rows) {
    process.stdout.write(
      `${r.theme.padEnd(5)} ${r.status.padEnd(4)} on-card ${r.onCard.toFixed(2)}:1  on-bg ${r.onBg.toFixed(2)}:1\n`,
    );
  }
});

test("the canonical light tokens alone would NOT pass (the overrides are load-bearing)", () => {
  // the guard against a vacuous gate: without the app-side overrides the
  // canonical light --ok-text/--warn-solid fall under the line, so the
  // override block above must really be what lifts them
  const plain = themeTokens(lightBlock);
  const okRatio = contrastRatio(plain.ok.text, blendOver(plain.ok.tint, plain.card));
  assert.ok(okRatio < AA, `canonical light --ok-text should fail the gate (${okRatio.toFixed(2)})`);
});
