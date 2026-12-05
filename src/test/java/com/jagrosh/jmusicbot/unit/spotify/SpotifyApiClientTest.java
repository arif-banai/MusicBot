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

import com.fasterxml.jackson.databind.JsonNode;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyApiClient;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyCollection;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyException;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyException.Kind;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyLogin;
import com.jagrosh.jmusicbot.audio.spotify.SpotifySong;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyTokenSource;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyWebValues;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyWebValuesProvider;
import com.sedmelluq.discord.lavaplayer.tools.io.HttpClientTools;
import com.sedmelluq.discord.lavaplayer.tools.io.HttpInterface;
import com.sedmelluq.discord.lavaplayer.tools.io.HttpInterfaceManager;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Runs {@link SpotifyApiClient} against a local server that answers like Spotify's embed page
 * and pathfinder API, using the captured fixtures in {@code src/test/resources/spotify/}.
 *
 * @author Arif Banai (arif-banai)
 */
@DisplayName("SpotifyApiClient Tests")
class SpotifyApiClientTest
{
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** Before the fixture token's {@code accessTokenExpirationTimestampMs} (1796265087949). */
    private static final long BEFORE_EXPIRY = 1_796_260_000_000L;

    private static final String ANON_TOKEN = "TEST_ACCESS_TOKEN";
    private static final String LOGIN_TOKEN = "LOGIN_ACCESS_TOKEN";

    private final AtomicLong now = new AtomicLong(BEFORE_EXPIRY);
    private final AtomicInteger embedFetches = new AtomicInteger();
    private final AtomicInteger refreshes = new AtomicInteger();
    private final List<RecordedRequest> pathfinder = Collections.synchronizedList(new ArrayList<>());

    /** Answers a pathfinder request; tests swap it to inject errors. */
    private volatile Function<RecordedRequest, MockResponse> handler = SpotifyApiClientTest::fixtureFor;

    /** Answers a login token exchange, for tests that use a real {@link SpotifyLogin}. */
    private volatile Function<RecordedRequest, MockResponse> tokenHandler = request -> json("token-response.json");
    private final AtomicInteger tokenExchanges = new AtomicInteger();

    @TempDir
    Path dir;

    private MockWebServer server;
    private HttpInterfaceManager httpManager;
    private SpotifyWebValuesProvider values;
    private String base;

    @BeforeEach
    void setUp() throws Exception
    {
        server = new MockWebServer();
        server.setDispatcher(new Dispatcher()
        {
            @Override
            public MockResponse dispatch(RecordedRequest request)
            {
                String path = request.getPath();
                if(path.startsWith("/embed/track/"))
                {
                    embedFetches.incrementAndGet();
                    return new MockResponse().setBody(text("embed-track.html")).setHeader("Content-Type", "text/html");
                }
                if(path.startsWith("/pathfinder/v1/query"))
                {
                    pathfinder.add(request);
                    return handler.apply(request);
                }
                if(path.startsWith("/api/server-time"))
                    return json("server-time.json");
                if(path.startsWith("/api/token"))
                {
                    tokenExchanges.incrementAndGet();
                    return tokenHandler.apply(request);
                }
                return new MockResponse().setResponseCode(404);
            }
        });
        server.start();

        httpManager = HttpClientTools.createDefaultThreadLocalManager();
        values = new SpotifyWebValuesProvider(SpotifyWebValues.bundled());
        values.setRefreshHook(refreshes::incrementAndGet);
        String url = server.url("/").toString();
        base = url.substring(0, url.length() - 1);
    }

    @AfterEach
    void tearDown() throws Exception
    {
        httpManager.close();
        server.shutdown();
    }

    private SpotifyApiClient client(@Nullable SpotifyTokenSource login, int maxTracks)
    {
        return new SpotifyApiClient(values, login, base, base, maxTracks, now::get);
    }

    private SpotifyApiClient client()
    {
        return client(null, 1000);
    }

    // ---- fixture helpers ----

    private static String text(String name)
    {
        try(InputStream in = SpotifyApiClientTest.class.getResourceAsStream("/spotify/" + name))
        {
            assertNotNull(in, "missing fixture: " + name);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        catch(Exception e)
        {
            throw new IllegalStateException(e);
        }
    }

    private static MockResponse json(String fixture)
    {
        return new MockResponse().setBody(text(fixture)).setHeader("Content-Type", "application/json");
    }

    private static MockResponse fixtureFor(RecordedRequest request)
    {
        return switch(operation(request))
        {
            case "getTrack" -> json("track.json");
            case "getAlbum" -> json("album.json");
            case "fetchPlaylist" -> json("playlist-page1.json");
            case "fetchPlaylistContents" -> json("playlist-page2.json");
            case "fetchLibraryTracks" -> json("liked-page.json");
            default -> new MockResponse().setResponseCode(400);
        };
    }

    private static String operation(RecordedRequest request)
    {
        return request.getRequestUrl().queryParameter("operationName");
    }

    private static JsonNode variables(RecordedRequest request)
    {
        try
        {
            return MAPPER.readTree(request.getRequestUrl().queryParameter("variables"));
        }
        catch(Exception e)
        {
            throw new IllegalStateException(e);
        }
    }

    private static String bearer(RecordedRequest request)
    {
        return request.getHeader("Authorization");
    }

    private static SpotifyException.Kind kindOf(Executable call)
    {
        return assertThrows(SpotifyException.class, call::run).kind();
    }

    @FunctionalInterface
    private interface Executable
    {
        void run() throws Exception;
    }

    // ---- tracks and the anonymous token ----

    @Test
    @DisplayName("loads a track with the anonymous token and the persisted-query hash")
    void track() throws Exception
    {
        SpotifySong song;
        try(HttpInterface http = httpManager.getInterface())
        {
            song = client().track(http, "4cOdK2wGLETKBW3PvgPWqT");
        }

        assertEquals("4cOdK2wGLETKBW3PvgPWqT", song.id());
        assertEquals("Never Gonna Give You Up", song.title());
        assertEquals(List.of("Rick Astley"), song.artists());

        RecordedRequest request = pathfinder.get(0);
        assertEquals("getTrack", operation(request));
        assertEquals("spotify:track:4cOdK2wGLETKBW3PvgPWqT", variables(request).path("uri").asText());
        assertEquals("Bearer " + ANON_TOKEN, bearer(request));
        String extensions = request.getRequestUrl().queryParameter("extensions");
        assertTrue(extensions.contains(values.current().operation("getTrack")), extensions);
    }

    @Test
    @DisplayName("caches the anonymous token across calls")
    void cachesAnonymousToken() throws Exception
    {
        SpotifyApiClient client = client();
        try(HttpInterface http = httpManager.getInterface())
        {
            client.track(http, "4cOdK2wGLETKBW3PvgPWqT");
            client.track(http, "4cOdK2wGLETKBW3PvgPWqT");
        }

        assertEquals(1, embedFetches.get());
        assertEquals(2, pathfinder.size());
    }

    @Test
    @DisplayName("fetches a new anonymous token once the cached one is about to expire")
    void refetchesExpiredToken() throws Exception
    {
        SpotifyApiClient client = client();
        try(HttpInterface http = httpManager.getInterface())
        {
            client.track(http, "4cOdK2wGLETKBW3PvgPWqT");
            now.set(1_796_265_087_949L - 30_000L);
            client.track(http, "4cOdK2wGLETKBW3PvgPWqT");
        }

        assertEquals(2, embedFetches.get());
    }

    @Test
    @DisplayName("on a 401, fetches a new token and retries the request once")
    void retriesOnceOn401() throws Exception
    {
        AtomicInteger calls = new AtomicInteger();
        handler = request -> calls.getAndIncrement() == 0
                ? json("error-unauthorized.json").setResponseCode(401)
                : fixtureFor(request);

        SpotifySong song;
        try(HttpInterface http = httpManager.getInterface())
        {
            song = client().track(http, "4cOdK2wGLETKBW3PvgPWqT");
        }

        assertEquals("4cOdK2wGLETKBW3PvgPWqT", song.id());
        assertEquals(2, embedFetches.get(), "token refetched after the 401");
        assertEquals(2, pathfinder.size(), "retried exactly once");
        assertEquals(0, refreshes.get());
    }

    @Test
    @DisplayName("two 401s in a row are CHANGED and ask for fresh web values")
    void twoConsecutive401sAreChanged() throws Exception
    {
        handler = request -> json("error-unauthorized.json").setResponseCode(401);

        try(HttpInterface http = httpManager.getInterface())
        {
            assertEquals(Kind.CHANGED, kindOf(() -> client().track(http, "4cOdK2wGLETKBW3PvgPWqT")));
        }

        assertEquals(2, pathfinder.size(), "no more than one retry");
        assertEquals(1, refreshes.get());
    }

    @Test
    @DisplayName("HTTP 429 is RATE_LIMITED")
    void rateLimited() throws Exception
    {
        handler = request -> new MockResponse().setResponseCode(429).setHeader("Retry-After", "5");

        try(HttpInterface http = httpManager.getInterface())
        {
            assertEquals(Kind.RATE_LIMITED, kindOf(() -> client().track(http, "4cOdK2wGLETKBW3PvgPWqT")));
        }
        assertEquals(1, pathfinder.size());
    }

    @Test
    @DisplayName("PersistedQueryNotFound is CHANGED and asks for fresh web values once")
    void persistedQueryNotFound() throws Exception
    {
        handler = request -> json("error-persisted-query-not-found.json");

        try(HttpInterface http = httpManager.getInterface())
        {
            assertEquals(Kind.CHANGED, kindOf(() -> client().track(http, "4cOdK2wGLETKBW3PvgPWqT")));
        }

        assertEquals(1, refreshes.get());
    }

    @Test
    @DisplayName("an unknown operation name (HTTP 400) is CHANGED, not NETWORK")
    void unknownOperationIsChanged() throws Exception
    {
        handler = request -> new MockResponse().setResponseCode(400).setBody(
                "{\"errors\":[{\"message\":\"Unknown operation named \\\"getTrack\\\"\","
                        + "\"extensions\":{\"code\":\"GRAPHQL_UNKNOWN_OPERATION_NAME\"}}]}");

        try(HttpInterface http = httpManager.getInterface())
        {
            assertEquals(Kind.CHANGED, kindOf(() -> client().track(http, "4cOdK2wGLETKBW3PvgPWqT")));
        }
        assertEquals(1, refreshes.get());
    }

    @Test
    @DisplayName("a server error with no JSON body is NETWORK")
    void serverErrorIsNetwork() throws Exception
    {
        handler = request -> new MockResponse().setResponseCode(503).setBody("<html>down</html>");

        try(HttpInterface http = httpManager.getInterface())
        {
            assertEquals(Kind.NETWORK, kindOf(() -> client().track(http, "4cOdK2wGLETKBW3PvgPWqT")));
        }
        assertEquals(0, refreshes.get());
    }

    @Test
    @DisplayName("a missing track is NOT_FOUND_OR_PRIVATE")
    void missingTrack() throws Exception
    {
        handler = request -> json("error-not-found-track.json");

        try(HttpInterface http = httpManager.getInterface())
        {
            assertEquals(Kind.NOT_FOUND_OR_PRIVATE, kindOf(() -> client().track(http, "0000000000000000000000")));
        }
        assertEquals(0, refreshes.get());
    }

    // ---- "Spotify changed" logging ----

    /** Runs {@code body}, returning the WARN lines {@link SpotifyApiClient} logged meanwhile. */
    private static List<String> clientWarnings(Executable body) throws Exception
    {
        ch.qos.logback.classic.Logger logger =
                (ch.qos.logback.classic.Logger) LoggerFactory.getLogger(SpotifyApiClient.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try
        {
            body.run();
        }
        finally
        {
            logger.detachAppender(appender);
        }
        return appender.list.stream()
                .filter(event -> event.getLevel() == Level.WARN)
                .map(ILoggingEvent::getFormattedMessage)
                .toList();
    }

    @Test
    @DisplayName("a CHANGED failure is logged once at WARN with the operation and the hint, and again only after new values")
    void changedIsLoggedOncePerValuesVersion() throws Exception
    {
        handler = request -> json("error-persisted-query-not-found.json");
        SpotifyApiClient client = client();

        List<String> warnings = clientWarnings(() ->
        {
            try(HttpInterface http = httpManager.getInterface())
            {
                assertEquals(Kind.CHANGED, kindOf(() -> client.track(http, "4cOdK2wGLETKBW3PvgPWqT")));
                assertEquals(Kind.CHANGED, kindOf(() -> client.track(http, "4cOdK2wGLETKBW3PvgPWqT")));
            }
        });

        assertEquals(1, warnings.size(), warnings.toString());
        assertTrue(warnings.get(0).contains("getTrack"), warnings.get(0));
        assertTrue(warnings.get(0).contains("PersistedQueryNotFound"), warnings.get(0));
        assertTrue(warnings.get(0).contains("update the bot, or turn on playback.spotify.autoUpdate"), warnings.get(0));

        SpotifyWebValues old = values.current();
        assertTrue(values.offer(new SpotifyWebValues(old.version() + 1, old.operations(), old.totp())));
        List<String> afterUpdate = clientWarnings(() ->
        {
            try(HttpInterface http = httpManager.getInterface())
            {
                assertEquals(Kind.CHANGED, kindOf(() -> client.track(http, "4cOdK2wGLETKBW3PvgPWqT")));
                assertEquals(Kind.CHANGED, kindOf(() -> client.track(http, "4cOdK2wGLETKBW3PvgPWqT")));
            }
        });
        assertEquals(1, afterUpdate.size(), "new values get one warning of their own: " + afterUpdate);
    }

    @Test
    @DisplayName("a response that no longer parses is logged as CHANGED with its operation")
    void parseFailureIsLoggedAsChanged() throws Exception
    {
        handler = request -> new MockResponse().setBody(
                "{\"data\":{\"trackUnion\":{\"__typename\":\"Track\",\"id\":\"x\",\"name\":\"y\"}}}");

        List<String> warnings = clientWarnings(() ->
        {
            try(HttpInterface http = httpManager.getInterface())
            {
                assertEquals(Kind.CHANGED, kindOf(() -> client().track(http, "4cOdK2wGLETKBW3PvgPWqT")));
            }
        });

        assertEquals(1, warnings.size(), warnings.toString());
        assertTrue(warnings.get(0).contains("getTrack"), warnings.get(0));
        assertTrue(warnings.get(0).contains("playback.spotify.autoUpdate"), warnings.get(0));
    }

    @Test
    @DisplayName("two 401s in a row log one CHANGED warning, not one per request")
    void twoConsecutive401sLogOnce() throws Exception
    {
        handler = request -> json("error-unauthorized.json").setResponseCode(401);
        SpotifyApiClient client = client();

        List<String> warnings = clientWarnings(() ->
        {
            try(HttpInterface http = httpManager.getInterface())
            {
                assertEquals(Kind.CHANGED, kindOf(() -> client.track(http, "4cOdK2wGLETKBW3PvgPWqT")));
                assertEquals(Kind.CHANGED, kindOf(() -> client.track(http, "4cOdK2wGLETKBW3PvgPWqT")));
            }
        });

        assertEquals(1, warnings.size(), warnings.toString());
        assertTrue(warnings.get(0).contains("getTrack"), warnings.get(0));
    }

    // ---- network errors ----

    @Test
    @DisplayName("an unreachable Spotify is NETWORK, naming the error's class rather than its text")
    void unreachableNamesExceptionClassOnly() throws Exception
    {
        server.shutdown();

        SpotifyException e;
        try(HttpInterface http = httpManager.getInterface())
        {
            e = assertThrows(SpotifyException.class, () -> client().track(http, "4cOdK2wGLETKBW3PvgPWqT"));
        }

        assertEquals(Kind.NETWORK, e.kind());
        assertTrue(e.getMessage().startsWith("Could not reach Spotify for the embed page ("), e.getMessage());
        assertTrue(e.getMessage().endsWith("Exception)"), e.getMessage());
        assertFalse(e.getMessage().contains(String.valueOf(server.getPort())), e.getMessage());
    }

    // ---- collections ----

    @Test
    @DisplayName("an album loads its name, artists and every song in one request")
    void album() throws Exception
    {
        SpotifyCollection album;
        try(HttpInterface http = httpManager.getInterface())
        {
            album = client().album(http, "4aawyAB9vmqN3uQ7FjRGTy");
        }

        assertEquals("Global Warming", album.name());
        assertEquals("Pitbull", album.owner());
        assertEquals(16, album.songs().size(), "18 tracks, two not playable where the fixture was captured");
        assertEquals(1, pathfinder.size());
        JsonNode vars = variables(pathfinder.get(0));
        assertEquals("getAlbum", operation(pathfinder.get(0)));
        assertEquals("spotify:album:4aawyAB9vmqN3uQ7FjRGTy", vars.path("uri").asText());
        assertEquals(0, vars.path("offset").asInt());
        assertEquals(200, vars.path("limit").asInt());
    }

    @Test
    @DisplayName("an album past one page fetches the rest with queryAlbumTracks, and later songs share the cover")
    void albumPagesPastFirst() throws Exception
    {
        // album.json holds all 18 of its items; claim 24 so a second page (6 items) is needed.
        ObjectNode firstPage = (ObjectNode) MAPPER.readTree(text("album.json"));
        ((ObjectNode) firstPage.path("data").path("albumUnion").path("tracksV2")).put("totalCount", 24);
        ObjectNode laterPage = (ObjectNode) MAPPER.readTree(text("album-tracks-page.json"));
        ((ObjectNode) laterPage.path("data").path("albumUnion").path("tracksV2")).put("totalCount", 24);
        handler = request -> new MockResponse().setHeader("Content-Type", "application/json").setBody(
                operation(request).equals("getAlbum") ? firstPage.toString() : laterPage.toString());

        SpotifyCollection album;
        try(HttpInterface http = httpManager.getInterface())
        {
            album = client().album(http, "4aawyAB9vmqN3uQ7FjRGTy");
        }

        assertEquals(2, pathfinder.size());
        assertEquals("getAlbum", operation(pathfinder.get(0)));
        RecordedRequest second = pathfinder.get(1);
        assertEquals("queryAlbumTracks", operation(second));
        JsonNode vars = variables(second);
        assertEquals("spotify:album:4aawyAB9vmqN3uQ7FjRGTy", vars.path("uri").asText());
        assertEquals(18, vars.path("offset").asInt(), "the next page starts after all 18 raw items");
        assertEquals(200, vars.path("limit").asInt());
        assertFalse(vars.has("locale"), "only the first album request sends a locale");
        String extensions = second.getRequestUrl().queryParameter("extensions");
        assertTrue(extensions.contains(values.current().operation("queryAlbumTracks")), extensions);

        assertEquals("Global Warming", album.name());
        assertEquals(16 + 6, album.songs().size());
        String cover = album.songs().get(0).artworkUrl();
        assertNotNull(cover);
        for(SpotifySong song : album.songs().subList(16, 22))
            assertEquals(cover, song.artworkUrl(), "a later page's song carries the album cover from page 1");
    }

    @Test
    @DisplayName("a two-page playlist returns every song in order")
    void playlistPagesInOrder() throws Exception
    {
        SpotifyCollection playlist;
        try(HttpInterface http = httpManager.getInterface())
        {
            playlist = client().playlist(http, "4YpAPlXAVfWMMAPwGoSSHf");
        }

        assertEquals(303, playlist.songs().size());
        assertNotNull(playlist.name());
        assertFalse(playlist.name().isBlank());

        assertEquals(2, pathfinder.size());
        assertEquals("fetchPlaylist", operation(pathfinder.get(0)));
        assertEquals(0, variables(pathfinder.get(0)).path("offset").asInt());
        assertEquals(200, variables(pathfinder.get(0)).path("limit").asInt());
        assertEquals("fetchPlaylistContents", operation(pathfinder.get(1)));
        assertEquals(200, variables(pathfinder.get(1)).path("offset").asInt());
        assertEquals("spotify:playlist:4YpAPlXAVfWMMAPwGoSSHf", variables(pathfinder.get(1)).path("uri").asText());

        // page 1's songs come first, then page 2's
        String firstOfPage2 = text("playlist-page2.json");
        String lastSongId = playlist.songs().get(302).id();
        assertTrue(firstOfPage2.contains("spotify:track:" + lastSongId));
        String firstSongId = playlist.songs().get(0).id();
        assertTrue(text("playlist-page1.json").contains("spotify:track:" + firstSongId));
        assertTrue(text("playlist-page2.json").contains("spotify:track:" + playlist.songs().get(200).id()));
    }

    @Test
    @DisplayName("stops at maxTracks without fetching a page it doesn't need")
    void stopsAtMaxTracks() throws Exception
    {
        SpotifyCollection playlist;
        try(HttpInterface http = httpManager.getInterface())
        {
            playlist = client(null, 120).playlist(http, "4YpAPlXAVfWMMAPwGoSSHf");
        }

        assertEquals(120, playlist.songs().size());
        assertEquals(1, pathfinder.size(), "page 1 already filled maxTracks");
    }

    @Test
    @DisplayName("maxTracks past the first page fetches the next page and truncates it")
    void maxTracksSpanningPages() throws Exception
    {
        SpotifyCollection playlist;
        try(HttpInterface http = httpManager.getInterface())
        {
            playlist = client(null, 250).playlist(http, "4YpAPlXAVfWMMAPwGoSSHf");
        }

        assertEquals(250, playlist.songs().size());
        assertEquals(2, pathfinder.size());
    }

    @Test
    @DisplayName("advances the offset by raw items, counting skipped local and unavailable ones")
    void offsetCountsSkippedItems() throws Exception
    {
        // 8 raw items, 3 playable songs, totalCount 916: the next page must start at 8, not 3.
        AtomicInteger calls = new AtomicInteger();
        handler = request -> calls.getAndIncrement() == 0
                ? json("playlist-with-local-and-unavailable.json")
                : new MockResponse().setBody("{\"data\":{\"playlistV2\":{\"__typename\":\"Playlist\","
                        + "\"content\":{\"totalCount\":916,\"items\":[]}}}}");

        SpotifyCollection playlist;
        try(HttpInterface http = httpManager.getInterface())
        {
            playlist = client().playlist(http, "0EoRevHK2iiDPuOG6o20vc");
        }

        assertEquals(3, playlist.songs().size());
        assertEquals(2, pathfinder.size(), "stops on an empty page");
        assertEquals(8, variables(pathfinder.get(1)).path("offset").asInt());
    }

    @Test
    @DisplayName("a private playlist is retried once with a working login")
    void privatePlaylistRetriesWithLogin() throws Exception
    {
        handler = request -> ("Bearer " + ANON_TOKEN).equals(bearer(request))
                ? json("error-not-found.json")
                : fixtureFor(request);
        SpotifyTokenSource login = http -> Optional.of(LOGIN_TOKEN);

        SpotifyCollection playlist;
        try(HttpInterface http = httpManager.getInterface())
        {
            playlist = client(login, 1000).playlist(http, "4YpAPlXAVfWMMAPwGoSSHf");
        }

        assertEquals(303, playlist.songs().size());
        assertEquals(3, pathfinder.size());
        assertEquals("Bearer " + ANON_TOKEN, bearer(pathfinder.get(0)));
        assertEquals("Bearer " + LOGIN_TOKEN, bearer(pathfinder.get(1)));
        assertEquals("Bearer " + LOGIN_TOKEN, bearer(pathfinder.get(2)), "later pages keep the login token");
    }

    @Test
    @DisplayName("a private playlist without a working login stays NOT_FOUND_OR_PRIVATE")
    void privatePlaylistWithoutLogin() throws Exception
    {
        handler = request -> json("error-not-found.json");

        try(HttpInterface http = httpManager.getInterface())
        {
            assertEquals(Kind.NOT_FOUND_OR_PRIVATE, kindOf(() -> client().playlist(http, "0000000000000000000000")));
            SpotifyApiClient emptyLogin = client(http2 -> Optional.empty(), 1000);
            assertEquals(Kind.NOT_FOUND_OR_PRIVATE, kindOf(() -> emptyLogin.playlist(http, "0000000000000000000000")));
        }
        assertEquals(2, pathfinder.size(), "one anonymous attempt each, no login retry");
    }

    @Test
    @DisplayName("Liked Songs use the login token and skip non-track items")
    void likedSongs() throws Exception
    {
        SpotifyCollection liked;
        try(HttpInterface http = httpManager.getInterface())
        {
            liked = client(http2 -> Optional.of(LOGIN_TOKEN), 1000).likedSongs(http);
        }

        assertEquals(3, liked.songs().size());
        assertEquals(1, pathfinder.size());
        assertEquals("fetchLibraryTracks", operation(pathfinder.get(0)));
        assertEquals("Bearer " + LOGIN_TOKEN, bearer(pathfinder.get(0)));
        assertEquals(0, variables(pathfinder.get(0)).path("offset").asInt());
        assertEquals(50, variables(pathfinder.get(0)).path("limit").asInt());
        assertEquals(0, embedFetches.get(), "no anonymous token needed");
    }

    @Test
    @DisplayName("a login token refused again after invalidating is CHANGED, after one retry")
    void loginTokenRefusedTwice() throws Exception
    {
        handler = request -> json("error-unauthorized.json").setResponseCode(401);

        try(HttpInterface http = httpManager.getInterface())
        {
            SpotifyApiClient client = client(http2 -> Optional.of(LOGIN_TOKEN), 1000);
            assertEquals(Kind.CHANGED, kindOf(() -> client.likedSongs(http)));
        }

        assertEquals(2, pathfinder.size());
        assertEquals(1, refreshes.get());
    }

    /**
     * A login token source that hands out {@code tokens} in turn, moving on each time the
     * current one is invalidated, and is empty once they run out.
     */
    private static final class ScriptedLogin implements SpotifyTokenSource
    {
        private final List<String> tokens;
        private final List<String> invalidated = Collections.synchronizedList(new ArrayList<>());
        private volatile int index;
        private volatile boolean rejected;

        ScriptedLogin(String... tokens)
        {
            this.tokens = List.of(tokens);
        }

        @Override
        public Optional<String> accessToken(HttpInterface http)
        {
            return index < tokens.size() ? Optional.of(tokens.get(index)) : Optional.empty();
        }

        @Override
        public synchronized void invalidate(String token)
        {
            invalidated.add(token);
            if(index < tokens.size() && tokens.get(index).equals(token))
                index++;
        }

        @Override
        public boolean isRejected()
        {
            return rejected;
        }
    }

    @Test
    @DisplayName("a refused login token is invalidated and the retry uses a fresh one")
    void refusedLoginTokenIsInvalidated() throws Exception
    {
        handler = request -> ("Bearer " + LOGIN_TOKEN).equals(bearer(request))
                ? json("error-unauthorized.json").setResponseCode(401)
                : fixtureFor(request);
        ScriptedLogin login = new ScriptedLogin(LOGIN_TOKEN, "FRESH_LOGIN_TOKEN");

        SpotifyCollection liked;
        try(HttpInterface http = httpManager.getInterface())
        {
            liked = client(login, 1000).likedSongs(http);
        }

        assertEquals(3, liked.songs().size());
        assertEquals(List.of(LOGIN_TOKEN), login.invalidated);
        assertEquals(2, pathfinder.size());
        assertEquals("Bearer " + LOGIN_TOKEN, bearer(pathfinder.get(0)));
        assertEquals("Bearer FRESH_LOGIN_TOKEN", bearer(pathfinder.get(1)));
        assertEquals(0, refreshes.get());
    }

    @Test
    @DisplayName("a refused login token with no fresh one behind it, the login rejected, is LOGIN_REJECTED without a values refresh")
    void refusedLoginWithoutFreshTokenIsRejected() throws Exception
    {
        handler = request -> json("error-unauthorized.json").setResponseCode(401);
        ScriptedLogin login = new ScriptedLogin(LOGIN_TOKEN);
        login.rejected = true;

        try(HttpInterface http = httpManager.getInterface())
        {
            SpotifyApiClient client = client(login, 1000);
            assertEquals(Kind.LOGIN_REJECTED, kindOf(() -> client.likedSongs(http)));
        }

        assertEquals(List.of(LOGIN_TOKEN), login.invalidated);
        assertEquals(1, pathfinder.size(), "nothing to retry with");
        assertEquals(0, refreshes.get(), "a rejected login is not a values problem");
    }

    @Test
    @DisplayName("a refused login token with no fresh one behind it, the login not rejected, is NETWORK")
    void refusedLoginWithoutFreshTokenNotRejectedIsNetwork() throws Exception
    {
        handler = request -> json("error-unauthorized.json").setResponseCode(401);
        ScriptedLogin login = new ScriptedLogin(LOGIN_TOKEN);

        SpotifyException e;
        try(HttpInterface http = httpManager.getInterface())
        {
            SpotifyApiClient client = client(login, 1000);
            e = assertThrows(SpotifyException.class, () -> client.likedSongs(http));
        }

        assertEquals(Kind.NETWORK, e.kind());
        assertEquals("Couldn't reach Spotify's login right now", e.getMessage());
        assertEquals(1, pathfinder.size());
        assertEquals(0, refreshes.get());
    }

    @Test
    @DisplayName("with a real login: a refused token whose re-exchange fails transiently is NETWORK, and the login stays OK")
    void realLoginTransientReexchange() throws Exception
    {
        handler = request -> json("error-unauthorized.json").setResponseCode(401);
        Files.writeString(dir.resolve("spotifycookie.txt"), "NOT_A_REAL_COOKIE");
        SpotifyLogin login = new SpotifyLogin(dir.resolve("spotifycookie.txt"), values, base, now::get);

        try(HttpInterface http = httpManager.getInterface())
        {
            SpotifyApiClient client = client(login, 1000);
            assertTrue(login.accessToken(http).isPresent());
            tokenHandler = request -> new MockResponse().setResponseCode(503);
            assertEquals(Kind.NETWORK, kindOf(() -> client.likedSongs(http)));
        }

        assertEquals(SpotifyLogin.State.OK, login.state());
        assertEquals(0, refreshes.get());
    }

    @Test
    @DisplayName("with a real login: a refused token whose cookie is then rejected is LOGIN_REJECTED")
    void realLoginCookieRejected() throws Exception
    {
        handler = request -> json("error-unauthorized.json").setResponseCode(401);
        Files.writeString(dir.resolve("spotifycookie.txt"), "NOT_A_REAL_COOKIE");
        SpotifyLogin login = new SpotifyLogin(dir.resolve("spotifycookie.txt"), values, base, now::get);

        try(HttpInterface http = httpManager.getInterface())
        {
            SpotifyApiClient client = client(login, 1000);
            assertTrue(login.accessToken(http).isPresent());
            tokenHandler = request -> json("token-response-anonymous.json");
            assertEquals(Kind.LOGIN_REJECTED, kindOf(() -> client.likedSongs(http)));
        }

        assertEquals(SpotifyLogin.State.COOKIE_REJECTED, login.state());
        assertEquals(2, tokenExchanges.get(), "the first login, then one fresh exchange after the 401");
        assertEquals(1, pathfinder.size());
        assertEquals(0, refreshes.get());
    }

    @Test
    @DisplayName("with a real login: a refused token whose secret is then outdated asks for new values once")
    void realLoginSecretOutdated() throws Exception
    {
        handler = request -> json("error-unauthorized.json").setResponseCode(401);
        Files.writeString(dir.resolve("spotifycookie.txt"), "NOT_A_REAL_COOKIE");
        SpotifyLogin login = new SpotifyLogin(dir.resolve("spotifycookie.txt"), values, base, now::get);

        try(HttpInterface http = httpManager.getInterface())
        {
            SpotifyApiClient client = client(login, 1000);
            assertTrue(login.accessToken(http).isPresent());
            tokenHandler = request -> json("token-response-totp-expired.json");
            assertEquals(Kind.LOGIN_REJECTED, kindOf(() -> client.likedSongs(http)));
        }

        assertEquals(SpotifyLogin.State.SECRET_OUTDATED, login.state());
        assertEquals(1, refreshes.get(), "the login asks once; the client adds nothing");
    }

    @Test
    @DisplayName("Liked Songs without a working login are LOGIN_REQUIRED and make no requests")
    void likedSongsNeedLogin() throws Exception
    {
        try(HttpInterface http = httpManager.getInterface())
        {
            assertEquals(Kind.LOGIN_REQUIRED, kindOf(() -> client().likedSongs(http)));
            SpotifyApiClient emptyLogin = client(http2 -> Optional.empty(), 1000);
            assertEquals(Kind.LOGIN_REQUIRED, kindOf(() -> emptyLogin.likedSongs(http)));
        }

        assertEquals(0, pathfinder.size());
        assertEquals(0, embedFetches.get());
    }
}
