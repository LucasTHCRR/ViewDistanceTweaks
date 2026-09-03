package de.empireblocks.viewDistanceTweaks;

import de.empireblocks.viewDistanceTweaks.config.VdtConfig;
import de.empireblocks.viewDistanceTweaks.engine.ComplexityWeigher;
import de.empireblocks.viewDistanceTweaks.engine.PlayerSnapshot;
import de.empireblocks.viewDistanceTweaks.util.SchedulerAdapter;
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

/**
 * The sampled multiplier has to survive the end of the pass that measured it.
 *
 * It did not. The pass published from whichever sample finished last, spotted as
 * "outstanding hit zero", and then wrote 1.0 after the dispatch loop if outstanding was
 * already zero by then. On Paper every dispatch runs inline, so that was always the case:
 * the measured value was overwritten with 1.0 on every cycle and use-complexity-weighting
 * did nothing at all, on every server that is not Folia, without a line anywhere to say so.
 *
 * The chunks here carry no tile entities, so the answer must be exactly the configured
 * default weight - a value deliberately different from 1.0, because 1.0 is what the bug
 * produced and a test that cannot tell the two apart proves nothing.
 */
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
                .put(id, new PlayerSnapshot.Snap(id, worldName, 0, 0, false, false));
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
