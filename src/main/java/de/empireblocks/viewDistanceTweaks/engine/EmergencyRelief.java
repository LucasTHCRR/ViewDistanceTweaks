package de.empireblocks.viewDistanceTweaks.engine;

import de.empireblocks.viewDistanceTweaks.config.VdtConfig;
import org.bukkit.GameRule;
import org.bukkit.World;
import org.bukkit.plugin.Plugin;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Last-resort load shedding for a world that has run out of distance to give back.
 *
 * Once simulation and view distance both sit at their configured minimum and the server
 * is STILL over the decrease threshold, the engine has nothing left to take away. Rather
 * than let the server keep sinking, this sheds two cheaper-to-lose sources of load:
 * thunderstorms (extra light and weather updates) and the daylight cycle.
 *
 * Everything is restored once MSPT recovers below recover-below-mspt, and on plugin
 * disable — the original gamerule and weather state are remembered per world, so a
 * server that had the daylight cycle deliberately switched off keeps it off afterwards.
 */
public final class EmergencyRelief {

    private final Plugin    plugin;
    private final VdtConfig config;

    private final Set<String>              active          = new HashSet<>();
    private final Map<String, Boolean>     originalDaylight = new HashMap<>();
    private final Map<String, Boolean>     originalStorm    = new HashMap<>();
    private final Map<String, Boolean>     originalThunder  = new HashMap<>();

    public EmergencyRelief(Plugin plugin, VdtConfig config) {
        this.plugin = plugin;
        this.config = config;
    }

    public boolean isActive(String worldName) {
        return active.contains(worldName);
    }

    public boolean hasActive() {
        return !active.isEmpty();
    }

    public Set<String> activeWorlds() {
        return Set.copyOf(active);
    }

    /**
     * @param atMinimum   true if this world can't be reduced any further
     * @param currentMspt current average MSPT
     * @return true if relief was just engaged (for logging/history)
     */
    public boolean evaluate(World world, boolean atMinimum, double currentMspt) {
        if (!config.reliefEnabled) {
            if (!active.isEmpty()) restoreAll();
            return false;
        }

        String name = world.getName();
        boolean overloaded = currentMspt > config.decreaseMsptThreshold;

        if (active.contains(name)) {
            // Only give the world its weather and clock back once things are genuinely
            // calm again — using decreaseMsptThreshold here would flap on and off
            // around the same value that triggered it.
            if (currentMspt < config.reliefRecoverMspt) {
                restore(world);
            }
            return false;
        }

        if (!overloaded || !atMinimum) return false;

        engage(world);
        return true;
    }

    private void engage(World world) {
        String name = world.getName();

        if (config.reliefClearWeather) {
            originalStorm.put(name, world.hasStorm());
            originalThunder.put(name, world.isThundering());
            world.setThundering(false);
            world.setStorm(false);
        }
        if (config.reliefFreezeTime) {
            Boolean current = world.getGameRuleValue(GameRule.DO_DAYLIGHT_CYCLE);
            originalDaylight.put(name, current == null || current);
            world.setGameRule(GameRule.DO_DAYLIGHT_CYCLE, false);
        }

        active.add(name);
        plugin.getLogger().warning("[" + name + "] Emergency relief engaged: distances are at minimum and the server "
                + "is still overloaded — weather cleared and daylight cycle frozen.");
    }

    public void restore(World world) {
        String name = world.getName();
        if (!active.remove(name)) return;

        Boolean storm = originalStorm.remove(name);
        Boolean thunder = originalThunder.remove(name);
        if (storm != null) world.setStorm(storm);
        if (thunder != null) world.setThundering(thunder);

        Boolean daylight = originalDaylight.remove(name);
        if (daylight != null) world.setGameRule(GameRule.DO_DAYLIGHT_CYCLE, daylight);

        plugin.getLogger().info("[" + name + "] Emergency relief lifted: weather and daylight cycle restored.");
    }

    /**
     * Lifts relief on every world whose tick time has recovered, wherever we are called from.
     *
     * FIX: the only thing that could lift relief was evaluate(), which sits at the very end
     * of DistanceEngine#checkWorld() behind six early returns. Engaging was safe — those
     * branches only run when a world wants to grow, which cannot happen while it is pinned
     * at its minimum — but lifting was not. A world that engaged relief and then recovered
     * its tick time while free heap stayed low took the memory-safeguard return every cycle
     * and never reached the check, so its weather stayed cleared and its clock stayed frozen
     * for as long as memory was tight. A temporary override did the same thing permanently,
     * because that return is the first statement in the method.
     *
     * Recovery does not depend on any of that, so it is checked on its own.
     */
    public void releaseRecovered(double currentMspt) {
        if (active.isEmpty()) return;
        if (currentMspt >= config.reliefRecoverMspt) return;
        for (String name : Set.copyOf(active)) {
            World world = plugin.getServer().getWorld(name);
            if (world != null) restore(world);
            else forget(name);
        }
    }

    /** Drops the bookkeeping for a world that is no longer loaded. */
    private void forget(String name) {
        active.remove(name);
        originalStorm.remove(name);
        originalThunder.remove(name);
        originalDaylight.remove(name);
    }

    /** Called on /vdt reload and plugin disable so nothing stays frozen behind our back. */
    public void restoreAll() {
        for (String name : Set.copyOf(active)) {
            World world = plugin.getServer().getWorld(name);
            if (world != null) {
                restore(world);
            } else {
                // World was unloaded while relief was active - drop the bookkeeping.
                forget(name);
            }
        }
    }
}
