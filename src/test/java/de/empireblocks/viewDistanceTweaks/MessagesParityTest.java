package de.empireblocks.viewDistanceTweaks;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import java.util.LinkedHashMap;
import java.io.InputStreamReader;
import org.bukkit.configuration.file.YamlConfiguration;
import de.empireblocks.viewDistanceTweaks.config.Messages;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Every message the code can ask for must also be in the shipped messages.yml.
 *
 * The two drifted apart from 2.8 onwards: the whole pre-generation command surface and the
 * update-download messages existed only as code defaults, so every server - fresh install
 * included - logged "25 message key(s) are missing" on load, and none of those messages
 * could be customised, because the keys were not in the file to edit. Deleting the file as
 * the log line suggested returned the same incomplete copy.
 *
 * A key added to one side and forgotten on the other is invisible until someone reads the
 * startup log carefully, so it is checked here instead.
 */
class MessagesParityTest {

    @SuppressWarnings("unchecked")
    private Set<String> codeDefaults() throws Exception {
        Field field = Messages.class.getDeclaredField("DEFAULTS");
        field.setAccessible(true);
        return new LinkedHashSet<>(((Map<String, String>) field.get(null)).keySet());
    }

    /** Flattens the YAML into dotted paths, which is how the code looks keys up. */
    private Set<String> shippedKeys() throws Exception {
        String yaml;
        try (InputStream in = getClass().getClassLoader().getResourceAsStream("messages.yml")) {
            assertTrue(in != null, "messages.yml is not on the test classpath");
            yaml = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }

        Set<String> keys = new HashSet<>();
        List<int[]> indents = new ArrayList<>();
        List<String> names = new ArrayList<>();
        Pattern line = Pattern.compile("^(\\s*)([A-Za-z0-9_-]+):\\s*(.*)$");

        for (String raw : yaml.split("\n")) {
            if (raw.isBlank() || raw.strip().startsWith("#")) continue;
            Matcher m = line.matcher(raw);
            if (!m.matches()) continue;

            int indent = m.group(1).length();
            while (!indents.isEmpty() && indents.get(indents.size() - 1)[0] >= indent) {
                indents.remove(indents.size() - 1);
                names.remove(names.size() - 1);
            }
            if (m.group(3).isBlank()) {           // a section header
                indents.add(new int[]{indent});
                names.add(m.group(2));
            } else {                               // an actual message
                keys.add(names.isEmpty() ? m.group(2) : String.join(".", names) + "." + m.group(2));
            }
        }
        return keys;
    }

    @Test
    @DisplayName("every code default is present in the shipped messages.yml")
    void shippedFileCoversEveryKey() throws Exception {
        Set<String> shipped = shippedKeys();
        List<String> missing = codeDefaults().stream().filter(k -> !shipped.contains(k)).toList();

        assertTrue(missing.isEmpty(),
                missing.size() + " key(s) exist as code defaults but not in messages.yml, so they"
                        + " cannot be customised and every server reports them as missing on load: "
                        + missing);
    }

    /**
     * The two copies of every message must also say the SAME thing.
     *
     * Key parity below caught keys that existed on one side only. It could not catch the
     * other half of the same problem: a text updated in one copy and not the other. The
     * shipped file wins at runtime, so a stale line there is what every server actually
     * shows - help.update advertised "/vdt update" long after the download argument
     * existed, and status.fixed.disabled named two features after a third was added to the
     * condition it describes. Neither was visible from the code alone.
     */
    @Test
    @DisplayName("code defaults and messages.yml carry identical text")
    void textIsIdenticalOnBothSides() throws Exception {
        Map<String, String> code = codeDefaultsWithValues();
        Map<String, String> shipped = shippedWithValues();

        List<String> drifted = new ArrayList<>();
        for (Map.Entry<String, String> e : code.entrySet()) {
            String other = shipped.get(e.getKey());
            if (other != null && !other.equals(e.getValue())) {
                drifted.add("\n  " + e.getKey() + "\n    code: " + e.getValue() + "\n    yml : " + other);
            }
        }
        assertTrue(drifted.isEmpty(),
                "these messages differ between Messages.DEFAULTS and messages.yml; the file is "
                        + "what servers see:" + String.join("", drifted));
    }

    @SuppressWarnings("unchecked")
    private Map<String, String> codeDefaultsWithValues() throws Exception {
        Field field = Messages.class.getDeclaredField("DEFAULTS");
        field.setAccessible(true);
        return new LinkedHashMap<>((Map<String, String>) field.get(null));
    }

    /** messages.yml as dotted key -> text, using the same YAML the plugin loads. */
    private Map<String, String> shippedWithValues() throws Exception {
        try (InputStream in = getClass().getClassLoader().getResourceAsStream("messages.yml")) {
            assertTrue(in != null, "messages.yml is not on the test classpath");
            YamlConfiguration yaml = YamlConfiguration.loadConfiguration(
                    new InputStreamReader(in, StandardCharsets.UTF_8));
            Map<String, String> out = new LinkedHashMap<>();
            for (String key : yaml.getKeys(true)) {
                if (!yaml.isConfigurationSection(key)) out.put(key, yaml.getString(key));
            }
            return out;
        }
    }

    /**
     * A dangling replacement must not take an admin's command output with it.
     *
     * The method carried a comment promising it would render what it could rather than
     * throw inside a command handler, and then threw. No call site passes an odd list
     * today, which is exactly why the contradiction could sit there unnoticed.
     */
    @Test
    @DisplayName("an odd replacement list renders instead of throwing")
    void oddReplacementListDoesNotThrow() {
        Messages messages = new Messages();
        String out = assertDoesNotThrow(() ->
                messages.get("world-not-found", "world", "arena", "leftover"));
        assertTrue(out.contains("arena"), "the complete pair is still substituted: " + out);
    }
}
