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
import com.jagrosh.jmusicbot.audio.spotify.SpotifyApiClient;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyLogin;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyService;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyWebValues;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyWebValuesProvider;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * Tests {@link SpotifyService}: how {@code create} builds the login from the config, and what
 * {@code isLoginWorking} reports.
 *
 * @author Arif Banai (arif-banai)
 */
@DisplayName("SpotifyService Tests")
class SpotifyServiceTest
{
    private Bot bot;
    private BotConfig config;

    @BeforeEach
    void setUp()
    {
        bot = mock(Bot.class);
        config = mock(BotConfig.class);
        when(bot.getConfig()).thenReturn(config);
        when(config.getSpotifyMaxTracks()).thenReturn(1000);
    }

    @Test
    @DisplayName("create with login off builds a disabled login, never working")
    void createLoginOff()
    {
        when(config.isSpotifyLoginEnabled()).thenReturn(false);

        SpotifyService service = SpotifyService.create(bot);

        assertEquals(SpotifyLogin.State.OFF, service.login().state());
        assertFalse(service.isLoginWorking());
        assertNotNull(service.values());
        assertNotNull(service.client());
    }

    @Test
    @DisplayName("create with login on builds a real login")
    void createLoginOn()
    {
        when(config.isSpotifyLoginEnabled()).thenReturn(true);

        SpotifyService service = SpotifyService.create(bot);

        assertNotEquals(SpotifyLogin.State.OFF, service.login().state());
    }

    @Test
    @DisplayName("isLoginWorking is true only while the login is OK")
    void loginWorking(@TempDir Path dir) throws Exception
    {
        SpotifyWebValuesProvider values = new SpotifyWebValuesProvider(SpotifyWebValues.bundled());
        Path cookie = dir.resolve("spotifycookie.txt");
        Files.writeString(cookie, "cookie-value");

        SpotifyService withCookie = new SpotifyService(values, new SpotifyLogin(cookie, values), mock(SpotifyApiClient.class));
        SpotifyService withoutCookie = new SpotifyService(values,
                new SpotifyLogin(dir.resolve("missing.txt"), values), mock(SpotifyApiClient.class));

        assertTrue(withCookie.isLoginWorking());
        assertFalse(withoutCookie.isLoginWorking());
    }
}
