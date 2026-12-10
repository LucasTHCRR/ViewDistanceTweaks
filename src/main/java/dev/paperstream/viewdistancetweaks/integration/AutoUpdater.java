package dev.paperstream.viewdistancetweaks.integration;

import de.empireblocks.updaterapi.UpdateVersion;
import org.bukkit.Bukkit;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.util.concurrent.atomic.AtomicBoolean;

/** Downloads a newer release through the updater-api and stages it for the next server start. */
public final class AutoUpdater {

    public enum Status { DISABLED, UP_TO_DATE, ALREADY_STAGED, STAGED, FAILED }

    /** Outcome of one attempt, plus a line suitable for a command sender. */
    public record Result(Status status, String version, String detail) {}

    private final JavaPlugin plugin;
    private final UpdateChecker checker;

    /** Guards against two downloads at once. */
    private final AtomicBoolean running = new AtomicBoolean(false);

    public AutoUpdater(JavaPlugin plugin, UpdateChecker checker) {
        this.plugin = plugin;
        this.checker = checker;
    }

    /**
     * Downloads the newest compatible version into the update folder if it is newer than
     * what is running. Blocking - call from {@code scheduler.runAsync}.
     *
     * @param ownJar this plugin's own jar file, used only for its file name
     */
    public Result run(File ownJar) {
        if (!running.compareAndSet(false, true)) {
            return new Result(Status.FAILED, null, "a download is already in progress");
        }
        try {
            return download(ownJar);
        } finally {
            running.set(false);
        }
    }

    private Result download(File ownJar) {
        UpdateVersion target = checker.getLatest();
        if (target == null || checker.api() == null) {
            return new Result(Status.FAILED, null, "no version information available (run the check first)");
        }
        if (!checker.isNewerAvailable()) {
            return new Result(Status.UP_TO_DATE, target.versionNumber(), null);
        }
        // Without a published hash there is no way to prove the file arrived intact.
        if (!target.hasHash()) {
            return new Result(Status.FAILED, target.versionNumber(),
                    "the file has no published hash, so it will not be installed");
        }
        de.empireblocks.updaterapi.AutoUpdater.Result result =
                new de.empireblocks.updaterapi.AutoUpdater(checker.api(), checker.userAgent())
                        .stage(target, ownJar, Bukkit.getUpdateFolderFile());
        Status status = switch (result.status()) {
            case STAGED -> Status.STAGED;
            case ALREADY_STAGED -> Status.ALREADY_STAGED;
            case UP_TO_DATE -> Status.UP_TO_DATE;
            case DISABLED -> Status.DISABLED;
            default -> Status.FAILED;
        };
        return new Result(status, result.version(), result.detail());
    }

    /** Logs the outcome of an automatic (not command-triggered) run. */
    public void logResult(Result result) {
        switch (result.status()) {
            case STAGED -> {
                plugin.getLogger().warning("=====================================");
                plugin.getLogger().warning("Downloaded ViewDistanceTweaks " + result.version() + ".");
                plugin.getLogger().warning("It will be installed on the next server restart.");
                plugin.getLogger().warning("=====================================");
            }
            case ALREADY_STAGED -> plugin.getLogger().info("ViewDistanceTweaks " + result.version()
                    + " is already waiting in the update folder - restart to apply it.");
            case FAILED -> plugin.getLogger().warning("Auto-update failed: " + result.detail());
            default -> { /* UP_TO_DATE and DISABLED are not worth a line of their own */ }
        }
    }
}
