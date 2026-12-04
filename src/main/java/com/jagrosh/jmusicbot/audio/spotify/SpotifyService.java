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
package com.jagrosh.jmusicbot.audio.spotify;

import com.jagrosh.jmusicbot.Bot;
import com.jagrosh.jmusicbot.BotConfig;
import com.jagrosh.jmusicbot.utils.OtherUtil;

import java.nio.file.Path;

/**
 * Everything Spotify support shares across guilds: the web values, the login and the API
 * client. One per bot, and only when {@code playback.spotify.enabled} is on; {@link Bot#getSpotify()}
 * is {@code null} otherwise.
 *
 * <p>Building one reads local files only (the optional {@code spotify-values.json} override and
 * whether {@code spotifycookie.txt} exists); it makes no network call.
 *
 * <p>Later parts of Spotify support add their pieces here: the saved picks, the YouTube match
 * resolver, the "pick a match" menus and the values auto-updater (which {@link #shutdown()} will
 * stop).
 *
 * @author Arif Banai (arif-banai)
 */
public class SpotifyService
{
    static final String VALUES_OVERRIDE_FILE = "spotify-values.json";
    static final String COOKIE_FILE = "spotifycookie.txt";

    private final SpotifyWebValuesProvider values;
    private final SpotifyLogin login;
    private final SpotifyApiClient client;

    /**
     * @param values the web values in use
     * @param login the login, {@link SpotifyLogin#disabled()} when login is off
     * @param client the API client, built on {@code values} and {@code login}
     */
    public SpotifyService(SpotifyWebValuesProvider values, SpotifyLogin login, SpotifyApiClient client)
    {
        this.values = values;
        this.login = login;
        this.client = client;
    }

    /**
     * Builds the service from the bot's config and the files next to the bot.
     */
    public static SpotifyService create(Bot bot)
    {
        return create(bot.getConfig(), OtherUtil.getPath(VALUES_OVERRIDE_FILE), OtherUtil.getPath(COOKIE_FILE));
    }

    /**
     * Builds the service from {@code config} and the given files.
     *
     * @param valuesOverrideFile the optional {@code spotify-values.json}; need not exist
     * @param cookieFile {@code spotifycookie.txt}; need not exist, and never read when login is off
     */
    public static SpotifyService create(BotConfig config, Path valuesOverrideFile, Path cookieFile)
    {
        SpotifyWebValuesProvider values = SpotifyWebValuesProvider.load(valuesOverrideFile);
        SpotifyLogin login = config.isSpotifyLoginEnabled()
                ? new SpotifyLogin(cookieFile, values)
                : SpotifyLogin.disabled();
        SpotifyApiClient client = new SpotifyApiClient(values, login, config.getSpotifyMaxTracks());
        return new SpotifyService(values, login, client);
    }

    public SpotifyWebValuesProvider values()
    {
        return values;
    }

    public SpotifyLogin login()
    {
        return login;
    }

    public SpotifyApiClient client()
    {
        return client;
    }

    /**
     * @return whether the login is on and its last known state is {@link SpotifyLogin.State#OK}
     */
    public boolean isLoginWorking()
    {
        return login.state() == SpotifyLogin.State.OK;
    }

    /**
     * Stops anything the service runs in the background. Nothing yet; the values auto-updater
     * will be stopped here.
     */
    public void shutdown()
    {
    }
}
