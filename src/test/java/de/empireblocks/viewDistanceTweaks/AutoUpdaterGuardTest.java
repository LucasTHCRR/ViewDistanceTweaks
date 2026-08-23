package de.empireblocks.viewDistanceTweaks;

import de.empireblocks.viewDistanceTweaks.integration.AutoUpdater;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The guards around downloading a jar and putting it where the server will install it.
 *
 * run() is reachable from the startup check and from /vdt update download, both async.
 * Overlapping calls wrote the same .part file from two threads, and the hash mismatch that
 * followed was reported as "corrupted or tampered with" — which reads as an attack rather
 * than as this plugin racing itself.
 */
class AutoUpdaterGuardTest {

    private AutoUpdater updater() {
        // Neither field is dereferenced on the paths under test.
        return new AutoUpdater(null, null);
    }

    private AtomicBoolean runningFlag(AutoUpdater u) throws Exception {
        Field f = AutoUpdater.class.getDeclaredField("running");
        f.setAccessible(true);
        return (AtomicBoolean) f.get(u);
    }

    @Test
    @DisplayName("a second download while one is running is refused, not raced")
    void concurrentRunIsRefused() throws Exception {
        AutoUpdater updater = updater();
        runningFlag(updater).set(true);          // a download is already under way

        AutoUpdater.Result second = updater.run(new java.io.File("whatever.jar"));

        assertEquals(AutoUpdater.Status.FAILED, second.status());
        assertTrue(second.detail().contains("already in progress"), second.detail());
        assertNotEquals("SHA-512 mismatch", second.detail(),
                "the collision must not be reported as tampering");
    }

    @Test
    @DisplayName("even a failure that throws releases the guard")
    void guardIsReleasedAfterAThrow() throws Exception {
        AutoUpdater updater = updater();
        assertTrue(!runningFlag(updater).get(), "idle to begin with");

        // A null checker makes the attempt blow up rather than return. That is the case
        // worth pinning down: if the guard were released on the normal path only, one
        // exception would block every download for the rest of the server's uptime, and
        // nothing would say why.
        try {
            updater.run(new java.io.File("whatever.jar"));
        } catch (RuntimeException expected) {
            // the attempt failing is not what is under test
        }

        assertTrue(!runningFlag(updater).get(),
                "a throw must still release the guard, or nothing downloads again this session");
    }
}
