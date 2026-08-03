package de.empireblocks.viewDistanceTweaks.engine;

import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerJoinEvent;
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

    private void reapplyShortly(Player player) {
        BukkitScheduler scheduler = plugin.getServer().getScheduler();
        // 1 tick immediately (in case the world's own view distance is already settled),
        // then again a bit later to override whatever the join/teleport chunk-loading
        // pipeline sets afterwards.
        scheduler.runTask(plugin, () -> engine.applyPerPlayerFixedView(player));
        scheduler.runTaskLater(plugin, () -> engine.applyPerPlayerFixedView(player), 20L);
    }
}
