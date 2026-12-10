#!/usr/bin/env node
// mock-server for rig-web — synthetic backend following the TASK.md API contract.
// Used for visual checks of the frontend while the real backend is developed.
//
//   node web/mock-server.mjs            # http://127.0.0.1:18091
//   MOCK_PORT=18092 node web/mock-server.mjs
//   MOCK_HOST=0.0.0.0 node web/mock-server.mjs   # listen on every interface
//
// Endpoints: GET /api/state, GET /api/models, GET /api/history, GET /api/stats*,
//            GET /api/models/{id}/log,
//            POST /api/models/{id}/start|stop, GET /api/events (SSE, 2 Hz).

import { createServer } from "node:http";

const PORT = Number(process.env.MOCK_PORT ?? 18091);
const HOST = process.env.MOCK_HOST ?? "127.0.0.1";
const TICK_MS = 500;
const LOAD_SEC = 8; // simulated model-load duration (real rig: 40–120 s)
const ENGINE_PORT = 8080; // RIG_WEB_ENGINE_PORT: the engine's own web app port
const GPU_POWER_LIMIT = 300; // V100-32GB power cap, like the real collector

// ---------------------------------------------------------------- catalog --
// mirrors the run-*.sh starters on the rig, synced 2026-12-10 from the rig
// itself (ls run-*.sh + the config parsing of server/strata.py). The real
// backend answers name = the config model_name, which equals the id for
// every current starter — the mock keeps that, not prettier display names.
const MODELS = [
  { id: "qwen3.8-flash-next-unsloth-ud-q4_k_xl", name: "qwen3.8-flash-next-unsloth-ud-q4_k_xl", starter: "run-unsloth-ud-q4_k_xl.sh", config: "strata-unsloth-ud-q4_k_xl.json", context: 262144, parallel: 0 },
  { id: "swift-1.5-iq3_s", name: "swift-1.5-iq3_s", starter: "run-swift-iq3_s.sh", config: "strata-swift-iq3_s.json", context: 262144, parallel: 0 },
  { id: "qwen4-35b-a3b-ultra-256k", name: "qwen4-35b-a3b-ultra-256k", starter: "run-qwen4-35b-a3b-ultra-256k.sh", config: "strata-qwen4-35b-a3b-ultra-256k.json", context: 262144, parallel: 2 },
  { id: "qwen4-35b-a3b-ud-q5_k_xl-p4", name: "qwen4-35b-a3b-ud-q5_k_xl-p4", starter: "run-qwen4-q5-1m-p4.sh", config: "strata-qwen4-q5-1m-p4.json", context: 1048576, parallel: 4 },
  { id: "qwen4-35b-a3b-ud-q5_k_xl-p8-512k", name: "qwen4-35b-a3b-ud-q5_k_xl-p8-512k", starter: "run-qwen4-q5-512k-p8.sh", config: "strata-qwen4-q5-512k-p8.json", context: 524288, parallel: 8 },
  { id: "qwen4-35b-a3b-ud-q4_k_xl-p16-336k", name: "qwen4-35b-a3b-ud-q4_k_xl-p16-336k", starter: "run-qwen4-336k-p16.sh", config: "strata-qwen4-336k-p16.json", context: 344064, parallel: 16 },
  { id: "qwen4-35b-a3b-ud-q5_k_xl-p16-336k", name: "qwen4-35b-a3b-ud-q5_k_xl-p16-336k", starter: "run-qwen4-q5-336k-p16.sh", config: "strata-qwen4-q5-336k-p16.json", context: 344064, parallel: 16 },
];

const N_CORES = 48; // EPYC 7413: 24C/48T
const MEM_TOTAL_GIB = 125;
const BOOT_TIME = Date.now() / 1000 - 3 * 86400 - 5 * 3600;

// Engine states mirror server/collectors/strata.py: model_id is always a
// string ("" when down), context/parallel are numbers, `port` is always there.
const engineUp = (m) => ({ up: true, model_id: m.id, state: "loaded", context: m.context, parallel: m.parallel, port: ENGINE_PORT });
const engineDown = (state) => ({ up: false, model_id: "", state, context: 0, parallel: 0, port: ENGINE_PORT });

// ------------------------------------------------------------- simulation --
const sim = {
  load: [1.2, 0.9, 0.7],
  cores: Array.from({ length: N_CORES }, () => 8 + Math.random() * 20),
  cpuTemp: 47,
  gpus: [
    { idx: 0, name: "V100-SXM2-32GB", util: 12, memUsed: 21500, memTotal: 32768, temp: 66, power: 95, powerLimit: GPU_POWER_LIMIT, pcieRx: 40, pcieTx: 6 },
    { idx: 1, name: "V100-SXM2-32GB", util: 8, memUsed: 21000, memTotal: 32768, temp: 63, power: 88, powerLimit: GPU_POWER_LIMIT, pcieRx: 35, pcieTx: 5 },
  ],
  memUsed: 71,
  diskRead: 2,
  diskWrite: 1.5,
  diskIo: 3,
  netRx: 1.1,
  netTx: 0.4,
  // the model the rig serves right now (checked on 2026-12-10 via /v1/models)
  engine: engineUp(MODELS.find((m) => m.id === "qwen4-35b-a3b-ud-q5_k_xl-p8-512k")),
  pendingStart: null, // { id, readyAt }
};

function walk(v, min, max, step) {
  v += (Math.random() - 0.5) * 2 * step;
  return Math.min(max, Math.max(min, v));
}

const r1 = (v) => Math.round(v * 10) / 10;
const r2 = (v) => Math.round(v * 100) / 100;

// The /metrics `live` block the backend publishes as monitor.live: one
// synthetic operation at a time (idle -> reading the prompt -> generating),
// the source of the progress card and the «thinking» chip.
const live = {
  state: "idle", phase: null, queued: 0, running: 0,
  prompt_read: 0, prompt_total: 0, generated: 0, max_tokens: 0,
  tok_s: 0, tok_s_mean: 0, prefill_tok_s_mean: 0, reused: 0, elapsed_s: 0,
};

function tickLive(dt) {
  if (!sim.engine.up) {
    live.state = "idle";
    live.phase = null;
    live.queued = 0;
    live.running = 0;
    return;
  }
  live.elapsed_s = r1(live.elapsed_s + dt);
  if (live.state === "idle") {
    live.tok_s = 0;
    live.tok_s_mean = 0;
    live.queued = Math.random() < 0.15 ? 1 : 0;
    live.running = 0;
    if (Math.random() < 0.3) { // a request arrives: read its prompt first
      live.state = "reading";
      live.phase = "reading prompt";
      live.running = 1;
      live.prompt_total = 2000 + Math.floor(Math.random() * 16000);
      live.prompt_read = 0;
      live.generated = 0;
      live.max_tokens = 300 + Math.floor(Math.random() * 1500);
      live.reused = Math.floor(live.prompt_total * 0.6);
      live.elapsed_s = 0;
    }
    return;
  }
  if (live.state === "reading") {
    live.prefill_tok_s_mean = r1(1800 + Math.random() * 900);
    live.prompt_read = Math.min(live.prompt_total, live.prompt_read + live.prefill_tok_s_mean * dt);
    if (live.prompt_read >= live.prompt_total) {
      live.state = "generating";
      live.phase = "generating";
      live.tok_s = r1(14 + Math.random() * 28);
    }
    return;
  }
  // generating
  live.tok_s = r1(walk(live.tok_s, 8, 45, 1.5));
  live.tok_s_mean = r1(live.tok_s * 0.95);
  live.generated = Math.min(live.max_tokens, live.generated + live.tok_s * dt);
  if (live.generated >= live.max_tokens) {
    live.state = "idle";
    live.phase = null;
    live.running = 0;
  }
}

function tick() {
  const now = Date.now() / 1000;
  const loading = !!sim.pendingStart;

  // finish a simulated start
  if (sim.pendingStart && now >= sim.pendingStart.readyAt) {
    const m = MODELS.find((x) => x.id === sim.pendingStart.id);
    sim.engine = engineUp(m);
    sim.pendingStart = null;
    broadcastModels();
  }

  tickLive(TICK_MS / 1000);

  sim.load = sim.load.map((v, i) => walk(v, 0.1, loading ? 26 : 9 + i, loading ? 1.8 : 0.25));
  sim.cores = sim.cores.map((c) => walk(c, 2, loading ? 96 : 85, loading ? 9 : 4));
  sim.cpuTemp = walk(sim.cpuTemp, 42, 58, 0.2);

  for (const g of sim.gpus) {
    g.util = walk(g.util, 0, loading ? 25 : 97, loading ? 5 : 9);
    g.temp = walk(g.temp, 55, loading ? 71 : 84, 0.7);
    g.power = walk(g.power, 60, loading ? 140 : 265, 6);
    // PCIe link: rx (host -> GPU) dominates while the engine answers — the
    // expert cache streams over the link, tx (KV / sampled tokens back) stays
    // an order lower; the contract (TASK.md) carries both fields
    g.pcieRx = walk(g.pcieRx, 5, loading ? 180 : 220, 18);
    g.pcieTx = walk(g.pcieTx, 3, loading ? 30 : 40, 4);
    const targetMem = sim.engine.up ? 20500 + g.idx * 400 : 320;
    g.memUsed += (targetMem - g.memUsed) * 0.06 + (Math.random() - 0.5) * 120;
    g.memUsed = Math.max(200, Math.min(g.memTotal, g.memUsed));
  }

  const targetMem = sim.engine.up ? 74 + (loading ? 16 : 0) : 21;
  sim.memUsed += (targetMem - sim.memUsed) * 0.05 + (Math.random() - 0.5) * 0.4;

  // during model load the strata process reads the weights at full speed
  const targetRead = loading ? 430 + Math.random() * 380 : sim.engine.up ? 3 + Math.random() * 6 : 1;
  sim.diskRead += (targetRead - sim.diskRead) * (loading ? 0.5 : 0.2) + (Math.random() - 0.5) * 4;
  sim.diskRead = Math.max(0, sim.diskRead);
  sim.diskWrite = Math.max(0, walk(sim.diskWrite, 0, loading ? 40 : 8, 1.2));
  sim.diskIo = Math.min(100, sim.diskRead / 11 + Math.random() * 4);

  sim.netRx = Math.max(0, walk(sim.netRx, 0.1, 25, 0.8));
  sim.netTx = Math.max(0, walk(sim.netTx, 0.05, 12, 0.5));
}

// ------------------------------------------------------------ snapshot --
function topProcs(loading) {
  const out = [];
  if (loading || sim.engine.up) {
    out.push({
      pid: 24817,
      cmd: loading ? "strata-engine (loading)" : "strata-engine",
      read_mib_s: r1(loading ? sim.diskRead * 0.92 : sim.diskRead * 0.2),
      write_mib_s: r2(loading ? sim.diskWrite * 0.5 : sim.diskWrite * 0.1),
    });
  }
  out.push({ pid: 812, cmd: "rsync", read_mib_s: r2(Math.random() * 2), write_mib_s: r2(Math.random() * 1.5) });
  out.push({ pid: 1345, cmd: "python3", read_mib_s: r2(Math.random() * 1.2), write_mib_s: r2(Math.random()) });
  out.sort((a, b) => b.read_mib_s + b.write_mib_s - (a.read_mib_s + a.write_mib_s));
  return out.slice(0, 6);
}

function buildMonitor() {
  const eng = sim.engine;
  const parallel = eng.parallel ?? 16;
  const active = Math.min(parallel, Math.random() < 0.35 ? 0 : 1 + Math.floor(Math.random() * Math.min(5, parallel)));
  const slots = [];
  for (let i = 0; i < parallel; i++) {
    if (i < active) {
      const state = Math.random() < 0.25 ? "reading" : "decoding";
      slots.push({
        slot: i,
        group: 0,
        replica: null,
        request_id: `req-${1000 + Math.floor(Math.random() * 9000)}`,
        state,
        held_tokens: 2000 + Math.floor(Math.random() * 180000),
        prompt_tokens: 3000 + Math.floor(Math.random() * 20000),
        prompt_read: null,
        generated: Math.floor(Math.random() * 2000),
        elapsed_s: r1(Math.random() * 30),
        tok_s: r1(8 + Math.random() * 35),
      });
    } else {
      slots.push({ slot: i, group: 0, replica: null, request_id: null, state: "idle", held_tokens: 0, prompt_tokens: null, prompt_read: null, generated: null, elapsed_s: null, tok_s: null });
    }
  }
  return {
    schema_version: 1,
    source: "runtime",
    sampled_at: Date.now() / 1000,
    instance: { id: "strata-main", boot_time: BOOT_TIME, server: "strata 0.2.24 (127.0.0.1:8080)", state: "ready" },
    model: { id: eng.model_id, loaded: true, context: eng.context },
    work: {
      slots_requested: parallel,
      slots_effective: parallel,
      active,
      queued: active >= parallel ? 1 : 0,
      waiting: 0,
      outside_slots: 0,
      groups: active > 0 ? 1 : 0,
      occupied_slots: active,
      max_queue: 64,
      admission_limit: 64,
      admission_reserved: 0,
      admission_rejected: 0,
      oldest_queue_s: null,
      queue_timeout_s: 120,
      queue_timeouts: 0,
      client_disconnect_cancels: 0,
      slots,
    },
    rates: {
      answer_tok_s: r1(active * (12 + Math.random() * 20)),
      answer_window_s: 5,
      prefill_tok_s: r1(active > 0 ? 300 + Math.random() * 900 : 0),
      output_tokens_server_counter: 4812307,
    },
    // the engine's /metrics live block (see `live` above)
    live: { ...live },
  };
}

function buildState() {
  const loading = !!sim.pendingStart;
  return {
    ts: Date.now() / 1000,
    cpu: {
      load1: r2(sim.load[0]),
      load5: r2(sim.load[1]),
      load15: r2(sim.load[2]),
      cores_pct: sim.cores.map((c) => r1(c)),
      temp_c: r1(sim.cpuTemp),
    },
    gpus: sim.gpus.map((g) => ({
      idx: g.idx,
      name: g.name,
      util_pct: r1(g.util),
      mem_used_mib: Math.round(g.memUsed),
      mem_total_mib: g.memTotal,
      temp_c: Math.round(g.temp),
      power_w: r1(g.power),
      power_limit: g.powerLimit,
      pcie_rx_mib_s: r1(g.pcieRx),
      pcie_tx_mib_s: r1(g.pcieTx),
    })),
    mem: {
      total_gib: MEM_TOTAL_GIB,
      used_gib: r1(sim.memUsed),
      avail_gib: r1(MEM_TOTAL_GIB - sim.memUsed - 2),
      swap_used_gib: 0,
      hugepages_mib: sim.engine.up ? 47964 : 1024,
    },
    disk: {
      read_mib_s: r1(sim.diskRead),
      write_mib_s: r2(sim.diskWrite),
      io_pct: r1(sim.diskIo),
      top: topProcs(loading),
    },
    net: { rx_mib_s: r2(sim.netRx), tx_mib_s: r2(sim.netTx) },
    strata: {
      engine: { ...sim.engine },
      monitor: sim.engine.up ? buildMonitor() : null,
    },
  };
}

function buildModels() {
  // the real backend always answers a string: "" when nothing is running
  const current = sim.engine.up ? sim.engine.model_id : "";
  return {
    current,
    items: MODELS.map((m) => ({
      ...m,
      family: m.id.split("-")[0], // family = first token of the id (TASK.md)
      running: current === m.id,
      // mirrors server/strata.py list_models: slots ascending, then context ascending
    })).sort((a, b) =>
      a.parallel - b.parallel ||
      a.context - b.context ||
      (a.id < b.id ? -1 : a.id > b.id ? 1 : 0)),
  };
}

// ------------------------------------------------------------------ http --
const sseClients = new Set();

function broadcastModels() {
  const payload = JSON.stringify(buildModels());
  for (const res of sseClients) {
    res.write(`event: models\ndata: ${payload}\n\n`);
  }
}

function sendJson(res, status, body) {
  const data = JSON.stringify(body);
  res.writeHead(status, {
    "Content-Type": "application/json; charset=utf-8",
    "Access-Control-Allow-Origin": "*",
    "Content-Length": Buffer.byteLength(data),
  });
  res.end(data);
}

function handleSse(req, res) {
  res.writeHead(200, {
    "Content-Type": "text/event-stream; charset=utf-8",
    "Cache-Control": "no-cache",
    Connection: "keep-alive",
    "Access-Control-Allow-Origin": "*",
    "X-Accel-Buffering": "no",
  });
  res.write(`event: snapshot\ndata: ${JSON.stringify(buildState())}\n\n`);
  sseClients.add(res);
  req.on("close", () => sseClients.delete(res));
}

// ------------------------------------------------------------ stats stub --
// The mock keeps no journal, but the «Статистика» tab must render and the
// price editor must round-trip. Defaults follow the TASK.md example.
const prices = {
  label: "deepseek-v3",
  price_in_usd: 0.27,
  price_cached_usd: 0.07,
  price_out_usd: 1.1,
  usd_rub: 90.0,
  tariff_rub_kwh: 6.0,
};

function buildStats(url) {
  const raw = url.searchParams.get("window") || "week";
  let win = raw;
  let bucketSec = 86400;
  if (raw === "day") {
    bucketSec = 3600;
  } else if (raw === "custom") {
    const from = Number(url.searchParams.get("from"));
    const to = Number(url.searchParams.get("to"));
    if (!Number.isFinite(from) || !Number.isFinite(to) || to <= from) {
      win = "week"; // broken custom range falls back, like the real backend
    } else {
      bucketSec = to - from <= 48 * 3600 ? 3600 : 86400;
    }
  } else if (!["week", "month", "all"].includes(raw)) {
    win = "week"; // unknown window falls back
  }
  const to = Date.now() / 1000;
  return {
    window: win,
    bucket_sec: bucketSec,
    from: to - 7 * 86400,
    to,
    first_ts: null,
    totals: {
      requests: 0, prompt_tokens: 0, fresh: 0, reused: 0, output_tokens: 0,
      prompt_ms: 0.0, decode_ms: 0.0, api_cost_usd: 0.0, api_cost_rub: 0.0,
      cache_saved_usd: 0.0, energy_wh: { gpu: 0.0, cpu: 0.0 },
      measured_sec: 0.0, energy_rub: 0.0,
    },
    buckets: [],
    by_model: [],
    speeds: [],
    prices: { ...prices },
  };
}

function readJsonBody(req) {
  return new Promise((resolve) => {
    let data = "";
    req.on("data", (c) => (data += c));
    req.on("end", () => {
      try {
        resolve(JSON.parse(data || "{}"));
      } catch {
        resolve({});
      }
    });
  });
}

const server = createServer(async (req, res) => {
  const url = new URL(req.url ?? "/", `http://${req.headers.host ?? HOST}`);
  const p = url.pathname;

  if (req.method === "OPTIONS") {
    res.writeHead(204, {
      "Access-Control-Allow-Origin": "*",
      "Access-Control-Allow-Methods": "GET, POST, PUT, OPTIONS",
      "Access-Control-Allow-Headers": "Content-Type",
    });
    return res.end();
  }

  if (p === "/api/state" && req.method === "GET") return sendJson(res, 200, buildState());
  if (p === "/api/models" && req.method === "GET") return sendJson(res, 200, buildModels());

  // chart history: no server-side ring buffer in the mock — charts fill
  // from the live SSE stream (the frontend tolerates an empty history)
  if (p === "/api/history" && req.method === "GET") return sendJson(res, 200, { points: [] });

  if (p === "/api/stats" && req.method === "GET") return sendJson(res, 200, buildStats(url));
  if (p === "/api/stats/prices" && req.method === "GET") return sendJson(res, 200, { ...prices });
  if (p === "/api/stats/prices" && req.method === "PUT") {
    const patch = await readJsonBody(req);
    for (const [k, v] of Object.entries(patch)) {
      if (!(k in prices)) continue;
      if (typeof v === "number" && Number.isFinite(v)) prices[k] = Math.max(0, v);
      else if (k === "label" && typeof v === "string") prices[k] = v;
    }
    return sendJson(res, 200, { ...prices });
  }
  if (p === "/api/stats/reset" && req.method === "POST") {
    return sendJson(res, 200, { ok: true, model: null, deleted: { requests: 0, energy_rows: 0 } });
  }

  const act = p.match(/^\/api\/models\/([^/]+)\/(start|stop|log)$/);
  if (act) {
    const id = decodeURIComponent(act[1]);
    const model = MODELS.find((m) => m.id === id);
    if (!model) return sendJson(res, 404, { ok: false, error: `unknown model: ${id}` });

    // REST log tail (LogView's snapshot fallback): a stub, the /ws/log
    // websocket is not simulated
    if (act[2] === "log" && req.method === "GET") {
      const running = sim.engine.up && sim.engine.model_id === id;
      const loading = sim.pendingStart?.id === id;
      const text = loading ? `[mock] loading ${id}...\n` : running ? `[mock] ${id} loaded\n` : "";
      return sendJson(res, 200, { path: null, size: text.length, offset: text.length, text, running });
    }

    if (act[2] !== "log" && req.method === "POST") {
      if (act[2] === "start") {
        // like the real backend (server/strata.py): 409 when THIS model is
        // already loaded OR already loading (the real one answers «model is
        // already loading» for an in-flight start). Starting another model is
        // the main scenario — every starter stops the previous engine itself,
        // so the old model goes away and a fresh load phase begins.
        if (sim.engine.up && sim.engine.model_id === id) {
          return sendJson(res, 409, { ok: false, error: "already running" });
        }
        if (sim.engine.up) console.log(`[mock] ${sim.engine.model_id} stopped (the starter stops the old engine)`);
        sim.pendingStart = { id, readyAt: Date.now() / 1000 + LOAD_SEC };
        sim.engine = engineDown("loading");
        broadcastModels();
        console.log(`[mock] start ${id} (ready in ${LOAD_SEC}s)`);
        return sendJson(res, 202, { ok: true, fake: true });
      }

      // stop mirrors the backend: 409 unless THIS model is the running one
      if (!sim.engine.up || sim.engine.model_id !== id) {
        return sendJson(res, 409, { ok: false, error: "not running" });
      }
      sim.engine = engineDown("down");
      sim.pendingStart = null;
      console.log(`[mock] stop ${id}`);
      broadcastModels();
      return sendJson(res, 200, { ok: true, fake: true });
    }
  }

  if (p === "/api/events" && req.method === "GET") return handleSse(req, res);

  sendJson(res, 404, { ok: false, error: "not found" });
});

// global 2 Hz simulation tick (TICK_MS=500); every SSE client gets the fresh snapshot
setInterval(() => {
  tick();
  const payload = JSON.stringify(buildState());
  for (const res of sseClients) {
    res.write(`event: snapshot\ndata: ${payload}\n\n`);
  }
}, TICK_MS);

server.listen(PORT, HOST, () => {
  console.log(`[mock] rig-web mock backend on http://${HOST}:${PORT}`);
  console.log(`[mock] endpoints: GET /api/state, GET /api/models, GET /api/history, GET /api/stats*,`);
  console.log(`[mock]            GET /api/models/{id}/log, POST /api/models/{id}/start|stop, GET /api/events (SSE 2 Hz)`);
  console.log(`[mock] point the vite dev proxy here:  VITE_PROXY_TARGET=http://${HOST}:${PORT} npm run dev`);
});
