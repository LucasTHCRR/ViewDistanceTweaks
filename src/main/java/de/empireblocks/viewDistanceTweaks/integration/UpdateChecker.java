package de.empireblocks.viewDistanceTweaks.integration;

import org.bukkit.Bukkit;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * Polls the Modrinth API for the latest published version. Safe to call from
 * any thread — {@link #checkForUpdates()} does blocking I/O itself and should
 * be invoked via {@code runTaskAsynchronously}.
 */
public final class UpdateChecker {

    private final JavaPlugin plugin;
    private final String     modrinthProjectId;

    private volatile String latestVersion = null; // null = not checked yet

    public UpdateChecker(JavaPlugin plugin, String modrinthProjectId) {
        this.plugin = plugin;
        this.modrinthProjectId = modrinthProjectId;
    }

    public String getLatestVersion() {
        return latestVersion;
    }

    public void checkForUpdates() {
        try {
            URL url = new URL("https://api.modrinth.com/v2/project/" + modrinthProjectId + "/version");
            HttpURLConnection conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("GET");
            conn.setRequestProperty("User-Agent", "ViewDistanceTweaks/" + plugin.getDescription().getVersion());
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(5000);

            if (conn.getResponseCode() != 200) return;

            StringBuilder sb = new StringBuilder();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream()))) {
                String line;
                while ((line = br.readLine()) != null) sb.append(line);
            }

            // Simple JSON parsing: extract the first "version_number" value
            String json = sb.toString();
            int idx = json.indexOf("\"version_number\"");
            if (idx == -1) return;
            int start = json.indexOf("\"", idx + 17) + 1;
            int end   = json.indexOf("\"", start);
            if (start <= 0 || end <= start) return;

            latestVersion = json.substring(start, end);
            String current = plugin.getDescription().getVersion();

            // Log on the main thread
            Bukkit.getScheduler().runTask(plugin, () -> {
                if (!latestVersion.equals(current)) {
                    plugin.getLogger().warning("=====================================");
                    plugin.getLogger().warning("Update available: " + current + " -> " + latestVersion);
                    plugin.getLogger().warning("https://modrinth.com/project/" + modrinthProjectId);
                    plugin.getLogger().warning("=====================================");
                } else {
                    plugin.getLogger().info("Plugin is up to date. (" + current + ")");
                }
            });

        } catch (Exception e) {
            plugin.getLogger().warning("Update check failed: " + e.getMessage());
        }
    }
}
