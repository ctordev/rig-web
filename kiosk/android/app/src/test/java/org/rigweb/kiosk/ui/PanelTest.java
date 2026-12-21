package org.rigweb.kiosk.ui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import android.graphics.Canvas;
import org.rigweb.kiosk.net.Snapshot;

/**
 * Contract tests for the step-0 panel interfaces (refactor plan §1.2).
 *
 * The recording stub proves Panel is implementable and JVM-testable:
 * Canvas only ever appears as a parameter type, no android runtime call
 * is made. Geometry and Frame are the frozen field contracts the facade
 * fills (onSizeChanged / once per frame); a field rename during the
 * wave breaks these tests on purpose — the contract is frozen for the
 * parallel writers until the wave lands.
 */
public class PanelTest {

    /** Recording stub: nothing but the contract under test. */
    private static final class RecordingPanel implements Panel {
        boolean sized;
        Geometry sizedGeo;
        float rectX, rectY, rectW, rectH;
        int draws;
        Snapshot lastSnapshot;
        Frame lastFrame;

        @Override
        public void onSizeChanged(Geometry geo, float x, float y,
                                  float w, float h) {
            sized = true;
            sizedGeo = geo;
            rectX = x;
            rectY = y;
            rectW = w;
            rectH = h;
        }

        @Override
        public void onDraw(Canvas canvas, Theme theme, Snapshot snapshot,
                           Geometry geo, Frame frame) {
            draws++;
            lastSnapshot = snapshot;
            lastFrame = frame;
        }
    }

    @Test
    public void onSizeChangedReceivesTheFacadeRectAndGeometry() {
        RecordingPanel p = new RecordingPanel();
        Geometry geo = new Geometry();
        geo.u = 0.78f;
        p.onSizeChanged(geo, 10f, 20f, 300f, 150f);
        assertTrue(p.sized);
        assertEquals(geo, p.sizedGeo);
        assertEquals(10f, p.rectX, 0f);
        assertEquals(20f, p.rectY, 0f);
        assertEquals(300f, p.rectW, 0f);
        assertEquals(150f, p.rectH, 0f);
    }

    @Test
    public void onDrawAcceptsANullSnapshotWaitingState() {
        RecordingPanel p = new RecordingPanel();
        Frame frame = new Frame();
        p.onDraw(null, Theme.DARK, null, new Geometry(), frame);
        assertEquals(1, p.draws);
        assertNull(p.lastSnapshot);
        assertEquals(frame, p.lastFrame);
    }

    @Test
    public void geometryFieldsAreTheFrozenContract() {
        Geometry geo = new Geometry();
        geo.u = 0.78f;
        geo.fTiny = 10f;
        geo.fLabel = 15f;
        geo.fValue = 24f;
        geo.fBody = 13f;
        geo.pad = 8f;
        geo.gap = 9f;
        geo.cardR = 12f;
        geo.borderW = 1f;
        geo.innerPad = 10f;
        geo.barH = 6f;
        geo.viewW = 1024f;
        geo.viewH = 600f;
        assertEquals(0.78f, geo.u, 0f);
        assertEquals(10f, geo.fTiny, 0f);
        assertEquals(15f, geo.fLabel, 0f);
        assertEquals(24f, geo.fValue, 0f);
        assertEquals(13f, geo.fBody, 0f);
        assertEquals(8f, geo.pad, 0f);
        assertEquals(9f, geo.gap, 0f);
        assertEquals(12f, geo.cardR, 0f);
        assertEquals(1f, geo.borderW, 0f);
        assertEquals(10f, geo.innerPad, 0f);
        assertEquals(6f, geo.barH, 0f);
        assertEquals(1024f, geo.viewW, 0f);
        assertEquals(600f, geo.viewH, 0f);
    }

    @Test
    public void frameFieldsCarryBothClocksAndTheChartEdges() {
        Frame f = new Frame();
        f.nowMs = 1734690000123L;
        f.upMs = 987654L;
        f.nowSec = f.nowMs / 1000;
        f.chartLeft = 100.5;
        f.chartRight = 900.25;
        assertEquals(1734690000123L, f.nowMs);
        assertEquals(987654L, f.upMs);
        assertEquals(1734690000L, f.nowSec);
        assertEquals(100.5, f.chartLeft, 0.0);
        assertEquals(900.25, f.chartRight, 0.0);
    }
}
