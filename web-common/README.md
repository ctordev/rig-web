# web-common — shared web foundation

The canonical visual tokens, the shared component recipes and the small
theme/heat/vars helpers that **both** web apps in this monorepo consume.
Owner decision Q36 (2026-12-29): option A — a neutral `web-common/` at the
repo root, owned by neither app.

## Files

| File | What it is | Consumers |
|---|---|---|
| `tokens.css` | `:root` dark + `[data-theme="light"]` design tokens — the single palette of the monorepo | every app (Vite import, before its own stylesheet) |
| `base.css` | framework-agnostic component recipes: topbar/nav, cards, chips, badges, tables, buttons, charts, empty state, toasts, modal, segmented, switch, qr-box, hover hints | every app (Vite import, after `tokens.css`) |
| `theme.js` | theme core: pre-paint + toggle + persistence, storage key parameterized (`init({key})`, or `<html data-theme-key="...">` for classic scripts). ES module + `window.Theme` shim | rig-web (React hook wrapper), llm-hub (until W3) |
| `heat.js` | load-heat ramp (0 % green → 55 % amber → 100 % red, dark/light stops), `tempColor`, theme getter parameterized (`setThemeGetter`). ES module + `window.Heat` shim | chart code of both apps |
| `vars.js` | `cssVar()` / `resolveColor()` — the single getComputedStyle helper for var()-valued canvas colours. ES module + `window.Vars` shim | chart code of both apps |
| `sync-to-llm-hub.sh` | POSIX sh copier: the five runtime files → `llm-hub/hub/web/assets/vendor/` (`css/`, `js/`), `--check` drift gate, `--dest` override for testing | transitional, until W3 |

## Naming rules

- **Canonical names only, NO aliases** (owner decision Q36). Semantic states
  use colour names: `--green` / `--amber` / `--red` (+ `-rgb`, `-soft` tint,
  `-border` tint), never `--ok` / `--warn` / `--err`. Surfaces are
  `--card` / `--card-2`, never `--bg-card` / `--bg-input`. Chart series are
  named hues (`--blue`, `--cyan`, `--violet`, `--pink`, `--green`, `--amber`),
  never numbered (`--chart-1`…).
- Token values are byte-equal to the rig-web token block they were extracted
  from. App-specific tokens stay in the app that owns them (rig-web keeps
  `--view-pad-top`, `--slot-read`, `--chart-val-halo`, `--logo-ink` in its
  own stylesheet; the brand logo recipe is not shared at all).
- The five synced files carry no brand elements — no logos, no brand
  gradient recipes (they may travel into llm-hub); provenance comments are
  allowed, the tokens.css header names its source. This README may name
  apps freely.

## Syntax check (node 18, no build step)

`node --check file.js` parses `.js` as CommonJS unless the nearest
package.json declares `"type": "module"` (web-common/ has none), so it
rejects the ES-module syntax. The working one-liner on node 18 — parse as
a module through stdin:

```sh
node --input-type=module --check < web-common/theme.js
```

All modules at once (from the repo root):

```sh
for f in web-common/*.js; do node --input-type=module --check < "$f" || exit 1; done
```

(Equivalent alternative: copy each file to a `.mjs` name and `node --check`
that.)

## The `:where()` contract (base.css)

Every selector in `base.css` is wrapped in `:where()`, which carries **zero
specificity**. Load order is `tokens.css` → `base.css` → app stylesheet, and
the app stylesheet therefore always wins — regardless of order — while
`base.css` supplies a recipe wherever the app is silent. Consequences:

- an app can keep a deviating recipe without specificity games;
- app-specific tweaks (margins, overflow guards, platform rendering
  choices like `-webkit-font-smoothing`) stay in the app, not here;
- a new app gets the full standard for free by importing the two files.

## Sync / drift workflow (llm-hub, transitional)

The llm-hub hub embeds `web/assets` with `//go:embed` (no parent paths) and
its devcontainer has no Node, so the shared runtime files exist there as a
checked-in byte-equal copy:

```sh
web-common/sync-to-llm-hub.sh            # sync + print what changed
web-common/sync-to-llm-hub.sh --check    # drift gate (exit 1 on drift)
```

`--check` is the drift enforcement until a root Makefile target exists.
**Status (owner decision Q38, 2026-12-29):** the llm-hub dashboard is
scheduled for a React rewrite on the rig-web stack (batch W3, built dist
embedded into the Go binary); the vanilla vendor consumption is transitional
and the vendor copy is expected to disappear with W3.

## Pending items

- **W2** (rig-web switches to the common files): `web/vite.config.ts`
  `server.fs.allow` for the workspace root, `main.tsx` imports
  `../web-common/tokens.css` + `base.css` before `./styles.css`, trim
  `web/src/styles.css` to app-specific sections, `theme.ts`/`heat.ts`
  delegate to the common modules, `/web-common/` added to
  `deploy/rsync-excludes.txt` (build-time only), root Makefile sync target.
- **W3** (llm-hub React rewrite): consumes the same two CSS files via Vite;
  the vendor copy + sync script are retired.
