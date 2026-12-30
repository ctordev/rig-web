package org.rigweb.kiosk.ui;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Before;
import org.junit.Test;

/**
 * K22 A: the transient marker lifecycle — the static survives between
 * cases in one class loader, so every test starts from a cleared
 * state. The contract the settings screen relies on: {@code isPending}
 * is a PEEK, not a consume (re-entering the screen keeps the marker),
 * only {@code clear} (the first Save) spends it.
 */
public class PendingConnChangeTest {

    @Before
    public void clearState() {
        PendingConnChange.clear();
    }

    @Test
    public void markThenPeekThenClear() {
        assertFalse(PendingConnChange.isPending());
        PendingConnChange.mark();
        assertTrue(PendingConnChange.isPending());
        // the peek is read-only: a second resume still sees it
        assertTrue(PendingConnChange.isPending());
        PendingConnChange.clear();
        assertFalse(PendingConnChange.isPending());
    }

    @Test
    public void markIsIdempotentAndClearIsToo() {
        PendingConnChange.mark();
        PendingConnChange.mark();
        assertTrue(PendingConnChange.isPending());
        PendingConnChange.clear();
        PendingConnChange.clear();
        assertFalse(PendingConnChange.isPending());
    }
}
