package io.llmhub.monitor.net;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;

/**
 * SseClient: WHATWG text/event-stream parsing and the reconnect/re-seed
 * loop (plan §17.12 step 5/10).
 */
public class SseClientTest {

    private static final class Collector implements SseClient.EventParser.Sink {
        final List<String> types = new ArrayList<String>();
        final List<String> data = new ArrayList<String>();

        @Override
        public void onEvent(String type, String payload) {
            types.add(type);
            data.add(payload);
        }
    }

    private static SseClient.EventParser parser(Collector sink, String text) {
        SseClient.EventParser p = new SseClient.EventParser(sink);
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        p.feed(bytes, bytes.length);
        return p;
    }

    @Test
    public void parsesNamedEventsAndDropsHeartbeatComments() {
        Collector sink = new Collector();
        String stream = ""
                + ": heartbeat\n"
                + "\n"
                + "event: point\n"
                + "data: {\"ts\": 1798766400, \"models\": [], \"gateways\": []}\n"
                + "\n"
                + ": heartbeat\n"
                + "event: status\n"
                + "data: {\"ts\": 1798766402, \"kind\": \"gateway\", "
                + "\"target\": \"gateway-b\", \"status\": \"down\"}\n"
                + "\n";
        parser(sink, stream);
        assertEquals(2, sink.types.size());
        assertEquals("point", sink.types.get(0));
        assertEquals("status", sink.types.get(1));
        assertTrue(sink.data.get(0).contains("\"ts\": 1798766400"));
        assertTrue(sink.data.get(1).contains("gateway-b"));
    }

    @Test
    public void parsesEventsSplitAcrossChunksAndCrlf() {
        Collector sink = new Collector();
        SseClient.EventParser p = new SseClient.EventParser(sink);
        String stream = "event: toolcall\r\n"
                + "data: {\"ts\":1,\"gateway\":\"g\",\"model\":\"m\","
                + "\"tool\":\"t\",\"blocked\":false}\r\n"
                + "\r\n";
        byte[] bytes = stream.getBytes(StandardCharsets.UTF_8);
        // Feed one byte at a time to exercise split CRLF and line buffers.
        for (int i = 0; i < bytes.length; i++) {
            p.feed(new byte[]{bytes[i]}, 1);
        }
        assertEquals(1, sink.types.size());
        assertEquals("toolcall", sink.types.get(0));
        assertTrue(sink.data.get(0).contains("\"tool\":\"t\""));
    }

    @Test
    public void multilineDataIsJoinedWithLfAndUnnamedEventIsMessage() {
        Collector sink = new Collector();
        String stream = "data: line1\n"
                + "data: line2\n"
                + "\n";
        parser(sink, stream);
        assertEquals(1, sink.types.size());
        assertEquals("message", sink.types.get(0));
        assertEquals("line1\nline2", sink.data.get(0));
    }

    @Test
    public void eventWithoutDataDoesNotDispatch() {
        Collector sink = new Collector();
        String stream = "event: point\n"
                + "\n"
                + "id: 7\n"
                + "\n"
                + ": comment\n"
                + "\n";
        parser(sink, stream);
        assertEquals(0, sink.types.size());
    }

    @Test
    public void resetsEventTypeAfterDispatch() {
        Collector sink = new Collector();
        String stream = "event: point\n"
                + "data: {\"ts\":1,\"models\":[],\"gateways\":[]}\n"
                + "\n"
                + "data: {\"ts\":2,\"models\":[],\"gateways\":[]}\n"
                + "\n";
        parser(sink, stream);
        assertEquals(2, sink.types.size());
        assertEquals("point", sink.types.get(0));
        assertEquals("message", sink.types.get(1));
    }

    @Test
    public void oversizedLineWithoutTerminatorIsBoundedAndDiscarded() {
        Collector sink = new Collector();
        SseClient.EventParser p = new SseClient.EventParser(sink);
        int cap = SseClient.EventParser.MAX_LINE_BYTES;
        // Feed well over the cap without any CR/LF terminator.
        byte[] prefix = "data: ".getBytes(StandardCharsets.UTF_8);
        p.feed(prefix, prefix.length);
        byte[] chunk = new byte[8192];
        java.util.Arrays.fill(chunk, (byte) 'x');
        int total = prefix.length;
        int limit = cap * 4;
        while (total < limit) {
            int n = Math.min(chunk.length, limit - total);
            p.feed(chunk, n);
            total += n;
            assertTrue(p.bufferedLineBytes() <= cap);
        }
        // Still no terminator: the buffer is pinned at the cap, not growing.
        assertEquals(cap, p.bufferedLineBytes());
        assertEquals(0, sink.types.size());
        // The terminator ends the oversized line; it is dropped, not parsed.
        p.feed(new byte[]{'\n'}, 1);
        assertEquals(0, sink.types.size());
        assertEquals(0, p.bufferedLineBytes());
        // Parsing continues normally after the discarded line.
        String stream = "event: point\n"
                + "data: {\"ts\":42,\"models\":[],\"gateways\":[]}\n"
                + "\n";
        byte[] bytes = stream.getBytes(StandardCharsets.UTF_8);
        p.feed(bytes, bytes.length);
        assertEquals(1, sink.types.size());
        assertEquals("point", sink.types.get(0));
        assertTrue(sink.data.get(0).contains("\"ts\":42"));
    }

    @Test
    public void reconnectCallsReseedAndDispatchesEvents() throws Exception {
        final AtomicInteger opens = new AtomicInteger();
        final CountDownLatch secondOpen = new CountDownLatch(1);
        final List<String> received = new ArrayList<String>();
        final List<Boolean> stopped = new ArrayList<Boolean>();
        final CountDownLatch reseeds = new CountDownLatch(2);

        SseClient.StreamOpener opener = new SseClient.StreamOpener() {
            @Override
            public InputStream open() throws Exception {
                int n = opens.incrementAndGet();
                if (n == 1) {
                    String first = "event: point\n"
                            + "data: {\"ts\":10,\"models\":[],\"gateways\":[]}\n\n";
                    return new ByteArrayInputStream(first.getBytes(StandardCharsets.UTF_8));
                }
                secondOpen.countDown();
                // A stream that blocks until closed: the client stays connected.
                return new InputStream() {
                    private volatile boolean closed;

                    @Override
                    public int read() throws IOException {
                        while (!closed) {
                            try {
                                Thread.sleep(20);
                            } catch (InterruptedException e) {
                                throw new IOException("interrupted");
                            }
                        }
                        return -1;
                    }

                    @Override
                    public void close() {
                        closed = true;
                    }
                };
            }
        };

        SseClient.Listener listener = new SseClient.Listener() {
            @Override
            public void onPoint(SnapshotParser.Point point) {
                synchronized (received) {
                    received.add("point:" + point.ts);
                }
            }

            @Override
            public void onStatus(SnapshotParser.StatusEvent event) {
                // not used
            }

            @Override
            public void onToolcall(SnapshotParser.ToolcallEvent event) {
                // not used
            }

            @Override
            public void onReseed() {
                reseeds.countDown();
            }

            @Override
            public void onStopped(Throwable error) {
                synchronized (stopped) {
                    stopped.add(Boolean.TRUE);
                }
            }
        };

        // FixedRandom(0.0) gives the minimum jitter delay (750 ms), keeping
        // the reconnect test fast while still exercising the loop.
        Backoff backoff = new Backoff(new Random() {
            @Override
            public double nextDouble() {
                return 0.0;
            }
        });
        SseClient client = new SseClient(opener, listener, backoff);
        client.start();
        try {
            assertTrue(reseeds.await(5, TimeUnit.SECONDS));
            assertTrue(secondOpen.await(5, TimeUnit.SECONDS));
            synchronized (received) {
                assertEquals(1, received.size());
                assertEquals("point:10", received.get(0));
            }
            // Stopping closes the current stream and joins the thread.
            client.stop();
            long deadline = System.currentTimeMillis() + 5000;
            while (client.isRunning() && System.currentTimeMillis() < deadline) {
                Thread.sleep(20);
            }
            assertTrue(!client.isRunning());
        } finally {
            client.stop();
        }
    }
}
