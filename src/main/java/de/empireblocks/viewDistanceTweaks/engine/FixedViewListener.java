package de.empireblocks.viewDistanceTweaks.engine;

import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitScheduler;

// without this, fixed-view players see their distance flash back to the world default on
// join/world-change until the next scheduled check catches it - reapply right away instead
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

    // FIX: respawning re-sends the player's chunk view from the world's own view distance,
    // which drops the per-player override the same way a world change does.
    @EventHandler
    public void onRespawn(PlayerRespawnEvent event) {
        reapplyShortly(event.getPlayer());
    }

    // FIX: without this the engine's applied-override map kept an entry for every player
    // who had ever held the permission, for as long as the server ran.
    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        engine.forgetPlayer(event.getPlayer().getUniqueId());
    }

    private void reapplyShortly(Player player) {
        BukkitScheduler scheduler = plugin.getServer().getScheduler();
        // 1 tick immediately (in case the world's own view distance is already settled),
        // then again a bit later to override whatever the join/teleport chunk-loading
        // pipeline sets afterwards.
        // force=true on both: the server assigned this player the world's view distance
        // without going through the engine, so its cache must not short-circuit the call.
        scheduler.runTask(plugin, () -> {
            if (player.isOnline()) engine.applyPerPlayerFixedView(player, true);
        });
        scheduler.runTaskLater(plugin, () -> {
            if (player.isOnline()) engine.applyPerPlayerFixedView(player, true);
        }, 20L);
    }
}
