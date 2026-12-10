package dev.paperstream.viewdistancetweaks;

import dev.paperstream.viewdistancetweaks.config.VdtConfig;
import dev.paperstream.viewdistancetweaks.engine.ChunkGenTracker;
import dev.paperstream.viewdistancetweaks.engine.MsptTracker;
import dev.paperstream.viewdistancetweaks.engine.PreGenerator;
import dev.paperstream.viewdistancetweaks.util.SchedulerAdapter;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Server;
import org.bukkit.World;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The zero-player trigger must not rebuild ground it has already finished. */
class PreGenCompletedAreaTest {

    @BeforeAll
    static void installServer() throws Exception {
        Server server = (Server) Proxy.newProxyInstance(
                Server.class.getClassLoader(),
                new Class<?>[]{Server.class},
                (proxy, method, args) -> switch (method.getName()) {
                    // The trigger only fires on an empty server, which is the case it is for.
                    case "getOnlinePlayers" -> Collections.emptyList();
                    case "getWorld"         -> "world".equals(args[0]) ? WORLD : null;
                    case "getLogger"        -> java.util.logging.Logger.getLogger("VdtTestServer");
                    case "getName", "getVersion", "getBukkitVersion" -> "test";
                    case "hashCode" -> 1;
                    case "equals"   -> proxy == args[0];
                    case "toString" -> "TestServer";
                    default -> throw new UnsupportedOperationException(
                            "test stub has no answer for Server." + method.getName());
                });
        Field field = Bukkit.class.getDeclaredField("server");
        field.setAccessible(true);
        field.set(null, server);
    }

    /** Spawn sits at 0,0, so the area the trigger wants is centred on chunk 0,0. */
    private static final World WORLD = (World) Proxy.newProxyInstance(
            World.class.getClassLoader(),
            new Class<?>[]{World.class},
            (proxy, method, args) -> switch (method.getName()) {
                case "getName"          -> "world";
                case "getSpawnLocation" -> new Location(null, 0, 64, 0);
                case "hashCode" -> "world".hashCode();
                case "equals"   -> proxy == args[0];
                case "toString" -> "World[world]";
                default -> throw new UnsupportedOperationException(
                        "test stub has no answer for World." + method.getName());
            });

    private VdtConfig config;

    private PreGenerator trigger(String completed) throws Exception {
        config = new VdtConfig();
        config.pregenEnabled   = true;
        config.pregenAutoStart = true;
        config.pregenAutoWorld = "world";
        config.pregenAutoRadius = 3;
        config.pregenMaxRadius  = 1000;

        PreGenerator pregen = new PreGenerator(null, config, new MsptTracker(config),
                new ChunkGenTracker(config), new SchedulerAdapter(null));
        // Neither file is read here: loadState() and loadCompleted() both want a data folder,
        // and the branch under test is which area the trigger picks, not how it is stored.
        set(pregen, "stateProbed", true);
        set(pregen, "completedProbed", true);
        set(pregen, "completedSignature", completed);
        return pregen;
    }

    private void set(PreGenerator pregen, String field, Object value) throws Exception {
        Field f = PreGenerator.class.getDeclaredField(field);
        f.setAccessible(true);
        if (value instanceof Boolean b) f.setBoolean(pregen, b);
        else f.set(pregen, value);
    }

    private void autoStart(PreGenerator pregen) throws Exception {
        Method m = PreGenerator.class.getDeclaredMethod("maybeAutoStart");
        m.setAccessible(true);
        m.invoke(pregen);
    }

    @Test
    @DisplayName("an area a previous automatic run finished is not started over")
    void finishedAreaIsNotRebuilt() throws Exception {
        // Exactly what finish() records for this world, centre and radius.
        PreGenerator pregen = trigger("world:0:0:3");

        // Two things are asserted at once, and both matter. isRunning() is the behaviour;
        // not throwing is the evidence it never reached start(), which writes the progress
        // file through a plugin this test does not have. Before the fix it got that far.
        assertDoesNotThrow(() -> autoStart(pregen),
                "the trigger must stop at the marker, not walk into starting the run again");
        assertFalse(pregen.isRunning(),
                "the area is already built - starting it again re-probes every chunk in it");
    }

    @Test
    @DisplayName("a different area is still started")
    void unfinishedAreaStillRuns() throws Exception {
        // The same world and centre, but the admin has since raised the radius: that is new
        // work, and the marker must not be read as "this world is done forever".
        PreGenerator pregen = trigger("world:0:0:2");

        try {
            autoStart(pregen);
        } catch (Exception expected) {
            // start() got as far as writing the progress file, which needs a plugin. That it
            // got there at all is the point of this case.
        }
        assertTrue(pregen.isRunning(),
                "a radius the marker does not cover is unfinished work and has to run");
    }
}
