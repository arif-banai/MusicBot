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
import com.sedmelluq.discord.lavaplayer.player.AudioPlayerManager;

import java.nio.file.Path;

/**
 * Everything Spotify support shares across guilds: the web values, the login, the API client,
 * the saved picks and the YouTube match resolver. One per bot, and only when
 * {@code playback.spotify.enabled} is on; {@link Bot#getSpotify()} is {@code null} otherwise.
 *
 * <p>Building one reads local files only (the optional {@code spotify-values.json} override,
 * {@code spotify-matches.json} and whether {@code spotifycookie.txt} exists); it makes no network
 * call and starts no thread.
 *
 * <p>Later parts of Spotify support add their pieces here: the "pick a match" menus and the values
 * auto-updater (which {@link #shutdown()} will stop).
 *
 * @author Arif Banai (arif-banai)
 */
public class SpotifyService
{
    static final String VALUES_OVERRIDE_FILE = "spotify-values.json";
    static final String COOKIE_FILE = "spotifycookie.txt";
    static final String MATCHES_FILE = "spotify-matches.json";

    private final SpotifyWebValuesProvider values;
    private final SpotifyLogin login;
    private final SpotifyApiClient client;
    private final SpotifyMatchStore matches;
    private final SpotifyMatchResolver resolver;

    /**
     * @param values the web values in use
     * @param login the login, {@link SpotifyLogin#disabled()} when login is off
     * @param client the API client, built on {@code values} and {@code login}
     * @param matches the saved picks
     * @param resolver the YouTube match resolver, built on {@code matches}
     */
    public SpotifyService(SpotifyWebValuesProvider values, SpotifyLogin login, SpotifyApiClient client,
                          SpotifyMatchStore matches, SpotifyMatchResolver resolver)
    {
        this.values = values;
        this.login = login;
        this.client = client;
        this.matches = matches;
        this.resolver = resolver;
    }

    /**
     * Builds the service from the bot's config, the files next to the bot and its player manager
     * (which {@link Bot} creates first; the resolver only uses it when a song is about to play).
     */
    public static SpotifyService create(Bot bot)
    {
        return create(bot.getConfig(), OtherUtil.getPath(VALUES_OVERRIDE_FILE), OtherUtil.getPath(COOKIE_FILE),
                OtherUtil.getPath(MATCHES_FILE), bot.getPlayerManager());
    }

    /**
     * Builds the service from {@code config} and the given files.
     *
     * @param valuesOverrideFile the optional {@code spotify-values.json}; need not exist
     * @param cookieFile {@code spotifycookie.txt}; need not exist, and never read when login is off
     * @param matchesFile {@code spotify-matches.json}; need not exist, and not created until a pick is saved
     * @param players the player manager the resolver searches YouTube through
     */
    public static SpotifyService create(BotConfig config, Path valuesOverrideFile, Path cookieFile, Path matchesFile,
                                        AudioPlayerManager players)
    {
        SpotifyWebValuesProvider values = SpotifyWebValuesProvider.load(valuesOverrideFile);
        SpotifyLogin login = config.isSpotifyLoginEnabled()
                ? new SpotifyLogin(cookieFile, values)
                : SpotifyLogin.disabled();
        SpotifyApiClient client = new SpotifyApiClient(values, login, config.getSpotifyMaxTracks());
        SpotifyMatchStore matches = SpotifyMatchStore.load(matchesFile);
        return new SpotifyService(values, login, client, matches, new SpotifyMatchResolver(players, matches));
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
     * @return the saved "pick a match" choices
     */
    public SpotifyMatchStore matches()
    {
        return matches;
    }

    /**
     * @return the resolver that finds each Spotify song's YouTube video
     */
    public SpotifyMatchResolver resolver()
    {
        return resolver;
    }

    /**
     * @return whether the login is on and its last known state is {@link SpotifyLogin.State#OK}
     */
    public boolean isLoginWorking()
    {
        return login.state() == SpotifyLogin.State.OK;
    }

    /**
     * Stops anything the service runs in the background: the resolver's search threads (and,
     * later, the values auto-updater).
     */
    public void shutdown()
    {
        resolver.shutdown();
    }
}
