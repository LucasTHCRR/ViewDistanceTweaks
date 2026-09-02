package de.empireblocks.viewDistanceTweaks.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A key named after a YAML boolean is silently not the key you wrote.
 *
 * This shipped: a message key `off` under mspt.perworld parsed as the boolean `false`, so
 * the path mspt.perworld.off resolved to nothing and every server logged "1 message key(s)
 * are missing" on load while the built-in fallback quietly stood in. The parity tests all
 * passed — they compare the same file the loader misreads, so both sides agreed on the
 * wrong thing. Only starting a real server surfaced it.
 *
 * YAML 1.1, which SnakeYAML implements, resolves all of these to booleans when unquoted.
 */
class YamlKeywordKeyTest {

    /** Unquoted, any of these is a boolean rather than a name. */
    private static final Set<String> BOOLEAN_WORDS = Set.of(
            "y", "n", "yes", "no", "on", "off", "true", "false");

    private static final Pattern KEY = Pattern.compile("^\\s*([A-Za-z_][A-Za-z0-9_-]*)\\s*:");

    @Test
    @DisplayName("no shipped resource uses a YAML boolean word as a key")
    void noBooleanKeywordKeys() throws IOException {
        List<String> offenders = new ArrayList<>();
        for (String file : List.of("src/main/resources/config.yml", "src/main/resources/messages.yml")) {
            Path path = Path.of(file);
            List<String> lines = Files.readAllLines(path, StandardCharsets.UTF_8);
            for (int i = 0; i < lines.size(); i++) {
                String line = lines.get(i);
                if (line.stripLeading().startsWith("#")) continue;
                Matcher m = KEY.matcher(line);
                if (m.find() && BOOLEAN_WORDS.contains(m.group(1).toLowerCase(Locale.ROOT))) {
                    offenders.add(file + ":" + (i + 1) + "  " + line.strip());
                }
            }
        }
        assertTrue(offenders.isEmpty(),
                "these keys parse as booleans, not names — rename them:\n  " + String.join("\n  ", offenders));
    }
}
