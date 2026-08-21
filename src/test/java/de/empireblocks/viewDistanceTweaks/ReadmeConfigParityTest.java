package de.empireblocks.viewDistanceTweaks;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The README carries a full copy of config.yml, and a copy drifts.
 *
 * It did: the `off` adjustment mode shipped while the README still described three modes
 * and still showed the old comment block, so the feature was invisible to anyone reading
 * the project page — which is where people actually read it. Same shape as the messages.yml
 * drift, one file quietly duplicating another.
 *
 * Keeping the copy is a deliberate choice: a single page that shows every option with its
 * comments is worth more than a link. So the copy is checked instead of removed.
 */
class ReadmeConfigParityTest {

    private static final Path README = Path.of("README.md");
    private static final Path CONFIG = Path.of("src/main/resources/config.yml");

    /** The contents of the first ```yaml fence in the README. */
    private List<String> embeddedConfig() throws IOException {
        List<String> lines = Files.readAllLines(README, StandardCharsets.UTF_8);
        int start = -1;
        for (int i = 0; i < lines.size(); i++) {
            if (lines.get(i).strip().equals("```yaml")) { start = i; break; }
        }
        assertTrue(start >= 0, "the README no longer contains a ```yaml block");

        List<String> block = new ArrayList<>();
        for (int i = start + 1; i < lines.size(); i++) {
            if (lines.get(i).strip().equals("```")) return block;
            block.add(lines.get(i));
        }
        throw new AssertionError("the README's yaml block is never closed");
    }

    @Test
    @DisplayName("the config shown in the README is the config that ships")
    void readmeShowsTheRealConfig() throws IOException {
        List<String> shipped  = Files.readAllLines(CONFIG, StandardCharsets.UTF_8);
        List<String> embedded = embeddedConfig();

        // Trailing blank lines are an artefact of the fence, not a difference worth failing on.
        while (!shipped.isEmpty()  && shipped.get(shipped.size() - 1).isBlank())   shipped.remove(shipped.size() - 1);
        while (!embedded.isEmpty() && embedded.get(embedded.size() - 1).isBlank()) embedded.remove(embedded.size() - 1);

        if (!shipped.equals(embedded)) {
            // Name the first divergence: a 600-line diff in an assertion message helps nobody.
            int max = Math.max(shipped.size(), embedded.size());
            for (int i = 0; i < max; i++) {
                String a = i < embedded.size() ? embedded.get(i) : "<end of README block>";
                String b = i < shipped.size()  ? shipped.get(i)  : "<end of config.yml>";
                if (!a.equals(b)) {
                    throw new AssertionError("README config block and config.yml differ from line "
                            + (i + 1) + " of the block:\n  README:     " + a
                            + "\n  config.yml: " + b
                            + "\n(" + embedded.size() + " lines in the README, " + shipped.size() + " shipped)");
                }
            }
        }
        assertEquals(shipped, embedded);
    }
}
