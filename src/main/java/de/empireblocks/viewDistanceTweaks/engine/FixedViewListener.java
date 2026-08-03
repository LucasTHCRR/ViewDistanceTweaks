package de.empireblocks.viewDistanceTweaks.engine;

import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitScheduler;

/**
 * FIX: per-player-fixed-view-distance previously only got (re-)applied on the shared
 * global check cadence (~every ticks-per-check). Both joining and switching worlds hand
 * the player a fresh, world-default view distance from the server itself, and — for a
 * player who's supposed to have a fixed override — that default stuck around until the
 * next scheduled cycle happened to run, which read to players as the plugin "randomly"
 * flashing their view distance back down before correcting itself seconds later.
 * Re-applying right on these two events (after a short delay, so it wins the race
 * against the game's own post-join/post-teleport chunk-distance assignment) closes
 * that window instead of waiting on the timer.
 */
public final class FixedViewListener implements Listener {

    private final JavaPlugin plugin;
    private final DistanceEngine engine;

    public FixedViewListener(JavaPlugin plugin, DistanceEngine engine) {
        this.plugin = plugin;
        this.engine = engine;
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        reapplyShortly(event.getPlayer());
    }

    @EventHandler
    public void onWorldChange(PlayerChangedWorldEvent event) {
        reapplyShortly(event.getPlayer());
    }

    private void reapplyShortly(Player player) {
        BukkitScheduler scheduler = plugin.getServer().getScheduler();
        // 1 tick immediately (in case the world's own view distance is already settled),
        // then again a bit later to override whatever the join/teleport chunk-loading
        // pipeline sets afterwards.
        scheduler.runTask(plugin, () -> engine.applyPerPlayerFixedView(player));
        scheduler.runTaskLater(plugin, () -> engine.applyPerPlayerFixedView(player), 20L);
    }
}
