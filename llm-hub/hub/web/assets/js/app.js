// app.js — the page controllers of the llm-hub web UI (plan §12.1).
// One script for every page; the controller runs from
// <body data-page="...">. Security rule (§12.1): every string that
// comes from a gateway, a model id or any API payload enters the DOM
// only as a text node — never through innerHTML/outerHTML. All
// mutations carry the X-Hub-UI: 1 CSRF header (§10.2).

(function () {
  "use strict";

  // --- DOM helpers -----------------------------------------------------

  // h(tag, attrs, ...children): element factory. attrs keys: text
  // (textContent), class, dataset, on<Event> handlers, anything else
  // goes through setAttribute. Children: nodes, strings (text nodes),
  // arrays and null/false (skipped).
  function h(tag, attrs) {
    var el = document.createElement(tag);
    attrs = attrs || {};
    var key;
    for (key in attrs) {
      var v = attrs[key];
      if (v === null || v === undefined || v === false) continue;
      if (key === "text") {
        el.textContent = String(v);
      } else if (key === "class") {
        el.className = v;
      } else if (key === "dataset") {
        for (var d in v) el.dataset[d] = v[d];
      } else if (key.length > 2 && key.slice(0, 2) === "on" && typeof v === "function") {
        el.addEventListener(key.slice(2).toLowerCase(), v);
      } else if (v === true) {
        el.setAttribute(key, "");
      } else {
        el.setAttribute(key, v);
      }
    }
    for (var i = 2; i < arguments.length; i++) {
      appendChild(el, arguments[i]);
    }
    return el;
  }

  function appendChild(el, child) {
    if (child === null || child === undefined || child === false) return;
    if (Array.isArray(child)) {
      for (var i = 0; i < child.length; i++) appendChild(el, child[i]);
    } else if (typeof child === "string" || typeof child === "number") {
      el.appendChild(document.createTextNode(String(child)));
    } else {
      el.appendChild(child);
    }
  }

  function $(id) {
    return document.getElementById(id);
  }

  // --- API helper -------------------------------------------------------

  // api(method, path, body): fetch with the CSRF header (§10.2), JSON
  // handling and the B.20 error envelope as a thrown Error with
  // .status/.code. A 401 anywhere but the login page redirects there.
  function api(method, path, body) {
    var opts = {
      method: method,
      headers: { "X-Hub-UI": "1" },
      credentials: "same-origin"
    };
    if (body !== undefined && body !== null) {
      opts.headers["Content-Type"] = "application/json";
      opts.body = JSON.stringify(body);
    }
    return fetch(path, opts).then(function (resp) {
      if (resp.status === 204) return null;
      var ct = resp.headers.get("Content-Type") || "";
      var parsed;
      if (ct.indexOf("application/json") >= 0) {
        parsed = resp.json().catch(function () { return null; });
      } else {
        parsed = resp.text().then(function (t) { return t ? { message: t } : null; });
      }
      return parsed.then(function (data) {
        if (!resp.ok) {
          if (resp.status === 401 && location.pathname.indexOf("login") < 0) {
            location.replace("/login.html");
            return new Promise(function () {}); // never settle: navigating away
          }
          var err = new Error((data && data.message) || "HTTP " + resp.status);
          err.status = resp.status;
          err.code = (data && data.error) || "";
          throw err;
        }
        return data;
      });
    });
  }

  // --- formatting -------------------------------------------------------

  function fmtNum(v, digits) {
    if (v === null || v === undefined || typeof v !== "number" || !isFinite(v)) return "—";
    var s = v.toFixed(digits === undefined ? 1 : digits);
    if (s.indexOf(".") >= 0) s = s.replace(/0+$/, "").replace(/\.$/, "");
    return s;
  }

  function fmtInt(v) {
    if (v === null || v === undefined || typeof v !== "number") return "—";
    return String(v);
  }

  function fmtTime(rfc3339) {
    if (!rfc3339) return "—";
    var d = new Date(rfc3339);
    if (isNaN(d.getTime())) return String(rfc3339);
    return d.toLocaleString("ru-RU", {
      day: "2-digit", month: "2-digit",
      hour: "2-digit", minute: "2-digit", second: "2-digit"
    });
  }

  function fmtBytes(n) {
    if (typeof n !== "number") return "—";
    if (n >= 1048576) return fmtNum(n / 1048576, 1) + " МиБ";
    if (n >= 1024) return fmtNum(n / 1024, 1) + " КиБ";
    return fmtInt(n) + " Б";
  }

  var STATUS_RU = {
    up: "работает",
    degraded: "деградация",
    down: "недоступен",
    misconfigured: "настроен неверно"
  };

  function statusText(s) {
    return STATUS_RU[s] || s || "—";
  }

  function statusBadge(s) {
    return h("span", { class: "badge status-" + (s || "unknown"), text: statusText(s) });
  }

  // --- toasts -----------------------------------------------------------

  function toast(text, kind) {
    var box = $("toasts");
    if (!box) {
      box = h("div", { id: "toasts" });
      document.body.appendChild(box);
    }
    var t = h("div", { class: "toast" + (kind ? " " + kind : ""), text: text });
    box.appendChild(t);
    setTimeout(function () {
      if (t.parentNode) t.parentNode.removeChild(t);
    }, 6000);
  }

  function toastErr(err) {
    var text = err && err.code ? err.code + ": " + err.message : String((err && err.message) || err);
    toast(text, "err");
  }

  // --- shared controls ----------------------------------------------------

  // The nav theme toggle: switches dark/light, persists under the neutral
  // key "llmhub.theme" (theme.js applied the stored choice pre-paint) and
  // tells the chart pipeline to re-resolve its palette — canvas colors
  // are not reachable from the CSS variables alone.
  var THEME_KEY = "llmhub.theme";

  function wireThemeToggle() {
    var btn = $("theme-toggle");
    if (!btn) return;
    function relabel() {
      var light = document.documentElement.getAttribute("data-theme") === "light";
      // the label names the theme the click switches to
      btn.textContent = light ? "Тёмная тема" : "Светлая тема";
      btn.setAttribute("aria-label", btn.textContent);
      btn.title = btn.textContent;
    }
    btn.addEventListener("click", function () {
      var next = document.documentElement.getAttribute("data-theme") === "light" ? "dark" : "light";
      document.documentElement.setAttribute("data-theme", next);
      document.documentElement.style.colorScheme = next;
      try {
        localStorage.setItem(THEME_KEY, next);
      } catch (e) {
        // storage blocked: the switch still applies for this page
      }
      relabel();
      if (window.Charts && window.Charts.invalidateTheme) window.Charts.invalidateTheme();
    });
    relabel();
  }

  function wireCommon(page) {
    var nav = document.querySelector('a[data-nav="' + page + '"]');
    if (nav) nav.classList.add("active");
    wireThemeToggle();
    var out = $("logout");
    if (out) {
      out.addEventListener("click", function () {
        api("POST", "/api/logout").then(function () {
          location.replace("/login.html");
        }).catch(toastErr);
      });
    }
  }

  // bindSSEPill(stream): the «события: …» pill reflects the stream state.
  var SSE_STATE_RU = {
    connecting: "поток: подключение",
    live: "поток: активен",
    reconnecting: "поток: переподключение",
    closed: "поток: отключён"
  };

  function bindSSEPill() {
    var pill = $("sse-state");
    if (!pill) return null;
    return function (state) {
      pill.textContent = SSE_STATE_RU[state] || ("поток: " + state);
      pill.classList.toggle("live", state === "live");
      pill.classList.toggle("broken", state === "closed" || state === "reconnecting");
    };
  }

  // --- metric helpers ------------------------------------------------------

  function metric(k, v) {
    return h("div", { class: "metric" }, h("div", { class: "k", text: k }), h("div", { class: "v", text: v }));
  }

  // --- login page ----------------------------------------------------------

  function pageLogin() {
    var form = $("login-form");
    var input = $("admin-token");
    var errEl = $("login-error");
    form.addEventListener("submit", function (ev) {
      ev.preventDefault();
      errEl.hidden = true;
      api("POST", "/api/login", { admin_token: input.value }).then(function () {
        location.replace("/dashboard.html");
      }).catch(function (err) {
        errEl.hidden = false;
        errEl.textContent = err.status === 401
          ? "Неверный токен администратора"
          : "Не удалось войти: " + err.message;
      });
    });
  }

  // --- dashboard page ------------------------------------------------------

  function pageDashboard() {
    wireCommon("dashboard");
    var setPill = bindSSEPill();
    var winSelect = $("win");
    var windowS = parseInt(winSelect.value, 10) || 300;

    var gwBlocks = {}; // gateway id → {tokS, ttft, inflight, status}
    var modelBlocks = {}; // model id → {tokS, inflight, sessions, status}
    var charts = {}; // model id → Charts.Chart
    var chartOrder = [];
    var CHART_CAP = 8;

    function gatewayBlock(g) {
      var badges = h("div", { class: "badges" });
      if (g.paid) badges.appendChild(h("span", { class: "badge badge-paid", text: "платный" }));
      if (g.external) badges.appendChild(h("span", { class: "badge badge-external", text: "внешний" }));
      if (g.budget && g.budget.exhausted) {
        badges.appendChild(h("span", { class: "badge badge-exhausted", text: "бюджет исчерпан" }));
      }
      if (g.discovery_stale) {
        badges.appendChild(h("span", { class: "badge badge-stale", text: "модели устарели" }));
      }
      var tokS = h("div", { class: "v", text: fmtNum(g.tok_s, 1) });
      var ttft = h("div", { class: "v", text: fmtNum(g.ttft_ms, 0) });
      var inflight = h("div", { class: "v", text: fmtInt(g.inflight) });
      var statusCell = h("span", {});
      statusCell.appendChild(statusBadge(g.status));
      var budgetLine = null;
      if (g.budget) {
        var parts = [];
        if (g.budget.daily_tokens_limit > 0) {
          parts.push(fmtInt(g.budget.daily_tokens_used) + " / " + fmtInt(g.budget.daily_tokens_limit) + " ток/день");
        }
        if (g.budget.monthly_cost_limit_usd > 0) {
          parts.push("$" + fmtNum(g.budget.monthly_cost_used_usd, 2) + " / $" + fmtNum(g.budget.monthly_cost_limit_usd, 2) + " / мес");
        }
        if (parts.length) budgetLine = h("div", { class: "block-sub", text: parts.join(" · ") });
      }
      var card = h("div", { class: "card" },
        h("div", { class: "block-head" },
          h("span", { class: "block-title", text: g.name || g.id }),
          statusCell),
        h("div", { class: "block-sub", text: g.id + " · " + (g.kind || "") }),
        h("div", { class: "metrics" },
          h("div", { class: "metric" }, h("div", { class: "k", text: "ток/с" }), tokS),
          h("div", { class: "metric" }, h("div", { class: "k", text: "TTFT, мс" }), ttft),
          h("div", { class: "metric" }, h("div", { class: "k", text: "в работе" }), inflight)),
        badges, budgetLine);
      gwBlocks[g.id] = { tokS: tokS, ttft: ttft, inflight: inflight, status: statusCell };
      return card;
    }

    function modelBlock(m) {
      var tokS = h("div", { class: "v", text: fmtNum(m.tok_s_agg, 1) });
      var inflight = h("div", { class: "v", text: fmtInt(m.inflight) });
      var sessions = h("div", { class: "v", text: fmtInt(m.active_sessions) });
      var statusCell = h("span", {});
      statusCell.appendChild(statusBadge(m.status));
      var card = h("div", { class: "card" },
        h("div", { class: "block-head" },
          h("span", { class: "block-title", text: m.id }),
          statusCell),
        h("div", { class: "block-sub", text: "шлюз: " + (m.gateway || "—") }),
        h("div", { class: "metrics" },
          h("div", { class: "metric" }, h("div", { class: "k", text: "ток/с" }), tokS),
          h("div", { class: "metric" }, h("div", { class: "k", text: "в работе" }), inflight),
          h("div", { class: "metric" }, h("div", { class: "k", text: "сессии" }), sessions)));
      modelBlocks[m.id] = { tokS: tokS, inflight: inflight, sessions: sessions, status: statusCell };
      return card;
    }

    function renderStatus(st) {
      var gwBox = $("gateway-blocks");
      var mdBox = $("model-blocks");
      gwBox.textContent = "";
      mdBox.textContent = "";
      gwBlocks = {};
      modelBlocks = {};
      (st.gateways || []).forEach(function (g) { gwBox.appendChild(gatewayBlock(g)); });
      (st.models || []).forEach(function (m) { mdBox.appendChild(modelBlock(m)); });
      $("gateways-empty").hidden = (st.gateways || []).length > 0;
      $("models-empty").hidden = (st.models || []).length > 0;
    }

    function refreshStatus() {
      api("GET", "/api/status").then(renderStatus).catch(function (err) {
        if (err.status !== 401) toastErr(err);
      });
    }

    function ensureChart(modelId) {
      if (charts[modelId]) return charts[modelId];
      if (chartOrder.length >= CHART_CAP) return null;
      var canvas = h("canvas", { "aria-label": "график скорости модели " + modelId });
      var block = h("div", { class: "chart-block" }, h("h3", { text: modelId }), canvas);
      $("chart-blocks").appendChild(block);
      var chart = window.Charts.createChart(canvas, {
        // the palette slot, not a fixed hex: the chart follows the theme
        series: [{ key: modelId, seriesIndex: chartOrder.length }],
        windowS: windowS,
        y1: { min: 0 }
      });
      charts[modelId] = chart;
      chartOrder.push(modelId);
      $("charts-empty").hidden = true;
      return chart;
    }

    function seedHistory() {
      api("GET", "/api/history?window_s=" + windowS).then(function (points) {
        var series = {};
        (points || []).forEach(function (p) {
          (p.models || []).forEach(function (m) {
            if (!series[m.id]) series[m.id] = [];
            series[m.id].push({ t: p.ts, v: m.tok_s_agg });
          });
        });
        for (var id in series) {
          var chart = ensureChart(id);
          if (chart) chart.setData(id, series[id]);
        }
        $("charts-empty").hidden = chartOrder.length > 0;
      }).catch(function (err) {
        if (err.status !== 401) toastErr(err);
      });
    }

    function applyPoint(pt) {
      var ts = pt.ts;
      (pt.gateways || []).forEach(function (g) {
        var b = gwBlocks[g.id];
        if (!b) return;
        if (g.tok_s !== undefined) b.tokS.textContent = fmtNum(g.tok_s, 1);
        if (g.ttft_ms !== undefined) b.ttft.textContent = fmtNum(g.ttft_ms, 0);
        if (g.inflight !== undefined) b.inflight.textContent = fmtInt(g.inflight);
      });
      (pt.models || []).forEach(function (m) {
        var chart = ensureChart(m.id);
        if (chart) chart.appendPoint(m.id, ts, m.tok_s_agg);
        var b = modelBlocks[m.id];
        if (!b) return;
        if (m.tok_s_agg !== undefined) b.tokS.textContent = fmtNum(m.tok_s_agg, 1);
        if (m.inflight !== undefined) b.inflight.textContent = fmtInt(m.inflight);
        if (m.active_sessions !== undefined) b.sessions.textContent = fmtInt(m.active_sessions);
      });
    }

    winSelect.addEventListener("change", function () {
      windowS = parseInt(winSelect.value, 10) || 300;
      for (var id in charts) charts[id].setWindow(windowS);
      seedHistory();
    });

    refreshStatus();
    window.SSE.connect("/api/events", {
      onState: setPill || function () {},
      onOpen: seedHistory, // B.17: re-seed from the history on every (re)connect
      onEvent: function (name, data) {
        if (name === "point") applyPoint(data);
        else if (name === "status") refreshStatus();
      }
    });
  }

  // --- state page ------------------------------------------------------------

  function pageState() {
    wireCommon("state");
    var setPill = bindSSEPill();

    function fillTable(tbodySel, emptySel, rows, buildRow) {
      var tbody = document.querySelector(tbodySel);
      tbody.textContent = "";
      rows.forEach(function (item) { tbody.appendChild(buildRow(item)); });
      var empty = $(emptySel);
      if (empty) empty.hidden = rows.length > 0;
    }

    function renderStatus(st) {
      fillTable("#state-gateways tbody", "state-gateways-empty", st.gateways || [], function (g) {
        var flags = [];
        if (g.paid) flags.push("платный");
        if (g.external) flags.push("внешний");
        if (g.discovery_stale) flags.push("модели устарели");
        if (g.budget && g.budget.exhausted) flags.push("бюджет исчерпан");
        return h("tr", {},
          h("td", { text: g.id }),
          h("td", { text: g.name }),
          h("td", { text: g.kind }),
          h("td", {}, statusBadge(g.status)),
          h("td", { class: "num", text: fmtInt(g.inflight) }),
          h("td", { class: "num", text: fmtNum(g.tok_s, 1) }),
          h("td", { class: "num", text: fmtNum(g.ttft_ms, 0) }),
          h("td", { text: flags.join(", ") || "—" }));
      });
      fillTable("#state-models tbody", "state-models-empty", st.models || [], function (m) {
        return h("tr", {},
          h("td", { text: m.id }),
          h("td", { text: m.gateway }),
          h("td", {}, statusBadge(m.status)),
          h("td", { class: "num", text: fmtInt(m.inflight) }),
          h("td", { class: "num", text: fmtInt(m.active_sessions) }),
          h("td", { class: "num", text: fmtNum(m.tok_s_agg, 1) }));
      });
      fillTable("#state-routes tbody", "state-routes-empty", st.routes || [], function (r) {
        return h("tr", {},
          h("td", { text: r.alias }),
          h("td", { text: r.gateway }),
          h("td", { text: r.model }),
          h("td", { text: r.reason || "—" }));
      });
      fillTable("#state-switches tbody", "state-switches-empty", st.switches || [], function (s) {
        return h("tr", {},
          h("td", { text: fmtTime(s.ts) }),
          h("td", { text: s.alias }),
          h("td", { text: s.from }),
          h("td", { text: s.to }),
          h("td", { text: s.reason || "—" }));
      });
      var rt = st.runtime || {};
      var rtBox = $("state-runtime");
      rtBox.textContent = "";
      rtBox.appendChild(metric("горутины", fmtInt(rt.goroutines)));
      rtBox.appendChild(metric("куча", fmtBytes(rt.heap_bytes)));
      rtBox.appendChild(metric("пауза GC, мс (сред.)", fmtNum(rt.gc_pause_ms_avg, 2)));
      rtBox.appendChild(metric("оверхед хаба, мс p50", fmtNum(rt.hub_overhead_ms_p50, 2)));
      rtBox.appendChild(metric("оверхед хаба, мс p99", fmtNum(rt.hub_overhead_ms_p99, 2)));
    }

    var refreshTimer = 0;
    function refresh() {
      clearTimeout(refreshTimer);
      refreshTimer = setTimeout(function () {
        api("GET", "/api/status").then(renderStatus).catch(function (err) {
          if (err.status !== 401) toastErr(err);
        });
      }, 250);
    }

    api("GET", "/api/status").then(renderStatus).catch(function (err) {
      if (err.status !== 401) toastErr(err);
    });

    window.SSE.connect("/api/events", {
      onState: setPill || function () {},
      onEvent: function (name) {
        if (name === "status" || name === "point") refresh();
      }
    });
  }

  // --- stats page ---------------------------------------------------------------

  function pageStats() {
    wireCommon("stats");
    var sel = $("stats-window");
    var charts = null;

    function ensureCharts() {
      if (charts) return charts;
      charts = {
        requests: window.Charts.createChart($("chart-requests"), {
          series: [{ key: "requests", label: "запросы", seriesIndex: 0 }], windowS: 3600, y1: { min: 0 }
        }),
        toks: window.Charts.createChart($("chart-toks"), {
          series: [{ key: "tok_s", label: "ток/с", seriesIndex: 1 }], windowS: 3600, y1: { min: 0 }
        }),
        ttft: window.Charts.createChart($("chart-ttft"), {
          series: [{ key: "ttft_ms", label: "TTFT, мс", seriesIndex: 2 }], windowS: 3600, y1: { min: 0 }
        })
      };
      return charts;
    }

    function fillTable(tbodySel, emptySel, rows, buildRow) {
      var tbody = document.querySelector(tbodySel);
      tbody.textContent = "";
      (rows || []).forEach(function (item) { tbody.appendChild(buildRow(item)); });
      var empty = $(emptySel);
      if (empty) empty.hidden = (rows || []).length > 0;
    }

    function renderStats(st) {
      var t = st.totals || {};
      var totalsBox = $("stats-totals");
      totalsBox.textContent = "";
      totalsBox.appendChild(metric("запросы", fmtInt(t.requests)));
      totalsBox.appendChild(metric("ошибки", fmtInt(t.errors)));
      totalsBox.appendChild(metric("переключения", fmtInt(t.failovers)));
      totalsBox.appendChild(metric("prompt-токены", fmtInt(t.prompt_tokens)));
      totalsBox.appendChild(metric("completion-токены", fmtInt(t.completion_tokens)));
      totalsBox.appendChild(metric("стоимость, $", fmtNum(t.cost_usd, 2)));

      var ext = st.external || {};
      var extBox = $("stats-external");
      extBox.textContent = "";
      if (ext.requests !== undefined) {
        extBox.appendChild(metric("внешние запросы", fmtInt(ext.requests)));
        extBox.appendChild(metric("внешние токены", fmtInt(ext.tokens)));
        extBox.appendChild(metric("внешняя стоимость, $", fmtNum(ext.cost_usd, 2)));
        extBox.appendChild(metric("доля внешних, %", fmtNum(ext.share_pct, 1)));
      }

      fillTable("#stats-by-gateway tbody", "stats-by-gateway-empty", st.by_gateway, function (g) {
        var flags = [];
        if (g.external) flags.push("внешний");
        if (g.paid) flags.push("платный");
        return h("tr", {},
          h("td", { text: g.gateway }),
          h("td", { class: "num", text: fmtInt(g.requests) }),
          h("td", { class: "num", text: fmtInt(g.errors) }),
          h("td", { class: "num", text: fmtInt(g.tokens) }),
          h("td", { class: "num", text: fmtNum(g.tok_s_avg, 1) }),
          h("td", { class: "num", text: fmtNum(g.ttft_ms_avg, 0) }),
          h("td", { class: "num", text: fmtNum(g.cost_usd, 2) }),
          h("td", { text: flags.join(", ") || "—" }));
      });
      fillTable("#stats-by-model tbody", "stats-by-model-empty", st.by_model, function (m) {
        return h("tr", {},
          h("td", { text: m.model }),
          h("td", { class: "num", text: fmtInt(m.requests) }),
          h("td", { class: "num", text: fmtInt(m.errors) }),
          h("td", { class: "num", text: fmtInt(m.tokens) }),
          h("td", { class: "num", text: fmtNum(m.tok_s_avg, 1) }),
          h("td", { class: "num", text: fmtNum(m.ttft_ms_avg, 0) }),
          h("td", { class: "num", text: fmtNum(m.cost_usd, 2) }));
      });
      fillTable("#stats-by-class tbody", "stats-by-class-empty", st.by_class, function (c) {
        return h("tr", {},
          h("td", { text: c.agent_class || "(без класса)" }),
          h("td", { class: "num", text: fmtInt(c.requests) }),
          h("td", { class: "num", text: fmtInt(c.tokens) }),
          h("td", { class: "num", text: fmtNum(c.tok_s_avg, 1) }),
          h("td", { class: "num", text: fmtNum(c.cost_usd, 2) }));
      });

      // Series charts (B.11: ts is RFC3339, unix seconds on the wire of
      // the ring; the charts consume unix seconds).
      var ch = ensureCharts();
      var req = [], toks = [], ttft = [];
      var firstT = 0, lastT = 0;
      (st.series || []).forEach(function (p, i) {
        var ts = Date.parse(p.ts) / 1000;
        if (i === 0) firstT = ts;
        lastT = ts;
        req.push({ t: ts, v: p.requests });
        toks.push({ t: ts, v: p.tok_s });
        ttft.push({ t: ts, v: p.ttft_ms });
      });
      var span = Math.max(60, lastT - firstT + 10);
      ch.requests.setWindow(span);
      ch.toks.setWindow(span);
      ch.ttft.setWindow(span);
      ch.requests.setData("requests", req);
      ch.toks.setData("tok_s", toks);
      ch.ttft.setData("ttft_ms", ttft);
      var hasSeries = (st.series || []).length > 0;
      $("stats-charts-empty").hidden = hasSeries;
      document.querySelectorAll(".chart-block").forEach(function (b) {
        b.style.display = hasSeries ? "" : "none";
      });
    }

    function renderToolcalls(tc) {
      var t = tc.totals || {};
      var box = $("tool-totals");
      box.textContent = "";
      box.appendChild(metric("вызовы", fmtInt(t.calls)));
      box.appendChild(metric("заблокировано", fmtInt(t.blocked)));
      fillTable("#tools-by-tool tbody", "tools-by-tool-empty", tc.by_tool, function (r) {
        return h("tr", {},
          h("td", { text: r.tool }),
          h("td", { class: "num", text: fmtInt(r.calls) }),
          h("td", { class: "num", text: fmtInt(r.blocked) }));
      });
      fillTable("#tools-top tbody", "tools-top-empty", tc.top, function (r) {
        return h("tr", {},
          h("td", { text: r.tool }),
          h("td", { class: "num", text: fmtInt(r.calls) }),
          h("td", { class: "num", text: fmtInt(r.blocked) }));
      });
      fillTable("#tools-blocks tbody", "tools-blocks-empty", tc.blocks, function (b) {
        return h("tr", {},
          h("td", { text: b.tool }),
          h("td", { class: "num", text: fmtInt(b.count) }),
          h("td", { text: b.rule || "—" }),
          h("td", { text: b.reason || "—" }));
      });
    }

    function load() {
      var win = sel.value;
      api("GET", "/api/stats?window=" + encodeURIComponent(win))
        .then(renderStats)
        .catch(function (err) { if (err.status !== 401) toastErr(err); });
      api("GET", "/api/toolcalls?window=" + encodeURIComponent(win))
        .then(renderToolcalls)
        .catch(function (err) { if (err.status !== 401) toastErr(err); });
    }

    sel.addEventListener("change", load);
    load();
  }

  // --- settings page -------------------------------------------------------------

  function csvToList(s) {
    var out = [];
    String(s || "").split(",").forEach(function (part) {
      var v = part.trim();
      if (v) out.push(v);
    });
    return out;
  }

  function numOrNull(input) {
    var v = String(input.value).trim();
    if (v === "") return null;
    var n = Number(v);
    return isFinite(n) ? n : null;
  }

  // gatewayForm: the «Новый шлюз» form doubles as the editor (editing
  // state tracks the id under edit; the path value wins on PUT). The
  // module-level handle lets the gateway list open the editor.
  var gwForm = null;

  function buildGatewayForm(refresh) {
    var form = $("gateway-form");
    var editing = null; // gateway id under edit, null = create
    var submitBtn = form.querySelector('button[type="submit"]');

    function readForm() {
      var body = {
        id: $("gw-id").value.trim(),
        name: $("gw-name").value.trim(),
        kind: $("gw-kind").value,
        base_url: $("gw-base-url").value.trim(),
        paid: $("gw-paid").checked,
        external: $("gw-external").checked,
        enabled: $("gw-enabled").checked,
        allow_model_start: $("gw-allow-model-start").checked
      };
      var keyFile = $("gw-key-file").value.trim();
      if (keyFile) body.api_key_file = keyFile;
      var timeout = numOrNull($("gw-timeout"));
      if (timeout !== null) body.timeout_s = timeout;
      var connTimeout = numOrNull($("gw-connect-timeout"));
      if (connTimeout !== null) body.connect_timeout_s = connTimeout;
      var maxInflight = numOrNull($("gw-max-inflight"));
      if (maxInflight !== null) body.max_inflight = Math.round(maxInflight);
      var weight = numOrNull($("gw-weight"));
      if (weight !== null) body.weight = Math.round(weight);
      var classes = csvToList($("gw-allow-classes").value);
      if (classes.length) body.allow_classes = classes;
      return body;
    }

    function fillForm(g) {
      $("gw-id").value = g.id || "";
      $("gw-name").value = g.name || "";
      $("gw-kind").value = g.kind || "openai";
      $("gw-base-url").value = g.base_url || "";
      $("gw-key-file").value = g.api_key_file || "";
      $("gw-paid").checked = !!g.paid;
      $("gw-external").checked = !!g.external;
      $("gw-enabled").checked = g.enabled !== false;
      $("gw-allow-model-start").checked = !!g.allow_model_start;
      $("gw-timeout").value = g.timeout_s !== undefined && g.timeout_s !== null ? g.timeout_s : "";
      $("gw-connect-timeout").value = g.connect_timeout_s !== undefined && g.connect_timeout_s !== null ? g.connect_timeout_s : "";
      $("gw-max-inflight").value = g.max_inflight !== undefined && g.max_inflight !== null ? g.max_inflight : "";
      $("gw-weight").value = g.weight !== undefined && g.weight !== null ? g.weight : "";
      $("gw-allow-classes").value = (g.allow_classes || []).join(", ");
    }

    function setMode(id) {
      editing = id;
      submitBtn.textContent = id ? "Сохранить шлюз" : "Создать шлюз";
      $("gw-id").disabled = !!id; // the path value wins on PUT
      if (id) $("gateway-form-details").open = true;
    }

    form.addEventListener("submit", function (ev) {
      ev.preventDefault();
      var body = readForm();
      var promise;
      if (editing) {
        delete body.id;
        promise = api("PUT", "/api/gateways/" + encodeURIComponent(editing), body);
      } else {
        promise = api("POST", "/api/gateways", body);
      }
      promise.then(function () {
        toast(editing ? "Шлюз обновлён" : "Шлюз создан", "ok");
        setMode(null);
        form.reset();
        refresh();
      }).catch(toastErr);
    });

    $("gw-reset").addEventListener("click", function () {
      form.reset();
      setMode(null);
    });

    return {
      edit: function (g) {
        fillForm(g);
        setMode(g.id);
        window.scrollTo(0, $("gateway-form-details").offsetTop);
      },
      isEditing: function () { return editing; }
    };
  }
  function loadGateways(refresh) {
    api("GET", "/api/gateways").then(function (list) {
      var box = $("gateway-list");
      box.textContent = "";
      (list || []).forEach(function (g) {
        var flags = [];
        if (!g.enabled) flags.push("выключен");
        if (g.paid) flags.push("платный");
        if (g.external) flags.push("внешний");
        var row = h("div", { class: "row-editor" },
          h("span", { class: "block-title", text: g.id }),
          h("span", { class: "block-sub", text: (g.name || "") + " · " + (g.kind || "") +
            (g.api_key_masked ? " · ключ " + g.api_key_masked : "") +
            (flags.length ? " · " + flags.join(", ") : "") }),
          h("div", { class: "row-actions" },
            h("button", { class: "btn", type: "button", text: "Изменить",
              onClick: function () { gwForm.edit(g); } }),
            h("button", { class: "btn", type: "button", text: "Проверить",
              onClick: function () { testGateway(g.id); } }),
            h("button", { class: "btn btn-danger", type: "button", text: "Удалить",
              onClick: function () {
                if (!confirm("Удалить шлюз «" + g.id + "»?")) return;
                api("DELETE", "/api/gateways/" + encodeURIComponent(g.id)).then(function () {
                  toast("Шлюз удалён", "ok");
                  refresh();
                }).catch(toastErr);
              } })));
        box.appendChild(row);
      });
      $("gateway-list-empty").hidden = (list || []).length > 0;
    }).catch(toastErr);
  }

  function testGateway(id) {
    api("POST", "/api/gateways/" + encodeURIComponent(id) + "/test").then(function (r) {
      if (r && r.ok) {
        toast("Шлюз " + id + ": ответ за " + fmtNum(r.latency_ms, 0) + " мс", "ok");
      } else {
        toast("Шлюз " + id + ": " + ((r && r.error) || "ошибка проверки"), "err");
      }
    }).catch(toastErr);
  }

  function aliasForm(refresh) {
    var form = $("alias-form");
    form.addEventListener("submit", function (ev) {
      ev.preventDefault();
      var chain = String($("al-chain").value).split("\n").map(function (s) { return s.trim(); })
        .filter(function (s) { return s.length > 0; });
      if (!chain.length) {
        toast("Цепочка пуста: укажите хотя бы одну модель «шлюз/модель»", "err");
        return;
      }
      var body = {
        id: $("al-id").value.trim(),
        strategy: $("al-strategy").value,
        chain: chain,
        session: {
          affinity: $("al-affinity").value,
          ttl_idle_s: numOrNull($("al-ttl-idle")) || 0,
          ttl_max_s: numOrNull($("al-ttl-max")) || 0
        }
      };
      var primary = $("al-primary").value;
      if (primary) body.primary_gateway = primary;
      api("POST", "/api/aliases", body).then(function () {
        toast("Псевдоним создан", "ok");
        form.reset();
        refresh();
      }).catch(toastErr);
    });
  }

  function loadAliases(refresh) {
    api("GET", "/api/aliases").then(function (list) {
      var box = $("alias-list");
      box.textContent = "";
      (list || []).forEach(function (a) {
        box.appendChild(h("div", { class: "row-editor" },
          h("span", { class: "block-title", text: a.id }),
          h("span", { class: "block-sub", text: a.strategy + " · " + (a.chain || []).join(" → ") +
            (a.primary_gateway ? " · основной: " + a.primary_gateway : "") }),
          h("div", { class: "row-actions" },
            h("button", { class: "btn btn-danger", type: "button", text: "Удалить",
              onClick: function () {
                if (!confirm("Удалить псевдоним «" + a.id + "»?")) return;
                api("DELETE", "/api/aliases/" + encodeURIComponent(a.id)).then(function () {
                  toast("Псевдоним удалён", "ok");
                  refresh();
                }).catch(toastErr);
              } }))));
      });
      $("alias-list-empty").hidden = (list || []).length > 0;
      // Primary-gateway select of the alias form: the gateway list.
      var sel = $("al-primary");
      var current = sel.value;
      sel.textContent = "";
      sel.appendChild(h("option", { value: "", text: "— не задан —" }));
      api("GET", "/api/gateways").then(function (gws) {
        (gws || []).forEach(function (g) {
          sel.appendChild(h("option", { value: g.id, text: g.id }));
        });
        sel.value = current;
      }).catch(function () {});
    }).catch(toastErr);
  }

  function settingsForm() {
    var form = $("settings-form");
    form.addEventListener("submit", function (ev) {
      ev.preventDefault();
      var body = {
        health: {
          probes_enabled: $("st-probes-enabled").checked,
          probe_interval_s: numOrNull($("st-probe-interval")) || 0,
          probe_max_tokens: numOrNull($("st-probe-max-tokens")) || 0,
          probe_daily_token_cap: numOrNull($("st-probe-daily-cap")) || 0,
          fail_threshold: numOrNull($("st-fail-threshold")) || 0,
          recover_threshold: numOrNull($("st-recover-threshold")) || 0,
          retry_statuses: csvToList($("st-retry-statuses").value).map(Number).filter(function (n) { return isFinite(n); }),
          models_refresh_s: numOrNull($("st-models-refresh")) || 0,
          degraded_error_rate_pct: numOrNull($("st-degraded-rate")) || 0,
          degraded_window_s: numOrNull($("st-degraded-window")) || 0
        },
        limits: {
          max_body_bytes: numOrNull($("lm-max-body")) || 0,
          read_header_timeout_s: numOrNull($("lm-read-header")) || 0,
          idle_timeout_s: numOrNull($("lm-idle")) || 0,
          stream_max_duration_s: numOrNull($("lm-stream-duration")) || 0,
          stream_max_bytes: numOrNull($("lm-stream-bytes")) || 0,
          sse_clients_max: numOrNull($("lm-sse-max")) || 0,
          auth_throttle: {
            attempts_per_minute: numOrNull($("lm-throttle-attempts")) || 0,
            retry_after_s: numOrNull($("lm-throttle-retry")) || 0
          }
        }
      };
      api("PUT", "/api/settings", body).then(function () {
        toast("Настройки сохранены", "ok");
      }).catch(toastErr);
    });

    api("GET", "/api/settings").then(function (s) {
      var health = s.health || {};
      var limits = s.limits || {};
      var throttle = limits.auth_throttle || {};
      $("st-probes-enabled").checked = !!health.probes_enabled;
      $("st-probe-interval").value = health.probe_interval_s !== undefined ? health.probe_interval_s : "";
      $("st-probe-max-tokens").value = health.probe_max_tokens !== undefined ? health.probe_max_tokens : "";
      $("st-probe-daily-cap").value = health.probe_daily_token_cap !== undefined ? health.probe_daily_token_cap : "";
      $("st-fail-threshold").value = health.fail_threshold !== undefined ? health.fail_threshold : "";
      $("st-recover-threshold").value = health.recover_threshold !== undefined ? health.recover_threshold : "";
      $("st-retry-statuses").value = (health.retry_statuses || []).join(", ");
      $("st-models-refresh").value = health.models_refresh_s !== undefined ? health.models_refresh_s : "";
      $("st-degraded-rate").value = health.degraded_error_rate_pct !== undefined ? health.degraded_error_rate_pct : "";
      $("st-degraded-window").value = health.degraded_window_s !== undefined ? health.degraded_window_s : "";
      $("lm-max-body").value = limits.max_body_bytes !== undefined ? limits.max_body_bytes : "";
      $("lm-read-header").value = limits.read_header_timeout_s !== undefined ? limits.read_header_timeout_s : "";
      $("lm-idle").value = limits.idle_timeout_s !== undefined ? limits.idle_timeout_s : "";
      $("lm-stream-duration").value = limits.stream_max_duration_s !== undefined ? limits.stream_max_duration_s : "";
      $("lm-stream-bytes").value = limits.stream_max_bytes !== undefined ? limits.stream_max_bytes : "";
      $("lm-sse-max").value = limits.sse_clients_max !== undefined ? limits.sse_clients_max : "";
      $("lm-throttle-attempts").value = throttle.attempts_per_minute !== undefined ? throttle.attempts_per_minute : "";
      $("lm-throttle-retry").value = throttle.retry_after_s !== undefined ? throttle.retry_after_s : "";
    }).catch(toastErr);
  }

  function pricesSection() {
    var box = $("price-rows");

    function priceRow(model, prices) {
      prices = prices || {};
      return h("div", { class: "row-editor" },
        h("label", { text: "Модель" }, h("input", { class: "pr-model", value: model || "", placeholder: "шлюз/модель" })),
        h("label", { text: "$/млн вх." },
          h("input", { class: "pr-in", type: "number", step: "0.01", min: "0", value: prices.in_per_m !== undefined ? prices.in_per_m : "" })),
        h("label", { text: "$/млн исх." },
          h("input", { class: "pr-out", type: "number", step: "0.01", min: "0", value: prices.out_per_m !== undefined ? prices.out_per_m : "" })),
        h("label", { text: "$/млн кэш" },
          h("input", { class: "pr-cache", type: "number", step: "0.01", min: "0", value: prices.cache_per_m !== undefined ? prices.cache_per_m : "" })),
        h("div", { class: "row-actions" },
          h("button", { class: "btn btn-danger", type: "button", text: "Убрать",
            onClick: function (ev) { ev.target.closest(".row-editor").remove(); } })));
    }

    function load() {
      api("GET", "/api/stats/prices").then(function (map) {
        box.textContent = "";
        var keys = Object.keys(map || {});
        keys.forEach(function (model) { box.appendChild(priceRow(model, map[model])); });
        $("price-rows-empty").hidden = keys.length > 0;
      }).catch(toastErr);
    }

    $("price-add").addEventListener("click", function () {
      box.appendChild(priceRow("", null));
      $("price-rows-empty").hidden = true;
    });

    $("price-save").addEventListener("click", function () {
      var map = {};
      box.querySelectorAll(".row-editor").forEach(function (row) {
        var model = row.querySelector(".pr-model").value.trim();
        if (!model) return;
        map[model] = {
          in_per_m: Number(row.querySelector(".pr-in").value) || 0,
          out_per_m: Number(row.querySelector(".pr-out").value) || 0,
          cache_per_m: Number(row.querySelector(".pr-cache").value) || 0
        };
      });
      api("PUT", "/api/stats/prices", map).then(function () {
        toast("Цены сохранены", "ok");
        load();
      }).catch(toastErr);
    });

    load();
  }

  function sessionsSection() {
    var box = document.querySelector("#session-table tbody");

    function load() {
      api("GET", "/api/sessions?window_s=600").then(function (list) {
        box.textContent = "";
        (list || []).forEach(function (s) {
          box.appendChild(h("tr", {},
            h("td", { text: s.key }),
            h("td", { text: s.alias || "—" }),
            h("td", { text: s.gateway || "—" }),
            h("td", { text: s.model || "—" }),
            h("td", { text: s.agent_class || "—" }),
            h("td", { class: "num", text: fmtInt(s.requests) }),
            h("td", { class: "num", text: fmtInt(s.tokens) }),
            h("td", { text: fmtTime(s.last_ts) }),
            h("td", {},
              h("button", { class: "btn btn-danger", type: "button", text: "Сбросить",
                onClick: function () {
                  api("DELETE", "/api/sessions/" + encodeURIComponent(s.key)).then(function () {
                    toast("Сессия сброшена", "ok");
                    load();
                  }).catch(toastErr);
                } }))));
        });
        $("session-table-empty").hidden = (list || []).length > 0;
      }).catch(toastErr);
    }

    $("sessions-refresh").addEventListener("click", load);
    load();
  }

  function routingSection() {
    var resolverBox = $("resolver-list");
    var cdBox = $("class-default-rows");
    var arBox = $("agent-rows");
    var resolvers = []; // [{name, enabled}] in order
    var aliasOptions = [];

    function fillAliasSelect(select, value) {
      select.textContent = "";
      select.appendChild(h("option", { value: "", text: "— не задан —" }));
      aliasOptions.forEach(function (a) {
        select.appendChild(h("option", { value: a, text: a }));
      });
      if (value) select.value = value;
    }

    function renderResolvers() {
      resolverBox.textContent = "";
      resolvers.forEach(function (r, i) {
        resolverBox.appendChild(h("div", { class: "row-editor" },
          h("span", { class: "block-title", text: r.name }),
          h("label", { class: "check" },
            h("input", { type: "checkbox", checked: r.enabled !== false }),
            "включён"),
          h("div", { class: "row-actions" },
            h("button", { class: "btn", type: "button", text: "↑", disabled: i === 0,
              onClick: function () {
                var t = resolvers[i - 1];
                resolvers[i - 1] = resolvers[i];
                resolvers[i] = t;
                renderResolvers();
              } }),
            h("button", { class: "btn", type: "button", text: "↓", disabled: i === resolvers.length - 1,
              onClick: function () {
                var t = resolvers[i + 1];
                resolvers[i + 1] = resolvers[i];
                resolvers[i] = t;
                renderResolvers();
              } }))));
      });
    }

    function pairRow(keyInputClass, valInputClass, key, val, removable) {
      var keyCell = keyInputClass === "select"
        ? h("select", { class: "rt-key" }, h("option", { value: key || "", text: key || "" }))
        : h("input", { class: "rt-key", value: key || "" });
      var valSelect = h("select", { class: "rt-val" });
      fillAliasSelect(valSelect, val);
      return h("div", { class: "row-editor" },
        keyCell, valSelect,
        removable ? h("div", { class: "row-actions" },
          h("button", { class: "btn btn-danger", type: "button", text: "Убрать",
            onClick: function (ev) { ev.target.closest(".row-editor").remove(); } })) : null);
    }

    function load() {
      api("GET", "/api/aliases").then(function (list) {
        aliasOptions = (list || []).map(function (a) { return a.id; });
        return api("GET", "/api/routing");
      }).then(function (routing) {
        resolvers = (routing.resolvers || []).map(function (name) { return { name: name, enabled: true }; });
        renderResolvers();
        cdBox.textContent = "";
        var cd = routing.class_default_alias || {};
        Object.keys(cd).forEach(function (cls) {
          cdBox.appendChild(pairRow("input", "select", cls, cd[cls], true));
        });
        arBox.textContent = "";
        var ar = routing.agent_registry || {};
        Object.keys(ar).forEach(function (agent) {
          arBox.appendChild(pairRow("input", "select", agent, ar[agent], true));
        });
      }).catch(toastErr);
    }

    $("cd-add").addEventListener("click", function () {
      cdBox.appendChild(pairRow("input", "select", "", "", true));
    });
    $("ar-add").addEventListener("click", function () {
      arBox.appendChild(pairRow("input", "select", "", "", true));
    });

    $("routing-save").addEventListener("click", function () {
      var enabledResolvers = resolvers.filter(function (r) { return r.enabled !== false; })
        .map(function (r) { return r.name; });
      var classDefault = {};
      cdBox.querySelectorAll(".row-editor").forEach(function (row) {
        var k = row.querySelector(".rt-key").value.trim();
        var v = row.querySelector(".rt-val").value;
        if (k && v) classDefault[k] = v;
      });
      var agentRegistry = {};
      arBox.querySelectorAll(".row-editor").forEach(function (row) {
        var k = row.querySelector(".rt-key").value.trim();
        var v = row.querySelector(".rt-val").value;
        if (k && v) agentRegistry[k] = v;
      });
      api("PUT", "/api/routing", {
        resolvers: enabledResolvers,
        class_default_alias: classDefault,
        agent_registry: agentRegistry
      }).then(function () {
        toast("Маршрутизация сохранена", "ok");
      }).catch(toastErr);
    });

    // Class tokens (B.8).
    var tokenBox = document.querySelector("#token-table tbody");

    function loadTokens() {
      api("GET", "/api/routing/tokens").then(function (list) {
        tokenBox.textContent = "";
        (list || []).forEach(function (t) {
          tokenBox.appendChild(h("tr", {},
            h("td", { text: t.id }),
            h("td", { text: t.class }),
            h("td", { text: t.token_masked || "…" }),
            h("td", {},
              h("button", { class: "btn btn-danger", type: "button", text: "Удалить",
                onClick: function () {
                  if (!confirm("Удалить токен «" + t.id + "»?")) return;
                  api("DELETE", "/api/routing/tokens/" + encodeURIComponent(t.id)).then(function () {
                    toast("Токен удалён", "ok");
                    loadTokens();
                  }).catch(toastErr);
                } }))));
        });
        $("token-table-empty").hidden = (list || []).length > 0;
      }).catch(toastErr);
    }

    $("token-form").addEventListener("submit", function (ev) {
      ev.preventDefault();
      api("POST", "/api/routing/tokens", {
        id: $("tok-id").value.trim(),
        class: $("tok-class").value.trim(),
        token_file: $("tok-file").value.trim()
      }).then(function () {
        toast("Токен создан", "ok");
        ev.target.reset();
        loadTokens();
      }).catch(toastErr);
    });

    load();
    loadTokens();
  }

  function policySection() {
    var budgetBox = $("budget-rows");
    var allowBox = $("allowclass-rows");
    var gatewayIds = [];

    function budgetRow(scope, daily, monthly) {
      var sel = h("select", { class: "bg-scope" });
      gatewayIds.forEach(function (id) {
        sel.appendChild(h("option", { value: id, text: id }));
      });
      if (scope) sel.value = scope;
      return h("div", { class: "row-editor" },
        sel,
        h("label", { text: "токенов/день" },
          h("input", { class: "bg-daily", type: "number", min: "0", value: daily !== undefined ? daily : "" })),
        h("label", { text: "$/месяц" },
          h("input", { class: "bg-monthly", type: "number", step: "0.01", min: "0", value: monthly !== undefined ? monthly : "" })),
        h("div", { class: "row-actions" },
          h("button", { class: "btn btn-danger", type: "button", text: "Убрать",
            onClick: function (ev) { ev.target.closest(".row-editor").remove(); } })));
    }

    function allowRow(gateway, classes) {
      var sel = h("select", { class: "ac-gateway" });
      gatewayIds.forEach(function (id) {
        sel.appendChild(h("option", { value: id, text: id }));
      });
      if (gateway) sel.value = gateway;
      return h("div", { class: "row-editor" },
        sel,
        h("label", { text: "классы (через запятую)" },
          h("input", { class: "ac-classes", value: (classes || []).join(", ") })),
        h("div", { class: "row-actions" },
          h("button", { class: "btn btn-danger", type: "button", text: "Убрать",
            onClick: function (ev) { ev.target.closest(".row-editor").remove(); } })));
    }

    function load() {
      api("GET", "/api/gateways").then(function (gws) {
        gatewayIds = (gws || []).map(function (g) { return g.id; });
        return api("GET", "/api/policy");
      }).then(function (policy) {
        $("pol-external").checked = !!policy.external_enabled;
        $("pol-on-exhausted").value = policy.on_exhausted || "fallback";
        budgetBox.textContent = "";
        (policy.budgets || []).forEach(function (b) {
          budgetBox.appendChild(budgetRow(b.scope, b.daily_tokens, b.monthly_cost_usd));
        });
        allowBox.textContent = "";
        var ac = policy.allow_classes || {};
        Object.keys(ac).forEach(function (gw) {
          allowBox.appendChild(allowRow(gw, ac[gw]));
        });
      }).catch(toastErr);
    }

    $("budget-add").addEventListener("click", function () {
      budgetBox.appendChild(budgetRow(gatewayIds[0] || "", undefined, undefined));
    });
    $("allowclass-add").addEventListener("click", function () {
      allowBox.appendChild(allowRow(gatewayIds[0] || "", []));
    });

    $("policy-save").addEventListener("click", function () {
      var budgets = [];
      budgetBox.querySelectorAll(".row-editor").forEach(function (row) {
        var scope = row.querySelector(".bg-scope").value;
        if (!scope) return;
        var daily = Number(row.querySelector(".bg-daily").value);
        var monthly = Number(row.querySelector(".bg-monthly").value);
        budgets.push({
          scope: scope,
          daily_tokens: isFinite(daily) ? daily : 0,
          monthly_cost_usd: isFinite(monthly) ? monthly : 0
        });
      });
      var allowClasses = {};
      allowBox.querySelectorAll(".row-editor").forEach(function (row) {
        var gw = row.querySelector(".ac-gateway").value;
        if (!gw) return;
        allowClasses[gw] = csvToList(row.querySelector(".ac-classes").value);
      });
      api("PUT", "/api/policy", {
        external_enabled: $("pol-external").checked,
        on_exhausted: $("pol-on-exhausted").value,
        budgets: budgets,
        allow_classes: allowClasses
      }).then(function () {
        toast("Политика сохранена", "ok");
      }).catch(toastErr);
    });

    load();
  }

  function toolPolicySection() {
    var ruleBox = $("tp-rule-rows");

    function ruleRow(scope, tools, action) {
      var sel = h("select", { class: "tpr-action" });
      ["allow", "deny", "filter_request"].forEach(function (a) {
        sel.appendChild(h("option", { value: a, text: a }));
      });
      sel.value = action || "deny";
      return h("div", { class: "row-editor" },
        h("label", { text: "область" }, h("input", { class: "tpr-scope", value: scope || "", placeholder: "* или класс:scout" })),
        h("label", { class: "wide", text: "инструменты (через запятую, шаблоны *)" },
          h("input", { class: "tpr-tools", value: (tools || []).join(", ") })),
        h("label", { text: "действие" }, sel),
        h("div", { class: "row-actions" },
          h("button", { class: "btn btn-danger", type: "button", text: "Убрать",
            onClick: function (ev) { ev.target.closest(".row-editor").remove(); } })));
    }

    function load() {
      api("GET", "/api/toolpolicy").then(function (tp) {
        tp = tp || {};
        var limits = tp.limits || {};
        $("tp-mode").value = tp.mode || "off";
        $("tp-on-blocked").value = tp.on_blocked || "abort";
        $("tp-unknown-tool").value = tp.unknown_tool || "deny";
        $("tp-per-request").value = limits.per_request !== undefined ? limits.per_request : "";
        $("tp-per-session-hour").value = limits.per_session_hour !== undefined ? limits.per_session_hour : "";
        $("tp-repeat-streak").value = limits.repeat_streak !== undefined ? limits.repeat_streak : "";
        ruleBox.textContent = "";
        (tp.rules || []).forEach(function (r) {
          ruleBox.appendChild(ruleRow(r.scope, r.tools, r.action));
        });
        $("tp-rule-rows-empty").hidden = (tp.rules || []).length > 0;
      }).catch(toastErr);
    }

    $("tpr-add").addEventListener("click", function () {
      ruleBox.appendChild(ruleRow("", [], "deny"));
      $("tp-rule-rows-empty").hidden = true;
    });

    $("tp-save").addEventListener("click", function () {
      var rules = [];
      ruleBox.querySelectorAll(".row-editor").forEach(function (row) {
        var scope = row.querySelector(".tpr-scope").value.trim();
        var tools = csvToList(row.querySelector(".tpr-tools").value);
        if (!scope || !tools.length) return;
        rules.push({ scope: scope, tools: tools, action: row.querySelector(".tpr-action").value });
      });
      api("PUT", "/api/toolpolicy", {
        mode: $("tp-mode").value,
        on_blocked: $("tp-on-blocked").value,
        unknown_tool: $("tp-unknown-tool").value,
        limits: {
          per_request: numOrNull($("tp-per-request")) || 0,
          per_session_hour: numOrNull($("tp-per-session-hour")) || 0,
          repeat_streak: numOrNull($("tp-repeat-streak")) || 0
        },
        rules: rules
      }).then(function () {
        toast("Правила сохранены", "ok");
      }).catch(toastErr);
    });

    load();
  }

  var QR_ERROR_RU = {
    payload_too_large: "Данные слишком велики для QR-кода (максимум 271 байт)",
    no_canvas_context: "Canvas недоступен в этом браузере",
    no_monitor_token: "Токен монитора не настроен"
  };

  function qrError(elId, err) {
    var el = $(elId);
    if (!el) return;
    el.hidden = false;
    el.textContent = QR_ERROR_RU[err && err.code] || QR_ERROR_RU[err] ||
      ("Не удалось построить QR: " + ((err && err.message) || err));
  }

  function clearQrError(elId) {
    var el = $(elId);
    if (el) el.hidden = true;
  }

  function remoteSection() {
    function loadRelayStatus() {
      var line = $("relay-status");
      if (!line) return;
      api("GET", "/api/relay/status").then(function (r) {
        var text = "ретранслятор: " + (r.enabled ? (r.connected ? "подключён" : "не подключён") : "выключен");
        if (r.since && r.connected) text += ", с " + fmtTime(r.since);
        if (r.url_masked) text += " (" + r.url_masked + ")";
        if (r.last_error) text += " — последняя ошибка: " + r.last_error;
        line.textContent = text;
      }).catch(function (err) {
        line.textContent = "ретранслятор: " + (err.code === "not_found" ? "не настроен" : "нет данных");
      });
    }

    function loadRelayQR() {
      clearQrError("qr-relay-error");
      api("GET", "/api/qr/relay").then(function (payload) {
        var res = window.QR.render($("qr-relay-canvas"), JSON.stringify(payload));
        if (!res.ok) qrError("qr-relay-error", res.error);
      }).catch(function (err) {
        qrError("qr-relay-error", err);
      });
    }

    function loadLanQR() {
      clearQrError("qr-lan-error");
      api("GET", "/api/qr/lan").then(function (payload) {
        var res = window.QR.render($("qr-lan-canvas"), JSON.stringify(payload));
        if (!res.ok) qrError("qr-lan-error", res.error);
      }).catch(function (err) {
        qrError("qr-lan-error", err);
      });
    }

    $("remote-refresh").addEventListener("click", function () {
      loadRelayStatus();
      loadRelayQR();
    });
    $("lan-refresh").addEventListener("click", loadLanQR);

    loadRelayStatus();
    loadRelayQR();
    loadLanQR();
  }

  function pageSettings() {
    wireCommon("settings");
    var gwRefresh = function () { loadGateways(gwRefresh); };
    var alRefresh = function () { loadAliases(alRefresh); };
    gwForm = buildGatewayForm(gwRefresh);
    loadGateways(gwRefresh);
    aliasForm(alRefresh);
    loadAliases(alRefresh);
    settingsForm();
    pricesSection();
    sessionsSection();
    routingSection();
    policySection();
    toolPolicySection();
    remoteSection();
  }

  // --- boot ------------------------------------------------------------------

  document.addEventListener("DOMContentLoaded", function () {
    var page = document.body.dataset.page || "";
    switch (page) {
      case "login": pageLogin(); wireCommon(page); break;
      case "dashboard": pageDashboard(); break;
      case "state": pageState(); break;
      case "stats": pageStats(); break;
      case "settings": pageSettings(); break;
      default: wireCommon(page); break;
    }
  });
})();
