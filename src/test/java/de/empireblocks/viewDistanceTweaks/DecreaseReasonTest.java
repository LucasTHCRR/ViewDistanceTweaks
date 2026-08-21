package de.empireblocks.viewDistanceTweaks;

import de.empireblocks.viewDistanceTweaks.config.VdtConfig;
import de.empireblocks.viewDistanceTweaks.config.WorldSettings;
import de.empireblocks.viewDistanceTweaks.engine.DistanceEngine;
import de.empireblocks.viewDistanceTweaks.engine.MsptTracker;
import de.empireblocks.viewDistanceTweaks.util.SchedulerAdapter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What /vdt history says a decrease was for.
 *
 * Reported from a live server: an idle box at 1.9ms MSPT logged
 * "decrease (mspt=1.9, mode=reactive)" while dropping every world from 10 to 6. The change
 * was correct — the worlds sat above the maximum in config.yml and the clamp brought them
 * into range — but the line blamed tick load, which on an idle server reads as a
 * malfunction. The whole point of the history is answering "why is it 6", so naming the
 * wrong cause defeats it.
 */
class DecreaseReasonTest {

    private DistanceEngine engine;
    private Method decreaseReason;

    @BeforeEach
    void setUp() throws Exception {
        VdtConfig config = new VdtConfig();
        config.autoUpdateAcceptedTypes = List.of("release");
        config.complexityWeights = new HashMap<>();
        config.adjustmentMode = "reactive";
        engine = new DistanceEngine(null, config, new MsptTracker(config), new SchedulerAdapter(null));
        decreaseReason = DistanceEngine.class.getDeclaredMethod("decreaseReason",
                WorldSettings.class, int.class, int.class, double.class, boolean.class);
        decreaseReason.setAccessible(true);
    }

    private WorldSettings settings(int maxSim, int maxView) {
        WorldSettings ws = new WorldSettings();
        ws.minSimDistance = 2;  ws.maxSimDistance  = maxSim;
        ws.minViewDistance = 2; ws.maxViewDistance = maxView;
        return ws;
    }

    private String reason(WorldSettings ws, int sim, int view, double mspt, boolean variance) throws Exception {
        return (String) decreaseReason.invoke(engine, ws, sim, view, mspt, variance);
    }

    @Test
    @DisplayName("a world above its configured maximum is not blamed on tick load")
    void clampIsReportedAsAClamp() throws Exception {
        // The reported case: worlds at 10/10, config allows 6/8, server idling at 1.9ms.
        String r = reason(settings(6, 8), 10, 10, 1.9, false);

        assertFalse(r.contains("mspt"),
                "an idle server must not be told its distance dropped because of MSPT: " + r);
        assertTrue(r.contains("above the configured maximum"), r);
        assertTrue(r.contains("sim 10 > 6"), r);
        assertTrue(r.contains("view 10 > 8"), r);
    }

    @Test
    @DisplayName("only the value that is actually out of range is named")
    void onlyTheOffendingValueIsNamed() throws Exception {
        String r = reason(settings(6, 16), 10, 12, 1.9, false);
        assertTrue(r.contains("sim 10 > 6"), r);
        assertFalse(r.contains("view"), "view is inside its range and must not be listed: " + r);
    }

    @Test
    @DisplayName("a genuine load-driven decrease still reports MSPT and mode")
    void loadDrivenDecreaseStillNamesMspt() throws Exception {
        String r = reason(settings(12, 16), 8, 10, 61.4, false);
        assertTrue(r.contains("mspt=61.4"), r);
        assertTrue(r.contains("mode=reactive"), r);
        assertFalse(r.contains("configured maximum"), r);
    }

    @Test
    @DisplayName("high variance is still called out when it is the cause")
    void varianceIsStillReported() throws Exception {
        String r = reason(settings(12, 16), 8, 10, 33.0, true);
        assertTrue(r.contains("high variance"), r);
    }
}
