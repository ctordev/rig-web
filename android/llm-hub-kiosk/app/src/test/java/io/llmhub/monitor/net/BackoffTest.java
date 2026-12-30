package io.llmhub.monitor.net;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.Random;
import org.junit.Test;

/**
 * Backoff: exponential growth, cap, ±25 % jitter band, reset and attempt
 * counting (plan §17.12 step 5/10).
 */
public class BackoffTest {

    /** A deterministic Random for exact sequence assertions. */
    private static final class FixedRandom extends Random {
        private final double value;

        FixedRandom(double value) {
            this.value = value;
        }

        @Override
        public double nextDouble() {
            return value;
        }
    }

    @Test
    public void exactSequenceWithNeutralJitter() {
        Backoff b = new Backoff(new FixedRandom(0.5)); // factor = 1.0 exactly
        long[] expected = {1000, 2000, 4000, 8000, 16000, 30000, 30000, 30000};
        for (long want : expected) {
            assertEquals(want, b.nextDelayMs());
        }
        assertEquals(expected.length, b.attemptCount());
    }

    @Test
    public void jitterBandAtTheBounds() {
        Backoff low = new Backoff(new FixedRandom(0.0));
        assertEquals(750L, low.nextDelayMs()); // 1000 * 0.75
        Backoff high = new Backoff(new FixedRandom(0.999999999));
        assertEquals(1250L, high.nextDelayMs()); // 1000 * ~1.25
    }

    @Test
    public void randomJitterStaysWithinBand() {
        Backoff b = new Backoff(new Random(42));
        long nominal = Backoff.BASE_DELAY_MS;
        for (int i = 0; i < 12; i++) {
            long delay = b.nextDelayMs();
            assertTrue(delay >= Math.round(nominal * Backoff.JITTER_LOW) - 1);
            assertTrue(delay <= Math.round(nominal * Backoff.JITTER_HIGH) + 1);
            if (nominal < Backoff.MAX_DELAY_MS) {
                nominal = Math.min(Backoff.MAX_DELAY_MS, nominal * 2);
            }
        }
    }

    @Test
    public void resetRestartsFromBase() {
        Backoff b = new Backoff(new FixedRandom(0.5));
        assertEquals(1000L, b.nextDelayMs());
        assertEquals(2000L, b.nextDelayMs());
        assertEquals(2, b.attemptCount());
        b.reset();
        assertEquals(0, b.attemptCount());
        assertEquals(1000L, b.nextDelayMs());
    }

    @Test
    public void nullRandomIsRejected() {
        try {
            new Backoff(null);
            fail("null Random must be rejected");
        } catch (IllegalArgumentException expected) {
            // expected
        }
    }
}
