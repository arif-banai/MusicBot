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
package com.jagrosh.jmusicbot.unit.spotify;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.jagrosh.jmusicbot.BotConfig;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyService;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyWebValues;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyWebValuesProvider;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyWebValuesUpdater;
import com.sedmelluq.discord.lavaplayer.player.AudioPlayerManager;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Pins how {@link SpotifyWebValuesUpdater} fetches, validates and rate-limits updates to the
 * Spotify web values, and that {@link SpotifyService} only starts it when
 * {@code playback.spotify.autoUpdate} is on.
 *
 * @author Arif Banai (arif-banai)
 */
@DisplayName("SpotifyWebValuesUpdater Tests")
class SpotifyWebValuesUpdaterTest
{
    private static final String HASH = "a".repeat(64);

    private MockWebServer server;
    private final AtomicLong now = new AtomicLong(1_796_262_700_000L);

    @BeforeEach
    void setUp() throws IOException
    {
        server = new MockWebServer();
        server.start();
    }

    @AfterEach
    void tearDown() throws IOException
    {
        server.shutdown();
    }

    private static String values(int version)
    {
        return "{\"version\":" + version + ",\"operations\":{"
                + "\"getTrack\":\"" + HASH + "\","
                + "\"getAlbum\":\"" + HASH + "\","
                + "\"queryAlbumTracks\":\"" + HASH + "\","
                + "\"fetchPlaylist\":\"" + HASH + "\","
                + "\"fetchPlaylistContents\":\"" + HASH + "\","
                + "\"fetchLibraryTracks\":\"" + HASH + "\"},"
                + "\"totp\":[{\"v\":61,\"secret\":\"abc\"}]}";
    }

    private URI sourceUri()
    {
        return URI.create(server.url("/web-values.json").toString());
    }

    private SpotifyWebValuesUpdater updater(SpotifyWebValuesProvider provider)
    {
        return new SpotifyWebValuesUpdater(provider, sourceUri(), null, now::get);
    }

    @Test
    @DisplayName("fetchOnce accepts a newer remote version")
    void fetchOnceAcceptsNewer() throws Exception
    {
        SpotifyWebValuesProvider provider = new SpotifyWebValuesProvider(SpotifyWebValues.parse(values(1)).orElseThrow());
        server.enqueue(new MockResponse().setResponseCode(200).setBody(values(2)));

        assertTrue(updater(provider).fetchOnce());

        assertEquals(2, provider.current().version());
        RecordedRequest request = server.takeRequest(2, TimeUnit.SECONDS);
        assertNotNull(request);
        assertEquals("GET", request.getMethod());
    }

    @Test
    @DisplayName("fetchOnce ignores an older or equal remote version")
    void fetchOnceIgnoresOlderOrEqual() throws Exception
    {
        SpotifyWebValuesProvider provider = new SpotifyWebValuesProvider(SpotifyWebValues.parse(values(5)).orElseThrow());
        server.enqueue(new MockResponse().setResponseCode(200).setBody(values(5)));
        server.enqueue(new MockResponse().setResponseCode(200).setBody(values(4)));
        SpotifyWebValuesUpdater updater = updater(provider);

        assertFalse(updater.fetchOnce(), "equal version");
        assertFalse(updater.fetchOnce(), "older version");
        assertEquals(5, provider.current().version());
    }

    @Test
    @DisplayName("fetchOnce ignores invalid JSON, logging one WARN")
    void fetchOnceIgnoresInvalidJson() throws Exception
    {
        SpotifyWebValuesProvider provider = new SpotifyWebValuesProvider(SpotifyWebValues.bundled());
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{ not a valid values document"));

        Logger logger = (Logger) LoggerFactory.getLogger(SpotifyWebValuesUpdater.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try
        {
            assertFalse(updater(provider).fetchOnce());
        }
        finally
        {
            logger.detachAppender(appender);
        }

        assertEquals(SpotifyWebValues.bundled(), provider.current());
        List<ILoggingEvent> warnings = appender.list.stream().filter(e -> e.getLevel() == Level.WARN).toList();
        assertEquals(1, warnings.size());
    }

    @Test
    @DisplayName("fetchOnce keeps the previous values when the server is unreachable")
    void fetchOnceKeepsPreviousValuesWhenUnreachable() throws Exception
    {
        SpotifyWebValuesProvider provider = new SpotifyWebValuesProvider(SpotifyWebValues.bundled());
        SpotifyWebValuesUpdater updater = new SpotifyWebValuesUpdater(provider,
                URI.create("http://127.0.0.1:1/web-values.json"), null, now::get);

        assertFalse(updater.fetchOnce());
        assertEquals(SpotifyWebValues.bundled(), provider.current());
    }

    @Test
    @DisplayName("refreshSoon is rate-limited to one fetch per 10 minutes")
    void refreshSoonRateLimited() throws Exception
    {
        SpotifyWebValuesProvider provider = new SpotifyWebValuesProvider(SpotifyWebValues.parse(values(1)).orElseThrow());
        server.enqueue(new MockResponse().setResponseCode(200).setBody(values(2)));
        server.enqueue(new MockResponse().setResponseCode(200).setBody(values(3)));
        SpotifyWebValuesUpdater updater = updater(provider);

        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
        try
        {
            updater.start(scheduler);
            // the immediate fetch from start()
            assertNotNull(server.takeRequest(2, TimeUnit.SECONDS));

            updater.refreshSoon();
            assertNotNull(server.takeRequest(2, TimeUnit.SECONDS), "first refreshSoon should fetch");

            updater.refreshSoon();
            assertNull(server.takeRequest(500, TimeUnit.MILLISECONDS), "second refreshSoon within 10 min should be skipped");

            now.addAndGet(TimeUnit.MINUTES.toMillis(11));
            updater.refreshSoon();
            assertNotNull(server.takeRequest(2, TimeUnit.SECONDS), "refreshSoon after the cooldown should fetch again");
        }
        finally
        {
            scheduler.shutdownNow();
        }
    }

    @Test
    @DisplayName("start registers refreshSoon as the provider's refresh hook")
    void startWiresRefreshHook() throws Exception
    {
        SpotifyWebValuesProvider provider = new SpotifyWebValuesProvider(SpotifyWebValues.parse(values(1)).orElseThrow());
        server.enqueue(new MockResponse().setResponseCode(200).setBody(values(2)));
        server.enqueue(new MockResponse().setResponseCode(200).setBody(values(3)));
        SpotifyWebValuesUpdater updater = updater(provider);

        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
        try
        {
            updater.start(scheduler);
            assertNotNull(server.takeRequest(2, TimeUnit.SECONDS));

            provider.requestRefresh();
            assertNotNull(server.takeRequest(2, TimeUnit.SECONDS), "requestRefresh should trigger a fetch via the hook");
        }
        finally
        {
            scheduler.shutdownNow();
        }
    }

    @Test
    @DisplayName("SpotifyService starts the updater and fetches from its configured source when autoUpdate is on")
    void autoUpdateFetchesWhenEnabled() throws Exception
    {
        BotConfig config = mock(BotConfig.class);
        when(config.getSpotifyMaxTracks()).thenReturn(1000);
        when(config.isSpotifyLoginEnabled()).thenReturn(false);
        when(config.isSpotifyEnabled()).thenReturn(true);
        when(config.isSpotifyAutoUpdate()).thenReturn(true);
        when(config.proxyGithub()).thenReturn(false);

        server.enqueue(new MockResponse().setResponseCode(200).setBody(values(2)));

        SpotifyService service = createService(config, tempDir, sourceUri());
        try
        {
            assertNotNull(server.takeRequest(2, TimeUnit.SECONDS), "autoUpdate should fetch from the configured source");

            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while(service.values().current().version() != 2 && System.nanoTime() < deadline)
                Thread.sleep(10);
            assertEquals(2, service.values().current().version());
        }
        finally
        {
            service.shutdown();
        }

        // shutdown() stops the updater's single named daemon thread
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        boolean stillRunning;
        do
        {
            stillRunning = Thread.getAllStackTraces().keySet().stream()
                    .anyMatch(t -> t.isAlive() && "spotify-values-updater".equals(t.getName()));
        }
        while(stillRunning && System.nanoTime() < deadline);
        assertFalse(stillRunning, "the updater thread should stop after shutdown()");
    }

    @Test
    @DisplayName("SpotifyService built with autoUpdate=false never registers the refresh hook or fetches")
    void noFetchWhenDisabled() throws Exception
    {
        BotConfig config = mock(BotConfig.class);
        when(config.getSpotifyMaxTracks()).thenReturn(1000);
        when(config.isSpotifyLoginEnabled()).thenReturn(false);
        when(config.isSpotifyEnabled()).thenReturn(true);
        when(config.isSpotifyAutoUpdate()).thenReturn(false);

        SpotifyService service = createService(config, tempDir, sourceUri());
        try
        {
            // requestRefresh is a no-op unless the updater registered the hook via start()
            service.values().requestRefresh();
            assertNull(server.takeRequest(300, TimeUnit.MILLISECONDS), "no refresh hook should be registered");
        }
        finally
        {
            service.shutdown();
        }

        assertEquals(0, server.getRequestCount());
    }

    private SpotifyService createService(BotConfig config, Path dir, URI valuesSource) throws Exception
    {
        return SpotifyService.create(config, dir.resolve("spotify-values.json"), dir.resolve("spotifycookie.txt"),
                dir.resolve("spotify-matches.json"), mock(AudioPlayerManager.class), null, valuesSource);
    }

    @TempDir
    Path tempDir;
}
