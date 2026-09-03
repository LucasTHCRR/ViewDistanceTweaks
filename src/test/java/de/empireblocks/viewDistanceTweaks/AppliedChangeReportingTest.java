package de.empireblocks.viewDistanceTweaks;

import de.empireblocks.viewDistanceTweaks.config.VdtConfig;
import de.empireblocks.viewDistanceTweaks.config.WorldSettings;
import de.empireblocks.viewDistanceTweaks.engine.DistanceEngine;
import de.empireblocks.viewDistanceTweaks.engine.MsptTracker;
import de.empireblocks.viewDistanceTweaks.util.SchedulerAdapter;
import org.bukkit.Bukkit;
import org.bukkit.Server;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What the plugin says it changed has to be what it changed.
 *
 * applyDistances() skips the setter for a dimension the world excludes, then reported the
 * numbers it had been ASKED for rather than the ones the world ended up holding. A world
 * with exclude-simulation-distance therefore had its console line and its in-chat
 * announcement claim a simulation-distance change that never happened - while /vdt history,
 * which reads the same event, showed the true value. An admin comparing the two is being
 * told two different things about one change.
 */
class AppliedChangeReportingTest {

    private final List<String> announced = new ArrayList<>();

    private VdtConfig config;
    private DistanceEngine engine;

    /** A world whose distances the setters actually move, so a skipped setter is visible. */
    private World mutableWorld(String name, int[] sim, int[] view) {
        return (World) Proxy.newProxyInstance(
                World.class.getClassLoader(),
                new Class<?>[]{World.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getName"               -> name;
                    case "getSimulationDistance" -> sim[0];
                    case "getViewDistance"       -> view[0];
                    case "setSimulationDistance" -> { sim[0]  = (int) args[0]; yield null; }
                    case "setViewDistance"       -> { view[0] = (int) args[0]; yield null; }
                    case "getPlayers"            -> Collections.emptyList();
                    case "hashCode" -> name.hashCode();
                    case "equals"   -> proxy == args[0];
                    case "toString" -> "World[" + name + "]";
                    default -> throw new UnsupportedOperationException(
                            "test stub has no answer for World." + method.getName());
                });
    }

    /** One online player who holds viewdistancetweaks.notify and records what it is sent. */
    private Player listeningPlayer() {
        UUID id = UUID.randomUUID();
        return (Player) Proxy.newProxyInstance(
                Player.class.getClassLoader(),
                new Class<?>[]{Player.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "hasPermission" -> true;
                    case "sendMessage"   -> { announced.add((String) args[0]); yield null; }
                    case "getUniqueId"   -> id;
                    case "hashCode" -> id.hashCode();
                    case "equals"   -> proxy == args[0];
                    case "toString" -> "Player[test]";
                    default -> throw new UnsupportedOperationException(
                            "test stub has no answer for Player." + method.getName());
                });
    }

    @BeforeEach
    void setUp() throws Exception {
        announced.clear();

        List<Player> online = List.of(listeningPlayer());
        Server server = (Server) Proxy.newProxyInstance(
                Server.class.getClassLoader(),
                new Class<?>[]{Server.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getOnlinePlayers" -> online;
                    case "getLogger" -> java.util.logging.Logger.getLogger("VdtTestServer");
                    case "getName", "getVersion", "getBukkitVersion" -> "test";
                    case "hashCode" -> 1;
                    case "equals"   -> proxy == args[0];
                    case "toString" -> "TestServer";
                    default -> throw new UnsupportedOperationException(
                            "test stub has no answer for Server." + method.getName());
                });
        java.lang.reflect.Field field = Bukkit.class.getDeclaredField("server");
        field.setAccessible(true);
        field.set(null, server);

        config = new VdtConfig();
        config.adjustmentMode = "mixed";
        // The announcement is the only reporting path a headless test can read: the console
        // line goes through the plugin's logger, which needs a real JavaPlugin. Both are
        // built from the same two numbers, so covering one covers the other.
        config.logChanges = false;
        config.announceChangesInChat = true;
        config.announceFormat = "{world} sim {oldSim}->{newSim} view {oldView}->{newView}";

        engine = new DistanceEngine(null, config, new MsptTracker(config), new SchedulerAdapter(null));
    }

    @Test
    @DisplayName("an excluded simulation distance is not announced as having changed")
    void excludedSimulationIsReportedAsUnchanged() {
        WorldSettings ws = new WorldSettings();
        ws.excludeSimulation = true;
        config.worldSettingsMap.put("world", ws);

        int[] sim = {12};
        int[] view = {16};
        World world = mutableWorld("world", sim, view);

        engine.applyDistances(world, 4, 8, true, "test");

        assertEquals(12, sim[0], "the setter must not run for an excluded dimension");
        assertEquals(8, view[0], "view distance is managed and does change");
        assertEquals(1, announced.size(), "exactly one announcement");
        assertEquals("world sim 12->12 view 16->8", announced.get(0),
                "the announcement must report what the world holds, not what was requested");
    }

    @Test
    @DisplayName("a change that goes through is announced with its real numbers")
    void appliedChangeIsReportedAsApplied() {
        config.worldSettingsMap.put("world", new WorldSettings());

        int[] sim = {12};
        int[] view = {16};
        World world = mutableWorld("world", sim, view);

        engine.applyDistances(world, 6, 10, true, "test");

        assertEquals(6, sim[0]);
        assertEquals(10, view[0]);
        assertEquals("world sim 12->6 view 16->10", announced.get(0));
    }

    @Test
    @DisplayName("/vdt history records the same numbers the announcement carries")
    void historyAgreesWithTheAnnouncement() {
        WorldSettings ws = new WorldSettings();
        ws.excludeSimulation = true;
        config.worldSettingsMap.put("world", ws);

        engine.applyDistances(mutableWorld("world", new int[]{12}, new int[]{16}), 4, 8, true, "test");

        List<DistanceEngine.HistoryEntry> history = engine.getHistory();
        assertTrue(history.size() == 1, "one recorded change");
        DistanceEngine.HistoryEntry entry = history.get(0);
        assertEquals(12, entry.newSim(), "history already reported the applied value");
        assertTrue(announced.get(0).contains("sim 12->12"),
                "and the announcement now agrees with it");
    }
}
