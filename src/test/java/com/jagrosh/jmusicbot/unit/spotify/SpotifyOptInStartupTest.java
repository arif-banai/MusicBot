package com.jagrosh.jmusicbot.unit.spotify;

import com.jagrosh.jmusicbot.BotConfig;
import com.jagrosh.jmusicbot.spotify.SpotifyBridge;
import com.jagrosh.jmusicbot.spotify.SpotifyResult;
import com.jagrosh.jmusicbot.spotify.SpotifyType;
import com.jagrosh.jmusicbot.utils.PythonScriptManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class SpotifyOptInStartupTest
{
    private Path tempDir;
    private String originalUserDir;

    @BeforeEach
    void setUp() throws IOException
    {
        originalUserDir = System.getProperty("user.dir");
        tempDir = Files.createTempDirectory("jmusicbot-spotify-test-");
        System.setProperty("user.dir", tempDir.toAbsolutePath().toString());
    }

    @AfterEach
    void tearDown() throws IOException
    {
        System.setProperty("user.dir", originalUserDir);
        if (tempDir != null && Files.exists(tempDir))
        {
            Files.walk(tempDir)
                 .sorted(Comparator.reverseOrder())
                 .map(Path::toFile)
                 .forEach(File::delete);
        }
    }

    @Test
    void whenSpotifyDisabledInConfig_skipsScriptExtractionAndSetsDisabledStatus()
    {
        BotConfig config = mock(BotConfig.class);
        when(config.isSpotifyEnabled()).thenReturn(false);

        SpotifyBridge.init(config);

        assertEquals(SpotifyBridge.Status.DISABLED_IN_CONFIG, SpotifyBridge.getStatus(),
                "Status should be DISABLED_IN_CONFIG when spotify.enabled = false");
        assertFalse(SpotifyBridge.isAvailable(),
                "SpotifyBridge should report unavailable when disabled in config");

        // Verify scraper.py was never extracted into the working directory
        boolean anyPythonExtracted = tempDir.toFile().list((dir, name) -> name.endsWith(".py")) != null
                && tempDir.toFile().list((dir, name) -> name.endsWith(".py")).length > 0;
        assertFalse(anyPythonExtracted,
                "No Python script should be extracted to disk when spotify.enabled = false");
    }

    @Test
    void whenSpotifyDisabledInConfig_getTrackInfoFailsImmediatelyWithoutSpawningSubprocess()
    {
        BotConfig config = mock(BotConfig.class);
        when(config.isSpotifyEnabled()).thenReturn(false);

        SpotifyBridge.init(config);

        SpotifyResult result = SpotifyBridge.getTrackInfo(SpotifyType.TRACK, "02vw0tjLamMJAzMlCSiNH3");

        assertNotNull(result);
        assertFalse(result.success(), "Lookup must fail when Spotify integration is disabled");
        assertNotNull(result.errorMessage());
        assertTrue(result.errorMessage().toLowerCase().contains("disabled"),
                "Error message should clearly state that Spotify integration is disabled");
    }
}