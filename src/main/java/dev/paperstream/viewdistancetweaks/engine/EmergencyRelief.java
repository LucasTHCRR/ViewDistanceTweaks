package dev.paperstream.viewdistancetweaks.engine;

import dev.paperstream.viewdistancetweaks.config.VdtConfig;
import org.bukkit.GameRule;
import org.bukkit.World;
import org.bukkit.plugin.Plugin;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/** Last-resort load shedding for a world that has run out of distance to give back. */
public final class EmergencyRelief {

    /** The daylight-cycle gamerule. */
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
            // calm again - using decreaseMsptThreshold here would flap on and off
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
                    + "daylight-cycle gamerule - only the weather part of emergency relief is available.");
        }

        active.add(name);
        // The line used to name both measures whatever was actually taken, so a server
        // with clear-weather off read "weather cleared" while nothing had touched it.
        StringBuilder what = new StringBuilder();
        if (config.reliefClearWeather) what.append("weather cleared");
        if (config.reliefClearWeather && froze) what.append(" and ");
        if (froze) what.append("daylight cycle frozen");
        if (what.isEmpty()) what.append("nothing left to shed");
        plugin.getLogger().warning("[" + name + "] Emergency relief engaged: distances are at minimum and the server "
                + "is still overloaded - " + what + ".");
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

    /** Lifts relief on every world whose tick time has recovered, wherever we are called from. */
    public void releaseRecovered(double currentMspt) {
        releaseRecovered(currentMspt, world -> currentMspt);
    }

    /** Releases every world whose own figure has recovered. */
    public void releaseRecovered(double globalMspt, java.util.function.ToDoubleFunction<World> msptOf) {
        if (active.isEmpty()) return;
        for (String name : Set.copyOf(active)) {
            World world = plugin.getServer().getWorld(name);
            // A world that is gone has no per-world figure to ask for, so it is judged by
            // the server-wide one - and is only dropped once that has recovered, which is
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
