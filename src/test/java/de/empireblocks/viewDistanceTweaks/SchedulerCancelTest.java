package de.empireblocks.viewDistanceTweaks;

import de.empireblocks.viewDistanceTweaks.util.SchedulerAdapter;
import org.bukkit.Bukkit;
import org.bukkit.Server;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitScheduler;
import org.bukkit.scheduler.BukkitTask;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Every repeating task has to be cancellable, not just the most recent one.
 *
 * The adapter kept a single BukkitTask field, so a second runRepeating() overwrote the
 * first and cancelAll() cancelled only the newer one. Nothing needed two repeating tasks
 * until the update re-check was added - at which point the engine's per-tick driver would
 * have gone on running against a disabled plugin after a reload or an unload, which on
 * Paper means a task calling into a plugin that is no longer there.
 */
class SchedulerCancelTest {

    /** Tasks handed out by the stub scheduler, so the test can see what was cancelled. */
    private static final List<boolean[]> HANDED_OUT = new ArrayList<>();

    @BeforeAll
    static void installServer() throws Exception {
        BukkitScheduler scheduler = (BukkitScheduler) Proxy.newProxyInstance(
                BukkitScheduler.class.getClassLoader(),
                new Class<?>[]{BukkitScheduler.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "runTaskTimer" -> {
                        boolean[] cancelled = new boolean[1];
                        HANDED_OUT.add(cancelled);
                        yield (BukkitTask) Proxy.newProxyInstance(
                                BukkitTask.class.getClassLoader(),
                                new Class<?>[]{BukkitTask.class},
                                (p2, m2, a2) -> switch (m2.getName()) {
                                    case "cancel"   -> { cancelled[0] = true; yield null; }
                                    case "hashCode" -> System.identityHashCode(p2);
                                    case "equals"   -> p2 == a2[0];
                                    case "toString" -> "BukkitTask[stub]";
                                    default -> throw new UnsupportedOperationException(m2.getName());
                                });
                    }
                    case "hashCode" -> 1;
                    case "equals"   -> proxy == args[0];
                    case "toString" -> "Scheduler[stub]";
                    default -> throw new UnsupportedOperationException("BukkitScheduler." + method.getName());
                });

        Server server = (Server) Proxy.newProxyInstance(
                Server.class.getClassLoader(), new Class<?>[]{Server.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getScheduler" -> scheduler;
                    case "getLogger"    -> java.util.logging.Logger.getLogger("VdtTestServer");
                    case "getName", "getVersion", "getBukkitVersion" -> "test";
                    case "hashCode" -> 1;
                    case "equals"   -> proxy == args[0];
                    case "toString" -> "TestServer";
                    default -> throw new UnsupportedOperationException("Server." + method.getName());
                });
        Field field = Bukkit.class.getDeclaredField("server");
        field.setAccessible(true);
        field.set(null, server);
    }

    private static Plugin plugin() {
        return (Plugin) Proxy.newProxyInstance(
                Plugin.class.getClassLoader(), new Class<?>[]{Plugin.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getLogger" -> java.util.logging.Logger.getLogger("VdtTestPlugin");
                    case "hashCode"  -> 1;
                    case "equals"    -> proxy == args[0];
                    case "toString"  -> "Plugin[stub]";
                    default -> throw new UnsupportedOperationException("Plugin." + method.getName());
                });
    }

    @Test
    @DisplayName("cancelAll cancels every repeating task, not only the last one registered")
    void cancelAllCancelsEveryTask() {
        HANDED_OUT.clear();
        SchedulerAdapter adapter = new SchedulerAdapter(plugin());

        adapter.runRepeating(() -> {}, 1L, 1L);        // the engine's per-tick driver
        adapter.runRepeating(() -> {}, 100L, 100L);    // the update re-check

        assertEquals(2, HANDED_OUT.size(), "both tasks were registered");

        adapter.cancelAll();

        assertTrue(HANDED_OUT.get(0)[0],
                "the first task survived cancelAll() - it would keep running after a reload");
        assertTrue(HANDED_OUT.get(1)[0], "the second task was cancelled");
    }
}
