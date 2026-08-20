package de.empireblocks.viewDistanceTweaks;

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
 * update-download messages existed only as code defaults, so every server — fresh install
 * included — logged "25 message key(s) are missing" on load, and none of those messages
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
}
