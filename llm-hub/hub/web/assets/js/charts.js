// charts.js — the live chart pipeline (plan §12.2): one rAF loop for
// all charts on the page, ~10 Hz per-chart throttle, a viewport clock
// with VIEW_DELAY 1.2 s, causal moving average + per-segment decimation
// + quadratic spline + soft alpha fills (0.22 dark / 0.10 light), gaps
// breaking the line, a theme-aware heat ramp, an optional y2 axis, layer
// caches keyed by the data revision and a localized empty state. Canvas
// only, no libraries. The palette is resolved from the CSS variables
// (readTheme) and re-resolved on a theme switch (invalidateTheme).

window.Charts = (function () {
  "use strict";

  // --- constants (§12.2) ---------------------------------------------

  var VIEW_DELAY = 1.2; // the right edge sits this far behind the newest point
  var TICK_MS = 100; // ~10 Hz per-chart throttle
  var MAX_STEP_S = 0.5; // the edge advances at most 0.5 s per step
  var GAP_REANCHOR_S = 5; // a data gap longer than this re-anchors the edge
  var QUIET_S = 5; // no data for this long: the edge parks (no frames)

  // --- theme ----------------------------------------------------------

  function cssVar(name, fallback) {
    var v = getComputedStyle(document.documentElement).getPropertyValue(name);
    v = (v || "").trim();
    return v || fallback;
  }

  var theme = null;
  function readTheme() {
    var light = document.documentElement.getAttribute("data-theme") === "light";
    theme = {
      light: light,
      // the fallbacks below mirror the :root values of style.css in
      // lockstep — keep the two files in sync
      grid: cssVar("--chart-grid", "#22272c"),
      text: cssVar("--chart-axis", "#7c8698"),
      card: cssVar("--bg-card", "#161a1d"),
      // area-fill opacity: 0.22 on the dark surfaces, 0.10 on white
      fillAlpha: light ? 0.1 : 0.22,
      colors: [
        cssVar("--chart-1", "#3aa9ff"),
        cssVar("--chart-2", "#34d399"),
        cssVar("--chart-3", "#f5b53d"),
        cssVar("--chart-4", "#a78bfa"),
        cssVar("--chart-5", "#22d3ee"),
        cssVar("--chart-6", "#f472b6")
      ]
    };
  }

  // Re-resolve the palette after a theme switch: every chart rebuilds
  // its cached layers with the new colors on the next tick (canvas colors
  // are not reachable from the CSS variables alone).
  function invalidateTheme() {
    readTheme();
    for (var i = 0; i < registry.length; i++) {
      registry[i]._rebuild = true;
      registry[i]._emptyDrawn = false;
    }
  }

  // The heat ramp: green → amber (~55%) → red (occupancy and errors).
  // Dark stops are pale pastels; light swaps in deeper stops of the same
  // hue family so a thin line keeps its contrast on a light surface.
  var HEAT_STOPS_DARK = {
    green: [74, 222, 128], // #4ade80 — idle
    amber: [251, 191, 36], // #fbbf24 — busy
    red: [248, 113, 113] // #f87171 — hot
  };
  var HEAT_STOPS_LIGHT = {
    green: [21, 128, 61], // #15803d — idle
    amber: [180, 83, 9], // #b45309 — busy
    red: [185, 28, 28] // #b91c1c — hot
  };

  function heatStops() {
    return theme && theme.light ? HEAT_STOPS_LIGHT : HEAT_STOPS_DARK;
  }

  function lerpColor(a, b, t) {
    return [
      Math.round(a[0] + (b[0] - a[0]) * t),
      Math.round(a[1] + (b[1] - a[1]) * t),
      Math.round(a[2] + (b[2] - a[2]) * t)
    ];
  }

  function heatColor(ratio) {
    var stops = heatStops();
    var r = Math.max(0, Math.min(1, ratio));
    var c = r < 0.55 ? lerpColor(stops.green, stops.amber, r / 0.55)
                     : lerpColor(stops.amber, stops.red, (r - 0.55) / 0.45);
    return "rgb(" + c[0] + "," + c[1] + "," + c[2] + ")";
  }

  function heatColorAlpha(ratio, alpha) {
    var stops = heatStops();
    var r = Math.max(0, Math.min(1, ratio));
    var c = r < 0.55 ? lerpColor(stops.green, stops.amber, r / 0.55)
                     : lerpColor(stops.amber, stops.red, (r - 0.55) / 0.45);
    return "rgba(" + c[0] + "," + c[1] + "," + c[2] + "," + alpha + ")";
  }

  function withAlpha(color, alpha) {
    // "#rrggbb" → "rgba(r,g,b,alpha)"; anything else passes through.
    if (color.charAt(0) === "#" && color.length === 7) {
      var r = parseInt(color.substr(1, 2), 16);
      var g = parseInt(color.substr(3, 2), 16);
      var b = parseInt(color.substr(5, 2), 16);
      return "rgba(" + r + "," + g + "," + b + "," + alpha + ")";
    }
    return color;
  }

  // --- number formatting (axis labels) --------------------------------

  function fmtAxisValue(v) {
    if (Math.abs(v) >= 1000000) return (v / 1000000).toFixed(1) + "M";
    if (Math.abs(v) >= 10000) return (v / 1000).toFixed(0) + "k";
    if (Math.abs(v) >= 100) return v.toFixed(0);
    if (Math.abs(v) >= 10) return v.toFixed(1).replace(/\.0$/, "");
    return v.toFixed(2).replace(/0$/, "");
  }

  var TIME_STEPS = [1, 2, 5, 10, 15, 30, 60, 120, 300, 600, 900, 1800, 3600];

  function fmtTimeLabel(t, windowS) {
    var d = new Date(t * 1000);
    var hh = String(d.getHours()).padStart(2, "0");
    var mm = String(d.getMinutes()).padStart(2, "0");
    var ss = String(d.getSeconds()).padStart(2, "0");
    if (windowS <= 120) return hh + ":" + mm + ":" + ss;
    return hh + ":" + mm;
  }

  // --- statistics helpers ---------------------------------------------

  function median(values) {
    if (values.length === 0) return 0;
    var s = values.slice().sort(function (a, b) { return a - b; });
    var mid = Math.floor(s.length / 2);
    return s.length % 2 ? s[mid] : (s[mid - 1] + s[mid]) / 2;
  }

  // --- the chart -------------------------------------------------------

  var registry = [];
  var rafId = 0;
  var lastTickMs = 0;

  function loop(nowMs) {
    rafId = requestAnimationFrame(loop);
    if (nowMs - lastTickMs < 8) return; // the loop runs at frame rate;
    lastTickMs = nowMs; // each chart throttles itself to ~10 Hz
    var nowS = nowMs / 1000;
    for (var i = 0; i < registry.length; i++) registry[i]._tick(nowS, nowMs);
  }

  function Chart(canvas, opts) {
    this.canvas = canvas;
    this.opts = opts || {};
    this.windowS = this.opts.windowS || 300;
    this.seriesDefs = this.opts.series || [];
    this.data = {}; // key → [{t, v}] sorted by t, v may be null
    for (var i = 0; i < this.seriesDefs.length; i++) this.data[this.seriesDefs[i].key] = [];

    this._revision = 0; // bumped on every data change
    this._drawnRevision = -1;
    this._anchored = false;
    this._edge = 0;
    this._prevLastTS = -1;
    this._lastDataWall = 0;
    this._lastDrawWall = 0;
    this._lastEdgeWall = 0;
    this._rebuild = true;
    this._emptyDrawn = false;

    this._gridLayer = null;
    this._dataLayer = null;
    this._layerW = 0;
    this._layerH = 0;
    this._layerAnchor = 0;
    this._geomW = 0;
    this._geomH = 0;

    this._ctx = canvas.getContext("2d");
    registry.push(this);
    if (!rafId) rafId = requestAnimationFrame(loop);
  }

  Chart.prototype.setData = function (key, points) {
    this.data[key] = points || [];
    this._revision++;
    this._lastDataWall = performance.now();
  };

  // appendPoint keeps the series trimmed to the window plus a margin.
  Chart.prototype.appendPoint = function (key, t, v) {
    var arr = this.data[key];
    if (!arr) return;
    var last = arr.length ? arr[arr.length - 1] : null;
    if (last && t <= last.t) return; // points arrive in order
    arr.push({ t: t, v: v });
    var cut = this._edge - this.windowS * 2 - 30;
    while (arr.length > 2 && arr[0].t < cut) arr.shift();
    this._revision++;
    this._lastDataWall = performance.now();
  };

  Chart.prototype.setWindow = function (windowS) {
    if (windowS === this.windowS) return;
    this.windowS = windowS;
    this._rebuild = true;
  };

  Chart.prototype.destroy = function () {
    var idx = registry.indexOf(this);
    if (idx >= 0) registry.splice(idx, 1);
    if (registry.length === 0 && rafId) {
      cancelAnimationFrame(rafId);
      rafId = 0;
    }
  };

  // The visible geometry: CSS pixel size with the device pixel ratio.
  Chart.prototype._geometry = function () {
    var dpr = window.devicePixelRatio || 1;
    var w = this.canvas.clientWidth;
    var h = this.canvas.clientHeight;
    if (w === 0 || h === 0) return null;
    var pw = Math.round(w * dpr);
    var ph = Math.round(h * dpr);
    if (this.canvas.width !== pw) this.canvas.width = pw;
    if (this.canvas.height !== ph) this.canvas.height = ph;
    return { w: w, h: h, dpr: dpr, pw: pw, ph: ph };
  };

  // The plot rectangle inside the canvas (room for the axes).
  Chart.prototype._plot = function (geom) {
    var left = 44;
    var right = this._hasY2() ? 44 : 12;
    var top = 8;
    var bottom = 20;
    return {
      x: left,
      y: top,
      w: Math.max(10, geom.w - left - right),
      h: Math.max(10, geom.h - top - bottom)
    };
  };

  Chart.prototype._hasY2 = function () {
    for (var i = 0; i < this.seriesDefs.length; i++) {
      if (this.seriesDefs[i].axis === 2) return true;
    }
    return false;
  };

  // All series merged into (t → {key: v}) rows for the visible window.
  Chart.prototype._visibleRows = function (fromT, toT) {
    var rows = [];
    for (var i = 0; i < this.seriesDefs.length; i++) rows[i] = [];
    var keys = {};
    for (var s = 0; s < this.seriesDefs.length; s++) keys[this.seriesDefs[s].key] = true;
    var maxT = 0;
    for (var k in this.data) {
      if (!keys[k]) continue;
      var arr = this.data[k];
      for (var j = 0; j < arr.length; j++) {
        if (arr[j].t > maxT) maxT = arr[j].t;
      }
    }
    if (maxT === 0) return rows;
    void fromT; void toT;
    // The dashboard feeds one point object per timestamp; merge the
    // series by timestamp so every chart shares one x grid.
    var allT = [];
    for (var k2 in this.data) {
      if (!keys[k2]) continue;
      var a2 = this.data[k2];
      for (var j2 = 0; j2 < a2.length; j2++) allT.push(a2[j2].t);
    }
    allT.sort(function (a, b) { return a - b; });
    // Deduplicate.
    var uniq = [];
    for (var u = 0; u < allT.length; u++) {
      if (uniq.length === 0 || uniq[uniq.length - 1] !== allT[u]) uniq.push(allT[u]);
    }
    for (var t = 0; t < uniq.length; t++) {
      var ts = uniq[t];
      if (ts < fromT || ts > toT) continue;
      var row = { t: ts };
      for (var s2 = 0; s2 < this.seriesDefs.length; s2++) {
        var def = this.seriesDefs[s2];
        var series = this.data[def.key];
        var v = null;
        // Binary search by t (the series are sorted).
        var lo = 0, hi = series.length - 1, found = -1;
        while (lo <= hi) {
          var mid = (lo + hi) >> 1;
          if (series[mid].t === ts) { found = mid; break; }
          if (series[mid].t < ts) lo = mid + 1; else hi = mid - 1;
        }
        if (found >= 0) v = series[found].v;
        row[def.key] = v;
      }
      rows.push(row);
    }
    return rows;
  };

  // The y scale of one axis over the visible rows: fixed min/max, a
  // floor ("not below X") or an auto range with a 10% headroom.
  Chart.prototype._yScale = function (axis, rows, plot) {
    var opt = (axis === 2 ? this.opts.y2 : this.opts.y1) || {};
    var max = -Infinity;
    for (var i = 0; i < rows.length; i++) {
      for (var s = 0; s < this.seriesDefs.length; s++) {
        var def = this.seriesDefs[s];
        if ((def.axis || 1) !== axis) continue;
        var v = rows[i][def.key];
        if (v !== null && v !== undefined && v > max) max = v;
      }
    }
    var lo = opt.min !== undefined ? opt.min : 0;
    var hi;
    if (opt.max !== undefined) {
      hi = opt.max;
    } else if (max === -Infinity) {
      hi = lo + 1;
    } else {
      hi = max * 1.1;
      if (opt.floor !== undefined && hi < opt.floor) hi = opt.floor;
      hi = niceCeil(hi);
    }
    if (hi <= lo) hi = lo + 1;
    return { lo: lo, hi: hi };
  };

  function niceCeil(v) {
    if (v <= 0) return 1;
    var exp = Math.floor(Math.log10(v));
    var frac = v / Math.pow(10, exp);
    var nice = frac <= 1 ? 1 : frac <= 2 ? 2 : frac <= 5 ? 5 : 10;
    return nice * Math.pow(10, exp);
  }

  // --- smoothing (§12.2) -----------------------------------------------

  // Causal moving average over one run: window = max(1 s, window/120).
  function movingAverage(run, windowS) {
    var winS = Math.max(1, windowS / 120);
    var out = new Array(run.length);
    var lo = 0;
    for (var i = 0; i < run.length; i++) {
      while (lo < i && run[i].t - run[lo].t > winS) lo++;
      var sum = 0;
      for (var j = lo; j <= i; j++) sum += run[j].v;
      out[i] = { t: run[i].t, v: sum / (i - lo + 1) };
    }
    return out;
  }

  // Per-segment decimation: time buckets of window/width seconds; each
  // bucket keeps the mean ts and the mean value. Only dense runs are
  // decimated (more points than pixels).
  function decimate(run, bucketStep) {
    if (run.length <= 2) return run;
    var buckets = {};
    var order = [];
    for (var i = 0; i < run.length; i++) {
      var b = Math.floor(run[i].t / bucketStep);
      if (!buckets[b]) {
        buckets[b] = { tSum: 0, vSum: 0, n: 0 };
        order.push(b);
      }
      buckets[b].tSum += run[i].t;
      buckets[b].vSum += run[i].v;
      buckets[b].n++;
    }
    var out = new Array(order.length);
    for (var k = 0; k < order.length; k++) {
      var bb = buckets[order[k]];
      out[k] = { t: bb.tSum / bb.n, v: bb.vSum / bb.n };
    }
    return out;
  }

  // Split the rows of one series into continuous runs: a null value or
  // a time break ends a run; a value is never drawn as zero.
  function splitRuns(rows, key, breakS) {
    var runs = [];
    var cur = null;
    for (var i = 0; i < rows.length; i++) {
      var v = rows[i][key];
      var t = rows[i].t;
      if (v === null || v === undefined) {
        if (cur) { runs.push(cur); cur = null; }
        continue;
      }
      if (cur && t - cur[cur.length - 1].t > breakS) {
        runs.push(cur);
        cur = null;
      }
      if (!cur) cur = [];
      cur.push({ t: t, v: v });
    }
    if (cur) runs.push(cur);
    return runs;
  }

  // The typical point interval of the whole chart (for the break
  // threshold): the median of the consecutive deltas.
  function typicalDt(rows) {
    var deltas = [];
    for (var i = 1; i < rows.length; i++) {
      if (rows[i].t > rows[i - 1].t) deltas.push(rows[i].t - rows[i - 1].t);
    }
    return median(deltas) || 2;
  }

  // --- drawing ---------------------------------------------------------

  // The quadratic spline over the mean points: a point is the control
  // point, the curve end is the midpoint of the neighboring segment
  // (C1-continuous); a two-point run is a straight line.
  function traceSpline(ctx, pts, xOf, yOf) {
    ctx.moveTo(xOf(pts[0].t), yOf(pts[0].v));
    if (pts.length === 2) {
      ctx.lineTo(xOf(pts[1].t), yOf(pts[1].v));
      return;
    }
    for (var i = 1; i < pts.length - 1; i++) {
      var mx = (xOf(pts[i].t) + xOf(pts[i + 1].t)) / 2;
      var my = (yOf(pts[i].v) + yOf(pts[i + 1].v)) / 2;
      ctx.quadraticCurveTo(xOf(pts[i].t), yOf(pts[i].v), mx, my);
    }
    var last = pts[pts.length - 1];
    ctx.lineTo(xOf(last.t), yOf(last.v));
  }

  Chart.prototype._rebuildLayers = function (geom, plot) {
    var fromT = this._edge - this.windowS;
    var toT = this._edge;
    var rows = this._visibleRows(fromT, toT);
    var pad = Math.max(QUIET_S, this.windowS / 4);
    // The data layer covers the window plus a margin so the blit can
    // shift it left between data revisions.
    var layerFrom = fromT - pad;
    var layerTo = toT + pad;
    var pxPerSec = plot.w / this.windowS;

    var y1 = this._yScale(1, rows, plot);
    var y2 = this._hasY2() ? this._yScale(2, rows, plot) : null;
    this._y1 = y1;
    this._y2 = y2;

    var layerW = Math.max(1, Math.round((layerTo - layerFrom) * pxPerSec));
    var layerH = plot.h;
    this._layerW = layerW;
    this._layerH = layerH;
    this._layerAnchor = layerFrom;

    // Grid layer (rebuilt with the layers: the scale follows the data).
    var grid = document.createElement("canvas");
    grid.width = Math.round(geom.w * geom.dpr);
    grid.height = Math.round(geom.h * geom.dpr);
    var gctx = grid.getContext("2d");
    gctx.scale(geom.dpr, geom.dpr);
    this._drawGrid(gctx, geom, plot, fromT, toT, pxPerSec, y1, y2);

    // Data layer: the series paths in layer space (x relative to
    // layerFrom).
    var data = document.createElement("canvas");
    data.width = Math.max(1, Math.round(layerW * geom.dpr));
    data.height = Math.max(1, Math.round((layerH + 2) * geom.dpr));
    var dctx = data.getContext("2d");
    dctx.scale(geom.dpr, geom.dpr);
    dctx.translate(-plot.x, 0); // layer x space starts at the plot origin
    var breakS = Math.max(typicalDt(rows) * 4, 6);
    var bucketStep = Math.max(0.001, this.windowS / Math.max(50, plot.w));
    for (var s = 0; s < this.seriesDefs.length; s++) {
      this._drawSeries(dctx, rows, this.seriesDefs[s], layerFrom, pxPerSec, plot, y1, y2,
                       breakS, bucketStep);
    }

    this._gridLayer = grid;
    this._dataLayer = data;
    this._rebuild = false;
    this._emptyDrawn = false;
  };

  Chart.prototype._drawGrid = function (ctx, geom, plot, fromT, toT, pxPerSec, y1, y2) {
    ctx.clearRect(0, 0, geom.w, geom.h);
    ctx.font = "10px system-ui, sans-serif";

    // Horizontal grid + y1 labels.
    var steps = 4;
    ctx.textAlign = "right";
    ctx.textBaseline = "middle";
    for (var i = 0; i <= steps; i++) {
      var frac = i / steps;
      var y = plot.y + plot.h * (1 - frac);
      ctx.strokeStyle = theme.grid;
      ctx.lineWidth = 1;
      ctx.beginPath();
      ctx.moveTo(plot.x, Math.round(y) + 0.5);
      ctx.lineTo(plot.x + plot.w, Math.round(y) + 0.5);
      ctx.stroke();
      var val = y1.lo + (y1.hi - y1.lo) * frac;
      ctx.fillStyle = theme.text;
      ctx.fillText(fmtAxisValue(val), plot.x - 5, y);
    }

    // y2 labels on the right.
    if (y2) {
      ctx.textAlign = "left";
      for (var j = 0; j <= steps; j += 2) {
        var frac2 = j / steps;
        var y2v = y2.lo + (y2.hi - y2.lo) * frac2;
        var y2y = plot.y + plot.h * (1 - frac2);
        ctx.fillStyle = theme.text;
        ctx.fillText(fmtAxisValue(y2v), plot.x + plot.w + 5, y2y);
      }
    }

    // Vertical grid + time labels.
    var windowS = toT - fromT;
    var step = TIME_STEPS[TIME_STEPS.length - 1];
    for (var k = 0; k < TIME_STEPS.length; k++) {
      if (TIME_STEPS[k] * pxPerSec >= 56) { step = TIME_STEPS[k]; break; }
    }
    ctx.textAlign = "center";
    ctx.textBaseline = "top";
    var first = Math.ceil(fromT / step) * step;
    for (var t = first; t <= toT; t += step) {
      var x = plot.x + (t - fromT) * pxPerSec;
      ctx.strokeStyle = theme.grid;
      ctx.beginPath();
      ctx.moveTo(Math.round(x) + 0.5, plot.y);
      ctx.lineTo(Math.round(x) + 0.5, plot.y + plot.h);
      ctx.stroke();
      ctx.fillStyle = theme.text;
      ctx.fillText(fmtTimeLabel(t, windowS), x, plot.y + plot.h + 5);
    }
  };

  Chart.prototype._drawSeries = function (ctx, rows, def, layerFrom, pxPerSec, plot, y1, y2,
                                        breakS, bucketStep) {
    var key = def.key;
    var scale = (def.axis === 2 && y2) ? y2 : y1;
    var runs = splitRuns(rows, key, breakS);
    // A series may pick a palette slot (seriesIndex) instead of a fixed
    // hex, so a theme switch re-colors it from the resolved palette.
    var color = def.color || theme.colors[(def.seriesIndex || 0) % theme.colors.length];
    var xOf = function (t) { return (t - layerFrom) * pxPerSec + plot.x; };
    var yOf = function (v) {
      var frac = (v - scale.lo) / (scale.hi - scale.lo);
      return plot.y + plot.h * (1 - Math.max(0, Math.min(1, frac)));
    };

    for (var r = 0; r < runs.length; r++) {
      var run = runs[r];
      if (run.length === 0) continue;
      var pts = run;
      if (!def.raw) {
        pts = movingAverage(pts, this.windowS);
        // Decimate dense runs: more points than pixels.
        if (pts.length > plot.w * 1.25) pts = decimate(pts, bucketStep);
      }
      if (pts.length === 0) continue;

      // Fill: the curve closed to the run floor (the axis minimum).
      var floorY = plot.y + plot.h;
      ctx.beginPath();
      traceSpline(ctx, pts, xOf, yOf);
      ctx.lineTo(xOf(pts[pts.length - 1].t), floorY);
      ctx.lineTo(xOf(pts[0].t), floorY);
      ctx.closePath();
      if (def.heat) {
        // The heat ramp also colors the fill (vertical gradient, low
        // alpha): green at the floor, red at the top of the scale.
        var grad = ctx.createLinearGradient(0, floorY, 0, plot.y);
        grad.addColorStop(0, heatColorAlpha(0, theme.fillAlpha));
        grad.addColorStop(0.55, heatColorAlpha(0.55, theme.fillAlpha));
        grad.addColorStop(1, heatColorAlpha(1, theme.fillAlpha));
        ctx.fillStyle = grad;
      } else {
        ctx.fillStyle = withAlpha(color, theme.fillAlpha);
      }
      ctx.fill();

      // Stroke: the heat ramp colors each segment by its value ratio.
      ctx.lineWidth = 1.6;
      ctx.lineJoin = "round";
      ctx.lineCap = "round";
      if (def.heat) {
        for (var i = 0; i < pts.length - 1; i++) {
          var ratio = ((pts[i].v + pts[i + 1].v) / 2 - scale.lo) / (scale.hi - scale.lo);
          ctx.strokeStyle = heatColor(ratio);
          ctx.beginPath();
          ctx.moveTo(xOf(pts[i].t), yOf(pts[i].v));
          ctx.lineTo(xOf(pts[i + 1].t), yOf(pts[i + 1].v));
          ctx.stroke();
        }
      } else {
        ctx.strokeStyle = color;
        ctx.beginPath();
        traceSpline(ctx, pts, xOf, yOf);
        ctx.stroke();
      }
    }
  };

  Chart.prototype._drawEmpty = function (ctx, geom) {
    ctx.clearRect(0, 0, geom.w, geom.h);
    ctx.font = "12px system-ui, sans-serif";
    ctx.fillStyle = theme.text;
    ctx.textAlign = "center";
    ctx.textBaseline = "middle";
    // Localized empty state (§12.2).
    ctx.fillText("Нет данных", geom.w / 2, geom.h / 2);
  };

  // --- the tick ---------------------------------------------------------

  Chart.prototype._tick = function (nowS, wallMs) {
    if (wallMs - this._lastDrawWall < TICK_MS) return; // ~10 Hz throttle

    var geom = this._geometry();
    if (!geom) return;
    var geomChanged = geom.w !== this._geomW || geom.h !== this._geomH ||
                      geom.dpr !== this._geomDpr;
    if (geomChanged) {
      this._geomW = geom.w;
      this._geomH = geom.h;
      this._geomDpr = geom.dpr;
      this._rebuild = true;
    }
    if (!theme) readTheme();

    var plot = this._plot(geom);
    var ctx = this._ctx;
    ctx.setTransform(geom.dpr, 0, 0, geom.dpr, 0, 0);

    // The newest data point (the viewport frontier).
    var lastTS = -1;
    var hasData = false;
    for (var k in this.data) {
      var arr = this.data[k];
      if (arr.length) {
        hasData = true;
        if (arr[arr.length - 1].t > lastTS) lastTS = arr[arr.length - 1].t;
      }
    }

    if (!hasData) {
      if (!this._emptyDrawn) {
        this._drawEmpty(ctx, geom);
        this._emptyDrawn = true;
        this._lastDrawWall = wallMs;
        this._drawnRevision = this._revision;
      }
      return;
    }

    // The viewport clock (§12.2): the edge slides along wall-clock
    // time, VIEW_DELAY behind the newest point; it never runs past the
    // frontier (the edge parks there when the data stops).
    var redraw = false;
    if (!this._anchored || lastTS < this._prevLastTS ||
        lastTS - this._prevLastTS > GAP_REANCHOR_S) {
      this._edge = lastTS - VIEW_DELAY;
      this._anchored = true;
      this._rebuild = true;
      redraw = true;
    } else {
      var dt = nowS - this._lastEdgeWall;
      if (dt > 0) {
        var step = Math.min(dt, MAX_STEP_S);
        var limit = lastTS + VIEW_DELAY; // park at the frontier
        var next = this._edge + step;
        if (next > limit) next = limit;
        if (next > this._edge) {
          this._edge = next;
          redraw = true;
        }
      }
    }
    this._prevLastTS = lastTS;
    this._lastEdgeWall = nowS;

    // Redraw only on new data, geometry change or edge motion; the
    // paths and gradients stay cached with the data revision, the tick
    // blits the ready layers.
    var revisionChanged = this._revision !== this._drawnRevision;
    if (this._rebuild || revisionChanged || geomChanged || redraw) {
      if (this._rebuild || revisionChanged || geomChanged || !this._dataLayer) {
        this._rebuildLayers(geom, plot);
      }
      this._blit(ctx, geom, plot);
      this._lastDrawWall = wallMs;
      this._drawnRevision = this._revision;
    }
  };

  Chart.prototype._blit = function (ctx, geom, plot) {
    ctx.clearRect(0, 0, geom.w, geom.h);
    if (this._gridLayer) ctx.drawImage(this._gridLayer, 0, 0, geom.w, geom.h);
    if (this._dataLayer) {
      var pxPerSec = plot.w / this.windowS;
      var dx = (this._layerAnchor - this._edge) * pxPerSec;
      // Safety: if the edge drifted past the built margin, rebuild.
      if (dx < -this._layerW + plot.w * 0.5) {
        this._rebuild = true;
        return;
      }
      ctx.drawImage(this._dataLayer,
                    dx - 0, 0,
                    this._layerW, this._dataLayer.height / (window.devicePixelRatio || 1));
    }
  };

  // --- public factory ----------------------------------------------------

  // createChart(canvas, opts) — opts: {series: [{key, label, color,
  // axis, heat, raw}], windowS, y1: {min, max, floor}, y2: {...}}.
  function createChart(canvas, opts) {
    return new Chart(canvas, opts);
  }

  return {
    createChart: createChart,
    // exposed for the page controllers and tests
    VIEW_DELAY: VIEW_DELAY,
    MAX_STEP_S: MAX_STEP_S,
    GAP_REANCHOR_S: GAP_REANCHOR_S,
    heatColor: heatColor,
    // called by the nav theme toggle (app.js) so the canvas palette
    // follows the CSS variables after a theme switch
    invalidateTheme: invalidateTheme
  };
})();
