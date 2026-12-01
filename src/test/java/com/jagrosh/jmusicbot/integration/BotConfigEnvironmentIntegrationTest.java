package com.jagrosh.jmusicbot.integration;

import com.jagrosh.jmusicbot.BaseConfigTest;
import com.jagrosh.jmusicbot.BotConfig;
import com.jagrosh.jmusicbot.config.io.ConfigIO;
import com.jagrosh.jmusicbot.testutil.config.LegacyConfigBuilder;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Environment variable overrides (DISCORD_TOKEN, DISCORD_OWNER, CONFIG_FORCE_*) through the full load flow,
 * and the starter config.txt written when there is none.
 */
@DisplayName("BotConfig Environment Integration Tests")
class BotConfigEnvironmentIntegrationTest extends BaseConfigTest {

    private static final String TOKEN = "env.token.value";
    private static final Map<String, String> ENV = Map.of("DISCORD_TOKEN", TOKEN, "DISCORD_OWNER", "112233445566778899");

    private Path missingConfig() {
        Path p = tempDir.resolve("config.txt");
        setConfigFileProperty(p);
        return p;
    }

    @Test
    @DisplayName("No file and no console: writes a starter config.txt and stops")
    void headlessFirstRunWritesStarterConfig() throws IOException {
        Path p = missingConfig();
        mockUserInteraction.setPromptCancelled();

        BotConfig config = new BotConfig(mockUserInteraction, Map.of());
        config.load();

        assertFalse(config.isValid());
        assertTrue(Files.exists(p));
        String content = Files.readString(p);
        assertTrue(content.contains("BOT_TOKEN_HERE"));
        assertTrue(content.contains("0 # OWNER ID"));
        assertTrue(mockUserInteraction.getAlertCalls().stream()
                .anyMatch(a -> a.getMessage().contains("DISCORD_TOKEN")));
    }

    @Test
    @DisplayName("Never overwrites an existing config.txt")
    void existingFileNotOverwritten() throws IOException {
        Path p = missingConfig();
        // A complete placeholder file (so the config updater has nothing to add) plus the user's own line
        Files.writeString(p, ConfigIO.loadDefaultConfig() + "\n# my notes\n");
        mockUserInteraction.setPromptCancelled();

        new BotConfig(mockUserInteraction, Map.of()).load();

        assertTrue(Files.readString(p).contains("# my notes"));
    }

    @Test
    @DisplayName("No file, token and owner from env: loads, writes a file without them, no prompts")
    void envOnlyFirstRun() throws IOException {
        Path p = missingConfig();

        BotConfig config = new BotConfig(mockUserInteraction, ENV);
        config.load();

        assertTrue(config.isValid());
        assertEquals(TOKEN, config.getToken());
        assertEquals(112233445566778899L, config.getOwnerId());
        assertTrue(mockUserInteraction.getPromptCalls().isEmpty());
        assertTrue(Files.exists(p));
        assertFalse(Files.readString(p).contains(TOKEN));
        assertFalse(Files.readString(p).contains("112233445566778899"));
    }

    @Test
    @DisplayName("Second start with the starter file and env: no rewrite, no backup")
    void secondStartIsQuiet() throws IOException {
        Path p = missingConfig();
        new BotConfig(mockUserInteraction, ENV).load();
        String first = Files.readString(p);

        BotConfig again = new BotConfig(mockUserInteraction, ENV);
        again.load();

        assertTrue(again.isValid());
        assertEquals(first, Files.readString(p));
        try (var files = Files.list(tempDir)) {
            assertEquals(0, files.filter(f -> f.getFileName().toString().contains(".bak")).count());
        }
    }

    @Test
    @DisplayName("Env token with owner typed at the prompt: file gets the owner, not the token")
    void promptedOwnerDoesNotLeakEnvToken() throws IOException {
        Path p = missingConfig();
        mockUserInteraction.setPromptResponse("998877665544332211");

        BotConfig config = new BotConfig(mockUserInteraction, Map.of("DISCORD_TOKEN", TOKEN));
        config.load();

        assertTrue(config.isValid());
        String content = Files.readString(p);
        assertFalse(content.contains(TOKEN));
        assertTrue(content.contains("BOT_TOKEN_HERE"));
        assertTrue(content.contains("998877665544332211"));
    }

    @Test
    @DisplayName("Blank env variables leave config.txt values alone")
    void blankEnvUsesFile() throws IOException {
        Path p = createTempConfigFile("meta.configVersion = 2\ndiscord.token = file_token\ndiscord.owner = 555");
        setConfigFileProperty(p);

        BotConfig config = new BotConfig(mockUserInteraction, Map.of("DISCORD_TOKEN", "", "DISCORD_OWNER", ""));
        config.load();

        assertTrue(config.isValid());
        assertEquals("file_token", config.getToken());
        assertEquals(555L, config.getOwnerId());
    }

    @Test
    @DisplayName("Env wins over config.txt, and CONFIG_FORCE_ sets any key")
    void envWinsOverFile() throws IOException {
        Path p = createTempConfigFile("meta.configVersion = 2\ndiscord.token = file_token\ndiscord.owner = 555\n"
                + "commands.prefix = \"?\"");
        setConfigFileProperty(p);

        BotConfig config = new BotConfig(mockUserInteraction, Map.of("DISCORD_TOKEN", TOKEN,
                "CONFIG_FORCE_commands_prefix", "!!"));
        config.load();

        assertTrue(config.isValid());
        assertEquals(TOKEN, config.getToken());
        assertEquals("!!", config.getPrefix());
        assertFalse(Files.readString(p).contains(TOKEN));
    }

    @Test
    @DisplayName("Migrating a legacy config.txt never writes the env token into it")
    void migrationDoesNotLeakEnvToken() throws IOException {
        Path p = createTempConfigFile(new LegacyConfigBuilder().withToken("legacy_token").withOwner(777L).buildAsString());
        setConfigFileProperty(p);

        BotConfig config = new BotConfig(mockUserInteraction, Map.of("DISCORD_TOKEN", TOKEN));
        config.load();

        assertTrue(config.isValid());
        assertEquals(TOKEN, config.getToken());
        String content = Files.readString(p);
        assertFalse(content.contains(TOKEN));
        assertTrue(content.contains("legacy_token"));
    }
}
