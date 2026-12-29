package io.llmhub.monitor.net;

import java.io.IOException;
import java.io.InputStream;

/**
 * The SSE client of GET /api/monitor/events (docs/API.md; plan §17.12
 * step 5): text/event-stream parsing, reconnect with the exponential
 * backoff + jitter of {@link Backoff}, and the re-seed callback — on
 * every (re)connect the listener re-reads the seed from
 * GET /api/monitor/history (§13.4).
 *
 * <p>The stream parser ({@link EventParser}) is pure JVM and fully tested
 * without a network; the run loop takes the stream opener as a seam
 * ({@link StreamOpener}) so the tests drive the reconnect path with fake
 * streams.</p>
 *
 * <p>Threading: {@link #start()} spawns one daemon thread that owns the
 * stream; all listener callbacks run on that thread. Malformed event
 * payloads are skipped (one bad event never kills the stream); the client
 * reconnects forever until {@link #stop()}.</p>
 */
public final class SseClient {

    /** Callbacks of the monitor events; all invoked on the client thread. */
    public interface Listener {
        void onPoint(SnapshotParser.Point point);

        void onStatus(SnapshotParser.StatusEvent event);

        void onToolcall(SnapshotParser.ToolcallEvent event);

        /** The stream (re)connected: re-read the seed from history (§13.4). */
        void onReseed();

        /** The client stopped for good; the last stream error, or null. */
        void onStopped(Throwable error);
    }

    /** Seam: opens GET /api/monitor/events and returns its body stream. */
    public interface StreamOpener {
        InputStream open() throws Exception;
    }

    /**
     * The text/event-stream frame parser (pure JVM, WHATWG SSE semantics):
     * lines end with LF, CRLF or CR (terminators split across chunk
     * boundaries are handled); a blank line dispatches; {@code event:}
     * sets the type; {@code data:} lines append with LF; {@code :} comment
     * lines (the 2 s heartbeat of docs/API.md) are ignored; unknown fields
     * are ignored; an empty data buffer never dispatches.
     *
     * <p>Line buffer cap: at most {@link #MAX_LINE_BYTES} bytes are
     * accumulated for one line. A line that exceeds the cap is discarded:
     * further bytes of that line are ignored until its terminator arrives,
     * the buffer is reset, and parsing continues normally with the next
     * line. This bounds memory against a peer streaming bytes without any
     * CR/LF (no unbounded growth, no OOM on a device).</p>
     */
    public static final class EventParser {

        /** Receives the dispatched events. */
        public interface Sink {
            void onEvent(String type, String data);
        }

        /** Maximum bytes kept for a single line; longer lines are discarded. */
        static final int MAX_LINE_BYTES = 256 * 1024;

        private final Sink sink;
        private final java.io.ByteArrayOutputStream lineBytes =
                new java.io.ByteArrayOutputStream();
        private final StringBuilder data = new StringBuilder();
        private String type = "";
        private boolean pendingCr;
        private boolean lineOverflow;

        public EventParser(Sink sink) {
            if (sink == null) {
                throw new IllegalArgumentException("sink must not be null");
            }
            this.sink = sink;
        }

        /**
         * Feed one chunk of the stream body. Lines are accumulated as
         * bytes and decoded as UTF-8 at the line boundary — splitting on
         * LF/CR bytes is safe because UTF-8 continuation bytes are never
         * below 0x80.
         *
         * <p>A line longer than {@link #MAX_LINE_BYTES} is dropped (its
         * remaining bytes are ignored up to the terminator); see the class
         * comment.</p>
         */
        public void feed(byte[] buf, int len) {
            for (int i = 0; i < len; i++) {
                byte b = buf[i];
                if (pendingCr) {
                    pendingCr = false;
                    if (b == '\n') {
                        continue; // the second half of a CRLF split
                    }
                }
                if (b == '\n' || b == '\r') {
                    if (lineOverflow) {
                        // Drop the oversized line; do not dispatch it.
                        lineOverflow = false;
                    } else {
                        processLine(new String(lineBytes.toByteArray(),
                                java.nio.charset.Charset.forName("UTF-8")));
                    }
                    lineBytes.reset();
                    if (b == '\r') {
                        pendingCr = true;
                    }
                } else if (lineOverflow) {
                    // Ignore the rest of the oversized line.
                } else if (lineBytes.size() < MAX_LINE_BYTES) {
                    lineBytes.write(b & 0xFF);
                } else {
                    lineOverflow = true;
                }
            }
        }

        /** Test hook: bytes currently buffered for the pending line. */
        int bufferedLineBytes() {
            return lineBytes.size();
        }

        private void processLine(String text) {
            if (text.isEmpty()) {
                dispatch();
                return;
            }
            if (text.charAt(0) == ':') {
                return; // comment — the heartbeat
            }
            int colon = text.indexOf(':');
            String field;
            String value;
            if (colon >= 0) {
                field = text.substring(0, colon);
                value = text.substring(colon + 1);
                if (value.startsWith(" ")) {
                    value = value.substring(1); // one optional leading space
                }
            } else {
                field = text;
                value = "";
            }
            if ("event".equals(field)) {
                type = value;
            } else if ("data".equals(field)) {
                data.append(value).append('\n');
            }
            // "id", "retry" and unknown fields: ignored (the monitor does
            // not use id/resume; docs/API.md sends heartbeats only).
        }

        private void dispatch() {
            if (data.length() == 0) {
                type = "";
                return;
            }
            String payload = data.toString();
            if (payload.endsWith("\n")) {
                payload = payload.substring(0, payload.length() - 1);
            }
            data.setLength(0);
            String eventType = type.isEmpty() ? "message" : type;
            type = "";
            sink.onEvent(eventType, payload);
        }
    }

    private final StreamOpener opener;
    private final Listener listener;
    private final Backoff backoff;
    private volatile boolean running;
    private volatile InputStream current;
    private Thread thread;

    public SseClient(StreamOpener opener, Listener listener) {
        this(opener, listener, new Backoff());
    }

    public SseClient(StreamOpener opener, Listener listener, Backoff backoff) {
        if (opener == null || listener == null || backoff == null) {
            throw new IllegalArgumentException("opener, listener and backoff must not be null");
        }
        this.opener = opener;
        this.listener = listener;
        this.backoff = backoff;
    }

    /** Start the client thread (idempotent while running). */
    public synchronized void start() {
        if (running) {
            return;
        }
        running = true;
        thread = new Thread(new Runnable() {
            @Override
            public void run() {
                runLoop();
            }
        }, "sse-monitor-events");
        thread.setDaemon(true);
        thread.start();
    }

    /** Stop the client; the current stream is closed, the loop exits. */
    public synchronized void stop() {
        running = false;
        InputStream in = current;
        if (in != null) {
            try {
                in.close();
            } catch (IOException ignored) {
                // Closing is best-effort; the loop treats it as a failure.
            }
        }
        Thread t = thread;
        if (t != null) {
            t.interrupt();
        }
    }

    public boolean isRunning() {
        return running;
    }

    private void runLoop() {
        Throwable lastError = null;
        while (running) {
            InputStream in = null;
            try {
                in = opener.open();
                current = in;
                // §13.4: on (re)connect the seed is re-read from history.
                listener.onReseed();
                // A successful connection proves liveness: restart the
                // backoff from the base delay.
                backoff.reset();
                EventParser parser = new EventParser(new EventParser.Sink() {
                    @Override
                    public void onEvent(String type, String dataJson) {
                        handleEvent(type, dataJson);
                    }
                });
                byte[] buf = new byte[4096];
                int n;
                while (running && (n = in.read(buf)) > 0) {
                    parser.feed(buf, n);
                }
                if (!running) {
                    break;
                }
                throw new IOException("SSE stream ended by the server");
            } catch (Throwable t) {
                if (!running) {
                    break;
                }
                lastError = t;
                try {
                    if (in != null) {
                        in.close();
                    }
                } catch (Throwable ignored) {
                    // best-effort
                }
                try {
                    Thread.sleep(backoff.nextDelayMs());
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            } finally {
                current = null;
            }
        }
        listener.onStopped(lastError);
    }

    /** Map one dispatched event onto the typed listener; unknown types ignored. */
    private void handleEvent(String type, String dataJson) {
        try {
            if ("point".equals(type)) {
                listener.onPoint(SnapshotParser.parsePoint(dataJson));
            } else if ("status".equals(type)) {
                listener.onStatus(SnapshotParser.parseStatus(dataJson));
            } else if ("toolcall".equals(type)) {
                listener.onToolcall(SnapshotParser.parseToolcall(dataJson));
            }
            // Unknown event types: ignored (forward compatibility).
        } catch (Exception e) {
            // A malformed event never kills the stream (docs/API.md is the
            // contract; a violation is skipped, not fatal).
        }
    }
}
