// FE-5: SseChannel transport tests in node:test. The module under test is
// bundled with esbuild — a declared devDependency at the exact version Vite
// already installs (it was an undeclared transitive dep before).
import test, { after } from "node:test";
import assert from "node:assert/strict";
import { existsSync } from "node:fs";
import { mkdtemp, rm } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";
import { build } from "esbuild";

const tempBase = existsSync("/tmp/opencode") ? "/tmp/opencode" : tmpdir();
const tempDir = await mkdtemp(join(tempBase, "rig-web-sse-"));
const bundle = join(tempDir, "sse.mjs");
await build({
  entryPoints: [fileURLToPath(new URL("../src/sse.ts", import.meta.url))],
  outfile: bundle,
  bundle: true,
  format: "esm",
  platform: "node",
  target: "node18",
  logLevel: "silent",
});
const { subscribeSse, MIN_LIVE_MS, SILENCE_MS } = await import(pathToFileURL(bundle).href);

after(async () => {
  await rm(tempDir, { recursive: true, force: true });
});

class MockEventSource {
  static instances = [];

  constructor(url) {
    this.url = url;
    this.listeners = new Map();
    this.onopen = null;
    this.onerror = null;
    this.onmessage = null;
    this.closed = false;
    MockEventSource.instances.push(this);
  }

  addEventListener(name, fn) {
    const set = this.listeners.get(name) ?? new Set();
    set.add(fn);
    this.listeners.set(name, set);
  }

  removeEventListener(name, fn) {
    this.listeners.get(name)?.delete(fn);
  }

  close() {
    this.closed = true;
  }

  open() {
    this.onopen?.({ type: "open" });
  }

  fail() {
    this.onerror?.({ type: "error" });
  }

  emit(name, data) {
    const event = { data: JSON.stringify(data) };
    if (name === "") {
      this.onmessage?.(event);
      return;
    }
    for (const fn of this.listeners.get(name) ?? []) fn(event);
  }
}

/** deterministic timers: SseChannel only needs timeout/interval/clear */
function fakeWindow() {
  let now = 1_000_000;
  let nextId = 1;
  const timers = new Map();
  const api = {
    setTimeout(fn, ms = 0) {
      const id = nextId++;
      timers.set(id, { id, at: now + Math.max(0, Number(ms) || 0), fn });
      return id;
    },
    clearTimeout(id) {
      timers.delete(id);
    },
    setInterval(fn, ms = 0) {
      const id = nextId++;
      timers.set(id, { id, at: now + Math.max(0, Number(ms) || 0), fn, every: Math.max(1, Number(ms) || 1) });
      return id;
    },
    clearInterval(id) {
      timers.delete(id);
    },
    get now() {
      return now;
    },
    nextDelay() {
      // reconnect backoff only: watchdog intervals are not retries
      const next = [...timers.values()]
        .filter((timer) => timer.every === undefined)
        .sort((a, b) => a.at - b.at)[0];
      return next ? next.at - now : null;
    },
    tick(ms) {
      const target = now + ms;
      for (;;) {
        const due = [...timers.values()]
          .filter((timer) => timer.at <= target)
          .sort((a, b) => a.at - b.at)[0];
        if (!due) break;
        now = due.at;
        timers.delete(due.id);
        due.fn();
        if (due.every !== undefined) {
          timers.set(due.id, { ...due, at: now + due.every });
        }
      }
      now = target;
    },
  };
  globalThis.window = api;
  return api;
}

function installGlobals(t) {
  const clock = fakeWindow();
  const previous = {
    window: globalThis.window,
    EventSource: globalThis.EventSource,
    random: Math.random,
    now: Date.now,
    hadWindow: Object.prototype.hasOwnProperty.call(globalThis, "window"),
    hadEventSource: Object.prototype.hasOwnProperty.call(globalThis, "EventSource"),
  };
  MockEventSource.instances = [];
  globalThis.EventSource = MockEventSource;
  Math.random = () => 0;
  Date.now = () => clock.now;
  t.after(() => {
    if (previous.hadWindow) globalThis.window = previous.window;
    else delete globalThis.window;
    if (previous.hadEventSource) globalThis.EventSource = previous.EventSource;
    else delete globalThis.EventSource;
    Math.random = previous.random;
    Date.now = previous.now;
  });
  return clock;
}

function subscriber(event, onFrame) {
  return {
    event,
    reconnectMs: 1000,
    onFrame,
    onOpen: () => {},
    onStatus: () => {},
  };
}

test("two subscribers with different events share one socket and both receive frames", (t) => {
  installGlobals(t);
  const snapshots = [];
  const models = [];
  const a = subscribeSse("/api/events?test=fanout", subscriber("snapshot", (d) => snapshots.push(d)));
  assert.equal(MockEventSource.instances.length, 1);
  const b = subscribeSse("/api/events?test=fanout", subscriber("models", (d) => models.push(d)));
  t.after(() => {
    a.stop();
    b.stop();
  });

  // add() must syncListeners() on the existing socket, not reconnect
  assert.equal(MockEventSource.instances.length, 1);
  const es = MockEventSource.instances[0];
  es.open();
  assert.equal(a.connected, false); // snapshot taken before onopen
  es.emit("snapshot", { ts: 1 });
  es.emit("models", { current: "m" });

  assert.deepEqual(snapshots, [{ ts: 1 }]);
  assert.deepEqual(models, [{ current: "m" }]);
  assert.equal(es.closed, false);
});

test("backoff grows 1 -> 2 -> 4 when sockets fail before onopen", (t) => {
  const clock = installGlobals(t);
  const sub = subscribeSse("/api/events?test=backoff", subscriber("snapshot", () => {}));
  t.after(() => sub.stop());

  assert.equal(MockEventSource.instances.length, 1);
  MockEventSource.instances[0].fail();
  assert.equal(clock.nextDelay(), 1000);

  clock.tick(1000);
  assert.equal(MockEventSource.instances.length, 2);
  MockEventSource.instances[1].fail();
  assert.equal(clock.nextDelay(), 2000);

  clock.tick(2000);
  assert.equal(MockEventSource.instances.length, 3);
  MockEventSource.instances[2].fail();
  assert.equal(clock.nextDelay(), 4000);
});

test("a short-lived open does not reset backoff; a lived connection does", (t) => {
  const clock = installGlobals(t);
  const sub = subscribeSse("/api/events?test=lived", subscriber("snapshot", () => {}));
  t.after(() => sub.stop());

  MockEventSource.instances[0].fail();
  assert.equal(clock.nextDelay(), 1000);
  clock.tick(1000);

  const shortLived = MockEventSource.instances[1];
  shortLived.open();
  shortLived.fail(); // age 0: still the previous retry level
  assert.equal(clock.nextDelay(), 2000);
  clock.tick(2000);

  const lived = MockEventSource.instances[2];
  lived.open();
  clock.tick(MIN_LIVE_MS);
  lived.fail();
  assert.equal(clock.nextDelay(), 1000);
});

test("a stale socket's queued listener cannot deliver after reconnect", (t) => {
  const clock = installGlobals(t);
  const frames = [];
  const sub = subscribeSse("/api/events?test=stale", subscriber("snapshot", (d) => frames.push(d)));
  t.after(() => sub.stop());

  const first = MockEventSource.instances[0];
  first.open();
  first.fail();
  clock.tick(1000);
  const second = MockEventSource.instances[1];
  second.open();

  // closeSocket removed the named listeners from the dead socket, and the
  // generation guard rejects anything it had already queued.
  first.emit("snapshot", { stale: true });
  second.emit("snapshot", { live: true });
  assert.deepEqual(frames, [{ live: true }]);
});

test("the silence watchdog drops a half-open socket", (t) => {
  const clock = installGlobals(t);
  const sub = subscribeSse("/api/events?test=watchdog", subscriber("snapshot", () => {}));
  t.after(() => sub.stop());

  const first = MockEventSource.instances[0];
  first.open();
  assert.equal(MockEventSource.instances.length, 1);
  clock.tick(SILENCE_MS + 5000); // watchdog passes with no frames
  assert.equal(first.closed, true);
  clock.tick(1000); // reconnect backoff
  assert.equal(MockEventSource.instances.length, 2);
});
