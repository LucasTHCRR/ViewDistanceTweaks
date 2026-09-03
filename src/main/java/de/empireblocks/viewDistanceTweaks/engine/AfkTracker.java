package de.empireblocks.viewDistanceTweaks.engine;

import de.empireblocks.viewDistanceTweaks.config.VdtConfig;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.lang.reflect.Method;
import java.time.Duration;

/**
 * Decides whether a player counts as AFK.
 *
 * Primary source is Paper's own {@code Player#getIdleDuration()}, which needs no
 * third-party plugin. If EssentialsX is installed its AFK state is preferred, because
 * admins and players already think in terms of "the /afk list" - a player who typed
 * /afk should be treated as AFK immediately, without waiting out afk-time-minutes.
 *
 * The Essentials call goes through reflection so EssentialsX stays a genuinely optional
 * soft dependency rather than a compile-time one.
 */
public final class AfkTracker {

    private final Plugin    plugin;
    private final VdtConfig config;

    private Object  essentials;          // com.earth2me.essentials.Essentials
    private Method  essGetUser;          // Essentials#getUser(Player) -> User
    private Method  userIsAfk;           // User#isAfk() -> boolean
    private boolean essentialsBroken = false;

    public AfkTracker(Plugin plugin, VdtConfig config) {
        this.plugin = plugin;
        this.config = config;
    }

    /** Resolved after all plugins have loaded, so EssentialsX is guaranteed to be up. */
    public void hookEssentials() {
        essentials = null;
        essentialsBroken = false;
        if (!config.afkUseEssentials) return;

        Plugin ess = Bukkit.getPluginManager().getPlugin("Essentials");
        if (ess == null || !ess.isEnabled()) return;

        try {
            essGetUser = ess.getClass().getMethod("getUser", Player.class);
            userIsAfk  = Class.forName("com.earth2me.essentials.User").getMethod("isAfk");
            essentials = ess;
            plugin.getLogger().info("AFK throttling: using EssentialsX AFK state.");
        } catch (Throwable t) {
            plugin.getLogger().info("AFK throttling: EssentialsX found but its AFK API could not be resolved ("
                    + t.getClass().getSimpleName() + ") - falling back to Paper's idle timer.");
        }
    }

    /**
     * Whether this player counts as idle.
     *
     * FIX (Folia): getIdleDuration() reads the player's own state, so this may only be
     * called from that player's region thread. Both callers now are: the per-player
     * override sweep dispatches the whole evaluation there, and PlayerSnapshot asks each
     * region for its own players. The count for /vdt status and bStats comes from that
     * snapshot rather than from a loop over every player, which no single thread could
     * legally run.
     */
    public boolean isAfk(Player player) {
        if (!config.afkThrottleEnabled) return false;

        if (essentials != null && !essentialsBroken) {
            try {
                Object user = essGetUser.invoke(essentials, player);
                if (user != null) return (boolean) userIsAfk.invoke(user);
            } catch (Throwable t) {
                // Log once, then stop trying - a per-player exception every sweep would
                // flood the console far faster than it would help anyone.
                essentialsBroken = true;
                plugin.getLogger().warning("AFK throttling: EssentialsX AFK lookup failed ("
                        + t + ") - using Paper's idle timer from now on.");
            }
        }

        try {
            Duration idle = player.getIdleDuration();
            return idle != null && idle.toMinutes() >= config.afkTimeMinutes;
        } catch (Throwable t) {
            return false; // not a Paper server, or the API moved - never guess "AFK"
        }
    }

    public boolean isUsingEssentials() {
        return essentials != null && !essentialsBroken;
    }
}
