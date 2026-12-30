// SSE client contract tests (plan §10.5, §12.1, §12.2 «Transport», ported
// from the vanilla sse.js): the state machine, the exponential backoff with
// its cap and jitter, the silence watchdog, the B.17 re-seed on every
// (re)open and the malformed-frame skip.
import test from "node:test";
import assert from "node:assert/strict";
import { loadTs } from "./helpers.mjs";

const { mod, cleanup } = await loadTs("../src/sse.ts");
test.after(cleanup);
const { connect, WATCHDOG_SILENCE_MS, BACKOFF_CAP_MS } = mod;

class MockEventSource {
  static instances = [];

  constructor(url) {
    this.url = url;
    this.listeners = new Map();
    this.onopen = null;
    this.onerror = null;
    this.closed = false;
    MockEventSource.instances.push(this);
  }

  addEventListener(name, fn) {
    const set = this.listeners.get(name) ?? new Set();
    set.add(fn);
    this.listeners.set(name, set);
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
    this.emitRaw(name, JSON.stringify(data));
  }

  emitRaw(name, raw) {
    const event = { data: raw };
    for (const fn of this.listeners.get(name) ?? []) fn(event);
  }
}

/** deterministic clock: the module only uses setTimeout/clearTimeout */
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
    pending: () => timers.size,
    nextDelay() {
      const next = [...timers.values()].sort((a, b) => a.at - b.at)[0];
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
    hadWindow: Object.prototype.hasOwnProperty.call(globalThis, "window"),
    hadEventSource: Object.prototype.hasOwnProperty.call(globalThis, "EventSource"),
  };
  MockEventSource.instances = [];
  globalThis.EventSource = MockEventSource;
  // zero jitter: the backoff assertions read the pure exponential part
  Math.random = () => 0;
  t.after(() => {
    if (previous.hadWindow) globalThis.window = previous.window;
    else delete globalThis.window;
    if (previous.hadEventSource) globalThis.EventSource = previous.EventSource;
    else delete globalThis.EventSource;
    Math.random = previous.random;
  });
  return clock;
}

function harness(t, opts = {}) {
  const clock = installGlobals(t);
  const states = [];
  const events = [];
  let opens = 0;
  const conn = connect("/api/events", {
    onState: (s) => states.push(s),
    onEvent: (name, data) => events.push({ name, data }),
    onOpen: () => {
      opens++;
      opts.onOpen?.();
    },
  });
  t.after(() => conn.close());
  return { clock, states, events, opens: () => opens, conn };
}

test("connect opens once: connecting, then live + the re-seed on open", (t) => {
  const h = harness(t);
  assert.equal(MockEventSource.instances.length, 1);
  assert.equal(MockEventSource.instances[0].url, "/api/events");
  assert.equal(h.states.at(-1), "connecting");

  MockEventSource.instances[0].open();
  assert.equal(h.states.at(-1), "live");
  assert.equal(h.opens(), 1); // B.17: the history re-seed rides on open
});

test("named events deliver parsed frames; malformed frames are skipped", (t) => {
  const h = harness(t);
  const es = MockEventSource.instances[0];
  es.open();

  es.emit("point", { ts: 5, models: [] });
  es.emit("status", { ts: 6 });
  es.emitRaw("point", "{oops"); // malformed: the watchdog guards, no throw
  es.emitRaw("toolcall", "not json");

  assert.deepEqual(h.events, [
    { name: "point", data: { ts: 5, models: [] } },
    { name: "status", data: { ts: 6 } },
  ]);
});

test("the backoff grows 1 -> 2 -> 4 s while sockets fail before onopen", (t) => {
  const h = harness(t);
  MockEventSource.instances[0].fail();
  assert.equal(h.states.at(-1), "reconnecting");
  assert.equal(h.clock.nextDelay(), 1000);

  h.clock.tick(1000);
  assert.equal(MockEventSource.instances.length, 2);
  MockEventSource.instances[1].fail();
  assert.equal(h.clock.nextDelay(), 2000);

  h.clock.tick(2000);
  assert.equal(MockEventSource.instances.length, 3);
  MockEventSource.instances[2].fail();
  assert.equal(h.clock.nextDelay(), 4000);
});

test("the backoff caps at 10 s", (t) => {
  const h = harness(t);
  // fail repeatedly without ever opening: 1, 2, 4, 8, 10, 10 …
  const delays = [];
  MockEventSource.instances[0].fail(); // schedules the first reconnect
  for (let i = 0; i < 6; i++) {
    delays.push(h.clock.nextDelay());
    h.clock.tick(delays[i]);
    MockEventSource.instances.at(-1).fail();
  }
  assert.deepEqual(delays, [1000, 2000, 4000, 8000, BACKOFF_CAP_MS, BACKOFF_CAP_MS]);
});

test("a successful open resets the backoff (B.17 re-seed on every open)", (t) => {
  const h = harness(t);
  MockEventSource.instances[0].fail();
  assert.equal(h.clock.nextDelay(), 1000);
  h.clock.tick(1000);

  const second = MockEventSource.instances[1];
  second.open();
  assert.equal(h.opens(), 1); // the re-seed rides on EVERY (re)connect
  assert.equal(h.states.at(-1), "live");

  second.fail();
  assert.equal(h.clock.nextDelay(), 1000); // attempts reset on open

  h.clock.tick(1000);
  MockEventSource.instances[2].open();
  assert.equal(h.opens(), 2);
});

test("the watchdog drops a silent socket after 15 s and reconnects", (t) => {
  const h = harness(t);
  const first = MockEventSource.instances[0];
  first.open();
  assert.equal(first.closed, false);

  // exactly the watchdog deadline: it fires, the reconnect is only armed
  h.clock.tick(WATCHDOG_SILENCE_MS);
  assert.equal(first.closed, true);
  assert.equal(h.states.at(-1), "reconnecting");
  assert.equal(h.clock.nextDelay(), 1000);

  h.clock.tick(1000);
  assert.equal(MockEventSource.instances.length, 2);
  assert.equal(h.states.at(-1), "connecting");
});

test("a named event re-arms the watchdog (heartbeats alone do not)", (t) => {
  const h = harness(t);
  const es = MockEventSource.instances[0];
  es.open();

  h.clock.tick(14_000);
  es.emit("point", { ts: 1 }); // a real frame re-arms the 15 s watchdog
  h.clock.tick(14_000); // 28 s since open, 14 s since the frame: alive
  assert.equal(es.closed, false);

  h.clock.tick(1_000); // 15 s since the frame: the watchdog fires
  assert.equal(es.closed, true);
  assert.equal(h.states.at(-1), "reconnecting");
});

test("close() stops the socket, the timers and reports closed", (t) => {
  const h = harness(t);
  const es = MockEventSource.instances[0];
  es.open();
  h.conn.close();
  assert.equal(es.closed, true);
  assert.equal(h.states.at(-1), "closed");
  assert.equal(h.clock.pending(), 0); // no watchdog/reconnect left behind
  assert.equal(h.clock.nextDelay(), null);
});
