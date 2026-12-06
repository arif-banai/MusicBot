/*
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
package com.jagrosh.jmusicbot.unit.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jagrosh.jmusicbot.Bot;
import com.jagrosh.jmusicbot.BotConfig;
import com.jagrosh.jmusicbot.web.WebDashboard;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("WebDashboard")
class WebDashboardTest
{
    private static final ObjectMapper JSON = new ObjectMapper();
    private final HttpClient http = HttpClient.newHttpClient();
    private WebDashboard dashboard;
    private String base;

    private BotConfig config(boolean enabled, String password)
    {
        BotConfig c = mock(BotConfig.class);
        when(c.isWebEnabled()).thenReturn(enabled);
        when(c.getWebHost()).thenReturn("127.0.0.1");
        when(c.getWebPort()).thenReturn(0);
        when(c.getWebPassword()).thenReturn(password);
        when(c.isWebUpdateEnabled()).thenReturn(true);
        when(c.getWebUpdateRepo()).thenReturn("arif-banai/MusicBot");
        return c;
    }

    private Bot bot(BotConfig c)
    {
        Bot b = mock(Bot.class);
        when(b.getConfig()).thenReturn(c);
        when(b.getStartTime()).thenReturn(Instant.now());
        return b;
    }

    @BeforeEach
    void start()
    {
        dashboard = WebDashboard.startIfEnabled(bot(config(true, "s3cret")));
        assertNotNull(dashboard);
        base = "http://127.0.0.1:" + dashboard.getPort();
    }

    @AfterEach
    void stop()
    {
        dashboard.stop();
    }

    private HttpResponse<String> get(String path, String cookie) throws Exception
    {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + path));
        if (cookie != null) b.header("Cookie", cookie);
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(String path, String body, String cookie, boolean csrfHeader, String origin) throws Exception
    {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + path))
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (csrfHeader) b.header("X-Requested-With", "dashboard");
        if (cookie != null) b.header("Cookie", cookie);
        if (origin != null) b.header("Origin", origin);
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private String loginCookie() throws Exception
    {
        HttpResponse<String> r = post("/api/login", "{\"password\":\"s3cret\"}", null, true, null);
        assertEquals(200, r.statusCode());
        String set = r.headers().firstValue("Set-Cookie").orElseThrow();
        assertTrue(set.contains("HttpOnly") && set.contains("SameSite=Strict"));
        return set.split(";")[0];
    }

    @Test
    @DisplayName("is not started when disabled or without a password")
    void notStarted()
    {
        assertNull(WebDashboard.startIfEnabled(bot(config(false, "pw"))));
        assertNull(WebDashboard.startIfEnabled(bot(config(true, "  "))));
    }

    @Test
    @DisplayName("serves the page publicly with a strict CSP, but the API needs a login")
    void pageAndAuth() throws Exception
    {
        HttpResponse<String> page = get("/", null);
        assertEquals(200, page.statusCode());
        assertTrue(page.body().contains("JMusicBot Dashboard"));
        assertTrue(page.headers().firstValue("Content-Security-Policy").orElse("").contains("default-src 'none'"));
        assertEquals(401, get("/api/status", null).statusCode());
        assertEquals(401, get("/api/status", "jmb_session=bogus").statusCode());
    }

    @Test
    @DisplayName("rejects a wrong password and cross-site posts")
    void loginRejections() throws Exception
    {
        assertEquals(401, post("/api/login", "{\"password\":\"nope\"}", null, true, null).statusCode());
        assertEquals(403, post("/api/login", "{\"password\":\"s3cret\"}", null, false, null).statusCode());
        assertEquals(403, post("/api/login", "{\"password\":\"s3cret\"}", null, true, "http://evil.example").statusCode());
    }

    @Test
    @DisplayName("a signed-in session can read status, guilds and logs, and sign out")
    void signedIn() throws Exception
    {
        String cookie = loginCookie();
        JsonNode status = JSON.readTree(get("/api/status", cookie).body());
        assertEquals("STARTING", status.path("jdaStatus").asText());
        assertEquals(0, status.path("guildCount").asInt());
        assertEquals(200, get("/api/guilds", cookie).statusCode());
        assertEquals(200, get("/api/logs?after=0", cookie).statusCode());
        assertEquals(404, get("/api/guilds/123/queue", cookie).statusCode());

        assertEquals(200, post("/api/logout", "{}", cookie, true, null).statusCode());
        assertEquals(401, get("/api/status", cookie).statusCode());
    }

    @Test
    @DisplayName("refuses to self-update when the launcher cannot start a staged jar")
    void updateNeedsLauncher() throws Exception
    {
        String cookie = loginCookie();
        HttpResponse<String> r = post("/api/update/apply", "{}", cookie, true, null);
        assertEquals(409, r.statusCode());
        assertTrue(r.body().contains("JMUSICBOT_UPDATER"));
    }

    @Test
    @DisplayName("locks out after repeated wrong passwords")
    void lockout() throws Exception
    {
        for (int i = 0; i < 5; i++)
            assertEquals(401, post("/api/login", "{\"password\":\"x\"}", null, true, null).statusCode());
        assertEquals(429, post("/api/login", "{\"password\":\"s3cret\"}", null, true, null).statusCode());
    }
}
