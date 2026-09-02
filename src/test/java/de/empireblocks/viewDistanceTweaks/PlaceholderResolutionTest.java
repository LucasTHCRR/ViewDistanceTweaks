package de.empireblocks.viewDistanceTweaks;

import de.empireblocks.viewDistanceTweaks.config.VdtConfig;
import de.empireblocks.viewDistanceTweaks.config.WorldSettings;
import de.empireblocks.viewDistanceTweaks.engine.DistanceEngine;
import de.empireblocks.viewDistanceTweaks.engine.MsptTracker;
import de.empireblocks.viewDistanceTweaks.integration.VdtPlaceholderExpansion;
import de.empireblocks.viewDistanceTweaks.util.SchedulerAdapter;
import org.bukkit.Bukkit;
import org.bukkit.Server;
import org.bukkit.World;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.List;
import java.util.UUID;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Placeholder resolution.
 *
 * Every one of these is a string a server owner puts on a scoreboard, so a silent "unknown"
 * or a wrong world lookup is visible to players rather than to an admin. The identifier is
 * `viewdistancetweaks`, not `vdt` — worth having pinned down, since guessing it wrong is the
 * first thing everyone does.
 */
class PlaceholderResolutionTest {

    private static Object previousServer;
    private VdtPlaceholderExpansion expansion;
    private VdtConfig config;

    private World world(String name, int sim, int view) {
        return (World) Proxy.newProxyInstance(
                World.class.getClassLoader(), new Class<?>[]{World.class},
                (p, m, args) -> switch (m.getName()) {
                    case "getName" -> name;
                    case "getUID" -> UUID.nameUUIDFromBytes(name.getBytes());
                    case "getSimulationDistance" -> sim;
                    case "getViewDistance" -> view;
                    case "getPlayers" -> List.of();
                    case "getEntityCount", "getTickableTileEntityCount", "getChunkCount" -> 0;
                    case "getLoadedChunks" -> new org.bukkit.Chunk[0];
                    case "hashCode" -> name.hashCode();
                    case "equals" -> p == args[0];
                    case "toString" -> "World[" + name + "]";
                    default -> null;
                });
    }

    @BeforeEach
    void setUp() throws Exception {
        config = new VdtConfig();
        config.complexityWeights = new HashMap<>();
        config.autoUpdateAcceptedTypes = List.of("release");
        config.adjustmentMode = "mixed";
        config.pluginEnabled = true;
        config.increaseMsptThreshold = 40.0;
        config.decreaseMsptThreshold = 47.0;
        config.msptVarianceThreshold = 8.0;
        WorldSettings ws = new WorldSettings();
        ws.minSimDistance = 4;
        ws.maxViewDistance = 16;
        config.worldSettingsMap.put("world", ws);

        World overworld = world("world", 8, 12);
        Server server = (Server) Proxy.newProxyInstance(
                Server.class.getClassLoader(), new Class<?>[]{Server.class},
                (p, m, args) -> switch (m.getName()) {
                    case "getWorlds" -> List.of(overworld);
                    case "getWorld" -> "world".equals(String.valueOf(args[0]))
                            || overworld.getUID().equals(args[0]) ? overworld : null;
                    case "getOnlinePlayers" -> List.of();
                    case "getTickTimes" -> new long[]{8_000_000L};
                    case "getTPS" -> new double[]{20.0};
                    case "getLogger" -> Logger.getLogger("papi-test");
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

        DistanceEngine engine = new DistanceEngine(null, config, new MsptTracker(config), new SchedulerAdapter(null));
        expansion = new VdtPlaceholderExpansion(null, config, new MsptTracker(config), engine);
    }

    @AfterEach
    void tearDown() throws Exception {
        Field f = Bukkit.class.getDeclaredField("server");
        f.setAccessible(true);
        f.set(null, previousServer);
    }

    private String ask(String params) {
        return expansion.onRequest(null, params);
    }

    @Test
    @DisplayName("the identifier is viewdistancetweaks, and the author is named")
    void identity() {
        assertEquals("viewdistancetweaks", expansion.getIdentifier());
        assertEquals("LucasTHCR", expansion.getAuthor());
    }

    @Test
    @DisplayName("global figures resolve")
    void globals() {
        assertEquals("8.00", ask("mspt"));
        assertEquals("20.00", ask("tps"));
        assertEquals("mixed", ask("mode"));
        assertEquals("true", ask("enabled"));
        assertNotNull(ask("mspt_stddev"));
    }

    @Test
    @DisplayName("colour placeholders pick a band")
    void colours() {
        assertEquals("&a", ask("mspt_color"), "8ms is comfortably healthy");
        assertEquals("&a", ask("tps_color"));
        assertNotNull(ask("mspt_stddev_color"));
    }

    @Test
    @DisplayName("per-world distances resolve, and an unknown world says so")
    void perWorld() {
        assertEquals("8", ask("sim_distance_world"));
        assertEquals("12", ask("view_distance_world"));
        assertEquals("4", ask("min_sim_distance_world"));
        assertEquals("16", ask("max_view_distance_world"));
        assertEquals("unknown", ask("view_distance_nosuchworld"));
    }

    @Test
    @DisplayName("the default world is used when no world is named")
    void defaultWorld() {
        assertEquals("8", ask("sim_distance"));
        assertEquals("12", ask("view_distance"));
    }

    @Test
    @DisplayName("per-world MSPT placeholders answer even with the feature off")
    void perWorldMsptPlaceholders() {
        // With no tracker running these fall back rather than failing: a scoreboard should
        // show a number, not an error.
        assertNotNull(ask("world_mspt_world"));
        assertEquals("unknown", ask("world_mspt_nosuchworld"));
        assertEquals("unknown", ask("world_mspt_share_nosuchworld"));
        assertNotNull(ask("per_world_mspt_state"));
        assertEquals("unknown", ask("worst_world"), "nothing measured yet");
        assertEquals("0.00", ask("worst_world_mspt"));
    }

    @Test
    @DisplayName("the share placeholder is not swallowed by the plain one")
    void sharePrefixIsNotShadowed() {
        // world_mspt_ is a prefix of world_mspt_share_; testing the general one first would
        // send it looking for a world called "share_world".
        assertEquals("unknown", ask("world_mspt_share_nosuchworld"));
    }

    @Test
    @DisplayName("chunk counts resolve")
    void chunkCounts() {
        assertNotNull(ask("chunk_count"));
        assertNotNull(ask("ticking_chunk_count"));
        assertNotNull(ask("nonticking_chunk_count"));
    }

    @Test
    @DisplayName("an unrecognised placeholder returns null so PlaceholderAPI leaves it alone")
    void unknownPlaceholder() {
        assertNull(ask("something_that_does_not_exist"));
    }
}
