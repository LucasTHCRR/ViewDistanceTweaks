package de.empireblocks.viewDistanceTweaks.integration;

import de.empireblocks.viewDistanceTweaks.integration.UpdateChecker.ModrinthVersion;
import org.bukkit.Bukkit;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.HexFormat;

/**
 * Downloads a newer release from Modrinth and stages it for the next server start.
 *
 * It never touches the running jar. Bukkit has an update folder for exactly this: a file
 * placed in {@code plugins/update/} under the SAME name as an installed plugin's jar is
 * moved into place on the next startup, before anything is loaded. Swapping a jar while
 * its classes are loaded would at best do nothing and at worst break the plugin mid-run,
 * so "download now, apply on restart" is the only safe shape for this.
 *
 * The only file this ever writes is named after this plugin's own jar, so it cannot
 * replace, damage or stage anything for another plugin even if Modrinth served something
 * unexpected.
 */
public final class AutoUpdater {

    /** Refuse anything absurd for a plugin jar — a sign the URL served something else. */
    private static final long MAX_DOWNLOAD_BYTES = 100L * 1024 * 1024;

    public enum Status { DISABLED, UP_TO_DATE, ALREADY_STAGED, STAGED, FAILED }

    /** Outcome of one attempt, plus a line suitable for a command sender. */
    public record Result(Status status, String version, String detail) {}

    private final JavaPlugin plugin;
    private final UpdateChecker checker;

    public AutoUpdater(JavaPlugin plugin, UpdateChecker checker) {
        this.plugin = plugin;
        this.checker = checker;
    }

    /**
     * Downloads the newest compatible version into the update folder if it is newer than
     * what is running. Blocking — call from {@code scheduler.runAsync}.
     *
     * @param ownJar this plugin's own jar file, used only for its file name
     */
    public Result run(java.io.File ownJar) {
        ModrinthVersion target = checker.getLatest();
        if (target == null) {
            return new Result(Status.FAILED, null, "no version information available (run the check first)");
        }

        String current = checker.currentVersion();
        if (UpdateChecker.compareVersions(target.versionNumber(), current) <= 0) {
            return new Result(Status.UP_TO_DATE, current, null);
        }

        if (ownJar == null || !ownJar.isFile()) {
            return new Result(Status.FAILED, target.versionNumber(),
                    "could not locate this plugin's own jar file");
        }

        try {
            Path updateDir = Bukkit.getUpdateFolderFile().toPath().toAbsolutePath().normalize();
            Path jarDir    = ownJar.getAbsoluteFile().toPath().normalize().getParent();

            // An empty settings.update-folder in bukkit.yml resolves to the plugins folder
            // itself. Staging under our own file name would then land ON the running jar
            // instead of beside it — replacing a jar whose classes are still being loaded,
            // which is precisely what the update folder exists to avoid. Refuse instead.
            if (jarDir != null && updateDir.equals(jarDir)) {
                return new Result(Status.FAILED, target.versionNumber(),
                        "the update folder resolves to the plugins folder itself — check "
                        + "settings.update-folder in bukkit.yml; refusing to overwrite the running jar");
            }

            Files.createDirectories(updateDir);

            // Must match the installed jar's name — that is how Bukkit pairs the two.
            Path staged = updateDir.resolve(ownJar.getName());

            if (Files.exists(staged) && target.sha512().equalsIgnoreCase(sha512Of(staged))) {
                return new Result(Status.ALREADY_STAGED, target.versionNumber(),
                        staged.toAbsolutePath().toString());
            }

            Path part = updateDir.resolve(ownJar.getName() + ".part");
            Files.deleteIfExists(part);

            String actualHash = download(target, part);

            if (!target.sha512().equalsIgnoreCase(actualHash)) {
                Files.deleteIfExists(part);
                return new Result(Status.FAILED, target.versionNumber(),
                        "SHA-512 mismatch — the download was corrupted or tampered with, discarded");
            }

            Files.move(part, staged, StandardCopyOption.REPLACE_EXISTING);
            return new Result(Status.STAGED, target.versionNumber(), staged.toAbsolutePath().toString());

        } catch (Exception e) {
            return new Result(Status.FAILED, target.versionNumber(), String.valueOf(e));
        }
    }

    /** Streams the file to disk and returns its SHA-512, computed on the way through. */
    private String download(ModrinthVersion target, Path dest) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(target.downloadUrl()).openConnection();
        try {
            conn.setRequestMethod("GET");
            conn.setRequestProperty("User-Agent", checker.userAgent());
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(60000);
            conn.setInstanceFollowRedirects(true);

            int code = conn.getResponseCode();
            if (code != 200) throw new IllegalStateException("download returned HTTP " + code);

            long declared = conn.getContentLengthLong();
            if (declared > MAX_DOWNLOAD_BYTES) {
                throw new IllegalStateException("refusing a " + declared + " byte download");
            }

            MessageDigest digest = MessageDigest.getInstance("SHA-512");
            long total = 0;

            try (InputStream in = conn.getInputStream();
                 OutputStream out = Files.newOutputStream(dest)) {
                byte[] buffer = new byte[8192];
                int read;
                while ((read = in.read(buffer)) != -1) {
                    total += read;
                    if (total > MAX_DOWNLOAD_BYTES) {
                        throw new IllegalStateException("download exceeded the size limit");
                    }
                    digest.update(buffer, 0, read);
                    out.write(buffer, 0, read);
                }
            }

            if (target.fileSize() > 0 && total != target.fileSize()) {
                throw new IllegalStateException("expected " + target.fileSize()
                        + " bytes but received " + total);
            }
            return HexFormat.of().formatHex(digest.digest());
        } finally {
            conn.disconnect();
        }
    }

    private static String sha512Of(Path file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-512");
        try (InputStream in = Files.newInputStream(file)) {
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) != -1) digest.update(buffer, 0, read);
        }
        return HexFormat.of().formatHex(digest.digest());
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
                    + " is already waiting in the update folder — restart to apply it.");
            case FAILED -> plugin.getLogger().warning("Auto-update failed: " + result.detail());
            default -> { /* UP_TO_DATE and DISABLED are not worth a line of their own */ }
        }
    }
}
