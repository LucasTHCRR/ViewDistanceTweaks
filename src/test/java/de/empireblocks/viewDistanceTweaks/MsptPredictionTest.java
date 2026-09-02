package de.empireblocks.viewDistanceTweaks;

import de.empireblocks.viewDistanceTweaks.config.VdtConfig;
import de.empireblocks.viewDistanceTweaks.config.WorldSettings;
import de.empireblocks.viewDistanceTweaks.engine.DistanceEngine;
import de.empireblocks.viewDistanceTweaks.engine.MsptTracker;
import de.empireblocks.viewDistanceTweaks.util.SchedulerAdapter;
import org.bukkit.Bukkit;
import org.bukkit.Server;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.LinkedList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The MSPT prediction: a linear regression over recent (chunk count, MSPT) pairs that vetoes
 * an increase whose predicted cost lands past the decrease threshold. It is what breaks the
 * raise-lag-drop-raise loop, and it had no coverage.
 *
 * Driven directly rather than through a server, because what is worth pinning down is the
 * arithmetic and its guards — too few samples, a degenerate fit where every sample has the
 * same chunk count, and the ordinary case where more chunks have plainly meant more MSPT.
 */
class MsptPredictionTest {

    private VdtConfig config;
    private DistanceEngine engine;

    private static Object previousServer;

    /**
     * wouldPredictionBlock() asks Bukkit how many players are online, so this class needs a
     * server of its own.
     *
     * It used to borrow whichever one another test class happened to leave behind, which
     * worked only as long as that class ran first — adding an unrelated test elsewhere was
     * enough to break it. A test that depends on execution order is a test that will fail on
     * somebody else's machine.
     */
    @BeforeEach
    void installServer() throws Exception {
        Server server = (Server) Proxy.newProxyInstance(
                Server.class.getClassLoader(), new Class<?>[]{Server.class},
                (p, m, args) -> switch (m.getName()) {
                    case "getOnlinePlayers" -> java.util.List.of();
                    case "getLogger" -> java.util.logging.Logger.getLogger("prediction-test");
                    case "getName" -> "TestServer";
                    case "hashCode" -> 7;
                    case "equals" -> p == args[0];
                    case "toString" -> "TestServer";
                    default -> null;
                });
        Field f = Bukkit.class.getDeclaredField("server");
        f.setAccessible(true);
        previousServer = f.get(null);
        f.set(null, server);
    }

    @AfterEach
    void restoreServer() throws Exception {
        Field f = Bukkit.class.getDeclaredField("server");
        f.setAccessible(true);
        f.set(null, previousServer);
    }

    @BeforeEach
    void setUp() {
        config = new VdtConfig();
        config.autoUpdateAcceptedTypes = List.of("release");
        config.complexityWeights = new HashMap<>();
        config.msptPredictionEnabled = true;
        config.msptPredictionMinSamples = 5;
        config.decreaseMsptThreshold = 47.0;
        config.worldSettingsMap.put("world", new WorldSettings());
        engine = new DistanceEngine(null, config, new MsptTracker(config), new SchedulerAdapter(null));
    }

    @SuppressWarnings("unchecked")
    private void history(double[]... samples) throws Exception {
        Field f = DistanceEngine.class.getDeclaredField("msptChunkHistory");
        f.setAccessible(true);
        LinkedList<double[]> h = (LinkedList<double[]>) f.get(engine);
        h.clear();
        for (double[] s : samples) h.addLast(s);
    }

    private boolean wouldBlock(int newSim) throws Exception {
        Method m = DistanceEngine.class.getDeclaredMethod("wouldPredictionBlock", int.class);
        m.setAccessible(true);
        return (boolean) m.invoke(engine, newSim);
    }

    @Test
    @DisplayName("too few samples never blocks — a cold server must not be second-guessed")
    void notEnoughSamples() throws Exception {
        history(new double[]{1000, 10}, new double[]{2000, 20});
        assertFalse(wouldBlock(16));
    }

    @Test
    @DisplayName("a clear chunks-cost-MSPT trend blocks an increase that lands past the threshold")
    void steepTrendBlocks() throws Exception {
        // The predicted chunk count is (2*sim+1)^2 per player, so at one player even sim 32
        // only reaches 4225 chunks. The trend has to be steep enough that 4225 chunks land
        // past 47ms — 0.02ms per chunk does, and that is a server where MSPT has plainly been
        // tracking chunk count.
        history(new double[]{1000, 20}, new double[]{2000, 40}, new double[]{3000, 60},
                new double[]{4000, 80}, new double[]{5000, 100}, new double[]{6000, 120});
        assertTrue(wouldBlock(32), "predicted cost is well past the decrease threshold");
    }

    @Test
    @DisplayName("the same trend does not veto a small step, only one that would cost too much")
    void steepTrendStillAllowsASmallStep() throws Exception {
        history(new double[]{1000, 20}, new double[]{2000, 40}, new double[]{3000, 60},
                new double[]{4000, 80}, new double[]{5000, 100}, new double[]{6000, 120});
        // sim 10 predicts (21^2)=441 chunks -> ~8.8ms, nowhere near the threshold.
        assertFalse(wouldBlock(10), "a modest increase must still be allowed");
    }

    @Test
    @DisplayName("a flat history does not block")
    void flatTrendAllows() throws Exception {
        // More chunks have not cost more, so nothing predicts trouble.
        history(new double[]{1000, 10}, new double[]{2000, 10}, new double[]{3000, 10},
                new double[]{4000, 10}, new double[]{5000, 10}, new double[]{6000, 10});
        assertFalse(wouldBlock(16));
    }

    @Test
    @DisplayName("a degenerate fit is refused rather than divided by zero")
    void identicalChunkCountsDoNotBlock() throws Exception {
        // Every sample at the same chunk count: the regression denominator is zero. The
        // guard has to return false rather than produce NaN and compare it.
        history(new double[]{3000, 10}, new double[]{3000, 20}, new double[]{3000, 30},
                new double[]{3000, 40}, new double[]{3000, 50}, new double[]{3000, 60});
        assertFalse(wouldBlock(16), "a fit with no spread in x must not veto anything");
    }
}
