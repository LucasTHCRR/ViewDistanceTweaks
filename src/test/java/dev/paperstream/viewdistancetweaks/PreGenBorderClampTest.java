package dev.paperstream.viewdistancetweaks;

import dev.paperstream.viewdistancetweaks.config.VdtConfig;
import dev.paperstream.viewdistancetweaks.engine.ChunkGenTracker;
import dev.paperstream.viewdistancetweaks.engine.MsptTracker;
import dev.paperstream.viewdistancetweaks.engine.PreGenerator;
import dev.paperstream.viewdistancetweaks.util.SchedulerAdapter;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.WorldBorder;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * respect-world-border: a radius reaching past the border is clamped instead of generating
 * chunks nobody inside it can ever reach.
 *
 * The border is square, so the clamp is a straight chunk-space distance check on each axis -
 * these tests pin that arithmetic, not just "it clamps somehow".
 */
class PreGenBorderClampTest {

    /** A world whose border is centred at (0,0) with the given side length, in blocks. */
    private World worldWithBorder(double sizeBlocks) {
        WorldBorder border = (WorldBorder) Proxy.newProxyInstance(
                WorldBorder.class.getClassLoader(), new Class<?>[]{WorldBorder.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getSize"   -> sizeBlocks;
                    case "getCenter" -> new Location(null, 0, 0, 0);
                    case "hashCode"  -> 1;
                    case "equals"    -> proxy == args[0];
                    case "toString"  -> "WorldBorder[" + sizeBlocks + "]";
                    default -> throw new UnsupportedOperationException(
                            "test stub has no answer for WorldBorder." + method.getName());
                });
        return (World) Proxy.newProxyInstance(
                World.class.getClassLoader(), new Class<?>[]{World.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getName"        -> "world";
                    case "getWorldBorder" -> border;
                    case "hashCode" -> "world".hashCode();
                    case "equals"   -> proxy == args[0];
                    case "toString" -> "World[world]";
                    default -> throw new UnsupportedOperationException(
                            "test stub has no answer for World." + method.getName());
                });
    }

    /** plugin is null on purpose: only reached after the assertion, inside save(). */
    private PreGenerator generator(VdtConfig config) {
        return new PreGenerator(null, config, new MsptTracker(config), new ChunkGenTracker(config),
                new SchedulerAdapter(null));
    }

    @Test
    @DisplayName("a border far bigger than the request changes nothing")
    void generousBorderDoesNotClamp() {
        VdtConfig config = new VdtConfig();
        config.pregenMaxRadius = 1000;
        config.pregenRespectWorldBorder = true;
        PreGenerator pregen = generator(config);

        // 100,000-block border: 3125 chunks of half-size, nowhere near the requested 10.
        try {
            pregen.start(worldWithBorder(100_000), 0, 0, 10, true);
        } catch (Exception ignored) {
            // save() needs a real plugin; the field this test cares about is set before that.
        }
        assertEquals(10, pregen.radius());
    }

    @Test
    @DisplayName("a radius reaching past the border is clamped down to what fits")
    void tooBigRadiusIsClampedToTheBorder() {
        VdtConfig config = new VdtConfig();
        config.pregenMaxRadius = 1000;
        config.pregenRespectWorldBorder = true;
        PreGenerator pregen = generator(config);

        // 400-block border around (0,0): half-size 200 blocks = 12.5 chunks, floored to 12.
        try {
            pregen.start(worldWithBorder(400), 0, 0, 50, true);
        } catch (Exception ignored) {
        }
        assertEquals(12, pregen.radius(), "half of 400 blocks is 12 whole chunks from the centre");
    }

    @Test
    @DisplayName("a border leaving no room at all is refused before anything is touched")
    void noRoomIsRefusedCleanly() {
        VdtConfig config = new VdtConfig();
        config.pregenMaxRadius = 1000;
        config.pregenRespectWorldBorder = true;
        PreGenerator pregen = generator(config);

        // 16-block border: half-size 8 blocks is under one whole chunk from the centre.
        String error = pregen.start(worldWithBorder(16), 0, 0, 50, true);

        assertNotNull(error, "no exception either - this must return before any field is touched");
        assertFalse(pregen.isRunning());
    }

    @Test
    @DisplayName("turning the option off leaves an oversized request unclamped")
    void canBeSwitchedOff() {
        VdtConfig config = new VdtConfig();
        config.pregenMaxRadius = 1000;
        config.pregenRespectWorldBorder = false;
        PreGenerator pregen = generator(config);

        try {
            pregen.start(worldWithBorder(16), 0, 0, 50, true);
        } catch (Exception ignored) {
        }
        assertEquals(50, pregen.radius(), "the border must be ignored entirely with the option off");
    }
}
