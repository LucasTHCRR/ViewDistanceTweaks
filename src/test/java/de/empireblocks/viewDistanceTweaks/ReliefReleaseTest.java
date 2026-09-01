package de.empireblocks.viewDistanceTweaks;

import de.empireblocks.viewDistanceTweaks.config.VdtConfig;
import de.empireblocks.viewDistanceTweaks.engine.EmergencyRelief;
import org.bukkit.World;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * That emergency relief can always be lifted again.
 *
 * Relief clears a world's weather and freezes its clock, so the thing that matters most
 * about it is that it ends. The only path back used to be at the very end of
 * DistanceEngine#checkWorld(), behind six early returns — and two of those stay reachable
 * while relief is engaged. A world that recovered its tick time while free heap stayed low
 * hit the memory-safeguard return every cycle and never reached the check; a temporary
 * override did the same permanently, because that return is the method's first statement.
 */
class ReliefReleaseTest {

    private VdtConfig config() {
        VdtConfig c = new VdtConfig();
        c.reliefEnabled = true;
        c.reliefRecoverMspt = 30.0;
        c.decreaseMsptThreshold = 47.0;
        return c;
    }

    /** Marks a world as under relief without needing a server to clear its weather. */
    @SuppressWarnings("unchecked")
    private void markActive(EmergencyRelief relief, String world) throws Exception {
        Field f = EmergencyRelief.class.getDeclaredField("active");
        f.setAccessible(true);
        ((Set<String>) f.get(relief)).add(world);
    }

    /** A Plugin whose getServer().getWorld() returns a loaded world, so per-world figures apply. */
    private org.bukkit.plugin.Plugin pluginWithWorld(org.bukkit.World world) {
        Object server = java.lang.reflect.Proxy.newProxyInstance(
                org.bukkit.Server.class.getClassLoader(),
                new Class<?>[]{org.bukkit.Server.class},
                (p, m, a) -> switch (m.getName()) {
                    case "getWorld"  -> world;
                    case "getLogger" -> java.util.logging.Logger.getLogger("test");
                    case "hashCode"  -> 1;
                    case "equals"    -> p == a[0];
                    case "toString"  -> "TestServer";
                    default -> throw new UnsupportedOperationException("Server." + m.getName());
                });
        return (org.bukkit.plugin.Plugin) java.lang.reflect.Proxy.newProxyInstance(
                org.bukkit.plugin.Plugin.class.getClassLoader(),
                new Class<?>[]{org.bukkit.plugin.Plugin.class},
                (p, m, a) -> switch (m.getName()) {
                    case "getServer" -> server;
                    case "getLogger" -> java.util.logging.Logger.getLogger("test");
                    case "hashCode"  -> 2;
                    case "equals"    -> p == a[0];
                    case "toString"  -> "TestPlugin";
                    default -> throw new UnsupportedOperationException("Plugin." + m.getName());
                });
    }

    /** A Plugin whose getServer().getWorld() reports the world as gone. */
    private org.bukkit.plugin.Plugin pluginWithoutWorlds() {
        Object server = java.lang.reflect.Proxy.newProxyInstance(
                org.bukkit.Server.class.getClassLoader(),
                new Class<?>[]{org.bukkit.Server.class},
                (p, m, a) -> switch (m.getName()) {
                    case "getWorld" -> null;                       // unloaded meanwhile
                    case "getLogger" -> java.util.logging.Logger.getLogger("test");
                    case "hashCode" -> 1;
                    case "equals"   -> p == a[0];
                    case "toString" -> "TestServer";
                    default -> throw new UnsupportedOperationException("Server." + m.getName());
                });
        return (org.bukkit.plugin.Plugin) java.lang.reflect.Proxy.newProxyInstance(
                org.bukkit.plugin.Plugin.class.getClassLoader(),
                new Class<?>[]{org.bukkit.plugin.Plugin.class},
                (p, m, a) -> switch (m.getName()) {
                    case "getServer" -> server;
                    case "getLogger" -> java.util.logging.Logger.getLogger("test");
                    case "hashCode"  -> 2;
                    case "equals"    -> p == a[0];
                    case "toString"  -> "TestPlugin";
                    default -> throw new UnsupportedOperationException("Plugin." + m.getName());
                });
    }

    @Test
    @DisplayName("recovered tick time lifts relief without going through checkWorld")
    void releaseDoesNotDependOnCheckWorld() throws Exception {
        EmergencyRelief relief = new EmergencyRelief(pluginWithoutWorlds(), config());
        markActive(relief, "world");
        assertTrue(relief.hasActive(), "relief starts engaged");

        // The engine never reaches evaluate() this cycle — memory blocks the increase, or a
        // temporary override returned first. releaseRecovered() is what runs instead.
        relief.releaseRecovered(12.0);

        assertFalse(relief.hasActive(),
                "a world that recovered must not stay frozen because checkWorld returned early");
    }

    @Test
    @DisplayName("relief stays engaged while the server is still busy")
    void staysEngagedUntilRecovered() throws Exception {
        EmergencyRelief relief = new EmergencyRelief(pluginWithoutWorlds(), config());
        markActive(relief, "world");

        relief.releaseRecovered(44.0);   // below the decrease threshold, above recover
        assertTrue(relief.hasActive(),
                "lifting at anything short of recover-below-mspt would flap around the trigger");

        relief.releaseRecovered(30.0);   // exactly at the boundary
        assertTrue(relief.hasActive(), "the boundary itself is not yet recovered");

        relief.releaseRecovered(29.9);
        assertFalse(relief.hasActive(), "just past it, relief lifts");
    }

    @Test
    @DisplayName("nothing engaged means nothing to do")
    void noopWhenIdle() {
        EmergencyRelief relief = new EmergencyRelief(pluginWithoutWorlds(), config());
        relief.releaseRecovered(1.0);
        assertFalse(relief.hasActive());
    }

    @Test
    @DisplayName("engage and release read the same per-world scale, so relief cannot flap")
    void perWorldReleaseUsesTheSameScaleAsEngage() throws Exception {
        // With per-world attribution on, a world can be judged at up to twice the
        // server-wide figure. Releasing on the server-wide figure while engaging on the
        // per-world one would hand the world back while its own reading still says
        // overloaded, and the next check would engage it again — every cycle, forever.
        // config(): decrease threshold 40, recover below 30.
        org.bukkit.World world = BukkitStubs.world("world", 8, 10, 2);
        EmergencyRelief relief = new EmergencyRelief(pluginWithWorld(world), config());
        markActive(relief, "world");

        // Server-wide 29 looks recovered; this world carries twice its share, so its own
        // figure is 58 and it is still very much overloaded.
        relief.releaseRecovered(29.0, w -> 58.0);
        assertTrue(relief.hasActive(),
                "a world still over its own budget must not be released on the server-wide figure");

        // Once its own figure recovers too, it lifts.
        relief.releaseRecovered(29.0, w -> 20.0);
        assertFalse(relief.hasActive(), "recovered on its own scale, so relief lifts");
    }

}
