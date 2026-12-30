// Shared load-heat ramp: 0 % green -> 55 % amber -> 100 % red (plan §12.2
// «Load color»). The ramp itself lives in web-common/heat.js — the single
// source both web apps consume; this module binds the core's theme getter to
// the app theme state and re-exports the API unchanged.

import { setThemeGetter } from "../../../../web-common/heat.js";
import { getTheme } from "./theme";

// bind the shared ramp to the app theme store (the core defaults to the
// <html> data-theme attribute; the store is the app's authoritative state)
setThemeGetter(getTheme);

export { heatColor, heatRgba, heatGradient, tempColor } from "../../../../web-common/heat.js";
