package com.jagrosh.jmusicbot.unit.config.loader;

import com.jagrosh.jmusicbot.config.io.ConfigIO;
import com.jagrosh.jmusicbot.config.loader.ConfigLoader;
import com.jagrosh.jmusicbot.config.loader.EnvironmentOverrides;
import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

@DisplayName("EnvironmentOverrides Unit Tests")
class EnvironmentOverridesTest {

    private static Map<String, String> env(String... pairs) {
        Map<String, String> m = new HashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            m.put(pairs[i], pairs[i + 1]);
        }
        return m;
    }

    @Test
    @DisplayName("DISCORD_TOKEN and DISCORD_OWNER set the token and owner")
    void discordVariablesSetTokenAndOwner() {
        Config c = EnvironmentOverrides.from(env("DISCORD_TOKEN", "abc.def", "DISCORD_OWNER", "123456789012345678"));
        assertEquals("abc.def", c.getString("discord.token"));
        assertEquals(123456789012345678L, c.getLong("discord.owner"));
    }

    @Test
    @DisplayName("Blank and missing values are ignored")
    void blankValuesIgnored() {
        Config c = EnvironmentOverrides.from(env("DISCORD_TOKEN", "", "DISCORD_OWNER", "   ",
                "CONFIG_FORCE_commands_prefix", ""));
        assertTrue(c.isEmpty());
        assertTrue(EnvironmentOverrides.from(Map.of()).isEmpty());
    }

    @Test
    @DisplayName("Values are trimmed")
    void valuesTrimmed() {
        Config c = EnvironmentOverrides.from(env("DISCORD_TOKEN", "  tok \n"));
        assertEquals("tok", c.getString("discord.token"));
    }

    @Test
    @DisplayName("CONFIG_FORCE_ maps nested, case-sensitive keys")
    void forceMapsNestedKeys() {
        Config c = EnvironmentOverrides.from(env(
                "CONFIG_FORCE_playback_maxTrackSeconds", "600",
                "CONFIG_FORCE_playback_audioSources_youtube", "false",
                "CONFIG_FORCE_commands_prefix", "!!"));
        assertEquals(600, c.getInt("playback.maxTrackSeconds"));
        assertFalse(c.getBoolean("playback.audioSources.youtube"));
        assertEquals("!!", c.getString("commands.prefix"));
    }

    @Test
    @DisplayName("CONFIG_FORCE_ wins over DISCORD_TOKEN for the same key")
    void forceWinsOverDiscordVariable() {
        Config c = EnvironmentOverrides.from(env("DISCORD_TOKEN", "from-discord",
                "CONFIG_FORCE_discord_token", "from-force"));
        assertEquals("from-force", c.getString("discord.token"));
    }

    @Test
    @DisplayName("Underscore runs map like Typesafe Config: _ . / __ - / ___ _")
    void underscoreMapping() {
        Config c = EnvironmentOverrides.from(env(
                "CONFIG_FORCE_a__b", "dash",
                "CONFIG_FORCE_c___d", "underscore",
                "CONFIG_FORCE_e_f", "dot"));
        assertEquals("dash", c.getString("a-b"));
        assertEquals("underscore", c.getString("c_d"));
        assertEquals("dot", c.getString("e.f"));
    }

    @Test
    @DisplayName("Unmappable names are skipped instead of failing")
    void unmappableNamesSkipped() {
        Config c = EnvironmentOverrides.from(env(
                "CONFIG_FORCE_a____b", "x",
                "CONFIG_FORCE_", "x",
                "CONFIG_FORCE__lead", "x",
                "CONFIG_FORCE_trail_", "x",
                "CONFIG_FORCE_ok", "yes"));
        assertEquals(Set.of("ok"), EnvironmentOverrides.keys(c));
    }

    @Test
    @DisplayName("Other variables are ignored")
    void otherVariablesIgnored() {
        Config c = EnvironmentOverrides.from(env("PATH", "/bin", "JAVA_OPTS", "-Xmx1g", "config_force_x", "y"));
        assertTrue(c.isEmpty());
    }

    @Test
    @DisplayName("Overrides win over the user config and defaults in the merged config")
    void overridesWinWhenMerged() {
        Config user = ConfigFactory.parseString("discord.token = file-token\ndiscord.owner = 1\ncommands.prefix = \"?\"");
        Config overrides = EnvironmentOverrides.from(env("DISCORD_TOKEN", "env-token",
                "CONFIG_FORCE_playback_maxTrackSeconds", "42"));
        Config merged = ConfigLoader.mergeWithDefaults(user, ConfigIO.loadDefaults(), overrides);
        assertEquals("env-token", merged.getString("discord.token"));
        assertEquals(1L, merged.getLong("discord.owner"));
        assertEquals("?", merged.getString("commands.prefix"));
        assertEquals(42L, merged.getLong("playback.maxTrackSeconds"));
        // The user config itself is untouched
        assertEquals("file-token", user.getString("discord.token"));
    }
}
