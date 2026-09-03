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
        VdtConfig config = new VdtConfig();
        return new PreGenerator(null, config, new MsptTracker(config), new ChunkGenTracker(config),
                new SchedulerAdapter(null));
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
}
