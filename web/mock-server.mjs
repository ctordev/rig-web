#!/usr/bin/env node
// mock-server for rig-web — a synthetic backend mirroring the real backend's
// API contract and the engine's behaviour, for visual checks of the frontend
// without the rig.
//
//   node web/mock-server.mjs            # http://127.0.0.1:18091
//   MOCK_PORT=18092 node web/mock-server.mjs
//   MOCK_HOST=0.0.0.0 node web/mock-server.mjs   # listen on every interface
//
// HTTP endpoints: /api/state, /api/history, /api/models, /api/models/{id}/log,
//   /api/models/{id}/settings, /api/models/{id}/start|stop, /api/events (SSE),
//   /api/stats, /api/stats/prices, /api/stats/reset, /api/power,
//   /api/comfy/status|action|device|stages/reset, /api/vpn/status,
//   /api/settings (GET/PUT, the RIG_WEB_* section), /api/term/sessions[...].
// WebSockets: /ws/log and /ws/term are emulated with small RFC 6455 stubs
//   (meta/log tail and an echo shell); deliberately not production transports.
//
// Authorization stubs (MOCK_AUTH=1): the auth plan's endpoints — status,
//   login (401/429 rate limit), one-time pair codes, logout, the token
//   registry (409 on self-revoke) — plus a deny-by-default 401 on mutating
//   routes. MOCK_TLS=1 serves /api/tls/ca. MOCK_SERVE_DIST=1 serves the
//   built frontend (web/dist) on the same origin. All off by default: the
//   mock stays a plain synthetic backend.
//
// Security mirrors the backend defaults: no CORS headers (cross-origin reads
// are blocked by the browser), LocalNetOnly peer check, SameOriginWrites for
// mutating requests and WS upgrades, a Host allowlist, frame-ancestors CSP.

import { createServer } from "node:http";
import { createHash, randomBytes, timingSafeEqual } from "node:crypto";
import { readFileSync } from "node:fs";
import { hostname, networkInterfaces } from "node:os";
import { extname, join, resolve } from "node:path";
import { fileURLToPath } from "node:url";

const PORT = Number(process.env.MOCK_PORT ?? 18091);
const HOST = process.env.MOCK_HOST ?? "127.0.0.1";
const TICK_MS = 500;
const LOAD_SEC = 8; // simulated model-load duration (real rig: 40–120 s)
const ENGINE_PORT = 8080; // RIG_WEB_ENGINE_PORT: the engine's own web app port
const GPU_POWER_LIMIT = 300; // V100-32GB power cap, like the real collector
const LOG_MAX_BYTES = 262_144;
const WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";

// ---------------------------------------------------------------- catalog --
// mirrors the run-*.sh starters on the rig (the config parsing of
// server/strata.py)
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
const FIRST_STATS_TS = Date.now() / 1000 - 14 * 86400;

// Engine states mirror server/collectors/strata.py, including the additive
// known/reason fields.
const engineUp = (m) => ({
  up: true, known: true, reason: "ok", model_id: m.id, state: "loaded",
  context: m.context, parallel: m.parallel, port: ENGINE_PORT,
});
const engineDown = (state) => ({
  // the port is not serving a model (down or loading): a fresh poll would see
  // ECONNREFUSED — known=true/reason="down"
  up: false, known: true, reason: "down",
  model_id: "", state, context: 0, parallel: 0, port: ENGINE_PORT,
});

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
  // the model the rig serves right now (via /v1/models)
  engine: engineUp(MODELS.find((m) => m.id === "qwen4-35b-a3b-ud-q5_k_xl-p8-512k")),
  pendingStart: null, // { id, readyAt, startedAt }
};

function walk(v, min, max, step) {
  v += (Math.random() - 0.5) * 2 * step;
  return Math.min(max, Math.max(min, v));
}

const r1 = (v) => Math.round(v * 10) / 10;
const r2 = (v) => Math.round(v * 100) / 100;
const clamp = (v, lo, hi) => Math.min(hi, Math.max(lo, v));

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

// ------------------------------------------------------------- engine logs --
// per-model log buffer: offset/size/truncate semantics of /api/models/{id}/log
const logs = new Map(); // id -> { path, text, ident, token }

// ident mirrors the backend's "dev:ino" file identity: a fresh buffer means a
// new file, hence a new ident (the client echoes it back on the next poll);
// truncation keeps the same file, so the ident stays. token is the content
// generation: it changes when the same file is truncated and regrown, which
// ident alone cannot see.
let logIdentSeq = 0;
let logTokenSeq = 0;
function newLogEntry(id) {
  const path = `/tmp/rig-web-${id}.log`;
  return {
    path,
    text: "",
    ident: `${path}#${++logIdentSeq}`,
    token: `${path}#t${++logTokenSeq}`,
  };
}

function logEntry(id) {
  let e = logs.get(id);
  if (!e) {
    e = newLogEntry(id);
    logs.set(id, e);
  }
  return e;
}

function appendLog(id, line) {
  const e = logEntry(id);
  e.text += line.endsWith("\n") ? line : `${line}\n`;
  // keep the mock bounded; truncation is part of the delta protocol and
  // starts a new content generation (the token the client echoes)
  if (e.text.length > 512 * 1024) {
    e.text = e.text.slice(-256 * 1024);
    e.token = `${e.path}#t${++logTokenSeq}`;
  }
}

// ------------------------------------------------------------------- comfy --
const comfy = {
  installed: true,
  active: true,
  state: "active",
  sub_state: "running",
  since: Date.now() / 1000 - 3600,
  restarts: 0,
  pid: 4242,
  version: "0.48",
  python: "3.11.9",
  torch: "2.4.0",
  os: "Linux",
  devices_cfg: [0, 1],
  default_device: 0,
  port: 8188,
  packages: [
    { name: "comfyui-frontend-package", installed: "1.16.9", required: "1.16.9" },
    { name: "comfyui-workflow-templates", installed: "0.2.2", required: "0.2.2" },
  ],
  argv: ["python", "main.py", "--listen", "127.0.0.1", "--port", "8188", "--cuda-device", "0,1"],
  progress: {
    state: "idle", prompt_id: null, node: null, value: 0, max: 0, pct: null,
    updated: Date.now() / 1000, node_class: null,
  },
  stage_times: [
    { model: "sd_xl_base_1.0.safetensors", stage: "CheckpointLoaderSimple", runs: 12, avg_sec: 3.4, last_sec: 3.1 },
    { model: "sd_xl_base_1.0.safetensors", stage: "KSampler", runs: 12, avg_sec: 18.7, last_sec: 17.9 },
    { model: "sd_xl_base_1.0.safetensors", stage: "VAEDecode", runs: 12, avg_sec: 1.8, last_sec: 1.7 },
  ],
  current_model: "sd_xl_base_1.0.safetensors",
  running: [],
  pending: [],
  runs: [
    {
      id: "mock-run-1", at: Date.now() / 1000 - 300, ms: 24200, sec_per_step: 0.97,
      status: "success", model: "sd_xl_base_1.0.safetensors", loras: [], steps: 25,
      size: [1024, 1024], cached: 2, outputs: 1,
    },
  ],
  history: {
    total: 1, ok: 1, err: 0, avg_ms: 24200, sec_per_step: 0.97,
    last_ms: 24200, last_at: Date.now() / 1000 - 300, cached_avg: 2,
  },
  inventory: {
    folders: [{ key: "checkpoints", files: 3 }, { key: "loras", files: 5 }],
    files: 8, nodes: 42, extensions: 7, embeddings: 2,
  },
};

function buildComfyStatus() {
  if (!comfy.installed) {
    return {
      installed: false, active: false, devices_cfg: [], default_device: null,
      devices: [], queue_running: 0, queue_pending: 0,
    };
  }
  const devices = comfy.devices_cfg.map((phys, index) => {
    const g = sim.gpus.find((x) => x.idx === phys);
    return {
      name: g?.name ?? `GPU ${phys}`,
      type: "cuda",
      index,
      vram_total_gib: g ? r1(g.memTotal / 1024) : null,
      vram_free_gib: g ? r1((g.memTotal - g.memUsed) / 1024) : null,
      torch_total_gib: g ? r1(g.memTotal / 1024) : null,
      torch_free_gib: g ? r1((g.memTotal - g.memUsed) / 1024) : null,
    };
  });
  return {
    ...comfy,
    since: comfy.since,
    uptime_sec: comfy.active ? Math.max(0, Date.now() / 1000 - comfy.since) : null,
    rss_mib: comfy.active ? 9216 : null,
    cpu_pct: comfy.active ? r1(sim.cores[0]) : null,
    threads: comfy.active ? 24 : null,
    unit_result: "success",
    ram_total_gib: MEM_TOTAL_GIB,
    ram_free_gib: r1(MEM_TOTAL_GIB - sim.memUsed),
    devices,
    queue_running: comfy.running.length,
    queue_pending: comfy.pending.length,
    progress: { ...comfy.progress },
  };
}

function tickComfy(now) {
  if (!comfy.active) {
    comfy.progress = {
      state: "idle", prompt_id: null, node: null, value: 0, max: 0, pct: null,
      updated: now, node_class: null,
    };
    return;
  }
  const p = comfy.progress;
  if (p.state === "running") {
    p.value = Math.min(p.max, p.value + 1);
    p.pct = p.max > 0 ? Math.round((p.value / p.max) * 100) : null;
    p.updated = now;
    if (p.value >= p.max) {
      p.state = "idle";
      p.prompt_id = null;
      p.node = null;
      p.node_class = null;
      p.pct = null;
      comfy.current_model = "sd_xl_base_1.0.safetensors";
    }
    return;
  }
  // a new synthetic run every ~20 s
  if (Math.random() < 0.025) {
    comfy.progress = {
      state: "running",
      prompt_id: `mock-${Math.floor(now)}`,
      node: "76:37",
      value: 0,
      max: 25,
      pct: 0,
      updated: now,
      node_class: "KSampler",
    };
  }
}

// -------------------------------------------------------------------- tick --
let lastLogSec = 0;

function tick() {
  const now = Date.now() / 1000;
  const sec = Math.floor(now);
  const loading = !!sim.pendingStart;

  // finish a simulated start
  if (sim.pendingStart && now >= sim.pendingStart.readyAt) {
    const m = MODELS.find((x) => x.id === sim.pendingStart.id);
    sim.engine = engineUp(m);
    appendLog(m.id, `[mock] ${m.id} loaded, engine ready on :${ENGINE_PORT}`);
    sim.pendingStart = null;
    broadcastModels();
  }

  tickLive(TICK_MS / 1000);
  tickComfy(now);

  sim.load = sim.load.map((v, i) => walk(v, 0.1, loading ? 26 : 9 + i, loading ? 1.8 : 0.25));
  sim.cores = sim.cores.map((c) => walk(c, 2, loading ? 96 : 85, loading ? 9 : 4));
  sim.cpuTemp = walk(sim.cpuTemp, 42, 58, 0.2);

  for (const g of sim.gpus) {
    g.util = walk(g.util, 0, loading ? 25 : 97, loading ? 5 : 9);
    g.temp = walk(g.temp, 55, loading ? 71 : 84, 0.7);
    g.power = walk(g.power, 60, loading ? 140 : 265, 6);
    // PCIe link: rx (host -> GPU) dominates while the engine answers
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

  // a line of log per second while loading/running, so the REST delta and the
  // /ws/log stub have something to show
  if (sec !== lastLogSec) {
    lastLogSec = sec;
    if (sim.pendingStart) {
      const left = Math.max(0, Math.ceil(sim.pendingStart.readyAt - now));
      appendLog(sim.pendingStart.id, `[mock] loading weights… ${left}s left`);
    } else if (sim.engine.up && sec % 5 === 0) {
      appendLog(sim.engine.model_id, `[mock] ${new Date().toISOString()} tick`);
    }
  }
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

function buildProcs() {
  const engineOn = sim.engine.up || !!sim.pendingStart;
  const top = [
    {
      pid: 24817,
      name: "strata-engine",
      cpu_pct: engineOn ? r1(20 + Math.random() * 40) : 0,
      mem_pct: engineOn ? r1((sim.memUsed / MEM_TOTAL_GIB) * 100) : 0,
      rss_mib: engineOn ? 74 * 1024 : 0,
      cmd: sim.pendingStart ? "strata-engine --config strata-loading.json" : "strata-engine --config strata-qwen4.json",
    },
    { pid: 4242, name: "python3", cpu_pct: r1(2 + Math.random() * 8), mem_pct: 1.4, rss_mib: 1780, cmd: "python3 /opt/comfyui/main.py --port 8188" },
    { pid: 812, name: "rsync", cpu_pct: r1(Math.random() * 3), mem_pct: 0.1, rss_mib: 42, cmd: "rsync --daemon" },
    { pid: 1, name: "systemd", cpu_pct: 0, mem_pct: 0.2, rss_mib: 12, cmd: "/sbin/init" },
  ];
  return { top, total: 187 };
}

function buildFilesystems() {
  const rootTotal = 900;
  const rootUsed = 412 + Math.sin(Date.now() / 60000) * 2;
  const homeTotal = 1800;
  const homeUsed = 920;
  const fs = [
    { mount: "/", device: "/dev/nvme0n1p2", fstype: "ext4", total_gib: rootTotal, used_gib: rootUsed, free_gib: rootTotal - rootUsed, pct: Math.round((rootUsed / rootTotal) * 100) },
    { mount: "/home", device: "/dev/nvme0n1p3", fstype: "ext4", total_gib: homeTotal, used_gib: homeUsed, free_gib: homeTotal - homeUsed, pct: Math.round((homeUsed / homeTotal) * 100) },
  ];
  return fs;
}

function buildMonitor() {
  const eng = sim.engine;
  const parallel = eng.parallel ?? 0;
  const activeSlots = parallel > 0
    ? Math.min(parallel, Math.random() < 0.35 ? 0 : 1 + Math.floor(Math.random() * Math.min(5, parallel)))
    : 0;
  const slots = [];
  for (let i = 0; i < parallel; i++) {
    if (i < activeSlots) {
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

  // parallel:0 has no slot queue at all: the single request runs on the
  // engine's solo GEN path and reports through monitor.live. It must never
  // produce a permanent «1 in queue».
  const soloActive = parallel === 0 && live.running > 0;
  const requests = [];
  if (soloActive) {
    requests.push({
      id: "req-solo",
      state: live.state === "reading" ? "reading" : "decoding",
      slot: null,
      group: null,
      replica: null,
      prompt_tokens: live.prompt_total,
      prompt_read: Math.floor(live.prompt_read),
      generated: Math.floor(live.generated),
      first_engine_token_s: live.state === "generating" ? 0.18 : null,
      queued_at: null,
      admitted_at: Date.now() / 1000 - live.elapsed_s,
    });
  } else {
    for (const s of slots) {
      if (s.state === "idle") continue;
      requests.push({
        id: s.request_id,
        state: s.state,
        slot: s.slot,
        group: s.group,
        replica: null,
        prompt_tokens: s.prompt_tokens,
        prompt_read: s.prompt_read,
        generated: s.generated,
        first_engine_token_s: 0.12,
        queued_at: null,
        admitted_at: Date.now() / 1000 - (s.elapsed_s ?? 0),
      });
    }
  }
  const queued = parallel > 0 && activeSlots >= parallel ? 1 : 0;
  const active = parallel === 0 ? (soloActive ? 1 : 0) : activeSlots;

  const devices = sim.gpus.map((g) => ({
    index: g.idx,
    name: g.name,
    mem_used: Math.round(g.memUsed * 2 ** 20),
    mem_total: Math.round(g.memTotal * 2 ** 20),
    util: r1(g.util),
    temp: Math.round(g.temp),
    power: r1(g.power),
    power_limit: g.powerLimit,
    pcie_gen: 3,
    pcie_gen_max: 3,
    pcie_width: 16,
    pcie_width_max: 16,
  }));

  const now = Date.now() / 1000;
  return {
    schema_version: 1,
    source: "runtime",
    sampled_at: now,
    instance: { id: "strata-main", boot_time: BOOT_TIME, server: "strata 0.2.24 (127.0.0.1:8080)", state: "ready" },
    model: { id: eng.model_id, loaded: true, context: eng.context },
    work: {
      slots_requested: parallel,
      slots_effective: parallel,
      active,
      queued,
      waiting: 0,
      outside_slots: parallel === 0 ? active : 0,
      groups: active > 0 ? 1 : 0,
      occupied_slots: activeSlots,
      max_queue: 64,
      admission_limit: 64,
      admission_reserved: 0,
      admission_rejected: 0,
      oldest_queue_s: null,
      queue_timeout_s: 120,
      queue_timeouts: 0,
      client_disconnect_cancels: 0,
      slots,
      requests,
    },
    rates: {
      answer_tok_s: active > 0 ? r1(active * (12 + Math.random() * 20)) : null,
      answer_window_s: active > 0 ? 5 : null,
      prefill_tok_s: active > 0 ? r1(300 + Math.random() * 900) : null,
      output_tokens_server_counter: 4812307,
    },
    live: { ...live },
    topology: {
      mode: "layer",
      configured_split: sim.gpus.map(() => "1/1").join(","),
      selected_devices: sim.gpus.map((g) => g.idx),
      resolved: true,
      stages: sim.gpus.map((g, i) => ({
        stage: i, layer_start: i * 20, layer_end: (i + 1) * 20 - 1,
        engine_ordinal: i, device_index: g.idx,
      })),
      source: "runtime",
    },
    devices,
    // the engine's host GPU indices: the live frame carries the set so the
    // PCIe series keeps its meaning across the history/live boundary
    engine_devs: sim.gpus.map((g) => g.idx),
    recent: [
      {
        id: "req-recent-1", time: now - 12, duration_s: 4.2, finish: "stop",
        prompt_tokens: 1200, reused: 900, output_tokens: 180, prompt_ms: 240,
        decode_ms: 3100, first_engine_token_s: 0.14,
      },
      {
        id: "req-recent-2", time: now - 95, duration_s: 9.8, finish: "length",
        prompt_tokens: 8400, reused: 0, output_tokens: 700, prompt_ms: 980,
        decode_ms: 8200, first_engine_token_s: 0.31,
      },
    ],
    totals: {
      since: BOOT_TIME,
      requests: 4812,
      prompt_tokens: 98123456,
      output_tokens: 4812307,
    },
    activity: {
      available: true,
      last_seq: 42,
      events: [
        { seq: 42, at: now - 12, request_id: "req-recent-1", event: "finish", outcome: "stop" },
      ],
    },
    ram: { used: Math.round(sim.memUsed * 2 ** 30), total: MEM_TOTAL_GIB * 2 ** 30 },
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
      pcie_counters: true,
      pcie_gen: 3,
      pcie_width: 16,
      pcie_gen_max: 3,
      pcie_width_max: 16,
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
      fs: buildFilesystems(),
    },
    net: { rx_mib_s: r2(sim.netRx), tx_mib_s: r2(sim.netTx) },
    procs: buildProcs(),
    strata: {
      engine: {
        ...sim.engine,
        // the load in flight (backend: the hub stamps engine.loading onto
        // every snapshot while a start is pending): the Models tab draws its
        // pending row and Stop button from it. Cleared with pendingStart on
        // completion (tick) and on stop-during-load (abort)
        loading: sim.pendingStart
          ? {
              model_id: sim.pendingStart.id,
              since: sim.pendingStart.startedAt,
              // the guard's own TTL (backend: RIG_WEB_STARTING_TTL_SEC)
              ttl_sec: 300,
            }
          : null,
      },
      monitor: sim.engine.up ? buildMonitor() : null,
    },
    comfy: { progress: { ...comfy.progress } },
  };
}

function buildModels() {
  // the real backend always answers a string: "" when nothing is running
  const current = sim.engine.up ? sim.engine.model_id : "";
  return {
    current,
    items: MODELS.map((m) => ({
      ...m,
      family: m.id.split("-")[0], // family = first token of the id
      running: current === m.id,
    })).sort((a, b) =>
      a.parallel - b.parallel ||
      a.context - b.context ||
      (a.id < b.id ? -1 : a.id > b.id ? 1 : 0)),
    speeds: buildSpeeds(),
  };
}

// The rolling speed windows ride on BOTH /api/stats and /api/models: the
// Models tab renders its speed chips from the list response alone, so the two
// answers must carry the same numbers (reset-aware, like the stats endpoint)
function buildSpeeds() {
  return MODELS.slice(0, 3)
    .filter((m) => !resetAll && !resetModels.has(m.id))
    .map((m, i) => ({
      model: m.id,
      model_raw: m.id,
      tps: r1(70 + i * 9),
      tps_stream: r1(24 + i * 3),
      requests: 1000,
      solo_requests: 400,
      multi_requests: 600,
      active: true,
    }));
}

// ---------------------------------------------------------------- history --
// Synthetic, compact points so a fresh page opens with filled charts. The
// real backend's projection has no disk.top/work.requests; keep the same
// shape here (rates + slots + engine device indices).
function historyPoint(ts, i) {
  const eng = { ...sim.engine };
  const wave = (Math.sin(i / 17) + 1) / 2;
  const active = eng.up ? Math.round(wave * 4) : 0;
  const gpus = sim.gpus.map((g, k) => ({
    idx: g.idx,
    name: g.name,
    util_pct: eng.up ? r1(10 + wave * 60 + k * 4) : 0,
    mem_used_mib: Math.round(g.memUsed),
    mem_total_mib: g.memTotal,
    temp_c: Math.round(g.temp),
    power_w: r1(g.power),
    power_limit: g.powerLimit,
    pcie_rx_mib_s: r1(20 + wave * 100),
    pcie_tx_mib_s: r1(4 + wave * 10),
    pcie_counters: true,
  }));
  return {
    ts,
    cpu: {
      load1: r2(0.5 + wave * 4),
      load5: r2(0.6 + wave * 3),
      load15: r2(0.7 + wave * 2),
      cores_pct: sim.cores.map((_, c) => r1(5 + ((wave * 70 + c * 3) % 80))),
      temp_c: r1(45 + wave * 12),
    },
    gpus,
    mem: {
      total_gib: MEM_TOTAL_GIB,
      used_gib: r1(70 + wave * 5),
      avail_gib: r1(50 - wave * 5),
      swap_used_gib: 0,
      hugepages_mib: eng.up ? 47964 : 1024,
    },
    disk: {
      read_mib_s: r1(2 + wave * 8),
      write_mib_s: r1(1 + wave * 2),
      io_pct: r1(1 + wave * 4),
      fs: buildFilesystems(),
    },
    net: { rx_mib_s: r2(0.5 + wave), tx_mib_s: r2(0.2 + wave / 2) },
    strata: {
      engine: eng,
      monitor: eng.up
        ? {
            source: "runtime",
            sampled_at: ts,
            rates: {
              answer_tok_s: active > 0 ? r1(active * 22) : null,
              answer_window_s: active > 0 ? 5 : null,
              prefill_tok_s: active > 0 ? r1(500 + wave * 300) : null,
              output_tokens_server_counter: 4812307,
            },
            work: {
              slots_requested: eng.parallel,
              slots_effective: eng.parallel,
              active,
              queued: 0,
              outside_slots: eng.parallel === 0 ? active : 0,
              slots: [],
            },
            engine_devs: sim.gpus.map((g) => g.idx),
          }
        : null,
    },
  };
}

function buildHistory() {
  const points = [];
  const now = Date.now() / 1000;
  for (let i = 599; i >= 0; i--) points.push(historyPoint(now - i * TICK_MS / 1000, 599 - i));
  return { points };
}

// ------------------------------------------------------------------ stats --
const prices = {
  label: "deepseek-v3",
  price_in_usd: 0.27,
  price_cached_usd: 0.07,
  price_out_usd: 1.1,
  usd_rub: 90.0,
  tariff_rub_kwh: 6.0,
};
const PRICE_LIMITS = {
  price_in_usd: [0, 1000],
  price_cached_usd: [0, 1000],
  price_out_usd: [0, 1000],
  usd_rub: [1, 10000],
  tariff_rub_kwh: [0, 1000],
};
const resetModels = new Set();
// full reset: the synthetic journal stays empty (a real one would only
// refill as new requests arrive, which the mock does not generate)
let resetAll = false;

function statsWindow(url) {
  const now = Date.now() / 1000;
  const raw = url.searchParams.get("window") || "week";
  let win = raw;
  let from;
  let to = now;
  let bucketSec;
  if (raw === "custom") {
    const f = Number(url.searchParams.get("from"));
    const t = Number(url.searchParams.get("to"));
    if (!Number.isFinite(f) || !Number.isFinite(t) || !(f > 0) || !(f < t)) {
      win = "week";
    } else {
      // clamp both ends to now, cap the span at 366 days, then verify the
      // clamped range is still non-empty
      const fc = Math.min(f, now);
      const tc = Math.min(t, now);
      const frm = Math.max(fc, tc - 366 * 86400);
      if (!(frm < tc)) {
        win = "week";
      } else {
        from = frm;
        to = tc;
        bucketSec = tc - frm <= 48 * 3600 ? 3600 : 86400;
      }
    }
  } else if (!["day", "week", "month", "all"].includes(raw)) {
    win = "week";
  }
  if (win === "day") {
    from = now - 86400;
    bucketSec = 3600;
  } else if (win === "week") {
    from = now - 7 * 86400;
    bucketSec = 86400;
  } else if (win === "month") {
    from = now - 30 * 86400;
    bucketSec = 86400;
  } else if (win === "all") {
    from = Math.min(FIRST_STATS_TS, now - 30 * 86400);
    bucketSec = 86400;
  }
  return { win, from, to, bucketSec };
}

function buildStats(url) {
  const { win, from, to, bucketSec } = statsWindow(url);
  const off = -new Date(from * 1000).getTimezoneOffset() * 60;
  const start = from - ((from + off) % bucketSec);
  const count = resetAll
    ? 0
    : Math.max(1, Math.min(400, Math.ceil((to - start) / bucketSec)));
  const buckets = [];
  const totals = {
    requests: 0, prompt_tokens: 0, fresh: 0, reused: 0, output_tokens: 0,
    prompt_ms: 0, decode_ms: 0, api_cost_usd: 0, api_cost_rub: 0,
    energy_wh: { gpu: 0, cpu: 0 }, measured_sec: 0,
    energy_rub: 0,
  };
  for (let i = 0; i < count; i++) {
    const t = start + i * bucketSec;
    if (t >= to) break;
    const wave = (Math.sin(i * 0.8) + 1) / 2;
    const requests = Math.round(1 + wave * 8);
    const prompt = requests * 1600;
    const reused = Math.round(prompt * (0.45 + wave * 0.3));
    const fresh = prompt - reused;
    const output = requests * 260;
    const gpuWh = r1(requests * (10 + wave * 8));
    const cpuWh = r1(requests * 3.5);
    const measured = Math.min(bucketSec, Math.max(0, to - t));
    const cost =
      (fresh * prices.price_in_usd + reused * prices.price_cached_usd + output * prices.price_out_usd) / 1e6;
    buckets.push({
      t,
      requests,
      prompt,
      fresh,
      reused,
      output,
      gpu_wh: gpuWh,
      cpu_wh: cpuWh,
      measured_sec: measured,
      api_cost_usd: r2(cost),
    });
    totals.requests += requests;
    totals.prompt_tokens += prompt;
    totals.fresh += fresh;
    totals.reused += reused;
    totals.output_tokens += output;
    totals.prompt_ms += requests * 420;
    totals.decode_ms += requests * 2100;
    totals.api_cost_usd += cost;
    totals.energy_wh.gpu += gpuWh;
    totals.energy_wh.cpu += cpuWh;
    totals.measured_sec += measured;
  }
  totals.api_cost_usd = r2(totals.api_cost_usd);
  totals.api_cost_rub = r2(totals.api_cost_usd * prices.usd_rub);
  totals.energy_wh.gpu = r1(totals.energy_wh.gpu);
  totals.energy_wh.cpu = r1(totals.energy_wh.cpu);
  totals.energy_rub = r2(((totals.energy_wh.gpu + totals.energy_wh.cpu) / 1000) * prices.tariff_rub_kwh);

  const allByModel = MODELS.slice(0, 3).map((m, i) => {
    const requests = Math.max(1, Math.round(totals.requests / (i + 2)));
    const prompt = requests * 1400;
    const reused = Math.round(prompt * 0.5);
    return {
      model: m.id,
      model_raw: m.id,
      requests,
      prompt,
      fresh: prompt - reused,
      reused,
      output: requests * 240,
      decode_ms: requests * 1900,
      last_ts: to - 60,
      api_cost_usd: r2((prompt * prices.price_in_usd + requests * 240 * prices.price_out_usd) / 1e6),
      active: true,
    };
  });
  const byModel = allByModel.filter(
    (m) => !resetAll && !resetModels.has(m.model_raw),
  );
  // A per-model reset must shrink the charts and totals too, not just hide
  // the table row. Scale the synthetic buckets by the surviving share.
  if (!resetAll && resetModels.size > 0 && totals.requests > 0) {
    const gone = allByModel
      .filter((m) => resetModels.has(m.model_raw))
      .reduce((s, m) => s + m.requests, 0);
    const factor = Math.max(0, Math.min(1, (totals.requests - gone) / totals.requests));
    for (const b of buckets) {
      b.requests = Math.round(b.requests * factor);
      b.prompt = Math.round(b.prompt * factor);
      b.fresh = Math.round(b.fresh * factor);
      b.reused = Math.round(b.reused * factor);
      b.output = Math.round(b.output * factor);
      b.gpu_wh = r1(b.gpu_wh * factor);
      b.cpu_wh = r1(b.cpu_wh * factor);
      b.measured_sec = r1(b.measured_sec * factor);
      b.api_cost_usd = r2(
        (b.fresh * prices.price_in_usd + b.reused * prices.price_cached_usd
          + b.output * prices.price_out_usd) / 1e6,
      );
    }
    totals.requests = 0;
    totals.prompt_tokens = 0;
    totals.fresh = 0;
    totals.reused = 0;
    totals.output_tokens = 0;
    totals.prompt_ms = Math.round(totals.prompt_ms * factor);
    totals.decode_ms = Math.round(totals.decode_ms * factor);
    totals.api_cost_usd = 0;
    totals.energy_wh = { gpu: 0, cpu: 0 };
    totals.measured_sec = 0;
    for (const b of buckets) {
      totals.requests += b.requests;
      totals.prompt_tokens += b.prompt;
      totals.fresh += b.fresh;
      totals.reused += b.reused;
      totals.output_tokens += b.output;
      totals.api_cost_usd += b.api_cost_usd;
      totals.energy_wh.gpu += b.gpu_wh;
      totals.energy_wh.cpu += b.cpu_wh;
      totals.measured_sec += b.measured_sec;
    }
    totals.api_cost_usd = r2(totals.api_cost_usd);
    totals.energy_wh.gpu = r1(totals.energy_wh.gpu);
    totals.energy_wh.cpu = r1(totals.energy_wh.cpu);
  }
  totals.api_cost_rub = r2(totals.api_cost_usd * prices.usd_rub);
  totals.energy_rub = r2(((totals.energy_wh.gpu + totals.energy_wh.cpu) / 1000) * prices.tariff_rub_kwh);
  const speeds = buildSpeeds();

  return {
    window: win,
    bucket_sec: bucketSec,
    from,
    to,
    first_ts: resetAll ? null : FIRST_STATS_TS,
    // the zone the backend aligns buckets in (time.localtime); the UI uses
    // it for labels/date inputs and falls back to the browser zone if absent
    server_tz_offset_sec: -new Date().getTimezoneOffset() * 60,
    totals,
    buckets,
    by_model: byModel,
    speeds,
    prices: { ...prices },
  };
}

// --------------------------------------------------------------- settings --
const settingsOverrides = new Map();

function modelSettings(id) {
  const m = MODELS.find((x) => x.id === id);
  if (!m) return null;
  const over = settingsOverrides.get(id) ?? {};
  const context = over.context ?? m.context;
  const parallel = over.parallel ?? m.parallel;
  return {
    ok: true,
    id,
    starter: m.starter,
    config: m.config,
    // the type requires family (the settings dialog switches its ling mode
    // on family === "ling"); same derivation as the model list
    family: m.id.split("-")[0],
    context,
    parallel,
    prefill: over.prefill ?? Math.min(8192, context),
    vram_reserve_mib: over.vram_reserve_mib ?? 512,
    gpus: sim.gpus.map((g, i) => ({
      index: g.idx,
      name: g.name,
      role: i === sim.gpus.length - 1 ? "main" : "helper",
    })),
  };
}

// ------------------------------------------------------ /api/settings (F3) --
// Mirrors server/settings_api.py: the same spec table (36 rows, the contract
// order), the same value resolution (saved overlay > environment > code
// default) and the same PUT validation shapes. The saved overlay stands in
// for DATA_DIR/settings.json; MOCK_RIG_ENV stands in for /etc/rig-web.env so
// a fresh mock shows the env source badge without a real deployment
// (process.env wins over it — a dev may export one before the start).
const APP_CATEGORY_ORDER = ["engine", "paths", "timing", "usage", "features", "security", "meta"];

const LOCK_ALLOWLIST = "allowlist changes can lock everyone out of the unauthenticated UI; edit /etc/rig-web.env";
const LOCK_BIND = "bind address belongs to the service unit; edit /etc/rig-web.env";
const LOCK_EXEC = "execution surface: starters and stop scripts are executed by the UI";
const LOCK_CMD = "command executed with elevated privileges; deployment-level setting";
const LOCK_PRIV = "privilege switches; only the environment may enable them";
const LOCK_PATH = "paths to executables; deployment-level setting";
const LOCK_VPN = "WireGuard target; deployment-level setting";

const APP_SPEC = [
  // engine
  { key: "RIG_WEB_ENGINE_HOST", category: "engine", type: "str", apply: "runtime", editable: true, locked_reason: null, default: "127.0.0.1", choices: null, min: null, max: null },
  { key: "RIG_WEB_ENGINE_PORT", category: "engine", type: "int", apply: "runtime", editable: true, locked_reason: null, default: "8080", choices: null, min: 1, max: 65535 },
  { key: "RIG_WEB_STRATA_DIR", category: "engine", type: "str", apply: "static", editable: false, locked_reason: LOCK_EXEC, default: "/home/riguser/Strata/terminal", choices: null, min: null, max: null },
  { key: "RIG_WEB_STARTER_GLOB", category: "engine", type: "str", apply: "static", editable: false, locked_reason: LOCK_EXEC, default: "run-*.sh", choices: null, min: null, max: null },
  { key: "RIG_WEB_STOP_SCRIPT", category: "engine", type: "str", apply: "static", editable: false, locked_reason: LOCK_EXEC, default: "", choices: null, min: null, max: null },
  // paths
  { key: "RIG_WEB_LOG_DIR", category: "paths", type: "str", apply: "runtime", editable: true, locked_reason: null, default: "/tmp", choices: null, min: null, max: null },
  { key: "RIG_WEB_DATA_DIR", category: "paths", type: "str", apply: "static", editable: false, locked_reason: "location of the journal and the settings file itself", default: "/home/riguser/rig-web/data", choices: null, min: null, max: null },
  { key: "RIG_WEB_NVIDIA_SMI", category: "paths", type: "str", apply: "static", editable: false, locked_reason: LOCK_PATH, default: "", choices: null, min: null, max: null },
  { key: "RIG_WEB_LSPCI", category: "paths", type: "str", apply: "static", editable: false, locked_reason: LOCK_PATH, default: "", choices: null, min: null, max: null },
  { key: "RIG_WEB_KIOSK_RELEASE_DIR", category: "paths", type: "str", apply: "static", editable: false, locked_reason: "kiosk release staging; deployment infrastructure", default: "/home/riguser/rig-web/data/kiosk-release", choices: null, min: null, max: null },
  { key: "RIGWEB_COMFY_PROGRESS", category: "paths", type: "str", apply: "static", editable: false, locked_reason: "must match the comfyui.service environment; deployment-level setting", default: "/tmp/rigweb-comfy-progress.json", choices: null, min: null, max: null },
  // timing
  { key: "RIG_WEB_TICK_SEC", category: "timing", type: "float", apply: "restart", editable: true, locked_reason: null, default: "0.5", choices: null, min: null, max: null },
  { key: "RIG_WEB_HISTORY_SEC", category: "timing", type: "float", apply: "restart", editable: true, locked_reason: null, default: "1200", choices: null, min: null, max: null },
  { key: "RIG_WEB_MODELS_POLL_SEC", category: "timing", type: "float", apply: "restart", editable: true, locked_reason: null, default: "5.0", choices: null, min: null, max: null },
  { key: "RIG_WEB_STOP_TIMEOUT_SEC", category: "timing", type: "float", apply: "restart", editable: true, locked_reason: null, default: "90.0", choices: null, min: null, max: null },
  { key: "RIG_WEB_STARTING_TTL_SEC", category: "timing", type: "float", apply: "restart", editable: true, locked_reason: null, default: "300.0", choices: null, min: null, max: null },
  { key: "RIG_WEB_RETENTION_DAYS", category: "timing", type: "int", apply: "restart", editable: true, locked_reason: null, default: "90", choices: null, min: 1, max: null },
  { key: "RIG_WEB_MAX_LOG_SESSIONS", category: "timing", type: "int", apply: "restart", editable: true, locked_reason: null, default: "4", choices: null, min: 1, max: null },
  { key: "RIG_WEB_MAX_TERM_SESSIONS", category: "timing", type: "int", apply: "runtime", editable: true, locked_reason: null, default: "8", choices: null, min: 1, max: null },
  { key: "RIG_WEB_MAX_TERM_CLIENTS", category: "timing", type: "int", apply: "restart", editable: true, locked_reason: null, default: "8", choices: null, min: 1, max: null },
  // usage
  { key: "RIG_WEB_USD_RUB", category: "usage", type: "float", apply: "runtime", editable: true, locked_reason: null, default: "90.0", choices: null, min: null, max: null },
  { key: "RIG_WEB_TARIFF_RUB_KWH", category: "usage", type: "float", apply: "runtime", editable: true, locked_reason: null, default: "6.0", choices: null, min: null, max: null },
  { key: "RIG_WEB_CPU_POWER_CMD", category: "usage", type: "str", apply: "static", editable: false, locked_reason: LOCK_CMD, default: "", choices: null, min: null, max: null },
  { key: "RIG_WEB_POWER_REBOOT_CMD", category: "usage", type: "str", apply: "static", editable: false, locked_reason: LOCK_CMD, default: "", choices: null, min: null, max: null },
  { key: "RIG_WEB_POWER_SHUTDOWN_CMD", category: "usage", type: "str", apply: "static", editable: false, locked_reason: LOCK_CMD, default: "", choices: null, min: null, max: null },
  // features
  { key: "RIG_WEB_GPU_BACKEND", category: "features", type: "enum", apply: "restart", editable: true, locked_reason: null, default: "auto", choices: ["auto", "nvidia", "amd", "off"], min: null, max: null },
  { key: "RIG_WEB_VPN_IFACE", category: "features", type: "str", apply: "static", editable: false, locked_reason: LOCK_VPN, default: "wg0", choices: null, min: null, max: null },
  { key: "RIG_WEB_VPN_CONF_DIR", category: "features", type: "str", apply: "static", editable: false, locked_reason: LOCK_VPN, default: "/etc/wireguard", choices: null, min: null, max: null },
  { key: "RIG_WEB_POWER_ENABLED", category: "features", type: "enum", apply: "static", editable: false, locked_reason: LOCK_PRIV, default: "1", choices: ["1", "0"], min: null, max: null },
  { key: "RIG_WEB_TERM_ENABLED", category: "features", type: "enum", apply: "static", editable: false, locked_reason: LOCK_PRIV, default: "1", choices: ["1", "0"], min: null, max: null },
  // security
  { key: "RIG_WEB_HOST", category: "security", type: "str", apply: "static", editable: false, locked_reason: LOCK_BIND, default: "0.0.0.0", choices: null, min: null, max: null },
  { key: "RIG_WEB_PORT", category: "security", type: "int", apply: "static", editable: false, locked_reason: LOCK_BIND, default: "8090", choices: null, min: 1, max: 65535 },
  { key: "RIG_WEB_ALLOWED_NET", category: "security", type: "str", apply: "static", editable: false, locked_reason: LOCK_ALLOWLIST, default: "192.168.1.0/24", choices: null, min: null, max: null },
  { key: "RIG_WEB_ALLOWED_HOSTS", category: "security", type: "str", apply: "static", editable: false, locked_reason: LOCK_ALLOWLIST, default: "", choices: null, min: null, max: null },
  { key: "RIG_WEB_FAKE", category: "security", type: "str", apply: "static", editable: false, locked_reason: "development flag captured throughout the code", default: "", choices: null, min: null, max: null },
  // meta
  { key: "RIG_WEB_BUILD", category: "meta", type: "str", apply: "static", editable: false, locked_reason: "deployment identity, rendered by deploy.sh", default: "dev", choices: null, min: null, max: null },
].sort((a, b) =>
  APP_CATEGORY_ORDER.indexOf(a.category) - APP_CATEGORY_ORDER.indexOf(b.category) ||
  (a.key < b.key ? -1 : a.key > b.key ? 1 : 0));

const APP_SPEC_BY_KEY = new Map(APP_SPEC.map((s) => [s.key, s]));

// the settings.json overlay stand-in: one entry pre-seeded so a fresh mock
// shows the «saved» source badge (and a value differing from the default)
const appSaved = new Map([["RIG_WEB_MAX_TERM_SESSIONS", "12"]]);
// the /etc/rig-web.env stand-in: two keys so a fresh mock also shows the
// «env» source badge
const MOCK_RIG_ENV = {
  RIG_WEB_LOG_DIR: "/tmp/strata-logs",
  RIG_WEB_USD_RUB: "95",
};

// saved > environment > code default (the settings_api.settings_payload rule)
function appSettingValue(spec) {
  const saved = appSaved.get(spec.key);
  if (saved !== undefined) return { value: saved, source: "saved" };
  const env = process.env[spec.key] ?? MOCK_RIG_ENV[spec.key] ?? "";
  if (env) return { value: env, source: "env" };
  return { value: spec.default, source: "default" };
}

function buildAppSettings() {
  return {
    items: APP_SPEC.map((spec) => {
      const { value, source } = appSettingValue(spec);
      return {
        key: spec.key,
        category: spec.category,
        type: spec.type,
        value,
        default: spec.default,
        source,
        editable: spec.editable,
        apply: spec.apply,
        choices: spec.choices,
        min: spec.min,
        max: spec.max,
        locked_reason: spec.locked_reason,
      };
    }),
  };
}

// The literal forms the server accepts (config.py): int() takes an optional
// sign and digits only, float() a decimal with an optional exponent; hex is
// JS-only and must not pass here either.
const APP_INT_RE = /^[+-]?\d+$/;
const APP_FLOAT_RE = /^[+-]?(\d+(\.\d*)?|\.\d+)([eE][+-]?\d+)?$/;

// Mirror of config.validate_setting for one spec row: the English error
// naming the key, or null when the value passes.
function appValidateSetting(spec, raw) {
  if (typeof raw !== "string") {
    return `${spec.key}: expected a string value, got ${JSON.stringify(raw)}`;
  }
  const text = raw.trim();
  if (spec.type === "str") {
    if (!text) return `${spec.key}: expected a non-empty string, got ${JSON.stringify(raw)}`;
    return null;
  }
  if (spec.type === "int") {
    if (!APP_INT_RE.test(text)) return `${spec.key}: expected an integer, got ${JSON.stringify(raw)}`;
    const v = Number(text);
    if (spec.min !== null && v < spec.min) return `${spec.key}: expected >= ${spec.min}, got ${v}`;
    if (spec.max !== null && v > spec.max) return `${spec.key}: expected <= ${spec.max}, got ${v}`;
    return null;
  }
  if (spec.type === "float") {
    if (!APP_FLOAT_RE.test(text)) return `${spec.key}: expected a number, got ${JSON.stringify(raw)}`;
    const v = Number(text);
    if (!Number.isFinite(v) || v <= 0) {
      return `${spec.key}: expected a positive finite number, got ${JSON.stringify(raw)}`;
    }
    return null;
  }
  if (spec.type === "enum") {
    // exact membership, no trim — validate_choice compares raw
    if (!spec.choices.includes(raw)) {
      return `${spec.key}: expected ${spec.choices.join("|")}, got ${JSON.stringify(raw)}`;
    }
    return null;
  }
  return `${spec.key}: unknown setting type`;
}

// ------------------------------------------------------------------ http --
const sseClients = new Set();

function broadcastModels() {
  const payload = JSON.stringify(buildModels());
  for (const res of sseClients) {
    res.write(`event: models\ndata: ${payload}\n\n`);
  }
}

const SECURITY_HEADERS = {
  "X-Frame-Options": "DENY",
  "Content-Security-Policy": "frame-ancestors 'none'",
  "X-Content-Type-Options": "nosniff",
};

function sendJson(res, status, body) {
  const data = JSON.stringify(body);
  res.writeHead(status, {
    "Content-Type": "application/json; charset=utf-8",
    "Content-Length": Buffer.byteLength(data),
    ...SECURITY_HEADERS,
  });
  res.end(data);
}

function sendText(res, status, text) {
  res.writeHead(status, {
    "Content-Type": "text/plain; charset=utf-8",
    "Content-Length": Buffer.byteLength(text),
    ...SECURITY_HEADERS,
  });
  res.end(text);
}

function handleSse(req, res) {
  res.writeHead(200, {
    "Content-Type": "text/event-stream; charset=utf-8",
    "Cache-Control": "no-cache",
    Connection: "keep-alive",
    "X-Accel-Buffering": "no",
    ...SECURITY_HEADERS,
  });
  res.write(`event: snapshot\ndata: ${JSON.stringify(buildState())}\n\n`);
  res.write(`event: models\ndata: ${JSON.stringify(buildModels())}\n\n`);
  sseClients.add(res);
  req.on("close", () => sseClients.delete(res));
}

function readJsonBody(req) {
  return new Promise((resolve) => {
    let data = "";
    req.on("data", (c) => (data += c));
    req.on("end", () => {
      if (!data.trim()) return resolve({ ok: true, value: {} });
      try {
        resolve({ ok: true, value: JSON.parse(data) });
      } catch {
        resolve({ ok: false, error: "body is not JSON" });
      }
    });
    req.on("error", () => resolve({ ok: false, error: "body read failed" }));
  });
}

// ------------------------------------------------------- access control ----
// Defaults mirror server/config.py: loopback is always allowed, the LAN is
// 192.168.1.0/24 unless overridden. The mock is bound to loopback by default,
// so this matters only with MOCK_HOST=0.0.0.0.
function parseCidr(raw) {
  const m = raw.trim().match(/^(\d+)\.(\d+)\.(\d+)\.(\d+)\/(\d+)$/);
  if (!m) return null;
  const base = (((+m[1]) << 24) >>> 0) + (+m[2] * 2 ** 16) + (+m[3] * 2 ** 8) + +m[4];
  const bits = Number(m[5]);
  if (bits < 0 || bits > 32) return null;
  const mask = bits === 0 ? 0 : (0xffffffff << (32 - bits)) >>> 0;
  return { base: base & mask, mask };
}
const ALLOWED_NETS = (process.env.MOCK_ALLOWED_NET ?? "192.168.1.0/24")
  .split(",").map(parseCidr).filter(Boolean);

function ipv4Int(ip) {
  const m = ip.match(/^(\d+)\.(\d+)\.(\d+)\.(\d+)$/);
  if (!m) return null;
  return (((+m[1]) << 24) >>> 0) + (+m[2] * 2 ** 16) + (+m[3] * 2 ** 8) + +m[4];
}

function clientAllowed(req) {
  let ip = req.socket.remoteAddress ?? "";
  if (ip.startsWith("::ffff:")) ip = ip.slice(7);
  if (ip === "::1" || ip === "127.0.0.1" || ip.startsWith("127.")) return true;
  const n = ipv4Int(ip);
  if (n == null) return false;
  return ALLOWED_NETS.some((net) => (n & net.mask) === net.base);
}

function normHost(h) {
  const s = (h || "").trim().toLowerCase();
  return s.startsWith("[") && s.endsWith("]") ? s.slice(1, -1) : s;
}

function parseHostPort(value) {
  let raw = (value || "").trim();
  if (!raw) return { host: "", port: null };
  if (!raw.includes("://")) raw = `http://${raw}`;
  try {
    const u = new URL(raw);
    return { host: normHost(u.hostname), port: u.port ? Number(u.port) : null };
  } catch {
    return { host: "", port: null };
  }
}

function isLoopbackHost(host) {
  if (host === "localhost" || host.endsWith(".localhost")) return true;
  if (host === "::1") return true;
  return host.startsWith("127.");
}

const ALLOWED_HOSTS = new Set(["localhost", "127.0.0.1", "::1", hostname().toLowerCase()]);
for (const addrs of Object.values(networkInterfaces())) {
  for (const a of addrs ?? []) {
    if (a.family === "IPv4") ALLOWED_HOSTS.add(a.address.toLowerCase());
  }
}
for (const raw of (process.env.MOCK_ALLOWED_HOSTS ?? "").split(",")) {
  const h = normHost(raw);
  if (h) ALLOWED_HOSTS.add(h);
}

function hostAllowed(req) {
  const { host } = parseHostPort(req.headers.host ?? "");
  return ALLOWED_HOSTS.has(host);
}

function originAllowed(req) {
  const origin = req.headers.origin;
  if (origin == null) return true;
  const o = parseHostPort(origin);
  const h = parseHostPort(req.headers.host ?? "");
  const same = !!o.host && o.host === h.host &&
    !(o.port != null && h.port != null && o.port !== h.port);
  const devProxy = isLoopbackHost(o.host) && isLoopbackHost(h.host);
  return same || devProxy;
}

function writeAllowed(req) {
  const site = req.headers["sec-fetch-site"];
  if (site != null && !["same-origin", "none"].includes(String(site).toLowerCase())) return false;
  return originAllowed(req) && hostAllowed(req);
}

// -------------------------------------------------------------- auth mock --
// Authorization stubs behind MOCK_AUTH=1 (the real backend lands these in
// server/auth.py): the status/login/pair/logout/tokens contract of the auth
// plan plus the deny-by-default 401 on mutating routes. MOCK_TLS=1 serves
// /api/tls/ca (a clearly fake PEM — the visual checks only care about the
// 200/404 switch). MOCK_SERVE_DIST=1 serves the built frontend so the auth
// UI runs end to end on one origin. All flags default off.
const MOCK_AUTH_ON = (process.env.MOCK_AUTH ?? "0") === "1";
const MOCK_TLS_ON = (process.env.MOCK_TLS ?? "0") === "1";
const MOCK_ADMIN_TOKEN = process.env.MOCK_AUTH_TOKEN ?? "mock-admin-token";
const MOCK_PAIR_TTL_SEC = Math.max(1, Number(process.env.MOCK_PAIR_TTL_SEC ?? "60") || 60);
const MOCK_SESSION_DAYS = Math.max(1, Number(process.env.MOCK_SESSION_DAYS ?? "30") || 30);

const MOCK_CA_PEM = [
  "-----BEGIN CERTIFICATE-----",
  "bW9jay1jYS1wZW0tZm9yLXJpZy13ZWItdmlzdWFsLWNoZWNrcy1ub3QtcmVhbA==",
  "-----END CERTIFICATE-----",
  "",
].join("\n");

const auth = {
  accounts: new Map(), // id -> { id, name, created_at, last_used_at }
  secrets: new Map(), // id -> secret (the mock keeps them; the real backend keeps hashes only)
  sessions: new Map(), // cookie value -> account id
  pairCodes: new Map(), // code -> { accountId, expiresAt }
  loginFails: new Map(), // ip -> failure timestamps (the rate-limit window)
  nextId: 1,
};

// the emergency admin token signs in as this synthetic account (it is not in
// the token registry — like the real backend, where it lives in the env)
const ADMIN_ACCOUNT = { id: "admin", name: "admin" };

function constTimeEq(a, b) {
  const ba = Buffer.from(String(a), "utf8");
  const bb = Buffer.from(String(b), "utf8");
  if (ba.length !== bb.length) return false;
  return timingSafeEqual(ba, bb);
}

function parseCookie(req, name) {
  const raw = req.headers.cookie ?? "";
  for (const part of raw.split(";")) {
    const idx = part.indexOf("=");
    if (idx < 0) continue;
    if (part.slice(0, idx).trim() === name) return part.slice(idx + 1).trim();
  }
  return null;
}

/** the account behind the request's session cookie, or null. A device hit
 *  refreshes last_used_at (the registry's «activity» column follows). */
function sessionAccount(req) {
  const value = parseCookie(req, "rigweb_session");
  if (value == null) return null;
  const accountId = auth.sessions.get(value);
  if (accountId == null) return null;
  if (accountId === ADMIN_ACCOUNT.id) return ADMIN_ACCOUNT;
  const acct = auth.accounts.get(accountId);
  if (acct != null) acct.last_used_at = Date.now() / 1000;
  return acct ?? null;
}

function sessionCookie(accountId, maxAge) {
  const value = randomBytes(24).toString("base64url");
  if (maxAge > 0) auth.sessions.set(value, accountId);
  return `rigweb_session=${value}; Path=/; HttpOnly; SameSite=Strict; Max-Age=${maxAge}`;
}

function clientIp(req) {
  let ip = req.socket.remoteAddress ?? "?";
  if (ip.startsWith("::ffff:")) ip = ip.slice(7);
  return ip;
}

/** the rate limit of the auth plan: more than 10 failures per minute per IP
 *  answer 429 until the window slides past them */
function rateLimited(req) {
  const now = Date.now();
  const arr = (auth.loginFails.get(clientIp(req)) ?? []).filter((ts) => now - ts < 60_000);
  auth.loginFails.set(clientIp(req), arr);
  return arr.length >= 10;
}

function noteAuthFail(req) {
  const ip = clientIp(req);
  const arr = auth.loginFails.get(ip) ?? [];
  arr.push(Date.now());
  auth.loginFails.set(ip, arr);
}

function sendJsonCookie(res, status, body, cookie) {
  const data = JSON.stringify(body);
  res.writeHead(status, {
    "Content-Type": "application/json; charset=utf-8",
    "Content-Length": Buffer.byteLength(data),
    ...(cookie != null ? { "Set-Cookie": cookie } : {}),
    ...SECURITY_HEADERS,
  });
  res.end(data);
}

function createPairCode(accountId) {
  const code = randomBytes(18).toString("base64url");
  auth.pairCodes.set(code, { accountId, expiresAt: Date.now() + MOCK_PAIR_TTL_SEC * 1000 });
  return code;
}

async function handleAuthMock(req, res, p, method) {
  if (p === "/api/auth/status" && method === "GET") {
    const acct = sessionAccount(req);
    return sendJson(res, 200, {
      enabled: true,
      authed: acct != null,
      name: acct?.name ?? null,
    });
  }

  if (p === "/api/auth/login" && method === "POST") {
    if (rateLimited(req)) {
      return sendJson(res, 429, { ok: false, error: "too many attempts — try again in 60 s" });
    }
    const body = await readJsonBody(req);
    if (!body.ok) return sendJson(res, 400, { ok: false, error: body.error });
    const token = typeof body.value.token === "string" ? body.value.token.trim() : "";
    if (token === "") return sendJson(res, 400, { ok: false, error: "token: expected a string" });
    // the admin token or any device secret signs in (hmac.compare_digest on
    // the real backend: constant-time here too)
    let accountId = null;
    let name = "";
    if (constTimeEq(token, MOCK_ADMIN_TOKEN)) {
      accountId = ADMIN_ACCOUNT.id;
      name = ADMIN_ACCOUNT.name;
    } else {
      for (const [id, secret] of auth.secrets) {
        if (constTimeEq(token, secret)) {
          accountId = id;
          name = auth.accounts.get(id)?.name ?? id;
          break;
        }
      }
    }
    if (accountId == null) {
      noteAuthFail(req);
      return sendJson(res, 401, { ok: false, error: "authentication required" });
    }
    auth.loginFails.delete(clientIp(req)); // a success clears the failure window
    const acct = auth.accounts.get(accountId);
    if (acct != null) acct.last_used_at = Date.now() / 1000;
    return sendJsonCookie(res, 200, { ok: true, name }, sessionCookie(accountId, MOCK_SESSION_DAYS * 86400));
  }

  if (p === "/api/auth/pair" && method === "POST") {
    if (rateLimited(req)) {
      return sendJson(res, 429, { ok: false, error: "too many attempts — try again in 60 s" });
    }
    const body = await readJsonBody(req);
    if (!body.ok) return sendJson(res, 400, { ok: false, error: body.error });
    const code = typeof body.value.code === "string" ? body.value.code.trim() : "";
    const entry = auth.pairCodes.get(code);
    // one-time: the code dies with the attempt, valid or not
    auth.pairCodes.delete(code);
    if (entry == null || entry.expiresAt < Date.now()) {
      noteAuthFail(req);
      return sendJson(res, 401, { ok: false, error: "invalid or expired pair code" });
    }
    const name =
      entry.accountId === ADMIN_ACCOUNT.id
        ? ADMIN_ACCOUNT.name
        : auth.accounts.get(entry.accountId)?.name ?? entry.accountId;
    auth.loginFails.delete(clientIp(req));
    return sendJsonCookie(res, 200, { ok: true, name }, sessionCookie(entry.accountId, MOCK_SESSION_DAYS * 86400));
  }

  if (p === "/api/auth/logout" && method === "POST") {
    // lenient like the mock's own reads: clearing an unknown cookie is fine
    const value = parseCookie(req, "rigweb_session");
    if (value != null) auth.sessions.delete(value);
    return sendJsonCookie(res, 200, { ok: true }, sessionCookie("", 0));
  }

  if (p === "/api/auth/tokens" && method === "GET") {
    const list = [...auth.accounts.values()]
      .sort((a, b) => a.created_at - b.created_at)
      .map(({ id, name, created_at, last_used_at }) => ({ id, name, created_at, last_used_at }));
    // a bare array: the frontend tolerates both shapes, the contract says list
    return sendJson(res, 200, list);
  }

  if (p === "/api/auth/tokens" && method === "POST") {
    const body = await readJsonBody(req);
    if (!body.ok) return sendJson(res, 400, { ok: false, error: body.error });
    const name = typeof body.value.name === "string" ? body.value.name.trim() : "";
    if (name === "" || name.length > 64) {
      return sendJson(res, 400, { ok: false, error: "name: 1…64 characters" });
    }
    const id = `tok-${auth.nextId++}`;
    const secret = randomBytes(24).toString("base64url");
    const now = Date.now() / 1000;
    auth.accounts.set(id, { id, name, created_at: now, last_used_at: null });
    auth.secrets.set(id, secret);
    const code = createPairCode(id);
    const origin = `http://${req.headers.host ?? `${HOST}:${PORT}`}`;
    // the secret and the pair URL appear ONCE, here
    return sendJson(res, 200, {
      id,
      name,
      created_at: now,
      last_used_at: null,
      secret,
      pair_url: `${origin}/#pair=${code}`,
    });
  }

  const del = p.match(/^\/api\/auth\/tokens\/([^/]+)$/);
  if (del && method === "DELETE") {
    const id = decodeURIComponent(del[1]);
    const acct = sessionAccount(req);
    // revoking the session's own account is refused (the plan: 409)
    if (acct != null && acct.id === id) {
      return sendJson(res, 409, { ok: false, error: "cannot revoke your own session" });
    }
    if (!auth.accounts.has(id)) {
      return sendJson(res, 404, { ok: false, error: `unknown token: ${id}` });
    }
    auth.accounts.delete(id);
    auth.secrets.delete(id);
    // the revoke kills the device's live sessions and pending codes at once
    for (const [value, accountId] of auth.sessions) {
      if (accountId === id) auth.sessions.delete(value);
    }
    for (const [code, entry] of auth.pairCodes) {
      if (entry.accountId === id) auth.pairCodes.delete(code);
    }
    return sendJson(res, 200, { ok: true });
  }

  return sendJson(res, 404, { ok: false, error: "not found" });
}

// ------------------------------------------------------- static frontend ---
// MOCK_SERVE_DIST=1 serves the built frontend (web/dist) next to the API so
// the auth UI runs end to end on one origin. Off by default: the mock stays
// an API-only backend. Extensionless paths fall back to the app shell (the
// app routes by hash, never by path).
const DIST_DIR = fileURLToPath(new URL("./dist", import.meta.url));
const DIST_MIME = {
  ".html": "text/html; charset=utf-8",
  ".js": "text/javascript; charset=utf-8",
  ".css": "text/css; charset=utf-8",
  ".json": "application/json; charset=utf-8",
  ".map": "application/json; charset=utf-8",
  ".svg": "image/svg+xml",
  ".png": "image/png",
  ".ico": "image/x-icon",
  ".woff2": "font/woff2",
  ".woff": "font/woff",
};

function serveStatic(req, res, pathname) {
  if ((process.env.MOCK_SERVE_DIST ?? "0") !== "1") return false;
  if (req.method !== "GET" && req.method !== "HEAD") return false;
  // the API owns its paths: a missing /api/* must stay a 404, never fall
  // back to index.html (the SPA fallback would swallow every GET route)
  if (pathname.startsWith("/api/") || pathname.startsWith("/ws/")) return false;
  // path-traversal guard: the resolved path must stay inside the dist dir
  const rel = pathname === "/" ? "index.html" : pathname.replace(/^\/+/, "");
  const file = resolve(DIST_DIR, rel);
  if (file !== DIST_DIR && !file.startsWith(DIST_DIR + "/")) return false;
  let data = null;
  try {
    data = readFileSync(file);
  } catch {
    data = null;
  }
  let type = DIST_MIME[extname(file)] ?? "application/octet-stream";
  if (data == null) {
    if (/\.[a-z0-9]+$/i.test(rel)) return false; // a missing asset stays 404
    try {
      data = readFileSync(join(DIST_DIR, "index.html"));
      type = DIST_MIME[".html"];
    } catch {
      return false;
    }
  }
  res.writeHead(200, {
    "Content-Type": type,
    "Content-Length": data.length,
    "Cache-Control": "no-cache",
    ...SECURITY_HEADERS,
  });
  res.end(data);
  return true;
}

// ------------------------------------------------------------- websockets --
function wsAccept(key) {
  return createHash("sha1").update(key + WS_GUID).digest("base64");
}

function wsFrame(payload, opcode = 0x1) {
  const data = Buffer.isBuffer(payload) ? payload : Buffer.from(String(payload));
  const len = data.length;
  let head;
  if (len < 126) {
    head = Buffer.from([0x80 | opcode, len]);
  } else if (len < 65536) {
    head = Buffer.alloc(4);
    head[0] = 0x80 | opcode;
    head[1] = 126;
    head.writeUInt16BE(len, 2);
  } else {
    head = Buffer.alloc(10);
    head[0] = 0x80 | opcode;
    head[1] = 127;
    head.writeBigUInt64BE(BigInt(len), 2);
  }
  return Buffer.concat([head, data]);
}

function wsParser(onFrame) {
  let buf = Buffer.alloc(0);
  return (chunk) => {
    buf = Buffer.concat([buf, chunk]);
    while (buf.length >= 2) {
      const opcode = buf[0] & 0x0f;
      const masked = (buf[1] & 0x80) !== 0;
      let len = buf[1] & 0x7f;
      let off = 2;
      if (len === 126) {
        if (buf.length < 4) break;
        len = buf.readUInt16BE(2);
        off = 4;
      } else if (len === 127) {
        if (buf.length < 10) break;
        const big = buf.readBigUInt64BE(2);
        if (big > 4n * 1024n * 1024n) {
          buf = Buffer.alloc(0);
          return;
        }
        len = Number(big);
        off = 10;
      }
      const maskLen = masked ? 4 : 0;
      if (buf.length < off + maskLen + len) break;
      let payload = buf.subarray(off + maskLen, off + maskLen + len);
      if (masked) {
        const mask = buf.subarray(off, off + 4);
        const out = Buffer.alloc(len);
        for (let i = 0; i < len; i++) out[i] = payload[i] ^ mask[i % 4];
        payload = out;
      }
      onFrame(opcode, payload);
      buf = buf.subarray(off + maskLen + len);
    }
  };
}

function wsSend(socket, payload, opcode = 0x1) {
  if (!socket.destroyed) socket.write(wsFrame(payload, opcode));
}

function attachWs(req, socket, head, kind, url) {
  const key = req.headers["sec-websocket-key"];
  if (!key) {
    socket.destroy();
    return;
  }
  socket.write(
    "HTTP/1.1 101 Switching Protocols\r\n" +
      "Upgrade: websocket\r\n" +
      "Connection: Upgrade\r\n" +
      `Sec-WebSocket-Accept: ${wsAccept(key)}\r\n\r\n`,
  );

  let closed = false;
  const close = () => {
    if (closed) return;
    closed = true;
    try {
      socket.end();
    } catch {
      /* already gone */
    }
  };

  if (kind === "log") {
    const id = url.searchParams.get("model") ?? "";
    const model = MODELS.find((m) => m.id === id);
    if (!model) {
      wsSend(socket, JSON.stringify({ type: "meta", path: null, error: "model not found" }));
      close();
      return;
    }
    const entry = logs.get(id) ?? null;
    const running = sim.engine.up && sim.engine.model_id === id;
    wsSend(socket, JSON.stringify({
      type: "meta", path: entry?.path ?? null, size: entry?.text.length ?? 0,
      offset: entry?.text.length ?? 0, running,
      ident: entry?.ident, token: entry?.token,
    }));
    let sent = 0;
    if (entry?.text) {
      wsSend(socket, Buffer.from(entry.text), 0x2);
      sent = entry.text.length;
    }
    const timer = setInterval(() => {
      const e = logs.get(id);
      if (!e || e.text.length <= sent) return;
      wsSend(socket, Buffer.from(e.text.slice(sent)), 0x2);
      sent = e.text.length;
    }, 1000);
    socket.on("close", () => clearInterval(timer));
    socket.on("end", () => clearInterval(timer));
  } else {
    // /ws/term: an echo shell. Enough to exercise the xterm wiring.
    const rawSid = url.searchParams.get("sid");
    let sid = rawSid == null ? null : Number(rawSid);
    if (rawSid != null && (!Number.isInteger(sid) || !termSessions.has(sid))) {
      wsSend(socket, JSON.stringify({ type: "error", error: `session ${rawSid} not found` }));
      close();
      return;
    }
    if (sid == null) {
      sid = createTermSession();
    }
    wsSend(socket, `rig-web mock terminal, session ${sid}\r\n$ `);
    const parser = wsParser((opcode, payload) => {
      if (opcode === 0x8) {
        close();
        return;
      }
      if (opcode === 0x9) {
        wsSend(socket, payload, 0xa);
        return;
      }
      if (opcode !== 0x1 && opcode !== 0x2) return;
      let text;
      if (opcode === 0x1) {
        try {
          const ctl = JSON.parse(payload.toString("utf8"));
          if (ctl.type === "resize") return; // geometry only
        } catch {
          /* plain text input */
        }
        text = payload.toString("utf8");
      } else {
        text = payload.toString("utf8");
      }
      wsSend(socket, text);
      if (text.includes("\r") || text.includes("\n")) {
        wsSend(socket, "\r\n[mock] command accepted\r\n$ ");
      }
    });
    socket.on("data", parser);
    if (head.length) parser(head);
  }

  socket.on("error", close);
}

// --------------------------------------------------------------- terminal --
let nextSid = 1;
const termSessions = new Map(); // id -> { id, alive }

function createTermSession() {
  const id = nextSid++;
  termSessions.set(id, { id, alive: true });
  return id;
}

// -------------------------------------------------------------- http route --
function handleModelLog(res, id, url) {
  const model = MODELS.find((m) => m.id === id);
  if (!model) return sendJson(res, 404, { error: "model not found" });
  const running = sim.engine.up && sim.engine.model_id === id;
  const entry = logs.get(id);
  if (!entry) {
    return sendJson(res, 200, { path: null, size: 0, offset: 0, text: "", running });
  }
  const rawOffset = Number(url.searchParams.get("offset") ?? -1);
  const offset = Number.isFinite(rawOffset) ? Math.trunc(rawOffset) : -1;
  const rawMax = Number(url.searchParams.get("max_bytes") ?? LOG_MAX_BYTES);
  const maxBytes = clamp(Number.isFinite(rawMax) ? Math.trunc(rawMax) : LOG_MAX_BYTES, 1024, LOG_MAX_BYTES);
  const reqToken = url.searchParams.get("token") ?? "";
  // a token from another content generation means the file was truncated and
  // regrown under the same ident: the old offset points into other content
  const staleToken = reqToken !== "" && reqToken !== entry.token;
  const buf = Buffer.from(entry.text, "utf8");
  const size = buf.length;
  // negative or stale offset (file replaced/truncated) -> tail
  const start = offset < 0 || offset > size || staleToken
    ? Math.max(0, size - maxBytes)
    : offset;
  const data = buf.subarray(start, Math.min(size, start + maxBytes));
  return sendJson(res, 200, {
    path: entry.path,
    size,
    offset: start + data.length,
    text: data.toString("utf8"),
    running,
    ident: entry.ident,
    token: entry.token,
  });
}

async function handleRequest(req, res) {
  const url = new URL(req.url ?? "/", `http://${req.headers.host ?? HOST}`);
  const p = url.pathname;
  const method = req.method ?? "GET";

  if (!clientAllowed(req)) {
    return sendText(res, 403, `403: only local network (${process.env.MOCK_ALLOWED_NET ?? "192.168.1.0/24"})`);
  }
  if (!hostAllowed(req)) {
    return sendJson(res, 403, { ok: false, error: `host not allowed: ${req.headers.host ?? ""}` });
  }
  const mutating = ["POST", "PUT", "PATCH", "DELETE"].includes(method);
  if (mutating && !writeAllowed(req)) {
    return sendJson(res, 403, { ok: false, error: "cross-origin write refused" });
  }
  if (method === "OPTIONS") {
    // the backend has no CORS middleware: a cross-origin preflight is not
    // answered with Access-Control-Allow-Origin and the browser blocks it
    res.writeHead(405, { Allow: "GET, POST, PUT, OPTIONS", ...SECURITY_HEADERS });
    return res.end();
  }

  // the built frontend (MOCK_SERVE_DIST=1): GET/HEAD only, the API keeps
  // its own paths
  if (serveStatic(req, res, p)) return;

  // auth stubs (MOCK_AUTH=1): the whole /api/auth/* surface is the mock's
  if (MOCK_AUTH_ON && p.startsWith("/api/auth/")) {
    // RequireAuth emulation (deny-by-default, server/middleware.py): the
    // token registry needs a valid session; the auth-flow endpoints are the
    // plan's exempt list (login/pair/status open — the frontend polls
    // status before any login exists; logout stays exempt like the rest of
    // the mock's lenient reads).
    const authFlowExempt =
      p === "/api/auth/login" ||
      p === "/api/auth/pair" ||
      p === "/api/auth/status" ||
      p === "/api/auth/logout";
    if (!authFlowExempt && sessionAccount(req) == null) {
      return sendJson(res, 401, { ok: false, error: "authentication required" });
    }
    return handleAuthMock(req, res, p, method);
  }
  if (MOCK_TLS_ON && p === "/api/tls/ca" && method === "GET") {
    return sendText(res, 200, MOCK_CA_PEM);
  }
  // RequireAuth emulation for the rest of the API: with MOCK_AUTH=1 every
  // mutating request needs a valid session (the exempt list above is the
  // whole of it — reads stay open like the real backend's).
  if (MOCK_AUTH_ON && mutating && sessionAccount(req) == null) {
    return sendJson(res, 401, { ok: false, error: "authentication required" });
  }

  if (p === "/api/state" && method === "GET") return sendJson(res, 200, buildState());
  if (p === "/api/models" && method === "GET") {
    // MOCK_MODELS_FAIL=1 emulates the backend's degradation marker: 200 +
    // empty items + english reason (server/app.py api_models); the SSE
    // `models` event keeps the successful shape either way
    if ((process.env.MOCK_MODELS_FAIL ?? "0") === "1") {
      return sendJson(res, 200, { current: "", items: [], speeds: [], error: "starter dir gone (mock)" });
    }
    return sendJson(res, 200, buildModels());
  }
  if (p === "/api/history" && method === "GET") return sendJson(res, 200, buildHistory());
  if (p === "/api/events" && method === "GET") return handleSse(req, res);

  if (p === "/api/stats" && method === "GET") return sendJson(res, 200, buildStats(url));
  if (p === "/api/stats/prices" && method === "GET") return sendJson(res, 200, { ...prices });
  if (p === "/api/stats/prices" && method === "PUT") {
    const body = await readJsonBody(req);
    if (!body.ok || body.value === null || typeof body.value !== "object" || Array.isArray(body.value)) {
      return sendJson(res, 400, { ok: false, error: body.ok ? "expected an object {...}" : body.error });
    }
    for (const [key, [lo, hi]] of Object.entries(PRICE_LIMITS)) {
      const v = body.value[key];
      if (v == null) continue;
      if (typeof v !== "number" || !Number.isFinite(v)) {
        return sendJson(res, 400, { ok: false, error: `${key}: expected a number` });
      }
      prices[key] = clamp(v, lo, hi);
    }
    if (body.value.cached_factor != null) {
      const f = body.value.cached_factor;
      if (typeof f !== "number" || !Number.isFinite(f)) {
        return sendJson(res, 400, { ok: false, error: "cached_factor: expected a number" });
      }
      prices.price_cached_usd = Math.round(prices.price_in_usd * clamp(f, 0, 1) * 1e6) / 1e6;
    }
    if (body.value.label != null) prices.label = String(body.value.label).slice(0, 48);
    return sendJson(res, 200, { ...prices });
  }
  if (p === "/api/stats/reset" && method === "POST") {
    const ctype = String(req.headers["content-type"] ?? "").split(";")[0].trim().toLowerCase();
    if (ctype !== "application/json") {
      return sendJson(res, 415, { ok: false, error: "Content-Type: application/json required" });
    }
    const body = await readJsonBody(req);
    if (!body.ok || body.value === null || typeof body.value !== "object" || Array.isArray(body.value)) {
      return sendJson(res, 400, { ok: false, error: body.ok ? "expected an object {...}" : body.error });
    }
    const model = body.value.model;
    if (model != null && typeof model !== "string") {
      return sendJson(res, 400, { ok: false, error: "model must be a string" });
    }
    if (model == null) {
      resetAll = true;
      resetModels.clear();
    } else {
      resetModels.add(model);
    }
    return sendJson(res, 200, {
      ok: true,
      model: model ?? null,
      deleted: { requests: model == null ? 42 : 7, energy_rows: model == null ? 12 : 0 },
    });
  }

  if (p === "/api/power" && method === "POST") {
    if ((process.env.MOCK_POWER_ENABLED ?? "1") !== "1") {
      return sendJson(res, 403, { ok: false, error: "power actions disabled (RIG_WEB_POWER_ENABLED=0)" });
    }
    const body = await readJsonBody(req);
    if (!body.ok || body.value === null || typeof body.value !== "object") {
      return sendJson(res, 400, { ok: false, error: "body is not JSON" });
    }
    const action = body.value.action;
    if (action !== "reboot" && action !== "shutdown") {
      return sendJson(res, 400, { ok: false, error: `unknown action: ${action}` });
    }
    return sendJson(res, 200, { ok: true, fake: true, action, delay_s: 1 });
  }

  if (p === "/api/comfy/status" && method === "GET") {
    return sendJson(res, 200, buildComfyStatus());
  }
  if (p === "/api/comfy/action" && method === "POST") {
    const body = await readJsonBody(req);
    const action = body.ok ? body.value?.action : null;
    if (!["start", "stop", "restart"].includes(action)) {
      return sendJson(res, 400, { ok: false, error: "start|stop|restart" });
    }
    if (!comfy.installed) return sendJson(res, 404, { ok: false, error: "ComfyUI not installed" });
    if (action === "start") {
      comfy.active = true;
      comfy.state = "active";
      comfy.since = Date.now() / 1000;
    } else if (action === "stop") {
      comfy.active = false;
      comfy.state = "inactive";
    } else {
      comfy.active = true;
      comfy.state = "active";
      comfy.since = Date.now() / 1000;
      comfy.restarts++;
    }
    return sendJson(res, 200, { ok: true, state: comfy.state });
  }
  if (p === "/api/comfy/device" && method === "POST") {
    const body = await readJsonBody(req);
    const devices = body.ok ? body.value?.devices : null;
    const def = body.ok ? body.value?.default ?? null : null;
    if (!Array.isArray(devices) || devices.length === 0 ||
        devices.some((d) => !Number.isInteger(d) || d < 0 || d > 15) ||
        new Set(devices).size !== devices.length) {
      return sendJson(res, 400, { ok: false, error: "gpus: at least one, indexes 0 … 15 without repeats" });
    }
    if (def != null && !devices.includes(def)) {
      return sendJson(res, 400, { ok: false, error: "the default card must be among the selected ones" });
    }
    if (!comfy.installed) return sendJson(res, 404, { ok: false, error: "ComfyUI not installed" });
    comfy.devices_cfg = [...devices];
    comfy.default_device = def;
    comfy.active = true;
    comfy.state = "active";
    comfy.since = Date.now() / 1000;
    comfy.restarts++;
    return sendJson(res, 200, { ok: true, devices, default: def });
  }
  // stage-window reset stub: enough for the visual check not to 404 (the
  // mock keeps its demo stage_times either way)
  if (p === "/api/comfy/stages/reset" && method === "POST") {
    await readJsonBody(req);
    return sendJson(res, 200, { ok: true, removed: 0 });
  }

  // VPN stub: no wg-quick config in a mock environment — the toggle stays
  // hidden (configured=false), as on a rig without WireGuard
  if (p === "/api/vpn/status" && method === "GET") {
    return sendJson(res, 200, {
      configured: false,
      iface: "wg0",
      up: false,
      handshake_age_s: null,
      rx_mib: null,
      tx_mib: null,
      endpoint: null,
    });
  }

  // the RIG_WEB_* section (server/settings_api.py contract): GET the spec
  // rows with resolved values, PUT validates like the real backend (400
  // bodies name the key), saves to the overlay stand-in and echoes
  // applied/restart_required. Values are strings end to end.
  if (p === "/api/settings" && method === "GET") {
    return sendJson(res, 200, buildAppSettings());
  }
  if (p === "/api/settings" && method === "PUT") {
    const ctype = String(req.headers["content-type"] ?? "").split(";")[0].trim().toLowerCase();
    if (ctype !== "application/json") {
      return sendJson(res, 415, { ok: false, error: "Content-Type: application/json required" });
    }
    const body = await readJsonBody(req);
    if (!body.ok) {
      return sendJson(res, 400, { ok: false, error: body.error });
    }
    const values = body.value?.values;
    if (values === null || typeof values !== "object" || Array.isArray(values)) {
      return sendJson(res, 400, { ok: false, error: "values: expected an object of strings" });
    }
    // all-or-nothing: the first invalid entry answers 400, nothing is saved
    const coerced = new Map();
    for (const [key, raw] of Object.entries(values)) {
      const spec = APP_SPEC_BY_KEY.get(key);
      if (spec === undefined) {
        return sendJson(res, 400, { ok: false, error: `unknown setting: ${key}` });
      }
      if (!spec.editable) {
        // the locked reason repeats verbatim, like the real backend
        return sendJson(res, 400, { ok: false, error: `${key}: ${spec.locked_reason}` });
      }
      const error = appValidateSetting(spec, raw);
      if (error) return sendJson(res, 400, { ok: false, error });
      coerced.set(key, String(raw));
    }
    // the cross-key ring guard (config.history_points_error): the effective
    // HISTORY_SEC/TICK_SEC pair keeps the buffer size finite and bounded
    if (coerced.has("RIG_WEB_TICK_SEC") || coerced.has("RIG_WEB_HISTORY_SEC")) {
      const effective = (key) => {
        if (coerced.has(key)) return Number(coerced.get(key));
        return Number(appSettingValue(APP_SPEC_BY_KEY.get(key)).value);
      };
      const points = effective("RIG_WEB_HISTORY_SEC") / effective("RIG_WEB_TICK_SEC");
      if (!Number.isFinite(points) || points > 1_000_000) {
        return sendJson(res, 400, {
          ok: false,
          error: `RIG_WEB_HISTORY_SEC/RIG_WEB_TICK_SEC: too many history points (${points})`,
        });
      }
    }
    if (coerced.size === 0) {
      // an empty values object is a no-op, like the real backend
      return sendJson(res, 200, { ok: true, applied: [], restart_required: [] });
    }
    const applied = [];
    const restartRequired = [];
    for (const [key, value] of coerced) {
      appSaved.set(key, value);
      if (APP_SPEC_BY_KEY.get(key).apply === "runtime") applied.push(key);
      else restartRequired.push(key);
    }
    console.log(`[mock] settings update: applied=${JSON.stringify(applied)} restart_required=${JSON.stringify(restartRequired)}`);
    return sendJson(res, 200, { ok: true, applied, restart_required: restartRequired });
  }

  if (p === "/api/term/sessions" && method === "GET") {
    if ((process.env.MOCK_TERM_ENABLED ?? "1") !== "1") {
      return sendJson(res, 403, { ok: false, error: "terminal disabled (RIG_WEB_TERM_ENABLED=0)" });
    }
    return sendJson(res, 200, { sessions: [...termSessions.values()].map((s) => ({ id: s.id, alive: s.alive })) });
  }
  if (p === "/api/term/sessions" && method === "POST") {
    if ((process.env.MOCK_TERM_ENABLED ?? "1") !== "1") {
      return sendJson(res, 403, { ok: false, error: "terminal disabled (RIG_WEB_TERM_ENABLED=0)" });
    }
    return sendJson(res, 200, { ok: true, id: createTermSession() });
  }
  const termAct = p.match(/^\/api\/term\/sessions\/(\d+)\/(kill|restart)$/);
  if (termAct && method === "POST") {
    if ((process.env.MOCK_TERM_ENABLED ?? "1") !== "1") {
      return sendJson(res, 403, { ok: false, error: "terminal disabled (RIG_WEB_TERM_ENABLED=0)" });
    }
    const sid = Number(termAct[1]);
    if (!termSessions.has(sid)) {
      return sendJson(res, 404, { ok: false, error: `session ${sid} not found` });
    }
    termSessions.delete(sid);
    if (termAct[2] === "kill") return sendJson(res, 200, { ok: true });
    const id = createTermSession();
    return sendJson(res, 200, { ok: true, killed: sid, id });
  }

  const settings = p.match(/^\/api\/models\/([^/]+)\/settings$/);
  if (settings) {
    const id = decodeURIComponent(settings[1]);
    const current = modelSettings(id);
    if (!current) return sendJson(res, 404, { ok: false, error: "unknown model" });
    if (method === "GET") return sendJson(res, 200, current);
    if (method === "PUT") {
      const body = await readJsonBody(req);
      if (!body.ok || body.value === null || typeof body.value !== "object" || Array.isArray(body.value)) {
        return sendJson(res, 400, { ok: false, error: body.ok ? "expected an object {...}" : body.error });
      }
      const v = body.value;
      /* Partial patch: every knob is optional (the backend's ModelSettingsBody
         treats them the same way) — an absent field keeps its stored value, a
         present one is validated the backend way, where 0 means the engine
         default and must not be rejected as an empty field */
      const pick = (x) => (x === undefined || x === null ? undefined : Number(x));
      const context = pick(v.context);
      const parallel = pick(v.parallel);
      const prefill = pick(v.prefill);
      const reserve = pick(v.vram_reserve_mib);
      if (context !== undefined && (!Number.isInteger(context) || context < 0 || context > 4 * 1024 * 1024)) {
        return sendJson(res, 400, { ok: false, error: "context: 0 … 4 Mi (0 = engine default)" });
      }
      if (parallel !== undefined && (!Number.isInteger(parallel) || parallel < 0 || parallel > 256)) {
        return sendJson(res, 400, { ok: false, error: "parallel: 0 … 256" });
      }
      // the prefill-vs-context bound needs both fields: an omitted context is
      // bounded by the stored one, or a partial PUT could write prefill > context
      const effContext = context ?? current.context;
      if (prefill !== undefined && (!Number.isInteger(prefill) || prefill < 0 || prefill > effContext)) {
        return sendJson(res, 400, { ok: false, error: "prefill: 0 … context" });
      }
      if (reserve !== undefined && (!Number.isInteger(reserve) || reserve < 0 || reserve > 64 * 1024)) {
        return sendJson(res, 400, { ok: false, error: "vram_reserve_mib: 0 … 64 GiB" });
      }
      const over = { ...(settingsOverrides.get(id) ?? {}) };
      if (context !== undefined) over.context = context;
      if (parallel !== undefined) over.parallel = parallel;
      if (prefill !== undefined) over.prefill = prefill;
      if (reserve !== undefined) over.vram_reserve_mib = reserve;
      settingsOverrides.set(id, over);
      const m = MODELS.find((x) => x.id === id);
      if (m) {
        if (context !== undefined) m.context = context;
        if (parallel !== undefined) m.parallel = parallel;
      }
      broadcastModels();
      return sendJson(res, 200, { ok: true, id, config: current.config });
    }
  }

  const act = p.match(/^\/api\/models\/([^/]+)\/(start|stop|log)$/);
  if (act) {
    const id = decodeURIComponent(act[1]);
    const model = MODELS.find((m) => m.id === id);
    if (!model) return sendJson(res, 404, { ok: false, error: `unknown model: ${id}` });

    if (act[2] === "log" && method === "GET") return handleModelLog(res, id, url);

    if (act[2] === "start" && method === "POST") {
      // 409 semantics of server/strata.py start_model
      if (sim.pendingStart) {
        if (sim.pendingStart.id === id) {
          return sendJson(res, 409, { ok: false, error: "model is already loading" });
        }
        return sendJson(res, 409, { ok: false, error: `another model is loading: ${sim.pendingStart.id}` });
      }
      if (sim.engine.up && sim.engine.model_id === id) {
        return sendJson(res, 409, { ok: false, error: "already running" });
      }
      if (sim.engine.up) console.log(`[mock] ${sim.engine.model_id} stopped (the starter stops the old engine)`);
      logs.set(id, newLogEntry(id)); // a fresh log file: a new ident
      appendLog(id, `[mock] starting ${id}`);
      const startedAt = Date.now() / 1000;
      sim.pendingStart = { id, readyAt: startedAt + LOAD_SEC, startedAt };
      sim.engine = engineDown("loading");
      broadcastModels();
      console.log(`[mock] start ${id} (ready in ${LOAD_SEC}s)`);
      return sendJson(res, 202, { ok: true, fake: true });
    }

    if (act[2] === "stop" && method === "POST") {
      // stop during a load is the way to abort it: 200 and clear the guard
      if (sim.pendingStart) {
        if (sim.pendingStart.id !== id) {
          return sendJson(res, 409, { ok: false, error: `another model is loading: ${sim.pendingStart.id}` });
        }
        appendLog(id, "[mock] load aborted by stop");
        sim.pendingStart = null;
        sim.engine = engineDown("down");
        console.log(`[mock] stop ${id} during load`);
        broadcastModels();
        return sendJson(res, 200, { ok: true, fake: true });
      }
      if (!sim.engine.up || sim.engine.model_id !== id) {
        return sendJson(res, 409, { ok: false, error: "not running" });
      }
      sim.engine = engineDown("down");
      appendLog(id, "[mock] engine stopped");
      console.log(`[mock] stop ${id}`);
      broadcastModels();
      return sendJson(res, 200, { ok: true, fake: true });
    }
  }

  sendJson(res, 404, { ok: false, error: "not found" });
}

const server = createServer((req, res) => {
  handleRequest(req, res).catch((err) => {
    console.error("[mock] request failed", err);
    if (!res.headersSent) sendJson(res, 500, { ok: false, error: String(err) });
    else res.end();
  });
});

server.on("upgrade", (req, socket, head) => {
  if (!clientAllowed(req) || !hostAllowed(req) || !writeAllowed(req)) {
    socket.write("HTTP/1.1 403 Forbidden\r\n\r\n");
    socket.destroy();
    return;
  }
  let url;
  try {
    url = new URL(req.url ?? "/", `http://${req.headers.host ?? HOST}`);
  } catch {
    socket.destroy();
    return;
  }
  if (url.pathname === "/ws/log") return attachWs(req, socket, head, "log", url);
  if (url.pathname === "/ws/term") return attachWs(req, socket, head, "term", url);
  socket.write("HTTP/1.1 404 Not Found\r\n\r\n");
  socket.destroy();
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
  console.log(`[mock] HTTP: state/history/models/stats/prices/reset/power/comfy/term/model-settings/app-settings/log`);
  console.log(`[mock] SSE: snapshot + models; WS: /ws/log, /ws/term`);
  if (MOCK_AUTH_ON) {
    console.log(`[mock] AUTH stubs on: login/pair/logout/status/tokens + deny-by-default 401`);
    console.log(`[mock]   admin token: ${MOCK_ADMIN_TOKEN}  pair TTL: ${MOCK_PAIR_TTL_SEC}s  session days: ${MOCK_SESSION_DAYS}`);
    if (MOCK_TLS_ON) console.log(`[mock]   TLS stub on: /api/tls/ca serves the mock CA`);
  }
  if ((process.env.MOCK_SERVE_DIST ?? "0") === "1") {
    console.log(`[mock] serving the built frontend from ${DIST_DIR}`);
  }
  console.log(`[mock] point the vite dev proxy here:  VITE_PROXY_TARGET=http://${HOST}:${PORT} npm run dev`);
});