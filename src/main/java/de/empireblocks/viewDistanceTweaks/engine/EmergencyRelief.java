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

    /**
     * The daylight-cycle gamerule.
     *
     * FIX: this was GameRule.DO_DAYLIGHT_CYCLE, which is deprecated and marked for removal
     * in the Paper API — three warnings, and a build failure on whichever release finally
     * drops it. Its successor is GameRules.ADVANCE_TIME, but that class only exists from
     * 1.21.11 on and this plugin still loads on 1.21.x, where naming it directly would be a
     * NoClassDefFoundError instead.
     *
     * So the rule is resolved once, at class load, from whichever source the running server
     * has: the unambiguous legacy name first, because "doDaylightCycle" says exactly which
     * rule is meant on every version that still answers to it, and the new constant only if
     * that lookup has stopped working. If neither is there the field stays null and
     * freeze-time reports itself unavailable rather than taking the plugin down with it.
     */
    private static final GameRule<Boolean> DAYLIGHT_CYCLE = resolveDaylightCycle();

    @SuppressWarnings({"deprecation", "removal", "unchecked"})
    private static GameRule<Boolean> resolveDaylightCycle() {
        try {
            GameRule<Boolean> byName = GameRule.getByName("doDaylightCycle");
            if (byName != null) return byName;
        } catch (Throwable ignored) {
            // The whole lookup is gone; fall through to the constant below.
        }
        try {
            Object rule = Class.forName("org.bukkit.GameRules").getField("ADVANCE_TIME").get(null);
            if (rule instanceof GameRule<?> g) return (GameRule<Boolean>) g;
        } catch (Throwable ignored) {
            // Older server without the new class, or renamed again.
        }
        return null;
    }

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
        boolean froze = false;
        if (config.reliefFreezeTime && DAYLIGHT_CYCLE != null) {
            Boolean current = world.getGameRuleValue(DAYLIGHT_CYCLE);
            originalDaylight.put(name, current == null || current);
            world.setGameRule(DAYLIGHT_CYCLE, false);
            froze = true;
        } else if (config.reliefFreezeTime) {
            // Configured on, but this server has no gamerule we can drive. Saying so beats
            // a line claiming the clock was frozen when it is still running.
            plugin.getLogger().warning("[" + name + "] freeze-time is enabled but this server exposes no "
                    + "daylight-cycle gamerule — only the weather part of emergency relief is available.");
        }

        active.add(name);
        // FIX: the line used to name both measures whatever was actually taken, so a server
        // with clear-weather off read "weather cleared" while nothing had touched it.
        StringBuilder what = new StringBuilder();
        if (config.reliefClearWeather) what.append("weather cleared");
        if (config.reliefClearWeather && froze) what.append(" and ");
        if (froze) what.append("daylight cycle frozen");
        if (what.isEmpty()) what.append("nothing left to shed");
        plugin.getLogger().warning("[" + name + "] Emergency relief engaged: distances are at minimum and the server "
                + "is still overloaded — " + what + ".");
    }

    public void restore(World world) {
        String name = world.getName();
        if (!active.remove(name)) return;

        Boolean storm = originalStorm.remove(name);
        Boolean thunder = originalThunder.remove(name);
        if (storm != null) world.setStorm(storm);
        if (thunder != null) world.setThundering(thunder);

        Boolean daylight = originalDaylight.remove(name);
        if (daylight != null && DAYLIGHT_CYCLE != null) world.setGameRule(DAYLIGHT_CYCLE, daylight);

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
        releaseRecovered(currentMspt, world -> currentMspt);
    }

    /**
     * Releases every world whose own figure has recovered.
     *
     * <p>Takes a per-world figure rather than one number because engaging and releasing have
     * to agree on what "overloaded" means. With per-world-mspt on, a world can be judged at
     * twice the server-wide figure; releasing it on the server-wide one would hand it back
     * while its own reading still says overloaded, and the next check would engage it again
     * immediately. That flapping is exactly what reliefRecoverMspt exists to prevent, so the
     * two sides read the same scale.
     */
    public void releaseRecovered(double globalMspt, java.util.function.ToDoubleFunction<World> msptOf) {
        if (active.isEmpty()) return;
        for (String name : Set.copyOf(active)) {
            World world = plugin.getServer().getWorld(name);
            // A world that is gone has no per-world figure to ask for, so it is judged by
            // the server-wide one — and is only dropped once that has recovered, which is
            // what this did before per-world attribution existed.
            double mspt = world == null ? globalMspt : msptOf.applyAsDouble(world);
            if (mspt >= config.reliefRecoverMspt) continue;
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
