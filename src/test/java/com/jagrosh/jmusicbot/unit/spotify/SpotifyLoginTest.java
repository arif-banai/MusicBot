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
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.IThrowableProxy;
import ch.qos.logback.core.read.ListAppender;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyException;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyLogin;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyLogin.State;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyWebValues;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyWebValuesProvider;
import com.sedmelluq.discord.lavaplayer.tools.io.HttpClientTools;
import com.sedmelluq.discord.lavaplayer.tools.io.HttpInterface;
import com.sedmelluq.discord.lavaplayer.tools.io.HttpInterfaceManager;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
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
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Runs {@link SpotifyLogin} against a local server that answers like Spotify's server-time and
 * token endpoints, using the fixtures in {@code src/test/resources/spotify/}. No real cookie is
 * used anywhere.
 *
 * @author Arif Banai (arif-banai)
 */
@DisplayName("SpotifyLogin Tests")
class SpotifyLoginTest
{
    /** Not a real cookie; {@link #neverLogsCookie()} checks it never reaches the log. */
    private static final String COOKIE = "SECRETCOOKIE123";

    private static final String TOKEN = "TEST_ACCESS_TOKEN";

    /** {@code accessTokenExpirationTimestampMs} in every token fixture. */
    private static final long EXPIRY = 1_796_265_983_564L;

    /** {@code serverTime} in {@code server-time.json}. */
    private static final long SERVER_TIME = 1_796_262_699L;

    /** The TOTP secret for version 61, as {@code web-values.json} lists it today. */
    private static final String SECRET_V61 = ",7/*F(\"rLJ2oxaKL^f+E1xvP@N";

    /** The TOTP secret for version 60; it contains one backslash. */
    private static final String SECRET_V60 = "OmE{ZA.J^\":0FG\\Uz?[@WW";

    @TempDir
    Path dir;

    private final AtomicLong now = new AtomicLong(1_796_262_700_123L);
    private final AtomicInteger refreshes = new AtomicInteger();
    private final AtomicInteger serverTimeFetches = new AtomicInteger();
    private final List<RecordedRequest> tokenRequests = Collections.synchronizedList(new ArrayList<>());

    /** Answers a token request; tests swap it to simulate Spotify's replies. */
    private volatile Function<RecordedRequest, MockResponse> tokenHandler = request -> json("token-response.json");

    private MockWebServer server;
    private HttpInterfaceManager httpManager;
    private SpotifyWebValuesProvider values;
    private String base;
    private Path cookieFile;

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
                if(path.startsWith("/api/server-time"))
                {
                    serverTimeFetches.incrementAndGet();
                    return json("server-time.json");
                }
                if(path.startsWith("/api/token"))
                {
                    tokenRequests.add(request);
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
        cookieFile = dir.resolve("spotifycookie.txt");
    }

    @AfterEach
    void tearDown() throws Exception
    {
        httpManager.close();
        server.shutdown();
    }

    private SpotifyLogin login()
    {
        return new SpotifyLogin(cookieFile, values, base, now::get);
    }

    private void writeCookie(String content) throws Exception
    {
        Files.writeString(cookieFile, content, StandardCharsets.UTF_8);
    }

    private static String text(String name)
    {
        try(InputStream in = SpotifyLoginTest.class.getResourceAsStream("/spotify/" + name))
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

    private static MockResponse anonymousToken()
    {
        return json("token-response-anonymous.json");
    }

    // ---- TOTP ----

    @Test
    @DisplayName("totp matches the reference library's codes (README vector)")
    void totpMatchesReference()
    {
        assertEquals("371599", SpotifyLogin.totp(SECRET_V61, 1_700_000_000L));
        assertEquals("947302", SpotifyLogin.totp(SECRET_V61, 1_700_000_030L));
        assertEquals("834657", SpotifyLogin.totp(SECRET_V60, 1_700_000_000L), "single-backslash secret");
    }

    // ---- off and missing cookie ----

    @Test
    @DisplayName("a disabled login is OFF and never touches the file or the network")
    void disabledIsOff() throws Exception
    {
        writeCookie(COOKIE);
        SpotifyLogin login = SpotifyLogin.disabled();

        try(HttpInterface http = httpManager.getInterface())
        {
            assertEquals(State.OFF, login.state());
            assertEquals(Optional.empty(), login.accessToken(http));
            assertEquals(State.OFF, login.tryCookie(http, "ANOTHERCOOKIE"));
        }

        assertEquals(State.OFF, login.state());
        assertEquals(0, tokenRequests.size());
        assertEquals(0, serverTimeFetches.get());
        assertEquals(COOKIE, Files.readString(cookieFile), "file untouched");
    }

    @Test
    @DisplayName("a missing cookie file is NO_COOKIE and makes no requests")
    void missingFileIsNoCookie() throws Exception
    {
        SpotifyLogin login = login();
        assertEquals(State.NO_COOKIE, login.state());

        try(HttpInterface http = httpManager.getInterface())
        {
            assertEquals(Optional.empty(), login.accessToken(http));
        }

        assertEquals(State.NO_COOKIE, login.state());
        assertEquals(0, tokenRequests.size());
        assertEquals(0, serverTimeFetches.get());
    }

    @Test
    @DisplayName("a blank cookie file is NO_COOKIE too")
    void blankFileIsNoCookie() throws Exception
    {
        writeCookie("  \r\n");
        SpotifyLogin login = login();

        try(HttpInterface http = httpManager.getInterface())
        {
            assertEquals(Optional.empty(), login.accessToken(http));
        }

        assertEquals(State.NO_COOKIE, login.state());
        assertEquals(0, tokenRequests.size());
    }

    // ---- a good exchange ----

    @Test
    @DisplayName("a good exchange returns the token and sends the cookie with both TOTP codes")
    void goodExchange() throws Exception
    {
        writeCookie(COOKIE + "\r\n");
        SpotifyLogin login = login();

        Optional<String> token;
        try(HttpInterface http = httpManager.getInterface())
        {
            token = login.accessToken(http);
        }

        assertEquals(Optional.of(TOKEN), token);
        assertEquals(State.OK, login.state());
        assertEquals(1, tokenRequests.size());

        RecordedRequest request = tokenRequests.get(0);
        assertEquals(List.of("sp_dc=" + COOKIE), request.getHeaders().values("Cookie"), "trimmed, sent once");
        assertEquals("61", request.getRequestUrl().queryParameter("totpVer"));
        assertEquals("init", request.getRequestUrl().queryParameter("reason"));
        assertEquals("web-player", request.getRequestUrl().queryParameter("productType"));
        assertEquals(SpotifyLogin.totp(SECRET_V61, now.get() / 1000), request.getRequestUrl().queryParameter("totp"));
        assertEquals(SpotifyLogin.totp(SECRET_V61, SERVER_TIME), request.getRequestUrl().queryParameter("totpServer"));
    }

    @Test
    @DisplayName("cookies Spotify sets on other responses are not sent with the exchange")
    void ignoresSpotifySetCookies() throws Exception
    {
        server.setDispatcher(new Dispatcher()
        {
            @Override
            public MockResponse dispatch(RecordedRequest request)
            {
                if(request.getPath().startsWith("/api/server-time"))
                    return json("server-time.json").addHeader("Set-Cookie", "sp_t=TRACKER; Path=/");
                if(request.getPath().startsWith("/api/token"))
                {
                    tokenRequests.add(request);
                    return json("token-response.json").addHeader("Set-Cookie", "sp_landing=LANDING; Path=/");
                }
                return new MockResponse().setResponseCode(404);
            }
        });
        writeCookie(COOKIE);
        SpotifyLogin login = login();

        try(HttpInterface http = httpManager.getInterface())
        {
            login.accessToken(http);
            login.invalidate(TOKEN);
            login.accessToken(http);
        }

        assertEquals(2, tokenRequests.size());
        for(RecordedRequest request : tokenRequests)
            assertEquals(List.of("sp_dc=" + COOKIE), request.getHeaders().values("Cookie"));
    }

    @Test
    @DisplayName("a 403 is not blamed on the cookie")
    void forbiddenIsTransient() throws Exception
    {
        tokenHandler = request -> new MockResponse().setResponseCode(403);
        writeCookie(COOKIE);
        SpotifyLogin login = login();

        try(HttpInterface http = httpManager.getInterface())
        {
            assertEquals(Optional.empty(), login.accessToken(http));
        }

        assertEquals(State.OK, login.state());
    }

    @Test
    @DisplayName("a cached token is reused without another request")
    void tokenCached() throws Exception
    {
        writeCookie(COOKIE);
        SpotifyLogin login = login();

        try(HttpInterface http = httpManager.getInterface())
        {
            assertEquals(Optional.of(TOKEN), login.accessToken(http));
            now.set(EXPIRY - 60_001L);
            assertEquals(Optional.of(TOKEN), login.accessToken(http));
        }

        assertEquals(1, tokenRequests.size());
    }

    @Test
    @DisplayName("the token is refreshed 60 s before it expires")
    void refreshesBeforeExpiry() throws Exception
    {
        writeCookie(COOKIE);
        SpotifyLogin login = login();

        try(HttpInterface http = httpManager.getInterface())
        {
            assertEquals(Optional.of(TOKEN), login.accessToken(http));
            now.set(EXPIRY - 60_000L);
            assertEquals(Optional.of(TOKEN), login.accessToken(http));
        }

        assertEquals(2, tokenRequests.size());
        assertEquals(State.OK, login.state());
    }

    @Test
    @DisplayName("invalidate drops the cached token, but only if it is still the cached one")
    void invalidateDropsCachedToken() throws Exception
    {
        writeCookie(COOKIE);
        SpotifyLogin login = login();

        try(HttpInterface http = httpManager.getInterface())
        {
            login.accessToken(http);
            login.invalidate("SOME_OTHER_TOKEN");
            login.accessToken(http);
            assertEquals(1, tokenRequests.size(), "a stale token's invalidate changes nothing");

            login.invalidate(TOKEN);
            assertEquals(Optional.of(TOKEN), login.accessToken(http));
        }

        assertEquals(2, tokenRequests.size());
    }

    @Test
    @DisplayName("a totpVerExpired warning still logs in")
    void totpWarningIsOk() throws Exception
    {
        tokenHandler = request -> new MockResponse()
                .setBody(text("token-response-totp-warning.json").replace("\"isAnonymous\": true", "\"isAnonymous\": false"));
        writeCookie(COOKIE);
        SpotifyLogin login = login();

        try(HttpInterface http = httpManager.getInterface())
        {
            assertEquals(Optional.of(TOKEN), login.accessToken(http));
        }

        assertEquals(State.OK, login.state());
        assertEquals(0, refreshes.get());
    }

    // ---- rejections ----

    @Test
    @DisplayName("a 401 marks the cookie rejected, calls the listener once and stops retrying")
    void unauthorizedIsCookieRejected() throws Exception
    {
        tokenHandler = request -> json("error-unauthorized.json").setResponseCode(401);
        writeCookie(COOKIE);
        SpotifyLogin login = login();
        List<State> changes = Collections.synchronizedList(new ArrayList<>());
        login.setStateListener(changes::add);

        try(HttpInterface http = httpManager.getInterface())
        {
            assertEquals(Optional.empty(), login.accessToken(http));
            assertEquals(Optional.empty(), login.accessToken(http));
        }

        assertEquals(State.COOKIE_REJECTED, login.state());
        assertEquals(List.of(State.COOKIE_REJECTED), changes);
        assertEquals(1, tokenRequests.size(), "the same rejected cookie is not sent again");
        assertEquals(0, refreshes.get(), "a rejected cookie is not a values problem");
    }

    @Test
    @DisplayName("an anonymous token in reply to a cookie means the cookie was rejected")
    void anonymousReplyIsCookieRejected() throws Exception
    {
        tokenHandler = request -> anonymousToken();
        writeCookie(COOKIE);
        SpotifyLogin login = login();
        List<State> changes = Collections.synchronizedList(new ArrayList<>());
        login.setStateListener(changes::add);

        try(HttpInterface http = httpManager.getInterface())
        {
            assertEquals(Optional.empty(), login.accessToken(http));
        }

        assertEquals(State.COOKIE_REJECTED, login.state());
        assertEquals(List.of(State.COOKIE_REJECTED), changes);
    }

    @Test
    @DisplayName("a totpVerExpired error is SECRET_OUTDATED (checked before isAnonymous) and asks for new values once")
    void totpExpiredIsSecretOutdated() throws Exception
    {
        tokenHandler = request -> json("token-response-totp-expired.json");
        writeCookie(COOKIE);
        SpotifyLogin login = login();
        List<State> changes = Collections.synchronizedList(new ArrayList<>());
        login.setStateListener(changes::add);

        try(HttpInterface http = httpManager.getInterface())
        {
            assertEquals(Optional.empty(), login.accessToken(http));
            assertEquals(Optional.empty(), login.accessToken(http));
        }

        assertEquals(State.SECRET_OUTDATED, login.state());
        assertEquals(List.of(State.SECRET_OUTDATED), changes);
        assertEquals(1, refreshes.get());
        assertEquals(1, tokenRequests.size(), "the same outdated secret is not tried again");
    }

    @Test
    @DisplayName("a bare 400 (refused code) is retried once in the next TOTP window, then refreshes values and stays transient")
    void refusedCodeRetriesNextWindow() throws Exception
    {
        tokenHandler = request -> json("token-response-bad-totp.json").setResponseCode(400);
        writeCookie(COOKIE);
        SpotifyLogin login = login();
        List<State> changes = Collections.synchronizedList(new ArrayList<>());
        login.setStateListener(changes::add);
        long windowStart = Math.floorDiv(now.get(), 30_000L) * 30_000L;

        List<ILoggingEvent> events = captureLogs(() ->
        {
            try(HttpInterface http = httpManager.getInterface())
            {
                assertEquals(Optional.empty(), login.accessToken(http));
                assertEquals(0, refreshes.get(), "one refused code is not yet a values problem");
                now.set(windowStart + 29_999L);
                assertEquals(Optional.empty(), login.accessToken(http));
                assertEquals(1, tokenRequests.size(), "no retry within the same window");

                now.set(windowStart + 30_000L);
                assertEquals(Optional.empty(), login.accessToken(http));
                assertEquals(2, tokenRequests.size(), "one retry in the next window");
                assertEquals(2, serverTimeFetches.get(), "with a fresh server time");
                assertEquals(1, refreshes.get(), "a second refusal asks for new values");

                now.addAndGet(29_999L);
                assertEquals(Optional.empty(), login.accessToken(http));
                assertEquals(2, tokenRequests.size(), "then transient: nothing for 30 s");

                now.addAndGet(1L);
                assertEquals(Optional.empty(), login.accessToken(http));
                assertEquals(3, tokenRequests.size());
                assertEquals(1, refreshes.get(), "values are asked for once per streak");

                tokenHandler = request -> json("token-response.json");
                now.addAndGet(30_000L);
                assertEquals(Optional.of(TOKEN), login.accessToken(http));
            }
        });

        assertEquals(State.OK, login.state());
        assertEquals(List.of(), changes, "a refused code never leaves OK");
        List<String> warnings = events.stream().filter(e -> e.getLevel() == Level.WARN).map(ILoggingEvent::getFormattedMessage).toList();
        assertEquals(1, warnings.size(), warnings.toString());
        assertTrue(warnings.get(0).contains("clock"), warnings.get(0));
    }

    @Test
    @DisplayName("a 400 whose body says totpVerExpired error is SECRET_OUTDATED, and its warning does not blame the clock")
    void expiredVersion400IsSecretOutdated() throws Exception
    {
        tokenHandler = request -> new MockResponse().setResponseCode(400)
                .setBody("{\"error\":{\"code\":400,\"message\":\"Unauthorized request\"},\"totpVerExpired\":\"error\"}");
        writeCookie(COOKIE);
        SpotifyLogin login = login();

        List<ILoggingEvent> events = captureLogs(() ->
        {
            try(HttpInterface http = httpManager.getInterface())
            {
                assertEquals(Optional.empty(), login.accessToken(http));
            }
        });

        assertEquals(State.SECRET_OUTDATED, login.state());
        assertTrue(login.isRejected());
        assertEquals(1, refreshes.get());
        List<String> warnings = events.stream().filter(e -> e.getLevel() == Level.WARN).map(ILoggingEvent::getFormattedMessage).toList();
        assertEquals(1, warnings.size(), warnings.toString());
        assertFalse(warnings.get(0).contains("clock"), warnings.get(0));
    }

    @Test
    @DisplayName("new values with the same TOTP version but different secret bytes let an outdated login try again")
    void sameVersionNewSecretRetries() throws Exception
    {
        tokenHandler = request -> json("token-response-totp-expired.json");
        writeCookie(COOKIE);
        SpotifyLogin login = login();

        try(HttpInterface http = httpManager.getInterface())
        {
            assertEquals(Optional.empty(), login.accessToken(http));
            assertEquals(State.SECRET_OUTDATED, login.state());

            SpotifyWebValues old = values.current();
            List<SpotifyWebValues.TotpSecret> secrets = new ArrayList<>(old.totp());
            secrets.set(0, new SpotifyWebValues.TotpSecret(61, "FIXEDSECRETBYTES"));
            assertTrue(values.offer(new SpotifyWebValues(old.version() + 1, old.operations(), secrets)));
            tokenHandler = request -> json("token-response.json");

            assertEquals(Optional.of(TOKEN), login.accessToken(http));
        }

        assertEquals(State.OK, login.state());
        assertEquals(2, tokenRequests.size());
        assertEquals(SpotifyLogin.totp("FIXEDSECRETBYTES", now.get() / 1000),
                tokenRequests.get(1).getRequestUrl().queryParameter("totp"));
    }

    @Test
    @DisplayName("isRejected is true only when Spotify refused the cookie or the secret")
    void isRejectedFollowsState() throws Exception
    {
        SpotifyLogin login = login();
        assertFalse(login.isRejected(), "NO_COOKIE");
        assertFalse(SpotifyLogin.disabled().isRejected(), "OFF");

        tokenHandler = request -> anonymousToken();
        writeCookie(COOKIE);
        try(HttpInterface http = httpManager.getInterface())
        {
            login.accessToken(http);
        }
        assertEquals(State.COOKIE_REJECTED, login.state());
        assertTrue(login.isRejected());
    }

    @Test
    @DisplayName("newer values let an outdated login try again")
    void newerValuesRetrySecretOutdated() throws Exception
    {
        tokenHandler = request -> json("token-response-totp-expired.json");
        writeCookie(COOKIE);
        SpotifyLogin login = login();

        try(HttpInterface http = httpManager.getInterface())
        {
            assertEquals(Optional.empty(), login.accessToken(http));

            SpotifyWebValues old = values.current();
            List<SpotifyWebValues.TotpSecret> secrets = new ArrayList<>(old.totp());
            secrets.add(0, new SpotifyWebValues.TotpSecret(62, "NEWSECRET"));
            assertTrue(values.offer(new SpotifyWebValues(old.version() + 1, old.operations(), secrets)));
            tokenHandler = request -> json("token-response.json");

            assertEquals(Optional.of(TOKEN), login.accessToken(http));
        }

        assertEquals(State.OK, login.state());
        assertEquals(2, tokenRequests.size());
        assertEquals("62", tokenRequests.get(1).getRequestUrl().queryParameter("totpVer"));
    }

    @Test
    @DisplayName("a server error is not a rejection: empty, state unchanged, retried next time")
    void serverErrorIsTransient() throws Exception
    {
        tokenHandler = request -> new MockResponse().setResponseCode(503);
        writeCookie(COOKIE);
        SpotifyLogin login = login();
        List<State> changes = Collections.synchronizedList(new ArrayList<>());
        login.setStateListener(changes::add);

        try(HttpInterface http = httpManager.getInterface())
        {
            assertEquals(Optional.empty(), login.accessToken(http));
            tokenHandler = request -> json("token-response.json");
            now.addAndGet(29_999L);
            assertEquals(Optional.empty(), login.accessToken(http), "no new attempt for 30 s");
            assertEquals(1, tokenRequests.size());
            now.addAndGet(1L);
            assertEquals(Optional.of(TOKEN), login.accessToken(http));
        }

        assertEquals(State.OK, login.state());
        assertEquals(List.of(), changes);
        assertEquals(2, tokenRequests.size());
    }

    @Test
    @DisplayName("tryCookie is not held back by a recent transient failure")
    void tryCookieIgnoresTransientBackoff() throws Exception
    {
        tokenHandler = request -> new MockResponse().setResponseCode(503);
        writeCookie("OLDCOOKIE");
        SpotifyLogin login = login();

        try(HttpInterface http = httpManager.getInterface())
        {
            assertEquals(Optional.empty(), login.accessToken(http));
            tokenHandler = request -> json("token-response.json");
            assertEquals(State.OK, login.tryCookie(http, COOKIE));
            assertEquals(Optional.of(TOKEN), login.accessToken(http));
        }

        assertEquals(2, tokenRequests.size());
    }

    @Test
    @DisplayName("a refresh that fails transiently keeps using the cached token until it really expires")
    void keepsValidTokenWhenRefreshFails() throws Exception
    {
        writeCookie(COOKIE);
        SpotifyLogin login = login();

        try(HttpInterface http = httpManager.getInterface())
        {
            assertEquals(Optional.of(TOKEN), login.accessToken(http));

            tokenHandler = request -> new MockResponse().setResponseCode(503);
            now.set(EXPIRY - 30_000L);
            assertEquals(Optional.of(TOKEN), login.accessToken(http), "refresh failed; old token still valid");
            assertEquals(Optional.of(TOKEN), login.accessToken(http), "backing off; old token still valid");
            assertEquals(2, tokenRequests.size(), "one failed refresh, then no request while backing off");

            now.set(EXPIRY);
            assertEquals(Optional.empty(), login.accessToken(http), "expired and the refresh fails again");
        }

        assertEquals(3, tokenRequests.size());
        assertEquals(State.OK, login.state());
    }

    @Test
    @DisplayName("deleting the cookie file logs out at once: the cached token is dropped and the state is NO_COOKIE")
    void deletingCookieFileDropsCachedToken() throws Exception
    {
        writeCookie(COOKIE);
        SpotifyLogin login = login();
        List<State> changes = new ArrayList<>();
        login.setStateListener(changes::add);

        try(HttpInterface http = httpManager.getInterface())
        {
            assertEquals(Optional.of(TOKEN), login.accessToken(http));

            Files.delete(cookieFile);
            assertEquals(Optional.empty(), login.accessToken(http), "the cached token is not handed out any more");
            assertEquals(State.NO_COOKIE, login.state());

            writeCookie(COOKIE);
            assertEquals(Optional.of(TOKEN), login.accessToken(http), "a new file logs in again");
        }

        assertEquals(List.of(State.NO_COOKIE, State.OK), changes);
        assertEquals(2, tokenRequests.size());
    }

    @Test
    @DisplayName("deleting the cookie file while backing off from a failed refresh also logs out at once")
    void deletingCookieFileDuringBackoffDropsCachedToken() throws Exception
    {
        writeCookie(COOKIE);
        SpotifyLogin login = login();

        try(HttpInterface http = httpManager.getInterface())
        {
            assertEquals(Optional.of(TOKEN), login.accessToken(http));
            tokenHandler = request -> new MockResponse().setResponseCode(503);
            now.set(EXPIRY - 30_000L);
            assertEquals(Optional.of(TOKEN), login.accessToken(http), "refresh failed; old token still valid");

            Files.delete(cookieFile);
            assertEquals(Optional.empty(), login.accessToken(http));
        }

        assertEquals(State.NO_COOKIE, login.state());
    }

    @Test
    @DisplayName("tryCookie with an expired secret returns SECRET_OUTDATED, asks for new values once and saves nothing")
    void tryCookieSecretOutdated() throws Exception
    {
        tokenHandler = request -> json("token-response-totp-expired.json");
        SpotifyLogin login = login();
        List<State> changes = Collections.synchronizedList(new ArrayList<>());
        login.setStateListener(changes::add);

        try(HttpInterface http = httpManager.getInterface())
        {
            assertEquals(State.SECRET_OUTDATED, login.tryCookie(http, COOKIE));
        }

        assertEquals(1, refreshes.get());
        assertFalse(Files.exists(cookieFile));
        assertEquals(State.NO_COOKIE, login.state(), "the saved login is unchanged");
        assertEquals(List.of(), changes);
    }

    @Test
    @DisplayName("tryCookie reports a refused code as CHANGED, mentions the clock and saves nothing")
    void tryCookieRefusedCode() throws Exception
    {
        tokenHandler = request -> json("token-response-bad-totp.json").setResponseCode(400);
        SpotifyLogin login = login();

        try(HttpInterface http = httpManager.getInterface())
        {
            SpotifyException e = assertThrows(SpotifyException.class, () -> login.tryCookie(http, COOKIE));
            assertEquals(SpotifyException.Kind.CHANGED, e.kind());
            assertTrue(e.getMessage().contains("clock"), e.getMessage());
        }

        assertFalse(Files.exists(cookieFile));
        assertEquals(State.NO_COOKIE, login.state());
    }

    @Test
    @DisplayName("the cookie does not follow a redirect to another host")
    void cookieDoesNotFollowRedirect() throws Exception
    {
        MockWebServer other = new MockWebServer();
        List<RecordedRequest> redirected = Collections.synchronizedList(new ArrayList<>());
        other.setDispatcher(new Dispatcher()
        {
            @Override
            public MockResponse dispatch(RecordedRequest request)
            {
                redirected.add(request);
                return json("token-response.json");
            }
        });
        other.start();
        try
        {
            // Same machine, different host name: cookies ignore ports, so the host must differ.
            String host = server.url("/").host().equals("127.0.0.1") ? "localhost" : "127.0.0.1";
            String target = "http://" + host + ":" + other.getPort() + "/api/token";
            tokenHandler = request -> new MockResponse().setResponseCode(302).setHeader("Location", target);
            writeCookie(COOKIE);
            SpotifyLogin login = login();

            try(HttpInterface http = httpManager.getInterface())
            {
                login.accessToken(http);
            }

            assertEquals(List.of("sp_dc=" + COOKIE), tokenRequests.get(0).getHeaders().values("Cookie"));
            assertEquals(1, redirected.size(), "the redirect was followed");
            assertNull(redirected.get(0).getHeader("Cookie"), "no cookie at the other host");
        }
        finally
        {
            other.shutdown();
        }
    }

    @Test
    @DisplayName("without the server time the exchange sends totpServer=unavailable")
    void serverTimeUnavailable() throws Exception
    {
        server.setDispatcher(new Dispatcher()
        {
            @Override
            public MockResponse dispatch(RecordedRequest request)
            {
                if(request.getPath().startsWith("/api/token"))
                {
                    tokenRequests.add(request);
                    return json("token-response.json");
                }
                return new MockResponse().setResponseCode(500);
            }
        });
        writeCookie(COOKIE);
        SpotifyLogin login = login();

        try(HttpInterface http = httpManager.getInterface())
        {
            assertEquals(Optional.of(TOKEN), login.accessToken(http));
        }

        assertEquals("unavailable", tokenRequests.get(0).getRequestUrl().queryParameter("totpServer"));
    }

    // ---- tryCookie ----

    @Test
    @DisplayName("tryCookie with a rejected cookie leaves no file")
    void tryCookieRejectedLeavesNoFile() throws Exception
    {
        tokenHandler = request -> anonymousToken();
        SpotifyLogin login = login();

        try(HttpInterface http = httpManager.getInterface())
        {
            assertEquals(State.COOKIE_REJECTED, login.tryCookie(http, COOKIE));
        }

        assertFalse(Files.exists(cookieFile));
        assertEquals(State.NO_COOKIE, login.state(), "the saved login is unchanged");
        try(var files = Files.list(dir))
        {
            assertEquals(0, files.count(), "no temp file left behind either");
        }
    }

    @Test
    @DisplayName("tryCookie with a good cookie writes exactly the value and logs in")
    void tryCookieGoodWritesValue() throws Exception
    {
        SpotifyLogin login = login();
        List<State> changes = Collections.synchronizedList(new ArrayList<>());
        login.setStateListener(changes::add);

        try(HttpInterface http = httpManager.getInterface())
        {
            assertEquals(State.OK, login.tryCookie(http, "  " + COOKIE + "\n"));
            assertEquals(Optional.of(TOKEN), login.accessToken(http), "the exchanged token is cached");
        }

        assertEquals(COOKIE, Files.readString(cookieFile, StandardCharsets.UTF_8));
        assertEquals(State.OK, login.state());
        assertEquals(List.of(State.OK), changes);
        assertEquals(1, tokenRequests.size());
    }

    @Test
    @DisplayName("tryCookie replaces a rejected cookie and recovers the login")
    void tryCookieRecoversRejectedLogin() throws Exception
    {
        tokenHandler = request -> anonymousToken();
        writeCookie("OLDCOOKIE");
        SpotifyLogin login = login();

        try(HttpInterface http = httpManager.getInterface())
        {
            assertEquals(Optional.empty(), login.accessToken(http));
            assertEquals(State.COOKIE_REJECTED, login.state());

            tokenHandler = request -> json("token-response.json");
            assertEquals(State.OK, login.tryCookie(http, COOKIE));
        }

        assertEquals(COOKIE, Files.readString(cookieFile));
        assertEquals(State.OK, login.state());
    }

    @Test
    @DisplayName("a failed tryCookie does not disturb a working login")
    void tryCookieFailureKeepsWorkingLogin() throws Exception
    {
        writeCookie("GOODCOOKIE");
        SpotifyLogin login = login();

        try(HttpInterface http = httpManager.getInterface())
        {
            assertEquals(Optional.of(TOKEN), login.accessToken(http));
            tokenHandler = request -> anonymousToken();
            assertEquals(State.COOKIE_REJECTED, login.tryCookie(http, COOKIE));
            assertEquals(Optional.of(TOKEN), login.accessToken(http));
        }

        assertEquals("GOODCOOKIE", Files.readString(cookieFile));
        assertEquals(State.OK, login.state());
    }

    @Test
    @DisplayName("tryCookie refuses a value that cannot be a cookie, without a request")
    void tryCookieRefusesMalformedValue() throws Exception
    {
        SpotifyLogin login = login();

        try(HttpInterface http = httpManager.getInterface())
        {
            assertEquals(State.COOKIE_REJECTED, login.tryCookie(http, "abc\r\nX-Injected: 1"));
            assertEquals(State.COOKIE_REJECTED, login.tryCookie(http, "a;b"));
            assertEquals(State.COOKIE_REJECTED, login.tryCookie(http, "   "));
        }

        assertEquals(0, tokenRequests.size());
        assertFalse(Files.exists(cookieFile));
    }

    @Test
    @DisplayName("tryCookie accepts a pasted 'sp_dc=' prefix and saves only the value")
    void tryCookieStripsPrefix() throws Exception
    {
        SpotifyLogin login = login();

        try(HttpInterface http = httpManager.getInterface())
        {
            assertEquals(State.OK, login.tryCookie(http, "sp_dc=" + COOKIE));
        }

        assertEquals(List.of("sp_dc=" + COOKIE), tokenRequests.get(0).getHeaders().values("Cookie"));
        assertEquals(COOKIE, Files.readString(cookieFile));
    }

    @Test
    @DisplayName("tryCookie reports a network failure as an exception and saves nothing")
    void tryCookieNetworkFailure() throws Exception
    {
        tokenHandler = request -> new MockResponse().setResponseCode(503);
        SpotifyLogin login = login();

        try(HttpInterface http = httpManager.getInterface())
        {
            SpotifyException e = assertThrows(SpotifyException.class, () -> login.tryCookie(http, COOKIE));
            assertEquals(SpotifyException.Kind.NETWORK, e.kind());
            assertFalse(e.getMessage().contains(COOKIE));
        }

        assertFalse(Files.exists(cookieFile));
        assertEquals(State.NO_COOKIE, login.state());
    }

    @Test
    @DisplayName("the saved cookie file is owner-only where POSIX permissions exist")
    void cookieFileIsOwnerOnly() throws Exception
    {
        assumeTrue(dir.getFileSystem().supportedFileAttributeViews().contains("posix"), "no POSIX permissions here");
        SpotifyLogin login = login();

        try(HttpInterface http = httpManager.getInterface())
        {
            assertEquals(State.OK, login.tryCookie(http, COOKIE));
        }

        Set<PosixFilePermission> permissions = Files.getPosixFilePermissions(cookieFile);
        assertEquals(PosixFilePermissions.fromString("rw-------"), permissions);
    }

    // ---- logging ----

    @Test
    @DisplayName("neither the cookie nor the token ever reaches the log")
    void neverLogsCookie() throws Exception
    {
        ch.qos.logback.classic.Logger logger = (ch.qos.logback.classic.Logger) LoggerFactory.getLogger(SpotifyLogin.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        Level previous = logger.getLevel();
        logger.setLevel(Level.TRACE);
        logger.addAppender(appender);
        try(HttpInterface http = httpManager.getInterface())
        {
            // good file login, cached, invalidated, refreshed
            writeCookie(COOKIE);
            SpotifyLogin login = login();
            login.accessToken(http);
            login.invalidate(TOKEN);
            login.accessToken(http);
            now.set(EXPIRY);
            login.accessToken(http);

            // rejected, outdated, bad code, server error, unreachable
            for(Function<RecordedRequest, MockResponse> reply : List.<Function<RecordedRequest, MockResponse>>of(
                    request -> json("error-unauthorized.json").setResponseCode(401),
                    request -> anonymousToken(),
                    request -> json("token-response-totp-expired.json"),
                    request -> json("token-response-bad-totp.json").setResponseCode(400),
                    request -> new MockResponse().setResponseCode(503),
                    request -> new MockResponse().setBody("not json")))
            {
                tokenHandler = reply;
                login().accessToken(http);
                try
                {
                    login().tryCookie(http, COOKIE);
                }
                catch(SpotifyException e)
                {
                    assertFalse(e.getMessage().contains(COOKIE));
                }
            }

            // malformed file, then a good tryCookie, then Spotify unreachable
            writeCookie(COOKIE + ";bad");
            login().accessToken(http);
            tokenHandler = request -> json("token-response.json");
            login().tryCookie(http, COOKIE);
            SpotifyLogin offline = new SpotifyLogin(cookieFile, values, "http://127.0.0.1:1", now::get);
            offline.accessToken(http);
            assertThrows(SpotifyException.class, () -> offline.tryCookie(http, COOKIE));
        }
        finally
        {
            logger.detachAppender(appender);
            logger.setLevel(previous);
        }

        assertFalse(appender.list.isEmpty(), "the paths above should log something");
        for(ILoggingEvent event : appender.list)
        {
            assertSecretFree(event.getFormattedMessage());
            assertSecretFree(event.getMessage());
            if(event.getArgumentArray() != null)
            {
                for(Object argument : event.getArgumentArray())
                    assertSecretFree(String.valueOf(argument));
            }
            for(IThrowableProxy t = event.getThrowableProxy(); t != null; t = t.getCause())
                assertSecretFree(t.getMessage());
        }
    }

    @FunctionalInterface
    private interface ThrowingRunnable
    {
        void run() throws Exception;
    }

    /**
     * @return every event {@link SpotifyLogin} logged at DEBUG or above while {@code action} ran
     */
    private static List<ILoggingEvent> captureLogs(ThrowingRunnable action) throws Exception
    {
        ch.qos.logback.classic.Logger logger = (ch.qos.logback.classic.Logger) LoggerFactory.getLogger(SpotifyLogin.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        Level previous = logger.getLevel();
        logger.setLevel(Level.DEBUG);
        logger.addAppender(appender);
        try
        {
            action.run();
        }
        finally
        {
            logger.detachAppender(appender);
            logger.setLevel(previous);
        }
        return List.copyOf(appender.list);
    }

    private static void assertSecretFree(String text)
    {
        if(text == null)
            return;
        assertFalse(text.contains(COOKIE), "cookie in log: " + text.replace(COOKIE, "<cookie>"));
        assertFalse(text.contains(TOKEN), "token in log");
    }
}
