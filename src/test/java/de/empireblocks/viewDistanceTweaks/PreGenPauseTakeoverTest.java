package de.empireblocks.viewDistanceTweaks;

import de.empireblocks.viewDistanceTweaks.config.VdtConfig;
import de.empireblocks.viewDistanceTweaks.engine.ChunkGenTracker;
import de.empireblocks.viewDistanceTweaks.engine.MsptTracker;
import de.empireblocks.viewDistanceTweaks.engine.PreGenerator;
import de.empireblocks.viewDistanceTweaks.util.SchedulerAdapter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An operator has to be able to pause a run the engine has already paused by itself.
 *
 * pause() returned early whenever the run was paused at all, and that also covers the
 * AUTOMATIC pause the engine sets for players online, high MSPT or a tight heap. So
 * /vdt pregen pause during one of those changed nothing while the command replied
 * "paused" - and the moment the blocker cleared, tick() lifted its own pause and the run
 * carried straight on. What separates the two is autoPaused, not paused.
 *
 * The state is written directly rather than driven through tick(): reaching the automatic
 * pause for real needs a loaded world, a live MSPT reading and a plugin for the progress
 * file, none of which say anything about the branch under test.
 */
class PreGenPauseTakeoverTest {

    private PreGenerator generator() {
        return generator(new VdtConfig());
    }

    private PreGenerator generator(VdtConfig config) {
        return new PreGenerator(null, config, new MsptTracker(config), new ChunkGenTracker(config),
                new SchedulerAdapter(null));
    }

    /**
     * A config whose every tick() call finds a blocker, without needing a server.
     *
     * The memory floor is the first thing currentBlocker() looks at and the only one that
     * asks nothing of Bukkit. A live JVM always holds some heap, so free is always under
     * 100% and the blocker is certain to fire.
     */
    private VdtConfig alwaysBlocked() {
        VdtConfig config = new VdtConfig();
        config.pregenTickInterval = 1;
        config.memorySafeguardEnabled = true;
        config.pregenMinFreeMemoryPercent = 100.0;
        return config;
    }

    private String reasonField(PreGenerator pregen) {
        return pregen.pauseReason();
    }

    private void set(PreGenerator pregen, String field, boolean value) throws Exception {
        Field f = PreGenerator.class.getDeclaredField(field);
        f.setAccessible(true);
        f.setBoolean(pregen, value);
    }

    private boolean get(PreGenerator pregen, String field) throws Exception {
        Field f = PreGenerator.class.getDeclaredField(field);
        f.setAccessible(true);
        return f.getBoolean(pregen);
    }

    /**
     * pause() records the pause and then writes the progress file, which wants a plugin this
     * test does not have. Every field the assertions read is set before that write, so the
     * throw is swallowed here rather than papered over with a null check in production code.
     */
    private void pause(PreGenerator pregen) {
        try {
            pregen.pause();
        } catch (NullPointerException persistingWithoutAPlugin) {
            // Expected: save() -> plugin.getDataFolder(). Nothing above it can throw.
        }
    }

    /** Puts the run where the engine's own throttle would: paused, but not by a person. */
    private PreGenerator autoPausedRun() throws Exception {
        PreGenerator pregen = generator();
        set(pregen, "running", true);
        set(pregen, "paused", true);
        set(pregen, "autoPaused", true);
        return pregen;
    }

    @Test
    @DisplayName("pausing a run the engine auto-paused makes it an operator pause")
    void pauseTakesOverAnAutomaticPause() throws Exception {
        PreGenerator pregen = autoPausedRun();

        pause(pregen);

        assertTrue(pregen.isPaused(), "the run stays paused");
        assertFalse(get(pregen, "autoPaused"),
                "an automatic pause the operator has taken over is no longer automatic - "
                        + "left set, tick() lifts it again as soon as the blocker clears");
        assertEquals("paused by an operator", pregen.pauseReason(),
                "and the reason has to name the operator, not the blocker that got there first");
    }

    @Test
    @DisplayName("an operator pause is not overwritten by pausing again")
    void secondPauseChangesNothing() throws Exception {
        PreGenerator pregen = generator();
        set(pregen, "running", true);
        pause(pregen);
        assertEquals("paused by an operator", pregen.pauseReason());

        pause(pregen);

        assertTrue(pregen.isPaused());
        assertFalse(get(pregen, "autoPaused"));
        assertEquals("paused by an operator", pregen.pauseReason());
    }

    @Test
    @DisplayName("a run that is not running cannot be paused")
    void pausingAStoppedRunDoesNothing() throws Exception {
        PreGenerator pregen = generator();

        pause(pregen);

        assertFalse(pregen.isPaused(), "there is no run to pause");
        assertEquals("", pregen.pauseReason());
    }

    @Test
    @DisplayName("a blocker does not turn an operator pause into an automatic one")
    void operatorPauseSurvivesABlocker() throws Exception {
        PreGenerator pregen = generator(alwaysBlocked());
        set(pregen, "running", true);
        pause(pregen);
        assertFalse(get(pregen, "autoPaused"), "precondition: this is an operator pause");

        pregen.tick();

        // The bug: the blocker branch set autoPaused unconditionally, so the release at the
        // bottom of tick() lifted this pause as soon as the blocker cleared. An operator who
        // typed /vdt pregen pause found the run going again minutes later.
        assertTrue(pregen.isPaused(), "the run stays paused");
        assertFalse(get(pregen, "autoPaused"),
                "an operator pause must not be relabelled as automatic - relabelled, it gets "
                        + "released the moment the blocker clears");
        assertEquals("paused by an operator", reasonField(pregen),
                "and /vdt pregen status has to keep naming the operator, not the blocker");
    }

    @Test
    @DisplayName("a run stopped by an operator is not restarted by a passing blocker")
    void stoppedRunStaysStopped() throws Exception {
        PreGenerator pregen = generator(alwaysBlocked());
        set(pregen, "running", true);
        try {
            pregen.stop();
        } catch (NullPointerException persistingWithoutAPlugin) {
            // save() -> plugin.getDataFolder(); every field asserted below is set before it.
        }

        pregen.tick();
        pregen.tick();

        assertTrue(pregen.isPaused());
        assertFalse(get(pregen, "autoPaused"),
                "handleRequestFailure() calls stop() precisely so a refused chunk request is "
                        + "not retried; that only holds while the pause stays an operator one");
    }

    @Test
    @DisplayName("the automatic pause still engages on a run nobody paused")
    void automaticPauseStillEngages() throws Exception {
        PreGenerator pregen = generator(alwaysBlocked());
        set(pregen, "running", true);

        pregen.tick();

        assertTrue(pregen.isPaused(), "the blocker still has to stop the run");
        assertTrue(get(pregen, "autoPaused"),
                "and it is the engine's own pause, so it lifts again by itself");
        assertTrue(reasonField(pregen).startsWith("free heap"),
                "the reason names the blocker: " + reasonField(pregen));
    }
}
