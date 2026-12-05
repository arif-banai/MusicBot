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

import com.jagrosh.jmusicbot.Bot;
import com.jagrosh.jmusicbot.BotConfig;
import com.jagrosh.jmusicbot.audio.PlayerManager;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyApiClient;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyLogin;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyMatchResolver;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyMatchStore;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyService;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyWebValues;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyWebValuesProvider;
import com.sedmelluq.discord.lavaplayer.player.AudioPlayerManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * Tests {@link SpotifyService}: how {@code create} builds the login, the saved picks and the
 * resolver, what {@code isLoginWorking} reports, and what {@code shutdown} stops.
 *
 * @author Arif Banai (arif-banai)
 */
@DisplayName("SpotifyService Tests")
class SpotifyServiceTest
{
    /** Apache HttpClient's logger for a rejected Set-Cookie, which can print part of its value. */
    private static final java.util.logging.Logger APACHE_COOKIE_LOG =
            java.util.logging.Logger.getLogger("org.apache.http.client.protocol.ResponseProcessCookies");

    private Bot bot;
    private BotConfig config;

    @BeforeEach
    void setUp()
    {
        bot = mock(Bot.class);
        config = mock(BotConfig.class);
        when(bot.getConfig()).thenReturn(config);
        when(config.getSpotifyMaxTracks()).thenReturn(1000);
        when(bot.getPlayerManager()).thenReturn(mock(PlayerManager.class));
    }

    @AfterEach
    void resetApacheCookieLog()
    {
        APACHE_COOKIE_LOG.setLevel(null);
    }

    private SpotifyService create(Path dir, Path cookie)
    {
        return SpotifyService.create(config, dir.resolve("spotify-values.json"), cookie,
                dir.resolve("spotify-matches.json"), mock(AudioPlayerManager.class));
    }

    @Test
    @DisplayName("create with login off builds a disabled login, even with a cookie file present")
    void createLoginOff(@TempDir Path dir) throws Exception
    {
        when(config.isSpotifyLoginEnabled()).thenReturn(false);
        Path cookie = dir.resolve("spotifycookie.txt");
        Files.writeString(cookie, "cookie-value");

        SpotifyService service = create(dir, cookie);

        assertEquals(SpotifyLogin.State.OFF, service.login().state());
        assertFalse(service.isLoginWorking());
        assertNotNull(service.values());
        assertNotNull(service.client());
    }

    @Test
    @DisplayName("create with login on and no cookie file: NO_COOKIE")
    void createLoginOnNoCookie(@TempDir Path dir)
    {
        when(config.isSpotifyLoginEnabled()).thenReturn(true);

        SpotifyService service = create(dir, dir.resolve("spotifycookie.txt"));

        assertEquals(SpotifyLogin.State.NO_COOKIE, service.login().state());
        assertFalse(service.isLoginWorking());
    }

    @Test
    @DisplayName("create with login on and a cookie file: OK, and working")
    void createLoginOnWithCookie(@TempDir Path dir) throws Exception
    {
        when(config.isSpotifyLoginEnabled()).thenReturn(true);
        Path cookie = dir.resolve("spotifycookie.txt");
        Files.writeString(cookie, "cookie-value");

        SpotifyService service = create(dir, cookie);

        assertEquals(SpotifyLogin.State.OK, service.login().state());
        assertTrue(service.isLoginWorking());
    }

    @Test
    @DisplayName("create(bot) reads the bot's config")
    void createFromBot()
    {
        when(config.isSpotifyLoginEnabled()).thenReturn(false);

        assertEquals(SpotifyLogin.State.OFF, SpotifyService.create(bot).login().state());
        verify(bot, atLeastOnce()).getConfig();
    }

    @Test
    @DisplayName("isLoginWorking is true only while the login is OK")
    void loginWorking(@TempDir Path dir) throws Exception
    {
        SpotifyWebValuesProvider values = new SpotifyWebValuesProvider(SpotifyWebValues.bundled());
        Path cookie = dir.resolve("spotifycookie.txt");
        Files.writeString(cookie, "cookie-value");

        SpotifyService withCookie = new SpotifyService(values, new SpotifyLogin(cookie, values),
                mock(SpotifyApiClient.class), mock(SpotifyMatchStore.class), mock(SpotifyMatchResolver.class));
        SpotifyService withoutCookie = new SpotifyService(values,
                new SpotifyLogin(dir.resolve("missing.txt"), values), mock(SpotifyApiClient.class),
                mock(SpotifyMatchStore.class), mock(SpotifyMatchResolver.class));

        assertTrue(withCookie.isLoginWorking());
        assertFalse(withoutCookie.isLoginWorking());
    }

    @Test
    @DisplayName("create loads the saved picks from the given file and builds a resolver on them")
    void createLoadsMatches(@TempDir Path dir) throws Exception
    {
        when(config.isSpotifyLoginEnabled()).thenReturn(false);
        Files.writeString(dir.resolve("spotify-matches.json"), "{\"4cOdK2wGLETKBW3PvgPWqT\": \"dQw4w9WgXcQ\"}");

        SpotifyService service = create(dir, dir.resolve("spotifycookie.txt"));
        try
        {
            assertEquals(Optional.of("dQw4w9WgXcQ"), service.matches().videoIdFor("4cOdK2wGLETKBW3PvgPWqT"));
            assertNotNull(service.resolver());
        }
        finally
        {
            service.shutdown();
        }
    }

    @Test
    @DisplayName("create(bot) hands the resolver the bot's player manager")
    void createFromBotUsesPlayerManager()
    {
        when(config.isSpotifyLoginEnabled()).thenReturn(false);

        SpotifyService service = SpotifyService.create(bot);
        service.shutdown();
        verify(bot, atLeastOnce()).getPlayerManager();
    }

    @Test
    @DisplayName("shutdown stops the resolver")
    void shutdownStopsResolver(@TempDir Path dir)
    {
        SpotifyMatchResolver resolver = mock(SpotifyMatchResolver.class);
        SpotifyWebValuesProvider values = new SpotifyWebValuesProvider(SpotifyWebValues.bundled());
        new SpotifyService(values, SpotifyLogin.disabled(), mock(SpotifyApiClient.class),
                mock(SpotifyMatchStore.class), resolver).shutdown();

        verify(resolver).shutdown();
    }

    @Test
    @DisplayName("with Spotify on, Apache's rejected-cookie warnings are silenced, so a refreshed cookie is never printed")
    void enabledSilencesApacheCookieWarnings(@TempDir Path dir)
    {
        when(config.isSpotifyEnabled()).thenReturn(true);

        create(dir, dir.resolve("spotifycookie.txt"));

        assertEquals(java.util.logging.Level.SEVERE, APACHE_COOKIE_LOG.getLevel());
        assertFalse(APACHE_COOKIE_LOG.isLoggable(java.util.logging.Level.WARNING));
    }

    @Test
    @DisplayName("with Spotify off, Apache's logging is left alone")
    void disabledLeavesApacheLoggingAlone(@TempDir Path dir)
    {
        when(config.isSpotifyEnabled()).thenReturn(false);

        create(dir, dir.resolve("spotifycookie.txt"));

        assertNull(APACHE_COOKIE_LOG.getLevel());
    }
}
