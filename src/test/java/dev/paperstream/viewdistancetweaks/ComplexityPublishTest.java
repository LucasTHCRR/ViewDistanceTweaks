package dev.paperstream.viewdistancetweaks;

import dev.paperstream.viewdistancetweaks.config.VdtConfig;
import dev.paperstream.viewdistancetweaks.engine.ComplexityWeigher;
import dev.paperstream.viewdistancetweaks.engine.PlayerSnapshot;
import dev.paperstream.viewdistancetweaks.util.SchedulerAdapter;
import org.bukkit.Chunk;
import org.bukkit.World;
import org.bukkit.block.BlockState;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/** The sampled multiplier has to survive the end of the pass that measured it. */
class ComplexityPublishTest {

    private static final double DEFAULT_WEIGHT = 2.5;

    private static Chunk chunk() {
        return (Chunk) Proxy.newProxyInstance(
                Chunk.class.getClassLoader(),
                new Class<?>[]{Chunk.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getTileEntities" -> new BlockState[0];
                    case "hashCode"        -> 1;
                    case "equals"          -> proxy == args[0];
                    case "toString"        -> "Chunk[stub]";
                    default -> throw new UnsupportedOperationException("Chunk." + method.getName());
                });
    }

    private static World world(String name) {
        Chunk chunk = chunk();
        return (World) Proxy.newProxyInstance(
                World.class.getClassLoader(),
                new Class<?>[]{World.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getName"        -> name;
                    case "isChunkLoaded"  -> true;
                    case "getChunkAt"     -> chunk;
                    case "hashCode"       -> name.hashCode();
                    case "equals"         -> proxy == args[0];
                    case "toString"       -> "World[" + name + "]";
                    default -> throw new UnsupportedOperationException("World." + method.getName());
                });
    }

    /** A snapshot holding one player, filled directly: refresh() needs a live server. */
    @SuppressWarnings("unchecked")
    private static PlayerSnapshot snapshotWithOnePlayer(String worldName) throws Exception {
        PlayerSnapshot snapshot = new PlayerSnapshot(new SchedulerAdapter(null), null, null);
        Field f = PlayerSnapshot.class.getDeclaredField("snaps");
        f.setAccessible(true);
        UUID id = UUID.randomUUID();
        ((Map<UUID, PlayerSnapshot.Snap>) f.get(snapshot))
                .put(id, new PlayerSnapshot.Snap(id, worldName, 0, 0, false, false, 0));
        return snapshot;
    }

    @Test
    @DisplayName("the measured multiplier is what gets published, not 1.0")
    void measuredMultiplierSurvivesThePass() throws Exception {
        VdtConfig config = new VdtConfig();
        config.complexityWeightingEnabled = true;
        config.complexityDefaultWeight = DEFAULT_WEIGHT;
        config.complexitySampleChunks = 8;
        config.complexityWeights = new HashMap<>();

        ComplexityWeigher weigher = new ComplexityWeigher(config, new SchedulerAdapter(null));
        World world = world("sampled");

        weigher.refresh(List.of(world), snapshotWithOnePlayer("sampled"));

        double multiplier = weigher.multiplierFor("sampled");
        assertNotEquals(1.0, multiplier,
                "1.0 is the value the overwrite produced - the sample was thrown away again");
        assertEquals(DEFAULT_WEIGHT, multiplier, 1.0e-9,
                "every sampled chunk is an empty one, so the answer is the default weight");
    }

    @Test
    @DisplayName("a world nobody is standing in reports a neutral multiplier")
    void emptyWorldIsNeutral() throws Exception {
        VdtConfig config = new VdtConfig();
        config.complexityWeightingEnabled = true;
        config.complexityDefaultWeight = DEFAULT_WEIGHT;
        config.complexitySampleChunks = 8;
        config.complexityWeights = new HashMap<>();

        ComplexityWeigher weigher = new ComplexityWeigher(config, new SchedulerAdapter(null));
        weigher.refresh(List.of(world("empty")), snapshotWithOnePlayer("somewhere else"));

        assertEquals(1.0, weigher.multiplierFor("empty"), 1.0e-9,
                "no players, nothing sampled, so the world must not be weighted at all");
    }
}
