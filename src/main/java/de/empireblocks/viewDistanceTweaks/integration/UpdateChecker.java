package de.empireblocks.viewDistanceTweaks.integration;

import de.empireblocks.viewDistanceTweaks.util.SchedulerAdapter;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;

// polls Modrinth for the latest version. checkForUpdates() blocks, call it via runTaskAsynchronously
public final class UpdateChecker {

    private final JavaPlugin       plugin;
    private final String           modrinthProjectId;
    private final SchedulerAdapter scheduler;

    private volatile String latestVersion = null; // null = not checked yet

    public UpdateChecker(JavaPlugin plugin, String modrinthProjectId, SchedulerAdapter scheduler) {
        this.plugin = plugin;
        this.modrinthProjectId = modrinthProjectId;
        this.scheduler = scheduler;
    }

    public String getLatestVersion() {
        return latestVersion;
    }

    public void checkForUpdates() {
        HttpURLConnection conn = null;
        try {
            URL url = new URL("https://api.modrinth.com/v2/project/" + modrinthProjectId + "/version");
            conn = (HttpURLConnection) url.openConnection();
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
            scheduler.runGlobal(() -> {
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
        } finally {
            if (conn != null) conn.disconnect();
        }
    }
}
