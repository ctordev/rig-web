package org.rigweb.kiosk.net;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.fail;

import org.junit.Test;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * K23 (user requests 2026-12-26: keep-alive + reconnect on drop): the
 * HTTP-level contracts of the kiosk poll GETs, pinned against a raw
 * socket server that counts accepted TCP connections. The seam is the
 * package-private {@link RigClient#httpGet(String, int)} (the same
 * off-device pattern as {@link RigClientTest}): a plain http:// origin
 * keeps the test off TLS while driving the exact HttpURLConnection
 * pooling/retry path the poll loop runs on the device.
 *
 * <p>What is pinned here is the CLIENT contract: a fully consumed
 * response is handed back to the platform pool (no disconnect), so the
 * next GET reuses the same connection instead of paying a fresh
 * TCP+TLS handshake every poll tick; and a GET whose attempt dies with
 * IOException is retried EXACTLY ONCE on a fresh connection (GET is
 * idempotent, the replay is safe), with a second failure propagating
 * like today. The pooling machinery itself belongs to the platform —
 * the JDK keep-alive cache in these tests, the platform implementation
 * on the API 19 tablet — and both expose the same contract.
 *
 * <p>Why these failure injections: the JDK retries internally a
 * connection that is dropped SILENTLY or with RST before any answer
 * (one extra accept hides behind a single client call — measured
 * 2026-12-26), so those never reach the client code. A chunked
 * response cut mid-body instead reaches {@code readStream} as an
 * IOException with exactly one connection behind it — the honest
 * stand-in for a transfer that dies after the response started, the
 * realistic rig drop on a keep-alive connection.
 */
public class RigClientKeepAliveTest {

    private static final int MAX_CHARS = 1024 * 1024;
    private static final String BODY = "{\"ok\": true}";
    /** Idle bound of the test server: a forgotten connection dies on
     *  its own instead of hanging the suite. */
    private static final int SERVE_IDLE_TIMEOUT_MS = 5000;

    // ------------------------------------------------------------- fixture

    /** The scripted per-request behaviour of the test server. */
    private interface Answer {
        /** Writes the answer for one request and returns whether the
         *  connection survives for the next request (false = the
         *  scripted drop closes it). */
        boolean respond(OutputStream out) throws IOException;
    }

    /** The full 200 answer with Content-Length: the body transits
     *  completely, so a client that reads it fully and closes the
     *  stream hands the connection back to its pool. */
    private static void writeFull(OutputStream out) throws IOException {
        byte[] body = BODY.getBytes("UTF-8");
        out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n"
                + "Content-Length: " + body.length + "\r\n\r\n")
                .getBytes("UTF-8"));
        out.write(body);
        out.flush();
    }

    /** Chunked headers plus ONE complete chunk, then nothing: the
     *  socket dies mid-body and the client hits an unexpected end of
     *  stream while reading — a mid-transfer drop after a 200. */
    private static void writeDrop(OutputStream out) throws IOException {
        out.write(("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n"
                + "5\r\nhello\r\n").getBytes("UTF-8"));
        out.flush();
    }

    /** Answers every request with the full body and keeps the
     *  connection alive (the keep-alive pin). */
    private static final class ServeFull implements Answer {
        @Override
        public boolean respond(OutputStream out) throws IOException {
            writeFull(out);
            return true;
        }
    }

    /** Answers the first {@code drops} requests with a mid-body drop
     *  and every later request with the full body (the reconnect pin). */
    private static final class DropThenServe implements Answer {
        private final AtomicInteger served = new AtomicInteger();
        private final int drops;

        DropThenServe(int drops) {
            this.drops = drops;
        }

        @Override
        public boolean respond(OutputStream out) throws IOException {
            if (served.incrementAndGet() <= drops) {
                writeDrop(out);
                return false; // the connection dies mid-body
            }
            writeFull(out);
            return true;
        }
    }

    /** A minimal HTTP/1.1 server on an ephemeral port: per accepted
     *  connection it serves scripted answers until the peer drops, and
     *  it counts every accepted connection and every request — the two
     *  numbers the K23 pins are about. A raw ServerSocket instead of
     *  com.sun.net.httpserver because the pins need to COUNT accepted
     *  TCP connections and cut responses mid-body; the HttpServer API
     *  exposes neither. */
    private static final class CountingServer {
        final ServerSocket ss;
        final AtomicInteger accepts = new AtomicInteger();
        final AtomicInteger requests = new AtomicInteger();
        private final Answer answer;
        private volatile Socket current;
        private Thread thread;

        CountingServer(Answer answer) throws IOException {
            this.answer = answer;
            this.ss = new ServerSocket(0);
        }

        void start() {
            thread = new Thread(new Runnable() {
                @Override
                public void run() {
                    acceptLoop();
                }
            }, "k23-test-server");
            thread.setDaemon(true);
            thread.start();
        }

        void stop() throws IOException {
            Socket s = current;
            if (s != null) {
                try {
                    s.close(); // unblock the serve loop at once
                } catch (IOException ignored) {
                    // already gone
                }
            }
            ss.close();
        }

        String url(String path) {
            return "http://127.0.0.1:" + ss.getLocalPort() + path;
        }

        private void acceptLoop() {
            while (!ss.isClosed()) {
                Socket s;
                try {
                    s = ss.accept();
                } catch (IOException closed) {
                    return; // stop() closed the listening socket
                }
                accepts.incrementAndGet();
                current = s;
                serve(s);
            }
        }

        private void serve(Socket s) {
            try {
                s.setSoTimeout(SERVE_IDLE_TIMEOUT_MS);
                BufferedReader r = new BufferedReader(
                        new InputStreamReader(s.getInputStream(), "UTF-8"));
                OutputStream out = s.getOutputStream();
                String line;
                while ((line = r.readLine()) != null) {
                    if (line.length() == 0) {
                        continue; // stray blank line: not a request
                    }
                    requests.incrementAndGet();
                    while ((line = r.readLine()) != null
                            && line.length() > 0) {
                        // the request head ends at the blank line;
                        // a poll GET carries no body
                    }
                    if (!answer.respond(out)) {
                        return; // scripted drop: the connection ends
                    }
                }
            } catch (IOException peerGone) {
                // the client dropped the connection or the idle
                // timeout hit: nothing to do but close it
            } finally {
                try {
                    s.close();
                } catch (IOException ignored) {
                    // nothing left to clean up
                }
            }
        }
    }

    // ---------------------------------------------------------------- pins

    /** K23 keep-alive: two consecutive poll GETs must ride ONE TCP
     *  connection — the first response is pooled (fully read, stream
     *  closed, no disconnect) and the second reuses it instead of
     *  paying a fresh handshake. Re-adding disconnect() to httpGet
     *  makes the server see a second accept and fails this pin. */
    @Test
    public void consecutiveGetsReuseOneConnection() throws Exception {
        CountingServer server = new CountingServer(new ServeFull());
        server.start();
        try {
            String url = server.url("/api/kiosk/state");
            RigClient.HttpResult r1 = RigClient.httpGet(url, MAX_CHARS);
            RigClient.HttpResult r2 = RigClient.httpGet(url, MAX_CHARS);
            assertEquals(200, r1.code);
            assertEquals(BODY, r1.body);
            assertEquals(200, r2.code);
            assertEquals(BODY, r2.body);
            assertEquals("the second GET must reuse the pooled connection",
                    1, server.accepts.get());
            assertEquals(2, server.requests.get());
        } finally {
            server.stop();
        }
    }

    /** K23 reconnect: a GET whose first attempt dies mid-transfer with
     *  IOException is retried EXACTLY ONCE inside the same request, on
     *  a fresh connection (the failed socket is discarded by the
     *  platform), and the retry's answer is the result. */
    @Test
    public void aDroppedGetIsRetriedOnceOnAFreshConnection() throws Exception {
        CountingServer server = new CountingServer(new DropThenServe(1));
        server.start();
        try {
            RigClient.HttpResult r = RigClient.httpGet(
                    server.url("/api/kiosk/state"), MAX_CHARS);
            assertEquals("the retry must answer the dropped request",
                    200, r.code);
            assertEquals(BODY, r.body);
            assertEquals("the dropped connection plus the retry",
                    2, server.accepts.get());
            assertEquals(2, server.requests.get());
        } finally {
            server.stop();
        }
    }

    /** K23 reconnect bound: when the retry ALSO fails, the exception
     *  propagates like today (the poll loop shows the connection-error
     *  state) — after exactly one retry, never a loop. */
    @Test
    public void aSecondDropPropagatesAfterExactlyOneRetry() throws Exception {
        CountingServer server = new CountingServer(new DropThenServe(2));
        server.start();
        try {
            try {
                RigClient.httpGet(server.url("/api/kiosk/state"), MAX_CHARS);
                fail("a second drop must propagate like today");
            } catch (IOException expected) {
                // the poll loop turns it into the connection-error
                // state and retries on the next tick
            }
            assertEquals("the drop plus exactly one retry, no more",
                    2, server.accepts.get());
        } finally {
            server.stop();
        }
    }
}
