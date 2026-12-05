package com.jagrosh.jmusicbot.unit.spotify;

import com.jagrosh.jmusicbot.BotConfig;
import com.jagrosh.jmusicbot.spotify.SpotifyBridge;
import com.jagrosh.jmusicbot.spotify.SpotifyResult;
import com.jagrosh.jmusicbot.spotify.SpotifyTrack;
import com.jagrosh.jmusicbot.spotify.SpotifyType;
import com.jagrosh.jmusicbot.utils.PythonScriptManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.*;

@EnabledIf("isPythonEnvironmentAvailable")
class SpotifyEnabledResolutionTest
{
	// Public Spotify test fixtures (smoke-test track + a public Spotify playlist)
	private static final String TEST_TRACK_ID = "02vw0tjLamMJAzMlCSiNH3";
	private static final String TEST_PLAYLIST_ID = "37i9dQZF1DXcBWIGoYBM5M"; // Today's Top Hits (public)

	private Path tempDir;
	private String originalUserDir;

	static boolean isPythonEnvironmentAvailable()
	{
		try
		{
			String pythonCmd = PythonScriptManager.getPythonExecutablePath(null);
			Process p = new ProcessBuilder(pythonCmd, "--version").redirectErrorStream(true).start();
			return p.waitFor(5, TimeUnit.SECONDS) && p.exitValue() == 0;
		} catch (Exception e)
		{
			return false;
		}
	}

	@BeforeEach
	void setUp() throws IOException
	{
		originalUserDir = System.getProperty("user.dir");
		tempDir = Files.createTempDirectory("jmusicbot-spotify-enabled-test-");
		System.setProperty("user.dir", tempDir.toAbsolutePath().toString());
	}

	@AfterEach
	void tearDown() throws IOException
	{
		System.setProperty("user.dir", originalUserDir);
		if (tempDir != null && Files.exists(tempDir))
		{
			Files.walk(tempDir).sorted(Comparator.reverseOrder()).map(Path::toFile).forEach(File::delete);
		}
	}

	private BotConfig enabledConfig()
	{
		BotConfig config = mock(BotConfig.class);
		when(config.isSpotifyEnabled()).thenReturn(true);
		// Leave blank to auto-detect .venv or system python3 (or override with a specific path)
		return config;
	}

	@Test
	void whenSpotifyEnabledWithValidPython_extractsScriptAndReachesReadyStatus()
	{
		BotConfig config = enabledConfig();

		SpotifyBridge.init(config);

		assumeTrue(SpotifyBridge.getStatus() == SpotifyBridge.Status.READY,
				"Skipping live verification: Python dependencies or network unavailable in test environment");

		assertTrue(SpotifyBridge.isAvailable(),
				"SpotifyBridge should report available after passing pre-flight smoke test");

		File extractedScript = PythonScriptManager.getScriptFile();
		assertNotNull(extractedScript);
		assertTrue(extractedScript.exists() && extractedScript.length() > 0,
				"scraper.py should be extracted to disk when spotify.enabled = true");
	}

	@Test
	void whenSpotifyReady_resolvesSingleTrackMetadata()
	{
		SpotifyBridge.init(enabledConfig());
		assumeTrue(SpotifyBridge.isAvailable(), "SpotifyBridge not READY in current environment");

		SpotifyResult result = SpotifyBridge.getTrackInfo(SpotifyType.TRACK, TEST_TRACK_ID);

		assertNotNull(result);
		assertTrue(result.success(), "Single track lookup should succeed: " + result.errorMessage());
		assertNotNull(result.tracks());
		assertEquals(1, result.tracks().size(), "Single track lookup should return exactly 1 track");

		SpotifyTrack track = result.tracks().get(0);
		assertNotNull(track.title());
		assertFalse(track.title().isBlank(), "Resolved track must have a non-blank title");
		assertNotNull(track.artist());
		assertFalse(track.artist().isBlank(), "Resolved track must have a non-blank artist");
	}

	@Test
	void whenSpotifyReady_resolvesPlaylistMetadata()
	{
		SpotifyBridge.init(enabledConfig());
		assumeTrue(SpotifyBridge.isAvailable(), "SpotifyBridge not READY in current environment");

		SpotifyResult result = SpotifyBridge.getTrackInfo(SpotifyType.PLAYLIST, TEST_PLAYLIST_ID);

		assertNotNull(result);
		assertTrue(result.success(), "Playlist lookup should succeed: " + result.errorMessage());
		assertNotNull(result.tracks());
		assertTrue(result.tracks().size() > 1, "Public playlist lookup should return multiple tracks");
	}
}