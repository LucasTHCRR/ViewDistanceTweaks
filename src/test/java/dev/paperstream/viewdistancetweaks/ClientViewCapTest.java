package dev.paperstream.viewdistancetweaks;

import dev.paperstream.viewdistancetweaks.config.VdtConfig;
import dev.paperstream.viewdistancetweaks.config.WorldSettings;
import dev.paperstream.viewdistancetweaks.engine.DistanceEngine;
import dev.paperstream.viewdistancetweaks.engine.MsptTracker;
import dev.paperstream.viewdistancetweaks.engine.PlayerSnapshot;
import dev.paperstream.viewdistancetweaks.util.SchedulerAdapter;
import org.bukkit.World;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Capping view distance at what the clients in a world actually draw. */
class ClientViewCapTest {

    // MAX_SIM = MIN_SIM, damit die Simulation den Cap in den meisten Tests nicht nach oben drückt.
    private static final int MIN_SIM = 4, MAX_SIM = 4, MIN_VIEW = 6, MAX_VIEW = 16;

    private VdtConfig config;
    private DistanceEngine engine;
    private Method computeTarget;

    @BeforeEach
    void setUp() throws Exception {
        config = new VdtConfig();
        config.emptyWorldTarget = "max";        // push view up, so a cap has something to do
        config.autoUpdateAcceptedTypes = List.of("release");
        config.complexityWeights = new HashMap<>();
        config.increaseMsptThreshold = 40.0;
        config.decreaseMsptThreshold = 47.0;
        config.globalTickingChunkTarget = 5780;
        config.globalNonTickingChunkTarget = 6720;
        config.profileMaxSimCap = -1;
        config.profileMaxViewCap = -1;
        config.chunkGenEmergencyViewDistance = -1;
        config.adjustmentMode = "proactive";
        config.maxIncreaseStep = 32;            // no step clamp in the way
        config.maxDecreaseStep = 32;
        config.clientViewCapEnabled = true;
        config.clientViewCapHeadroom = 1;

        engine = new DistanceEngine(null, config, new MsptTracker(config), new SchedulerAdapter(null));
        computeTarget = DistanceEngine.class.getDeclaredMethod(
                "computeTarget", World.class, WorldSettings.class,
                int.class, int.class, double.class, boolean.class, double.class);
        computeTarget.setAccessible(true);
    }

    private WorldSettings settings() {
        WorldSettings ws = new WorldSettings();
        ws.minSimDistance = MIN_SIM;   ws.maxSimDistance = MAX_SIM;
        ws.minViewDistance = MIN_VIEW; ws.maxViewDistance = MAX_VIEW;
        return ws;
    }

    /** Puts one player with the given reported client setting into the snapshot. */
    @SuppressWarnings("unchecked")
    private void clientReports(String world, int... distances) throws Exception {
        Field f = DistanceEngine.class.getDeclaredField("playerSnapshot");
        f.setAccessible(true);
        PlayerSnapshot snapshot = (PlayerSnapshot) f.get(engine);
        Field snapsField = PlayerSnapshot.class.getDeclaredField("snaps");
        snapsField.setAccessible(true);
        Map<UUID, PlayerSnapshot.Snap> snaps =
                (ConcurrentHashMap<UUID, PlayerSnapshot.Snap>) snapsField.get(snapshot);
        snaps.clear();
        for (int d : distances) {
            UUID id = UUID.randomUUID();
            snaps.put(id, new PlayerSnapshot.Snap(id, world, 0, 0, false, false, d));
        }
    }

    private int[] target(int players) throws Exception {
        return target(players, settings());
    }

    private int[] target(int players, WorldSettings ws) throws Exception {
        World world = BukkitStubs.world("world", MIN_SIM, MAX_VIEW, players);
        return (int[]) computeTarget.invoke(engine, world, ws,
                MIN_SIM, MAX_VIEW, 5.0, false, 1.0);
    }

    @Test
    @DisplayName("view distance is capped at the highest client setting plus headroom")
    void capsAtHighestClient() throws Exception {
        clientReports("world", 8, 6, 7);

        int view = target(3)[1];

        assertEquals(9, view, "highest client is 8, headroom 1");
    }

    @Test
    @DisplayName("the highest client decides, not the average")
    void highestNotAverage() throws Exception {
        clientReports("world", 4, 4, 4, 16);

        assertEquals(MAX_VIEW, target(4)[1],
                "one player rendering 16 has to be served, whatever the others do");
    }

    @Test
    @DisplayName("the cap never pushes a world below its configured minimum")
    void neverBelowMinimum() throws Exception {
        clientReports("world", 2);
        config.clientViewCapHeadroom = 0;

        assertTrue(target(1)[1] >= MIN_VIEW,
                "min-view-distance outranks the cap; an admin asked for that floor");
    }

    @Test
    @DisplayName("a client that reported nothing is not treated as a cap of zero")
    void unknownClientIsIgnored() throws Exception {
        clientReports("world", 0, 0);

        assertEquals(MAX_VIEW, target(2)[1],
                "0 means the client never said, which is not the same as a small setting");
    }

    @Test
    @DisplayName("with the feature off nothing is capped")
    void disabledChangesNothing() throws Exception {
        clientReports("world", 4);
        config.clientViewCapEnabled = false;

        assertEquals(MAX_VIEW, target(1)[1]);
    }

    @Test
    @DisplayName("an empty world is not capped by whoever was there last")
    void emptyWorldUnaffected() throws Exception {
        clientReports("other_world", 4);

        assertEquals(MAX_VIEW, target(0)[1], "the reading belongs to a different world");
    }

    @Test
    @DisplayName("the cap never pulls simulation distance below where it is")
    void capLeavesSimulationAlone() throws Exception {
        WorldSettings ws = settings();
        ws.maxSimDistance = 12;
        clientReports("world", 6);
        World world = BukkitStubs.world("world", 10, MAX_VIEW, 1);

        int[] out = (int[]) computeTarget.invoke(engine, world, ws, 10, MAX_VIEW, 5.0, false, 1.0);

        assertTrue(out[0] >= 10, "one player's video settings must not slow farms for everyone: sim " + out[0]);
        assertTrue(out[1] < MAX_VIEW, "the view distance is still capped");
        assertTrue(out[0] <= out[1], "view >= sim is an invariant of the whole engine");
    }

    @Test
    @DisplayName("the cap holds back a simulation increase instead of keeping the view up for it")
    void capBlocksSimIncrease() throws Exception {
        WorldSettings ws = settings();
        ws.maxSimDistance = 12;
        clientReports("world", 6);
        World world = BukkitStubs.world("world", 6, MAX_VIEW, 1);

        int[] out = (int[]) computeTarget.invoke(engine, world, ws, 6, MAX_VIEW, 5.0, false, 1.0);

        assertEquals(7, out[1], "highest client 6 + 1 headroom");
        assertTrue(out[0] >= 6 && out[0] <= 7, "sim may grow up to the cap, not past it: " + out[0]);
    }

    @Test
    @DisplayName("a lower client reading does not drop the cap right away")
    void highestIsHeld() throws Exception {
        clientReports("world", 8);
        assertEquals(9, target(1)[1]);

        clientReports("world", 6);

        assertEquals(9, target(1)[1], "a player switching dimensions must not make the world jump");
    }

    @Test
    @DisplayName("a higher client reading does not lift the cap right away")
    void higherReadingWaitsForHold() throws Exception {
        clientReports("world", 6);
        assertEquals(7, target(1)[1]);

        clientReports("world", 10);

        assertEquals(7, target(1)[1], "a short visitor must not raise the distance and have it cut again");
    }

    @Test
    @DisplayName("the cap names itself as the reason")
    void capIsTheReason() throws Exception {
        clientReports("world", 8);

        int[] out = target(1);

        assertEquals(DistanceEngine.WHY_CLIENT_CAP, out[2]);
        assertEquals(8, out[3]);
    }

    @Test
    @DisplayName("headroom 0 caps exactly at the client value")
    void zeroHeadroom() throws Exception {
        clientReports("world", 10);
        config.clientViewCapHeadroom = 0;

        assertEquals(10, target(1)[1]);
    }
}
