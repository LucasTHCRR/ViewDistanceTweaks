package dev.paperstream.viewdistancetweaks.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ConfigUpgradeHistoryTest {

    private static final int CURRENT = VdtConfig.CURRENT_CONFIG_VERSION;

    @TempDir
    Path dir;

    private static String read(String resource) throws Exception {
        try (InputStream in = ConfigUpgradeHistoryTest.class.getResourceAsStream(resource)) {
            assertNotNull(in, resource + " is missing");
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static String current() throws Exception {
        return read("/config.yml");
    }

    private static Set<String> topLevelKeys(String yaml) {
        Set<String> keys = new LinkedHashSet<>();
        Matcher m = Pattern.compile("^([A-Za-z0-9_-]+):", Pattern.MULTILINE).matcher(yaml);
        while (m.find()) keys.add(m.group(1));
        return keys;
    }

    @Test
    @DisplayName("every older config version has its shipped default file, and it carries its own number")
    void historyIsComplete() throws Exception {
        for (int v = 1; v < CURRENT; v++) {
            String file = read("/config-history/config-v" + v + ".yml");
            assertEquals(v, ConfigUpgrader.readVersion(file), "config-v" + v + ".yml declares another version");
        }
        assertEquals(CURRENT, ConfigUpgrader.readVersion(current()),
                "config.yml and CURRENT_CONFIG_VERSION disagree. When the version goes up, copy the "
                        + "previous config.yml to config-history/config-v<old>.yml first.");
    }

    @Test
    @DisplayName("a file from any older version ends up with every top-level block of the current one")
    void everyOldVersionArrivesComplete() throws Exception {
        for (int v = 1; v < CURRENT; v++) {
            Path user = dir.resolve("config-from-v" + v + ".yml");
            Files.writeString(user, read("/config-history/config-v" + v + ".yml"));
            ConfigUpgrader.Result result = ConfigUpgrader.upgrade(user, current(), CURRENT);
            assertEquals(null, result.failure(), "v" + v);
            Set<String> have = topLevelKeys(Files.readString(user));
            Set<String> missing = new LinkedHashSet<>(topLevelKeys(current()));
            missing.removeAll(have);
            assertTrue(missing.isEmpty(), "from v" + v + " still missing: " + missing);
            assertEquals(CURRENT, ConfigUpgrader.readVersion(Files.readString(user)), "v" + v);
        }
    }

    @Test
    @DisplayName("a block the admin deleted stays deleted when it is not new")
    void deletedBlockStaysDeleted() throws Exception {
        String previous = read("/config-history/config-v" + (CURRENT - 1) + ".yml");
        // memory-safeguard exists in both versions, so deleting it was the admin's decision
        String without = previous.replaceAll("(?s)\\n# =+\\n#   MEMORY SAFEGUARD.*?(?=\\n# =+\\n#   [A-Z])", "\n");
        assertFalse(topLevelKeys(without).contains("memory-safeguard"), "test setup: block not removed");
        Path user = dir.resolve("config.yml");
        Files.writeString(user, without);
        ConfigUpgrader.upgrade(user, current(), CURRENT);
        assertFalse(topLevelKeys(Files.readString(user)).contains("memory-safeguard"));
    }

    @Test
    @DisplayName("running it twice adds nothing the second time")
    void secondRunIsQuiet() throws Exception {
        Path user = dir.resolve("config.yml");
        Files.writeString(user, read("/config-history/config-v2.yml"));
        assertTrue(ConfigUpgrader.upgrade(user, current(), CURRENT).changedAnything());
        String after = Files.readString(user);
        ConfigUpgrader.Result second = ConfigUpgrader.upgrade(user, current(), CURRENT);
        assertFalse(second.changedAnything());
        assertEquals(after, Files.readString(user));
    }

    @Test
    @DisplayName("the previous file is kept as a backup")
    void backupIsKept() throws Exception {
        Path user = dir.resolve("config.yml");
        String old = read("/config-history/config-v3.yml");
        Files.writeString(user, old);
        ConfigUpgrader.upgrade(user, current(), CURRENT);
        assertEquals(old, Files.readString(dir.resolve("config.yml.bak")));
    }

    @Test
    @DisplayName("a current file is left completely alone")
    void currentFileUntouched() throws Exception {
        Path user = dir.resolve("config.yml");
        Files.writeString(user, current());
        ConfigUpgrader.Result result = ConfigUpgrader.upgrade(user, current(), CURRENT);
        assertFalse(result.changedAnything());
        assertEquals(current(), Files.readString(user));
    }

    @Test
    @DisplayName("a file without a version marker counts as the oldest one")
    void missingMarker() throws Exception {
        Path user = dir.resolve("config.yml");
        Files.writeString(user, read("/config-history/config-v1.yml").replaceFirst("(?m)^version:.*\\n", ""));
        ConfigUpgrader.Result result = ConfigUpgrader.upgrade(user, current(), CURRENT);
        assertEquals(null, result.failure());
        assertEquals(CURRENT, ConfigUpgrader.readVersion(Files.readString(user)));
    }

    @Test
    @DisplayName("update-checker: false is carried over to update-notify")
    void legacyKeyKeepsItsValue() throws Exception {
        Path user = dir.resolve("config.yml");
        String old = read("/config-history/config-v1.yml");
        String legacy = old.replaceFirst("(?m)^update-notify:.*$", "update-checker: false");
        if (legacy.equals(old)) legacy = old + "\nupdate-checker: false\n";
        Files.writeString(user, legacy);
        ConfigUpgrader.upgrade(user, current(), CURRENT);
        String after = Files.readString(user);
        assertTrue(Pattern.compile("(?m)^update-notify:\\s*false").matcher(after).find(), "value was replaced");
        assertFalse(Pattern.compile("(?m)^update-checker:").matcher(after).find());
    }

    @Test
    @DisplayName("a file saved with Windows line endings is upgraded too")
    void windowsLineEndings() throws Exception {
        Path user = dir.resolve("config.yml");
        Files.writeString(user, read("/config-history/config-v4.yml").replace("\n", "\r\n"));
        ConfigUpgrader.Result result = ConfigUpgrader.upgrade(user, current(), CURRENT);
        assertEquals(null, result.failure());
        assertTrue(topLevelKeys(Files.readString(user)).containsAll(topLevelKeys(current())));
    }
}
