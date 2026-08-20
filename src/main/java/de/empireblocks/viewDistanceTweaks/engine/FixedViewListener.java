package de.empireblocks.viewDistanceTweaks.engine;

import de.empireblocks.viewDistanceTweaks.util.SchedulerAdapter;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.world.WorldUnloadEvent;

// without this, players with a fixed view/simulation distance see it flash back to the
// world default on join/respawn/world-change until the next sweep catches it - reapply
// right away instead
public final class FixedViewListener implements Listener {

    private final SchedulerAdapter scheduler;
    private final DistanceEngine   engine;

    public FixedViewListener(SchedulerAdapter scheduler, DistanceEngine engine) {
        this.scheduler = scheduler;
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

    // FIX: respawning re-sends the player's chunk view from the world's own distance,
    // which drops the per-player override the same way a world change does.
    @EventHandler
    public void onRespawn(PlayerRespawnEvent event) {
        reapplyShortly(event.getPlayer());
    }

    // FIX: without this the engine's applied-override maps kept an entry for every player
    // who had ever held the permission, for as long as the server ran.
    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        engine.forgetPlayer(event.getPlayer().getUniqueId());
    }

    // FIX: every per-world map in the engine is keyed by world name and nothing removed
    // entries for worlds that go away. Servers that create worlds at runtime accumulated
    // them for the whole process lifetime.
    @EventHandler
    public void onWorldUnload(WorldUnloadEvent event) {
        engine.forgetWorld(event.getWorld().getName());
    }

    private void reapplyShortly(Player player) {
        // Once on the next tick (in case the world's own distance is already settled),
        // then again a bit later to override whatever the join/teleport chunk-loading
        // pipeline sets afterwards.
        // force=true on both: the server assigned this player the world's distance
        // without going through the engine, so its cache must not short-circuit the call.
        // Routed through SchedulerAdapter so this lands on the player's own region
        // thread on Folia, which is the only thread allowed to touch them there.
        scheduler.runForPlayerLater(player, () -> {
            if (player.isOnline()) engine.applyPerPlayerOverrides(player, true);
        }, 1L);
        scheduler.runForPlayerLater(player, () -> {
            if (player.isOnline()) engine.applyPerPlayerOverrides(player, true);
        }, 20L);
    }
}
