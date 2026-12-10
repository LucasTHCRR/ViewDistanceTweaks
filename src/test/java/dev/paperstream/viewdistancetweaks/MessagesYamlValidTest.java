package dev.paperstream.viewdistancetweaks;

import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertFalse;

/** loadConfiguration schluckt YAML-Fehler, deshalb hier mit load(), das wirft. */
class MessagesYamlValidTest {

    @Test
    @DisplayName("the shipped messages.yml is valid YAML")
    void messagesYmlParses() throws Exception {
        try (var in = getClass().getResourceAsStream("/messages.yml")) {
            YamlConfiguration yaml = new YamlConfiguration();
            yaml.load(new InputStreamReader(in, StandardCharsets.UTF_8));
            assertFalse(yaml.getKeys(true).isEmpty());
        }
    }

    @Test
    @DisplayName("the shipped config.yml is valid YAML")
    void configYmlParses() throws Exception {
        try (var in = getClass().getResourceAsStream("/config.yml")) {
            YamlConfiguration yaml = new YamlConfiguration();
            yaml.load(new InputStreamReader(in, StandardCharsets.UTF_8));
            assertFalse(yaml.getKeys(true).isEmpty());
        }
    }
}
