package de.empireblocks.viewDistanceTweaks;

import de.empireblocks.viewDistanceTweaks.config.VdtConfig;
import de.empireblocks.viewDistanceTweaks.engine.MsptTracker;
import org.bukkit.Bukkit;
import org.bukkit.Server;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The plugin's own MSPT window: what it averages, and what it does when the server will not
 * tell it anything.
 *
 * Worth pinning down because every decision the engine makes rests on this number, and its
 * documented reason for existing is that Paper's own ring buffer is too short for a
 * collection-period longer than about five seconds.
 */
class MsptTrackerTest {

    private static Object previousServer;
    private long[] tickTimes = {5_000_000L};
    private double[] tps = {20.0};
    private boolean refuse;

    private VdtConfig config;

    @BeforeEach
    void setUp() throws Exception {
        config = new VdtConfig();
        config.msptCollectionPeriod = 5;
        config.msptVarianceSampleWindow = 100;
        config.msptVarianceMinSamples = 2;

        Server server = (Server) Proxy.newProxyInstance(
                Server.class.getClassLoader(), new Class<?>[]{Server.class},
                (p, m, args) -> switch (m.getName()) {
                    case "getTickTimes" -> {
                        if (refuse) throw new UnsupportedOperationException("no tick times here");
                        yield tickTimes;
                    }
                    case "getTPS" -> tps;
                    case "getAverageTickTime" -> 7.0;
                    case "getLogger" -> Logger.getLogger("mspt-test");
                    case "getName" -> "TestServer";
                    case "hashCode" -> 1;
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
    void tearDown() throws Exception {
        Field f = Bukkit.class.getDeclaredField("server");
        f.setAccessible(true);
        f.set(null, previousServer);
    }

    @Test
    @DisplayName("the collection window averages what was sampled, not Paper's short buffer")
    void ownWindowIsUsed() {
        MsptTracker tracker = new MsptTracker(config);
        tickTimes = new long[]{10_000_000L};   // 10ms
        tracker.sampleTick();
        tracker.sampleTick();
        tickTimes = new long[]{20_000_000L};   // 20ms
        tracker.sampleTick();
        tracker.sampleTick();

        assertEquals(15.0, tracker.getAverageMspt(), 1e-6, "mean of 10,10,20,20");
    }

    @Test
    @DisplayName("the window is bounded by collection-period")
    void windowIsBounded() {
        config.msptCollectionPeriod = 2;
        MsptTracker tracker = new MsptTracker(config);
        tickTimes = new long[]{100_000_000L};
        tracker.sampleTick();
        tickTimes = new long[]{10_000_000L};
        tracker.sampleTick();
        tracker.sampleTick();

        assertEquals(10.0, tracker.getAverageMspt(), 1e-6, "the 100ms sample should have fallen out");
    }

    @Test
    @DisplayName("before anything is sampled it falls back to the server's own figure")
    void fallbackBeforeSampling() {
        tickTimes = new long[]{12_000_000L};
        assertEquals(12.0, new MsptTracker(config).getAverageMspt(), 1e-6);
    }

    @Test
    @DisplayName("a server that refuses the API degrades instead of throwing")
    void refusedApiDegrades() {
        refuse = true;
        MsptTracker tracker = new MsptTracker(config);
        tracker.sampleTick();   // must not throw

        double mspt = tracker.getAverageMspt();
        assertTrue(mspt > 0, "a usable figure is still required, got " + mspt);
        assertEquals(0, tracker.getRecentTickTimesMs().length);
        assertFalse(tracker.hasEnoughVarianceSamples());
        assertEquals(0.0, tracker.getMsptStdDev(), 1e-9);
    }

    @Test
    @DisplayName("standard deviation describes the spread of recent ticks")
    void standardDeviation() {
        tickTimes = new long[]{10_000_000L, 20_000_000L, 10_000_000L, 20_000_000L};
        MsptTracker tracker = new MsptTracker(config);

        assertTrue(tracker.hasEnoughVarianceSamples());
        assertEquals(5.0, tracker.getMsptStdDev(), 1e-6, "10,20,10,20 has a spread of 5 around 15");
    }

    @Test
    @DisplayName("a flat server has no variance")
    void noVariance() {
        tickTimes = new long[]{10_000_000L, 10_000_000L, 10_000_000L};
        assertEquals(0.0, new MsptTracker(config).getMsptStdDev(), 1e-9);
    }

    @Test
    @DisplayName("TPS is capped at 20 and survives a refusal")
    void tpsHandling() {
        tps = new double[]{25.0};
        assertEquals(20.0, new MsptTracker(config).getTps(), 1e-9);
        tps = new double[]{13.5};
        assertEquals(13.5, new MsptTracker(config).getTps(), 1e-9);
    }

    @Test
    @DisplayName("the variance sample is capped at the configured window")
    void varianceWindowIsCapped() {
        config.msptVarianceSampleWindow = 2;
        tickTimes = new long[]{1_000_000L, 2_000_000L, 3_000_000L, 4_000_000L};
        assertEquals(2, new MsptTracker(config).getRecentTickTimesMs().length);
    }
}
