package de.empireblocks.viewDistanceTweaks;

import de.empireblocks.viewDistanceTweaks.config.VdtConfig;
import de.empireblocks.viewDistanceTweaks.engine.ChunkGenTracker;
import de.empireblocks.viewDistanceTweaks.engine.MsptTracker;
import de.empireblocks.viewDistanceTweaks.engine.PreGenerator;
import de.empireblocks.viewDistanceTweaks.util.SchedulerAdapter;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Server;
import org.bukkit.World;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * /vdt pregen schedule: a start triggered by a clock time instead of an empty server.
 *
 * The time arithmetic (today vs. tomorrow) and the "don't fire twice, don't fire late"
 * behaviour around an already-running generator are exactly the kind of off-by-a-day or
 * off-by-a-cycle mistakes that pass every manual test run on the day it was written and then
 * misfire the first time someone actually leaves it running overnight.
 */
class PreGenScheduleTest {

    private static final World WORLD = (World) Proxy.newProxyInstance(
            World.class.getClassLoader(), new Class<?>[]{World.class},
            (proxy, method, args) -> switch (method.getName()) {
                case "getName"          -> "world";
                case "getSpawnLocation" -> new Location(null, 0, 64, 0);
                case "hashCode" -> "world".hashCode();
                case "equals"   -> proxy == args[0];
                case "toString" -> "World[world]";
                default -> throw new UnsupportedOperationException(
                        "test stub has no answer for World." + method.getName());
            });

    @BeforeAll
    static void installServer() throws Exception {
        // Unconditional, not "if absent": another test class may have left a different stub
        // behind, and this one must not silently answer with someone else's world.
        Server server = (Server) Proxy.newProxyInstance(
                Server.class.getClassLoader(), new Class<?>[]{Server.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getOnlinePlayers" -> Collections.emptyList();
                    case "getWorld"         -> "world".equals(args[0]) ? WORLD : null;
                    case "getLogger"        -> java.util.logging.Logger.getLogger("VdtTestServer");
                    case "getName", "getVersion", "getBukkitVersion" -> "test";
                    case "hashCode" -> 1;
                    case "equals"   -> proxy == args[0];
                    case "toString" -> "TestServer";
                    default -> throw new UnsupportedOperationException(
                            "test stub has no answer for Server." + method.getName());
                });
        Field field = Bukkit.class.getDeclaredField("server");
        field.setAccessible(true);
        field.set(null, server);
    }

    private PreGenerator generator() {
        VdtConfig config = new VdtConfig();
        config.pregenMaxRadius = 1000;
        return new PreGenerator(null, config, new MsptTracker(config), new ChunkGenTracker(config),
                new SchedulerAdapter(null));
    }

    // -----------------------------------------------------------------
    // nextFireTime: pure arithmetic, a fixed clock pins it exactly
    // -----------------------------------------------------------------

    @Test
    @DisplayName("a time later today fires today")
    void timeLaterTodayFiresToday() throws Exception {
        Clock clock = Clock.fixed(Instant.parse("2026-01-01T10:00:00Z"), ZoneId.of("UTC"));
        long fireAt = nextFireTime(LocalTime.of(14, 0), clock);
        assertEquals(Instant.parse("2026-01-01T14:00:00Z").toEpochMilli(), fireAt);
    }

    @Test
    @DisplayName("a time already passed today fires tomorrow")
    void timePassedTodayFiresTomorrow() throws Exception {
        Clock clock = Clock.fixed(Instant.parse("2026-01-01T10:00:00Z"), ZoneId.of("UTC"));
        long fireAt = nextFireTime(LocalTime.of(4, 0), clock);
        assertEquals(Instant.parse("2026-01-02T04:00:00Z").toEpochMilli(), fireAt);
    }

    @Test
    @DisplayName("the exact current second is not \"later\" - it rolls to tomorrow")
    void theExactCurrentMomentRollsOver() throws Exception {
        Clock clock = Clock.fixed(Instant.parse("2026-01-01T04:00:00Z"), ZoneId.of("UTC"));
        long fireAt = nextFireTime(LocalTime.of(4, 0), clock);
        assertEquals(Instant.parse("2026-01-02T04:00:00Z").toEpochMilli(), fireAt);
    }

    @SuppressWarnings("unchecked")
    private long nextFireTime(LocalTime time, Clock clock) throws Exception {
        Method m = PreGenerator.class.getDeclaredMethod("nextFireTime", LocalTime.class, Clock.class);
        m.setAccessible(true);
        return (long) m.invoke(null, time, clock);
    }

    // -----------------------------------------------------------------
    // The public API: arm, read back, cancel
    // -----------------------------------------------------------------

    @Test
    @DisplayName("scheduling arms a future start with the requested world and radius")
    void schedulingArmsIt() {
        PreGenerator pregen = generator();
        assertFalse(pregen.hasScheduledStart());

        pregen.scheduleStart("world", 300, LocalTime.of(4, 0));

        assertTrue(pregen.hasScheduledStart());
        assertEquals("world", pregen.scheduledWorldName());
        assertEquals(300, pregen.scheduledRadius());
        assertTrue(pregen.scheduledFireAtEpochMilli() > System.currentTimeMillis(),
                "the next occurrence of any time of day is always still ahead of now");
    }

    @Test
    @DisplayName("cancelling drops it")
    void cancellingDropsIt() {
        PreGenerator pregen = generator();
        pregen.scheduleStart("world", 300, LocalTime.of(4, 0));
        pregen.cancelScheduledStart();
        assertFalse(pregen.hasScheduledStart());
    }

    // -----------------------------------------------------------------
    // maybeScheduledStart(): the tick()-driven trigger itself
    // -----------------------------------------------------------------

    private void setScheduledStart(PreGenerator pregen, String world, int radius, long fireAt) throws Exception {
        Class<?> scheduledStartClass = Class.forName(
                "de.empireblocks.viewDistanceTweaks.engine.PreGenerator$ScheduledStart");
        var ctor = scheduledStartClass.getDeclaredConstructor(String.class, int.class, long.class);
        ctor.setAccessible(true);
        Object scheduledStart = ctor.newInstance(world, radius, fireAt);

        Field f = PreGenerator.class.getDeclaredField("scheduledStart");
        f.setAccessible(true);
        f.set(pregen, scheduledStart);
    }

    /**
     * With a real plugin, this never throws - re-arming lives in a finally block precisely so
     * a failed start cannot skip it. With this test's null plugin, a failed start's own
     * warning log call has nothing to log to either, and that SECOND failure is what still
     * escapes here - but only after the finally block already ran, so scheduledStart has
     * already advanced by the time this returns or throws. Tolerated for that reason, not
     * because the method is allowed to throw.
     */
    private void maybeScheduledStart(PreGenerator pregen) throws Exception {
        Method m = PreGenerator.class.getDeclaredMethod("maybeScheduledStart");
        m.setAccessible(true);
        try {
            m.invoke(pregen);
        } catch (java.lang.reflect.InvocationTargetException ignored) {
        }
    }

    @Test
    @DisplayName("before the fire time, nothing happens")
    void notYetDueDoesNothing() throws Exception {
        PreGenerator pregen = generator();
        long farFuture = System.currentTimeMillis() + 3_600_000L;
        setScheduledStart(pregen, "world", 5, farFuture);

        maybeScheduledStart(pregen);

        assertFalse(pregen.isRunning());
        assertEquals(farFuture, pregen.scheduledFireAtEpochMilli(), "not due yet - must not have moved");
    }

    @Test
    @DisplayName("once due and idle, it starts and re-arms exactly 24h past the old time")
    void dueAndIdleStartsAndRearms() throws Exception {
        PreGenerator pregen = generator();
        long due = System.currentTimeMillis() - 1_000L;
        setScheduledStart(pregen, "world", 5, due);

        maybeScheduledStart(pregen);

        assertTrue(pregen.isRunning(), "the generator's own world spawn is a valid centre to start from");
        assertEquals(due + 24L * 60 * 60 * 1000, pregen.scheduledFireAtEpochMilli(),
                "re-armed relative to the time it was due, not to whenever this happened to run");
    }

    @Test
    @DisplayName("due while a run is already going: skipped, not queued, but still re-armed for tomorrow")
    void dueWhileRunningSkipsAndRearms() throws Exception {
        PreGenerator pregen = generator();
        // A manual run already occupying the generator. save() needs a real plugin; running
        // is set before that, so the exception is expected and tolerated - see start().
        try {
            pregen.start(WORLD, 0, 0, 5, true);
        } catch (Exception ignored) {
        }
        assertTrue(pregen.isRunning());
        int radiusBeforeSchedule = pregen.radius();

        long due = System.currentTimeMillis() - 1_000L;
        setScheduledStart(pregen, "world", 999, due);

        maybeScheduledStart(pregen);

        assertEquals(radiusBeforeSchedule, pregen.radius(),
                "the running manual job must not be replaced by the scheduled one");
        assertTrue(pregen.scheduledFireAtEpochMilli() > due, "must not fire again the instant the run frees up");
    }
}
