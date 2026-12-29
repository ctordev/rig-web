// sse.js — the SSE client of the web UI (plan §10.5, §12.1). Manual
// reconnect with exponential backoff and a silence watchdog: the
// heartbeat is an SSE comment, which EventSource consumes without
// dispatching, so the client watches the named events instead — the
// ring sampler emits a point every ~2 s unconditionally, therefore a
// silence longer than WATCHDOG_SILENCE_MS means the link is broken.
// On every (re)connect the onOpen callback fires so the page re-seeds
// its history from GET /api/history (B.17).

window.SSE = (function () {
  "use strict";

  var WATCHDOG_SILENCE_MS = 15000; // no named event for this long: reconnect
  var BACKOFF_BASE_MS = 1000; // first reconnect delay
  var BACKOFF_CAP_MS = 10000; // delay cap
  var JITTER_MS = 500; // 0–500 ms random jitter

  // connect(url, opts) opens the stream. opts:
  //   events:   array of event names to listen for (default point/status/toolcall)
  //   onEvent:  function(name, data) per named event
  //   onOpen:   function() on every successful (re)open — re-seed here
  //   onState:  function(state) state changes: connecting/live/
  //             reconnecting/closed
  // Returns {close()}.
  function connect(url, opts) {
    opts = opts || {};
    var names = opts.events || ["point", "status", "toolcall"];
    var es = null;
    var closed = false;
    var attempts = 0;
    var watchdogTimer = 0;
    var reconnectTimer = 0;

    function setState(state) {
      if (opts.onState) opts.onState(state);
    }

    function armWatchdog() {
      clearTimeout(watchdogTimer);
      watchdogTimer = setTimeout(function () {
        if (closed) return;
        // Silence longer than the ring period: the connection is dead
        // even though the browser may still consider it open.
        hardClose();
        scheduleReconnect();
      }, WATCHDOG_SILENCE_MS);
    }

    function hardClose() {
      clearTimeout(watchdogTimer);
      if (es) {
        es.close();
        es = null;
      }
    }

    function scheduleReconnect() {
      if (closed) return;
      setState("reconnecting");
      var delay = Math.min(BACKOFF_CAP_MS, BACKOFF_BASE_MS * Math.pow(2, attempts));
      attempts++;
      delay += Math.floor(Math.random() * (JITTER_MS + 1));
      reconnectTimer = setTimeout(open, delay);
    }

    function open() {
      if (closed) return;
      setState("connecting");
      es = new EventSource(url);
      es.onopen = function () {
        attempts = 0;
        armWatchdog();
        setState("live");
        if (opts.onOpen) opts.onOpen(); // re-seed the history (B.17)
      };
      es.onerror = function () {
        // The browser fires error both on a dropped stream and on a
        // closed one; always reconnect manually with backoff.
        hardClose();
        if (!closed) scheduleReconnect();
      };
      for (var i = 0; i < names.length; i++) {
        (function (name) {
          es.addEventListener(name, function (ev) {
            armWatchdog();
            var data = null;
            try {
              data = JSON.parse(ev.data);
            } catch (e) {
              return; // malformed frame: ignore, the watchdog guards
            }
            if (opts.onEvent) opts.onEvent(name, data);
          });
        })(names[i]);
      }
    }

    open();

    return {
      close: function () {
        closed = true;
        clearTimeout(reconnectTimer);
        hardClose();
        setState("closed");
      }
    };
  }

  return {
    connect: connect,
    WATCHDOG_SILENCE_MS: WATCHDOG_SILENCE_MS
  };
})();
