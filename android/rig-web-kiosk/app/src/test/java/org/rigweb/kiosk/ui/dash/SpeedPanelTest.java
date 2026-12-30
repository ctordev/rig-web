package org.rigweb.kiosk.ui.dash;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;
import org.rigweb.kiosk.net.Snapshot;
import org.rigweb.kiosk.net.SnapshotParser;

/**
 * JVM unit tests for the speed card's served-model name resolution
 * (the head title rides it: «Strata · скорость · <model>»). The title
 * budget/ellipsis itself lives in the facade draw path, which the
 * geometry tests deliberately never enter.
 */
public class SpeedPanelTest {

    @Test
    public void modelNamePrefersMonitorModelId() throws Exception {
        Snapshot s = SnapshotParser.parse("{"
                + " \"engine\": {\"up\": true, \"known\": true,"
                + "   \"model_id\": \"engine-id\"},"
                + " \"model\": {\"id\": \"monitor-id\", \"loaded\": true,"
                + "   \"context\": 262144, \"parallel\": 14}}");
        assertEquals("monitor-id", SpeedPanel.modelName(s));
    }

    @Test
    public void modelNameFallsBackToEngineModelId() throws Exception {
        // no monitor block at all: the served engine id carries the name
        Snapshot s = SnapshotParser.parse("{"
                + " \"engine\": {\"up\": true, \"known\": true,"
                + "   \"model_id\": \"engine-id\"}}");
        assertEquals("engine-id", SpeedPanel.modelName(s));
    }

    @Test
    public void modelNameEmptyMonitorIdFallsBack() throws Exception {
        Snapshot s = SnapshotParser.parse("{"
                + " \"engine\": {\"up\": true, \"known\": true,"
                + "   \"model_id\": \"engine-id\"},"
                + " \"model\": {\"loaded\": true, \"context\": 0,"
                + "   \"parallel\": 0}}");
        assertEquals("engine-id", SpeedPanel.modelName(s));
    }

    @Test
    public void modelNameNullWhenEngineHasNone() throws Exception {
        // the down engine shape (android/rig-web-kiosk/docs/API.md degraded example): the
        // title shows the label alone, no dash placeholder
        Snapshot s = SnapshotParser.parse("{"
                + " \"engine\": {\"up\": false, \"known\": true,"
                + "   \"reason\": \"error\", \"model_id\": \"\"}}");
        assertNull(SpeedPanel.modelName(s));
    }

    @Test
    public void modelNameNullOnEmptySnapshot() throws Exception {
        assertNull(SpeedPanel.modelName(SnapshotParser.parse("{}")));
    }
}
