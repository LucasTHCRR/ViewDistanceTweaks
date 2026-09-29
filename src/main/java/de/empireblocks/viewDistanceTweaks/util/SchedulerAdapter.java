package de.empireblocks.viewDistanceTweaks.util;

import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitTask;

import java.lang.reflect.Method;
import java.util.function.Consumer;

/** Runs tasks on either the classic Bukkit scheduler or Folia's regionized schedulers. */
public final class SchedulerAdapter {

    private final Plugin  plugin;
    private final boolean folia;

    // Folia handles, resolved once at construction. Null on Paper.
    private Object globalScheduler;
    private Object asyncScheduler;
    private Method globalRunAtFixedRate;
    private Method globalRunDelayed;
    private Method globalRun;
    private Method globalCancelTasks;
    private Method asyncRunNow;
    private Method entityGetScheduler;
    private Method entityRun;
    private Method entityRunDelayed;
    private Object regionScheduler;
    private Method regionExecute;

    /** Paper only; Folia cancels everything at once via cancelTasks(plugin). */
    private final java.util.List<BukkitTask> repeatingTasks = new java.util.ArrayList<>();

    public SchedulerAdapter(Plugin plugin) {
        this.plugin = plugin;
        this.folia = detectFolia();
        if (folia) {
            try {
                globalScheduler = Bukkit.class.getMethod("getGlobalRegionScheduler").invoke(null);
                asyncScheduler  = Bukkit.class.getMethod("getAsyncScheduler").invoke(null);

                Class<?> global = globalScheduler.getClass();
                globalRunAtFixedRate = global.getMethod("runAtFixedRate", Plugin.class, Consumer.class, long.class, long.class);
                globalRunDelayed     = global.getMethod("runDelayed", Plugin.class, Consumer.class, long.class);
                globalRun            = global.getMethod("run", Plugin.class, Consumer.class);
                globalCancelTasks    = global.getMethod("cancelTasks", Plugin.class);

                asyncRunNow = asyncScheduler.getClass().getMethod("runNow", Plugin.class, Consumer.class);

                // Work that touches a chunk has to run on the thread owning that chunk's
                // region - see runForChunk().
                regionScheduler = Bukkit.class.getMethod("getRegionScheduler").invoke(null);
                regionExecute = regionScheduler.getClass().getMethod(
                        "execute", Plugin.class, World.class, int.class, int.class, Runnable.class);

                entityGetScheduler = Class.forName("org.bukkit.entity.Entity").getMethod("getScheduler");
                Class<?> entityScheduler = Class.forName("io.papermc.paper.threadedregions.scheduler.EntityScheduler");
                entityRun        = entityScheduler.getMethod("run", Plugin.class, Consumer.class, Runnable.class);
                entityRunDelayed = entityScheduler.getMethod("runDelayed", Plugin.class, Consumer.class, Runnable.class, long.class);
            } catch (Throwable t) {
                // Folia was detected but its scheduler surface doesn't look the way we
                // expect (API change, or a fork that only half-implements it). Fall back
                // rather than dying at startup - the Bukkit path may still work.
                plugin.getLogger().warning("Folia detected but its schedulers could not be resolved ("
                        + t + ") - falling back to the Bukkit scheduler.");
                globalScheduler = null;
            }
        }
    }

    /** True if this server is Folia (or a fork exposing its regionized schedulers). */
    public boolean isFolia() {
        return folia && globalScheduler != null;
    }

    public String platformName() {
        return isFolia() ? "Folia (regionized schedulers)" : "Paper/Bukkit (main-thread scheduler)";
    }

    private static boolean detectFolia() {
        try {
            Class.forName("io.papermc.paper.threadedregions.RegionizedServer");
            return true;
        } catch (ClassNotFoundException e) {
            return false;
        }
    }

    // -------------------------------------------------------------------------
    // Global tasks
    // -------------------------------------------------------------------------

    /**
     * Starts the repeating driver task. Folia rejects an initial delay or period of 0,
     * so both are clamped to at least 1 tick - which is what the engine wants anyway.
     */
    public void runRepeating(Runnable task, long initialDelayTicks, long periodTicks) {
        long delay  = Math.max(initialDelayTicks, 1L);
        long period = Math.max(periodTicks, 1L);
        if (isFolia()) {
            invoke(globalRunAtFixedRate, globalScheduler, plugin, wrap(task), delay, period);
        } else {
            repeatingTasks.add(Bukkit.getScheduler().runTaskTimer(plugin, task, initialDelayTicks, period));
        }
    }

    /** Runs on the next tick of the global/main thread. */
    public void runGlobal(Runnable task) {
        if (isFolia()) {
            invoke(globalRun, globalScheduler, plugin, wrap(task));
        } else {
            Bukkit.getScheduler().runTask(plugin, task);
        }
    }

    /** Runs after a delay on the global/main thread. Folia requires a delay of >= 1. */
    public void runGlobalLater(Runnable task, long delayTicks) {
        long delay = Math.max(delayTicks, 1L);
        if (isFolia()) {
            invoke(globalRunDelayed, globalScheduler, plugin, wrap(task), delay);
        } else {
            Bukkit.getScheduler().runTaskLater(plugin, task, delay);
        }
    }

    public void runAsync(Runnable task) {
        if (isFolia()) {
            invoke(asyncRunNow, asyncScheduler, plugin, wrap(task));
        } else {
            Bukkit.getScheduler().runTaskAsynchronously(plugin, task);
        }
    }

    // -------------------------------------------------------------------------
    // Player-bound tasks
    // -------------------------------------------------------------------------

    /** Runs something that touches a single player's state. */
    public boolean runForPlayerNow(Player player, Runnable task) {
        if (!isFolia()) {
            task.run();
            return true;
        }
        try {
            Object entityScheduler = entityGetScheduler.invoke(player);
            // The third argument is the "retired" callback, invoked if the entity is
            // removed before the task runs - nothing to do for us in that case.
            entityRun.invoke(entityScheduler, plugin, wrap(task), (Runnable) () -> {});
            return true;
        } catch (Throwable t) {
            plugin.getLogger().warning("Could not schedule a per-player task on Folia: " + t);
            return false;
        }
    }

    /** Delayed variant of {@link #runForPlayerNow}. Folia requires a delay of >= 1. */
    public void runForPlayerLater(Player player, Runnable task, long delayTicks) {
        long delay = Math.max(delayTicks, 1L);
        if (!isFolia()) {
            Bukkit.getScheduler().runTaskLater(plugin, task, delay);
            return;
        }
        try {
            Object entityScheduler = entityGetScheduler.invoke(player);
            entityRunDelayed.invoke(entityScheduler, plugin, wrap(task), (Runnable) () -> {}, delay);
        } catch (Throwable t) {
            plugin.getLogger().warning("Could not schedule a delayed per-player task on Folia: " + t);
        }
    }

    // -------------------------------------------------------------------------
    // Chunk-bound tasks
    // -------------------------------------------------------------------------

    /** Runs something that touches one chunk, on the thread allowed to touch it. */
    public boolean runForChunk(World world, int chunkX, int chunkZ, Runnable task) {
        if (!isFolia() || regionExecute == null) {
            task.run();
            return true;
        }
        try {
            regionExecute.invoke(regionScheduler, plugin, world, chunkX, chunkZ, task);
            return true;
        } catch (Throwable t) {
            plugin.getLogger().warning("Could not schedule a chunk task on Folia: " + t);
            return false;
        }
    }

    // -------------------------------------------------------------------------
    // Shutdown
    // -------------------------------------------------------------------------

    public void cancelAll() {
        if (isFolia()) {
            invoke(globalCancelTasks, globalScheduler, plugin);
        } else {
            for (BukkitTask task : repeatingTasks) task.cancel();
            repeatingTasks.clear();
        }
    }

    // -------------------------------------------------------------------------
    // Reflection plumbing
    // -------------------------------------------------------------------------

    /** Folia's schedulers hand the ScheduledTask to a Consumer; we just ignore it. */
    private static Consumer<Object> wrap(Runnable task) {
        return ignored -> task.run();
    }

    private void invoke(Method method, Object target, Object... args) {
        try {
            method.invoke(target, args);
        } catch (Throwable t) {
            plugin.getLogger().severe("Folia scheduler call " + method.getName() + " failed: " + t);
        }
    }
}
