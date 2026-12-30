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
| `theme.js` | theme core: pre-paint + toggle + persistence, storage key parameterized (`init({key})`, or `<html data-theme-key="...">` for classic scripts). ES module + `window.Theme` shim | rig-web (React hook wrapper), llm-hub (React app) |
| `heat.js` | load-heat ramp (0 % green → 55 % amber → 100 % red, dark/light stops), `tempColor`, theme getter parameterized (`setThemeGetter`). ES module + `window.Heat` shim | chart code of both apps |
| `vars.js` | `cssVar()` / `resolveColor()` — the single getComputedStyle helper for var()-valued canvas colours. ES module + `window.Vars` shim | chart code of both apps |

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
- The five shared files carry no brand elements — no logos, no brand
  gradient recipes (both apps import them directly); provenance comments are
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

## Consumption (direct source imports)

Both apps import the web-common sources directly through their Vite builds —
there is no checked-in copy, no sync script and no drift gate:

- rig-web (`web/`): `web/src/main.tsx` imports `../../web-common/tokens.css`
  and `base.css` before `./styles.css` (the import order IS the cascade);
  `web/vite.config.ts` serves the repo root in dev (`server.fs.allow`) and
  the production build resolves the `../web-common` imports directly.
- llm-hub (`llm-hub/hub/web/`): the React SPA imports the same files by
  relative path (`../../../../web-common/...`); its devcontainer
  bind-mounts the repository root at `/workspace` for that reason (see
  `llm-hub/AGENTS.md`).

Removal note (batch D1, 2026-12-30): the former `sync-to-llm-hub.sh` copier
was removed — W3's React rewrite consumes the sources directly, so nothing
syncs anymore.

## Status

W2 (rig-web switched to the common files) and W3 (the llm-hub React rewrite)
have landed: both apps consume the sources directly as described above.
Nothing is pending.
