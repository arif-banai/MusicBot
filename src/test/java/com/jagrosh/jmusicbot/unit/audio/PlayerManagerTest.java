/*
 * Copyright 2026 Arif Banai (arif-banai)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.jagrosh.jmusicbot.unit.audio;

import com.jagrosh.jmusicbot.Bot;
import com.jagrosh.jmusicbot.BotConfig;
import com.jagrosh.jmusicbot.audio.AudioSource;
import com.jagrosh.jmusicbot.audio.PlayerManager;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyApiClient;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyAudioSourceManager;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyAudioTrack;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyCollection;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyDisabledSourceManager;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyException;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyLogin;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyMatchResolver;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyMatchStore;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyService;
import com.jagrosh.jmusicbot.audio.spotify.SpotifySong;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyWebValues;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyWebValuesProvider;
import com.sedmelluq.discord.lavaplayer.tools.FriendlyException;
import com.sedmelluq.discord.lavaplayer.tools.io.HttpInterface;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.client.methods.HttpGet;
import org.apache.http.util.EntityUtils;
import com.jagrosh.jmusicbot.ytdlp.LibraryAudioTrack;
import com.jagrosh.jmusicbot.ytdlp.ProcessRunner;
import com.jagrosh.jmusicbot.ytdlp.YtDlpDownloader;
import com.jagrosh.jmusicbot.ytdlp.YtDlpLibrary;
import com.jagrosh.jmusicbot.ytdlp.YtDlpService;
import com.jagrosh.jmusicbot.ytdlp.YtDlpSettings;
import com.sedmelluq.discord.lavaplayer.source.AudioSourceManager;
import com.sedmelluq.discord.lavaplayer.track.AudioItem;
import com.sedmelluq.discord.lavaplayer.track.AudioPlaylist;
import com.sedmelluq.discord.lavaplayer.track.AudioReference;
import com.sedmelluq.discord.lavaplayer.track.AudioTrackInfo;
import com.typesafe.config.ConfigFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.Mockito.atLeast;

@DisplayName("PlayerManager Tests")
class PlayerManagerTest {

    @Mock
    private Bot bot;

    @Mock
    private BotConfig config;

    private PlayerManager playerManager;

    @BeforeEach
    void setUp() {
        MockitoAnnotations.openMocks(this);
        when(bot.getConfig()).thenReturn(config);
        
        // Default config mock setup
        when(config.getFrameBufferMs()).thenReturn(2000);
        when(config.getTransforms()).thenReturn(ConfigFactory.empty());
        when(config.getEnabledAudioSources()).thenReturn(Set.of()); // Empty to avoid source registration
        
        playerManager = new PlayerManager(bot);
    }

    @Nested
    @DisplayName("Proxy Configuration Tests")
    class ProxyConfigurationTests {

        @Test
        @DisplayName("init() does not configure proxy when proxyLavaplayer is false")
        void initDoesNotConfigureProxyWhenDisabled() {
            when(config.proxyLavaplayer()).thenReturn(false);
            when(config.hasProxy()).thenReturn(true);
            when(config.getProxyHost()).thenReturn("127.0.0.1");
            when(config.getProxyPort()).thenReturn(8080);

            playerManager.init();

            // Verify proxy settings were checked
            verify(config).proxyLavaplayer();
            // hasProxy() should not be called when proxyLavaplayer() is false
            // (short-circuit evaluation)
        }

        @Test
        @DisplayName("init() does not configure proxy when hasProxy is false")
        void initDoesNotConfigureProxyWhenNoProxy() {
            when(config.proxyLavaplayer()).thenReturn(true);
            when(config.hasProxy()).thenReturn(false);

            playerManager.init();

            // Verify both conditions were checked
            verify(config).proxyLavaplayer();
            verify(config).hasProxy();
        }

        @Test
        @DisplayName("init() configures proxy when both conditions are true")
        void initConfiguresProxyWhenEnabled() {
            when(config.proxyLavaplayer()).thenReturn(true);
            when(config.hasProxy()).thenReturn(true);
            when(config.getProxyHost()).thenReturn("127.0.0.1");
            when(config.getProxyPort()).thenReturn(8080);

            playerManager.init();

            // Verify proxy configuration was accessed
            // Note: These may be called multiple times (PlayerManager + ProxyUtil)
            verify(config).proxyLavaplayer();
            verify(config, atLeast(1)).hasProxy();
            verify(config, atLeast(1)).getProxyHost();
            verify(config, atLeast(1)).getProxyPort();
        }

        @Test
        @DisplayName("init() logs proxy configuration when enabled")
        void initLogsProxyConfigurationWhenEnabled() {
            when(config.proxyLavaplayer()).thenReturn(true);
            when(config.hasProxy()).thenReturn(true);
            when(config.getProxyHost()).thenReturn("proxy.example.com");
            when(config.getProxyPort()).thenReturn(18080);

            // This test verifies the code path executes without error
            // Actual logging verification would require a logging framework mock
            assertDoesNotThrow(() -> playerManager.init());
        }
    }

    @Nested
    @DisplayName("getBot() Tests")
    class GetBotTests {

        @Test
        @DisplayName("getBot() returns the bot instance")
        void getBotReturnsBotInstance() {
            assertEquals(bot, playerManager.getBot());
        }
    }

    @Nested
    @DisplayName("Frame Buffer Configuration Tests")
    class FrameBufferConfigurationTests {

        @Test
        @DisplayName("init() configures frame buffer from config")
        void initConfiguresFrameBuffer() {
            when(config.getFrameBufferMs()).thenReturn(3000);
            when(config.proxyLavaplayer()).thenReturn(false);

            playerManager.init();

            verify(config).getFrameBufferMs();
        }
    }

    @Nested
    @DisplayName("yt-dlp Library Source Registration Tests")
    class LibrarySourceRegistrationTests {

        @Test
        @DisplayName("init() registers the ytdlp-library source manager before YouTube")
        void libraryRegisteredBeforeYoutube() {
            when(config.proxyLavaplayer()).thenReturn(false);
            when(config.getEnabledAudioSources()).thenReturn(Set.of(AudioSource.YOUTUBE));
            when(config.useYouTubeOauth()).thenReturn(false);
            when(config.getMaxYTPlaylistPages()).thenReturn(10);

            playerManager.init();

            List<AudioSourceManager> sources = playerManager.getSourceManagers();
            int libraryIndex = indexOfSource(sources, "ytdlp-library");
            int youtubeIndex = indexOfSource(sources, "youtube");

            assertTrue(libraryIndex >= 0, "ytdlp-library source manager should be registered");
            assertTrue(youtubeIndex >= 0, "youtube source manager should be registered");
            assertTrue(libraryIndex < youtubeIndex,
                    "ytdlp-library must be asked before youtube, so a library hit is never sent to YouTube");
        }

        @Test
        @DisplayName("init() registers the ytdlp-library source manager even with no audio sources enabled")
        void libraryRegisteredEvenWithoutYoutube() {
            when(config.proxyLavaplayer()).thenReturn(false);
            when(config.getEnabledAudioSources()).thenReturn(Set.of());

            playerManager.init();

            assertTrue(indexOfSource(playerManager.getSourceManagers(), "ytdlp-library") >= 0,
                    "ytdlp-library source manager should be registered even with the feature off");
        }
    }

    @Nested
    @DisplayName("Spotify Source Registration Tests")
    class SpotifySourceRegistrationTests {

        private static final String SPOTIFY_URL = "https://open.spotify.com/track/4cOdK2wGLETKBW3PvgPWqT";

        @TempDir
        Path tempDir;

        @Test
        @DisplayName("Spotify disabled: a Spotify URL fails with the turned-off message and the HTTP source never sees it")
        void disabledSpotifyClaimsLinkBeforeHttp() {
            when(config.proxyLavaplayer()).thenReturn(false);
            when(config.isSpotifyEnabled()).thenReturn(false);
            when(config.getEnabledAudioSources()).thenReturn(Set.of(AudioSource.HTTP));

            playerManager.init();

            List<AudioSourceManager> sources = playerManager.getSourceManagers();
            int spotifyIndex = indexOfSource(sources, "spotify");
            int httpIndex = indexOfSource(sources, "http");
            assertInstanceOf(SpotifyDisabledSourceManager.class, sources.get(spotifyIndex));
            assertTrue(httpIndex >= 0, "http source manager should be registered");
            assertTrue(spotifyIndex < httpIndex, "spotify must be asked before http's catch-all");

            FriendlyException e = assertThrows(FriendlyException.class,
                    () -> playerManager.loadItemSync(new AudioReference(SPOTIFY_URL, null)));
            assertEquals("Spotify links are turned off on this bot.", e.getMessage());
        }

        @Test
        @DisplayName("Spotify enabled: the real source is registered from bot.getSpotify(), before http")
        void enabledSpotifyRegistersRealSource() throws Exception {
            SpotifyApiClient client = mock(SpotifyApiClient.class);
            when(client.track(any(), eq("4cOdK2wGLETKBW3PvgPWqT"))).thenReturn(new SpotifySong(
                    "4cOdK2wGLETKBW3PvgPWqT", "Title", List.of("Artist"), 1000L, null, null));
            SpotifyService service = service(
                    new SpotifyWebValuesProvider(SpotifyWebValues.bundled()), SpotifyLogin.disabled(), client);
            when(bot.getSpotify()).thenReturn(service);
            when(config.proxyLavaplayer()).thenReturn(false);
            when(config.isSpotifyEnabled()).thenReturn(true);
            when(config.getEnabledAudioSources()).thenReturn(Set.of(AudioSource.HTTP));

            playerManager.init();

            List<AudioSourceManager> sources = playerManager.getSourceManagers();
            int spotifyIndex = indexOfSource(sources, "spotify");
            assertInstanceOf(SpotifyAudioSourceManager.class, sources.get(spotifyIndex));
            assertTrue(spotifyIndex < indexOfSource(sources, "http"));
            assertInstanceOf(SpotifyAudioTrack.class,
                    playerManager.loadItemSync(new AudioReference(SPOTIFY_URL, null)));
        }

        @Test
        @DisplayName("Spotify enabled: the service's login state reaches the source's error wording")
        void enabledSpotifyPassesLoginState() throws Exception {
            String playlistId = "37i9dQZF1DXcBWIGoYBM5M";
            Path cookie = tempDir.resolve("spotifycookie.txt");
            Files.writeString(cookie, "cookie-value");
            SpotifyWebValuesProvider values = new SpotifyWebValuesProvider(SpotifyWebValues.bundled());
            SpotifyApiClient client = mock(SpotifyApiClient.class);
            when(client.playlist(any(), eq(playlistId)))
                    .thenThrow(new SpotifyException(SpotifyException.Kind.NOT_FOUND_OR_PRIVATE, "detail"));
            when(bot.getSpotify()).thenReturn(service(values, new SpotifyLogin(cookie, values), client));
            when(config.proxyLavaplayer()).thenReturn(false);
            when(config.isSpotifyEnabled()).thenReturn(true);

            playerManager.init();

            FriendlyException e = assertThrows(FriendlyException.class, () -> playerManager.loadItemSync(
                    new AudioReference("https://open.spotify.com/playlist/" + playlistId, null)));
            assertEquals("The bot's Spotify account can't see that playlist. Share it with that account or make it public.",
                    e.getMessage());
        }

        @Test
        @DisplayName("Spotify enabled: playback.maxTrackSeconds reaches the source, dropping overlong songs")
        void enabledSpotifyPassesMaxSeconds() throws Exception {
            String albumId = "1DFixLWuPkv3KT3TnV35m3";
            SpotifyApiClient client = mock(SpotifyApiClient.class);
            when(client.album(any(), eq(albumId))).thenReturn(new SpotifyCollection("Album", null, List.of(
                    new SpotifySong("0000000000000000000001", "Short", List.of("A"), 30_000L, null, null),
                    new SpotifySong("0000000000000000000002", "Long", List.of("A"), 200_000L, null, null),
                    new SpotifySong("0000000000000000000003", "Short too", List.of("A"), 40_000L, null, null))));
            SpotifyWebValuesProvider values = new SpotifyWebValuesProvider(SpotifyWebValues.bundled());
            when(bot.getSpotify()).thenReturn(service(values, SpotifyLogin.disabled(), client));
            when(config.proxyLavaplayer()).thenReturn(false);
            when(config.isSpotifyEnabled()).thenReturn(true);
            when(config.getMaxSeconds()).thenReturn(60L);

            playerManager.init();

            AudioPlaylist playlist = assertInstanceOf(AudioPlaylist.class, playerManager.loadItemSync(
                    new AudioReference("https://open.spotify.com/album/" + albumId, null)));
            assertEquals(2, playlist.getTracks().size());
        }

        @Test
        @DisplayName("Spotify enabled but no service: the stub is registered instead")
        void enabledWithoutServiceFallsBackToStub() {
            when(bot.getSpotify()).thenReturn(null);
            when(config.proxyLavaplayer()).thenReturn(false);
            when(config.isSpotifyEnabled()).thenReturn(true);

            playerManager.init();

            List<AudioSourceManager> sources = playerManager.getSourceManagers();
            assertInstanceOf(SpotifyDisabledSourceManager.class, sources.get(indexOfSource(sources, "spotify")));
        }

        @Test
        @DisplayName("Spotify enabled with a lavaplayer proxy: the Spotify manager's requests go through the proxy")
        void enabledSpotifyUsesLavaplayerProxy() throws Exception {
            try (MockWebServer proxy = new MockWebServer()) {
                proxy.enqueue(new MockResponse().setBody("via proxy"));
                proxy.start();
                SpotifyWebValuesProvider values = new SpotifyWebValuesProvider(SpotifyWebValues.bundled());
                when(bot.getSpotify()).thenReturn(service(values, SpotifyLogin.disabled(),
                        mock(SpotifyApiClient.class)));
                when(config.isSpotifyEnabled()).thenReturn(true);
                when(config.proxyLavaplayer()).thenReturn(true);
                when(config.hasProxy()).thenReturn(true);
                when(config.getProxyHost()).thenReturn(proxy.getHostName());
                when(config.getProxyPort()).thenReturn(proxy.getPort());

                playerManager.init();

                SpotifyAudioSourceManager spotify = playerManager.source(SpotifyAudioSourceManager.class);
                assertNotNull(spotify);
                try (HttpInterface http = spotify.getHttpInterface();
                     CloseableHttpResponse response = http.execute(new HttpGet("http://spotify-proxy-check.invalid/probe"))) {
                    assertEquals("via proxy", EntityUtils.toString(response.getEntity()));
                }
                RecordedRequest request = proxy.takeRequest(5, TimeUnit.SECONDS);
                assertNotNull(request, "the request never reached the configured proxy");
                assertTrue(request.getRequestLine().contains("spotify-proxy-check.invalid"),
                        () -> "expected an absolute-URI proxy request, got " + request.getRequestLine());
            } finally {
                playerManager.shutdown();
            }
        }
    }

    /** A service with mocked saved picks and resolver: these tests only exercise source registration. */
    private static SpotifyService service(SpotifyWebValuesProvider values, SpotifyLogin login, SpotifyApiClient client) {
        return new SpotifyService(values, login, client, mock(SpotifyMatchStore.class), mock(SpotifyMatchResolver.class));
    }

    private static int indexOfSource(List<AudioSourceManager> sources, String name) {
        for (int i = 0; i < sources.size(); i++) {
            if (name.equals(sources.get(i).getSourceName())) {
                return i;
            }
        }
        return -1;
    }

    @Nested
    @DisplayName("yt-dlp Service Wiring Tests")
    class YtDlpServiceWiringTests {

        @TempDir
        Path tempDir;

        @Test
        @DisplayName("init() wires the library source manager to bot.getYtDlp(), so a library hit plays from disk")
        void libraryHitPlaysFromDiskThroughRealService() throws IOException {
            String videoId = "HITHITHIT01";
            Path libraryFolder = tempDir.resolve("ytdlp-library");
            Files.createDirectories(libraryFolder);
            Path hitFile = libraryFolder.resolve("Some Song [" + videoId + "].webm");
            Files.writeString(hitFile, "not really audio");

            YtDlpLibrary library = new YtDlpLibrary(libraryFolder,
                    tempDir.resolve("Playlists").resolve("ytdlp-library.txt"));
            library.record(videoId, hitFile, new AudioTrackInfo("Indexed Title", "Indexed Author", 123_000L,
                    videoId, false, "https://www.youtube.com/watch?v=" + videoId));
            YtDlpSettings settings = new YtDlpSettings("", YtDlpSettings.Mode.PROMPT, libraryFolder,
                    "ytdlp-library", 0, 300, List.of(), 120);
            YtDlpService service = new YtDlpService(settings, library, mock(YtDlpDownloader.class),
                    mock(ProcessRunner.class));

            when(bot.getYtDlp()).thenReturn(service);
            when(config.proxyLavaplayer()).thenReturn(false);
            // No other audio sources enabled: a regression that bypassed the library manager
            // can't accidentally "succeed" by reaching the network.
            when(config.getEnabledAudioSources()).thenReturn(Set.of());

            playerManager.init();

            AudioItem item = playerManager.loadItemSync(new AudioReference(
                    "https://www.youtube.com/watch?v=" + videoId, null));

            LibraryAudioTrack track = assertInstanceOf(LibraryAudioTrack.class, item);
            assertEquals(videoId, track.getKey());
        }
    }
}
