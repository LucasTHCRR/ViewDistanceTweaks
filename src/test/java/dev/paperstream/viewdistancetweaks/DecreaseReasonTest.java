package dev.paperstream.viewdistancetweaks;

import dev.paperstream.viewdistancetweaks.config.VdtConfig;
import dev.paperstream.viewdistancetweaks.config.WorldSettings;
import dev.paperstream.viewdistancetweaks.engine.DistanceEngine;
import dev.paperstream.viewdistancetweaks.engine.MsptTracker;
import dev.paperstream.viewdistancetweaks.util.SchedulerAdapter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What /vdt history says a decrease was for. */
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
    @DisplayName("a decrease caused by the client view cap says so, not MSPT")
    void clientCapNamesItself() throws Exception {
        Method withRule = DistanceEngine.class.getDeclaredMethod("decreaseReason",
                WorldSettings.class, int.class, int.class, double.class, boolean.class, int.class, int.class, int.class);
        withRule.setAccessible(true);
        String r = (String) withRule.invoke(engine, settings(12, 16), 12, 16, 10.7, false,
                DistanceEngine.WHY_CLIENT_CAP, 12, 0);
        assertTrue(r.contains("client view cap (highest client 12"), r);
        String both = (String) withRule.invoke(engine, settings(12, 16), 12, 16, 104.2, false,
                DistanceEngine.WHY_MSPT | DistanceEngine.WHY_CLIENT_CAP, 6, 0);
        assertTrue(both.contains("MSPT above") && both.contains("client view cap"), "both rules are named: " + both);
    }

    @Test
    @DisplayName("high variance is still called out when it is the cause")
    void varianceIsStillReported() throws Exception {
        String r = reason(settings(12, 16), 8, 10, 33.0, true);
        assertTrue(r.contains("high variance"), r);
    }
}
