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
import org.mockito.MockedConstruction;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.URI;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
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

    /**
     * Waits until {@code provider} actually reflects {@code version} &mdash; not just that the
     * server saw the request. {@code takeRequest} only confirms the server received a request;
     * the client may still be reading the response (and calling {@code provider.offer}) on the
     * scheduler thread, so shutting that scheduler down right after {@code takeRequest} can
     * interrupt an in-flight fetch and log a spurious WARN. Waiting for the version to land
     * avoids that race.
     */
    private static void awaitVersion(SpotifyWebValuesProvider provider, int version) throws InterruptedException
    {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while(provider.current().version() != version && System.nanoTime() < deadline)
            Thread.sleep(10);
        assertEquals(version, provider.current().version());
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
    @DisplayName("fetchOnce rejects a body over 512 KB, even a valid newer one, logging one WARN")
    void fetchOnceRejectsOversizedBody() throws Exception
    {
        SpotifyWebValuesProvider provider = new SpotifyWebValuesProvider(SpotifyWebValues.parse(values(1)).orElseThrow());
        String atCap = values(2) + " ".repeat(SpotifyWebValuesUpdater.MAX_BODY_BYTES - values(2).length());
        server.enqueue(new MockResponse().setResponseCode(200).setBody(atCap + " "));
        server.enqueue(new MockResponse().setResponseCode(200).setBody(atCap));
        SpotifyWebValuesUpdater updater = updater(provider);

        Logger logger = (Logger) LoggerFactory.getLogger(SpotifyWebValuesUpdater.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try
        {
            assertFalse(updater.fetchOnce(), "one byte over the cap");
            assertEquals(1, provider.current().version());
            assertTrue(updater.fetchOnce(), "exactly at the cap");
        }
        finally
        {
            logger.detachAppender(appender);
        }

        assertEquals(2, provider.current().version());
        List<ILoggingEvent> warnings = appender.list.stream().filter(e -> e.getLevel() == Level.WARN).toList();
        assertEquals(1, warnings.size());
        assertTrue(warnings.get(0).getFormattedMessage().contains("512 KB"), warnings.get(0).getFormattedMessage());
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
    @DisplayName("refreshSoon is rate-limited to one fetch per 10 minutes, counting the fetch from start() too")
    void refreshSoonRateLimited() throws Exception
    {
        SpotifyWebValuesProvider provider = new SpotifyWebValuesProvider(SpotifyWebValues.parse(values(1)).orElseThrow());
        // Exactly as many responses as fetches actually happen below (3): the startup fetch,
        // then the two refreshSoon calls that land after a cooldown. The two that are rate
        // limited never reach the server, so they must not consume (or need) a response.
        server.enqueue(new MockResponse().setResponseCode(200).setBody(values(2)));
        server.enqueue(new MockResponse().setResponseCode(200).setBody(values(3)));
        server.enqueue(new MockResponse().setResponseCode(200).setBody(values(4)));
        SpotifyWebValuesUpdater updater = updater(provider);

        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
        try
        {
            updater.start(scheduler);
            // the immediate fetch from start(); it stamps the rate-limit clock too.
            assertNotNull(server.takeRequest(2, TimeUnit.SECONDS), "the immediate fetch from start()");
            awaitVersion(provider, 2);

            // A stale-values signal right after that startup fetch is still within its cooldown.
            updater.refreshSoon();
            assertNull(server.takeRequest(500, TimeUnit.MILLISECONDS), "within 10 min of the startup fetch");

            now.addAndGet(TimeUnit.MINUTES.toMillis(11));
            updater.refreshSoon();
            assertNotNull(server.takeRequest(2, TimeUnit.SECONDS), "refreshSoon after the cooldown should fetch");
            awaitVersion(provider, 3);

            // Immediately asking again lands within that fetch's own cooldown.
            updater.refreshSoon();
            assertNull(server.takeRequest(500, TimeUnit.MILLISECONDS), "within 10 min of the previous refreshSoon fetch");

            now.addAndGet(TimeUnit.MINUTES.toMillis(11));
            updater.refreshSoon();
            assertNotNull(server.takeRequest(2, TimeUnit.SECONDS), "refreshSoon after another cooldown should fetch again");
            awaitVersion(provider, 4);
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
            awaitVersion(provider, 2);

            // Past the startup fetch's own cooldown, so this isn't rate-limited.
            now.addAndGet(TimeUnit.MINUTES.toMillis(11));
            provider.requestRefresh();
            assertNotNull(server.takeRequest(2, TimeUnit.SECONDS), "requestRefresh should trigger a fetch via the hook");
            awaitVersion(provider, 3);
        }
        finally
        {
            scheduler.shutdownNow();
        }
    }

    @Test
    @DisplayName("stop clears the refresh hook and makes refreshSoon a no-op, without touching the scheduler")
    void stopClearsHookAndRefreshSoon() throws Exception
    {
        SpotifyWebValuesProvider provider = new SpotifyWebValuesProvider(SpotifyWebValues.parse(values(1)).orElseThrow());
        server.enqueue(new MockResponse().setResponseCode(200).setBody(values(2)));
        SpotifyWebValuesUpdater updater = updater(provider);

        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
        try
        {
            updater.start(scheduler);
            assertNotNull(server.takeRequest(2, TimeUnit.SECONDS), "the immediate fetch from start()");
            awaitVersion(provider, 2);

            updater.stop();
            now.addAndGet(TimeUnit.MINUTES.toMillis(11));

            // Neither a direct refreshSoon() call nor the (now-cleared) hook should reach the server.
            updater.refreshSoon();
            assertNull(server.takeRequest(300, TimeUnit.MILLISECONDS), "refreshSoon after stop() should be a no-op");

            assertDoesNotThrow(provider::requestRefresh, "requestRefresh must stay safe with no hook");
            assertNull(server.takeRequest(300, TimeUnit.MILLISECONDS), "the cleared hook should not fetch");
        }
        finally
        {
            scheduler.shutdownNow();
        }
    }

    @Test
    @DisplayName("fetchOnce rejects a document with a higher version but otherwise invalid content")
    void fetchOnceRejectsHigherVersionButInvalid() throws Exception
    {
        SpotifyWebValuesProvider provider = new SpotifyWebValuesProvider(SpotifyWebValues.parse(values(1)).orElseThrow());
        String higherVersionButMissingOperation = values(99)
                .replace("\"fetchLibraryTracks\":\"" + HASH + "\"", "\"somethingElse\":\"" + HASH + "\"");
        server.enqueue(new MockResponse().setResponseCode(200).setBody(higherVersionButMissingOperation));

        assertFalse(updater(provider).fetchOnce(), "a higher version number doesn't excuse an invalid document");
        assertEquals(1, provider.current().version());
    }

    @Test
    @DisplayName("an accepted update logs exactly one INFO line naming the new version, never the fetched body")
    void acceptedUpdateLogsVersionOnlyNeverBody() throws Exception
    {
        SpotifyWebValuesProvider provider = new SpotifyWebValuesProvider(SpotifyWebValues.parse(values(1)).orElseThrow());
        server.enqueue(new MockResponse().setResponseCode(200).setBody(values(7)));

        Logger logger = (Logger) LoggerFactory.getLogger(SpotifyWebValuesUpdater.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try
        {
            assertTrue(updater(provider).fetchOnce());
        }
        finally
        {
            logger.detachAppender(appender);
        }

        List<ILoggingEvent> infos = appender.list.stream().filter(e -> e.getLevel() == Level.INFO).toList();
        assertEquals(1, infos.size());
        String message = infos.get(0).getFormattedMessage();
        assertTrue(message.contains("7"), "should mention the new version: " + message);
        assertFalse(message.contains(HASH), "must never log the fetched body's hashes: " + message);
        assertFalse(message.toLowerCase().contains("totp"), "must never log the fetched body's TOTP secrets: " + message);
        assertFalse(message.toLowerCase().contains("secret"), "must never log the fetched body's TOTP secrets: " + message);
    }

    @Test
    @DisplayName("fetchOnce routes through the configured proxy")
    void fetchOnceUsesProxy() throws Exception
    {
        try(MockWebServer proxy = new MockWebServer())
        {
            proxy.start();
            proxy.enqueue(new MockResponse().setResponseCode(200).setBody(values(2)));

            SpotifyWebValuesProvider provider = new SpotifyWebValuesProvider(SpotifyWebValues.parse(values(1)).orElseThrow());
            Proxy javaProxy = new Proxy(Proxy.Type.HTTP, new InetSocketAddress(proxy.getHostName(), proxy.getPort()));
            SpotifyWebValuesUpdater updater = new SpotifyWebValuesUpdater(provider,
                    URI.create("http://spotify-values-check.invalid/web-values.json"), javaProxy, now::get);

            assertTrue(updater.fetchOnce());
            assertEquals(2, provider.current().version());

            RecordedRequest request = proxy.takeRequest(5, TimeUnit.SECONDS);
            assertNotNull(request, "the request never reached the configured proxy");
            assertTrue(request.getRequestLine().contains("spotify-values-check.invalid"),
                    () -> "expected an absolute-URI proxy request, got " + request.getRequestLine());

            assertEquals(0, server.getRequestCount(), "nothing should reach a server other than the proxy");
        }
    }

    @Test
    @DisplayName("SpotifyService routes the auto-update fetch through the configured GitHub proxy")
    void autoUpdateUsesGithubProxy() throws Exception
    {
        try(MockWebServer proxy = new MockWebServer())
        {
            proxy.start();
            proxy.enqueue(new MockResponse().setResponseCode(200).setBody(values(2)));

            BotConfig config = mock(BotConfig.class);
            when(config.getSpotifyMaxTracks()).thenReturn(1000);
            when(config.isSpotifyLoginEnabled()).thenReturn(false);
            when(config.isSpotifyEnabled()).thenReturn(true);
            when(config.isSpotifyAutoUpdate()).thenReturn(true);
            when(config.proxyGithub()).thenReturn(true);
            when(config.hasProxy()).thenReturn(true);
            when(config.getProxyHost()).thenReturn(proxy.getHostName());
            when(config.getProxyPort()).thenReturn(proxy.getPort());

            SpotifyService service = createService(config, tempDir,
                    URI.create("http://spotify-values-check.invalid/web-values.json"));
            try
            {
                RecordedRequest request = proxy.takeRequest(5, TimeUnit.SECONDS);
                assertNotNull(request, "the request never reached the configured GitHub proxy");
                assertTrue(request.getRequestLine().contains("spotify-values-check.invalid"),
                        () -> "expected an absolute-URI proxy request, got " + request.getRequestLine());

                awaitVersion(service.values(), 2);
            }
            finally
            {
                service.shutdown();
            }

            assertEquals(0, server.getRequestCount(), "nothing should reach a server other than the proxy");
        }
    }

    @Test
    @DisplayName("SpotifyService does not use a configured proxy for auto-update when proxyGithub is off")
    void autoUpdateIgnoresProxyWhenGithubProxyOff() throws Exception
    {
        BotConfig config = mock(BotConfig.class);
        when(config.getSpotifyMaxTracks()).thenReturn(1000);
        when(config.isSpotifyLoginEnabled()).thenReturn(false);
        when(config.isSpotifyEnabled()).thenReturn(true);
        when(config.isSpotifyAutoUpdate()).thenReturn(true);
        when(config.proxyGithub()).thenReturn(false);
        // A proxy IS configured, just not for GitHub; using it anyway would route the fetch to a
        // port nothing listens on, so the fetch would fail (or hang) instead of reaching `server`.
        when(config.hasProxy()).thenReturn(true);
        when(config.getProxyHost()).thenReturn("127.0.0.1");
        when(config.getProxyPort()).thenReturn(1);

        server.enqueue(new MockResponse().setResponseCode(200).setBody(values(2)));

        SpotifyService service = createService(config, tempDir, sourceUri());
        try
        {
            assertNotNull(server.takeRequest(5, TimeUnit.SECONDS),
                    "should fetch the real source directly, not through the unreachable proxy");
            awaitVersion(service.values(), 2);
        }
        finally
        {
            service.shutdown();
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
            awaitVersion(service.values(), 2);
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

    @Test
    @DisplayName("SpotifyService never starts the updater when Spotify itself is disabled, even if autoUpdate is on")
    void noFetchWhenSpotifyDisabledEvenIfAutoUpdateOn() throws Exception
    {
        BotConfig config = mock(BotConfig.class);
        when(config.getSpotifyMaxTracks()).thenReturn(1000);
        when(config.isSpotifyLoginEnabled()).thenReturn(false);
        when(config.isSpotifyEnabled()).thenReturn(false);
        when(config.isSpotifyAutoUpdate()).thenReturn(true);

        SpotifyService service = createService(config, tempDir, sourceUri());
        try
        {
            service.values().requestRefresh();
            assertNull(server.takeRequest(300, TimeUnit.MILLISECONDS), "no refresh hook should be registered");
        }
        finally
        {
            service.shutdown();
        }

        assertEquals(0, server.getRequestCount());
    }

    @Test
    @DisplayName("after shutdown, a late requestRefresh() stays safe (no-op, no throw) end to end")
    void shutdownLeavesLateSignalSafe() throws Exception
    {
        BotConfig config = mock(BotConfig.class);
        when(config.getSpotifyMaxTracks()).thenReturn(1000);
        when(config.isSpotifyLoginEnabled()).thenReturn(false);
        when(config.isSpotifyEnabled()).thenReturn(true);
        when(config.isSpotifyAutoUpdate()).thenReturn(true);
        when(config.proxyGithub()).thenReturn(false);

        server.enqueue(new MockResponse().setResponseCode(200).setBody(values(2)));

        SpotifyService service = createService(config, tempDir, sourceUri());
        assertNotNull(server.takeRequest(2, TimeUnit.SECONDS), "the immediate fetch from start()");
        awaitVersion(service.values(), 2);

        service.shutdown();

        assertDoesNotThrow(() -> service.values().requestRefresh(), "a late signal must not throw after shutdown");
        assertNull(server.takeRequest(300, TimeUnit.MILLISECONDS), "a late signal must not fetch after shutdown");
    }

    @Test
    @DisplayName("shutdown calls the updater's stop(), specifically")
    void shutdownCallsUpdaterStop() throws Exception
    {
        // The end-to-end test above can't actually tell stop() apart from the rate-limit cooldown
        // alone (the startup fetch just stamped it, on the real clock, a moment earlier) - so
        // intercept construction and verify the call directly.
        BotConfig config = mock(BotConfig.class);
        when(config.getSpotifyMaxTracks()).thenReturn(1000);
        when(config.isSpotifyLoginEnabled()).thenReturn(false);
        when(config.isSpotifyEnabled()).thenReturn(true);
        when(config.isSpotifyAutoUpdate()).thenReturn(true);
        when(config.proxyGithub()).thenReturn(false);

        try(MockedConstruction<SpotifyWebValuesUpdater> mocked = mockConstruction(SpotifyWebValuesUpdater.class))
        {
            SpotifyService service = createService(config, tempDir, sourceUri());
            assertEquals(1, mocked.constructed().size(), "exactly one updater should be constructed");
            SpotifyWebValuesUpdater updater = mocked.constructed().get(0);
            verify(updater, never()).stop();

            service.shutdown();

            verify(updater).stop();
        }
    }

    private SpotifyService createService(BotConfig config, Path dir, URI valuesSource) throws Exception
    {
        return SpotifyService.create(config, dir.resolve("spotify-values.json"), dir.resolve("spotifycookie.txt"),
                dir.resolve("spotify-matches.json"), mock(AudioPlayerManager.class), null, valuesSource);
    }

    @TempDir
    Path tempDir;
}
