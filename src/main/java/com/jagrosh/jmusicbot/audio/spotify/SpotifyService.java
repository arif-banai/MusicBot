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
import com.jagrosh.jmusicbot.utils.ProxyUtil;
import com.sedmelluq.discord.lavaplayer.player.AudioPlayerManager;
import org.jetbrains.annotations.Nullable;

import java.net.Proxy;
import java.net.URI;
import java.nio.file.Path;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

/**
 * Everything Spotify support shares across guilds: the web values, the login, the API client,
 * the saved picks and the YouTube match resolver. One per bot, and only when
 * {@code playback.spotify.enabled} is on; {@link Bot#getSpotify()} is {@code null} otherwise.
 *
 * <p>Building one reads local files only (the optional {@code spotify-values.json} override,
 * {@code spotify-matches.json} and whether {@code spotifycookie.txt} exists); it makes no network
 * call and starts no thread.
 *
 * <p>When {@code playback.spotify.autoUpdate} is on, {@link #create} also starts the values
 * auto-updater, on a single named daemon thread this service owns; {@link #shutdown()} stops it.
 *
 * <p>With Spotify on, {@link #create} also raises Apache HttpClient's rejected-cookie logger to
 * SEVERE: it logs a {@code Set-Cookie} it rejects at WARN with part of the value, and a token
 * response could carry a refreshed {@code sp_dc}.
 *
 * @author Arif Banai (arif-banai)
 */
public class SpotifyService
{
    static final String VALUES_OVERRIDE_FILE = "spotify-values.json";
    /** The saved login cookie, next to the bot; holds only the {@code sp_dc} value. */
    public static final String COOKIE_FILE = "spotifycookie.txt";
    static final String MATCHES_FILE = "spotify-matches.json";

    /** Where {@code autoUpdate} fetches the repo's copy of the web values from. */
    static final URI VALUES_UPDATE_SOURCE = URI.create(
            "https://raw.githubusercontent.com/arif-banai/MusicBot/master/src/main/resources/spotify/web-values.json");

    /**
     * Apache HttpClient's (through commons-logging to {@code java.util.logging}) logger for a
     * rejected or malformed {@code Set-Cookie}, which it prints with up to 100 characters of the
     * cookie's value.
     */
    static final String APACHE_COOKIE_LOGGER = "org.apache.http.client.protocol.ResponseProcessCookies";

    /**
     * Holds {@link #APACHE_COOKIE_LOGGER} once its level is set: {@code java.util.logging} keeps
     * loggers only weakly, so an unreferenced one could be collected and come back at the
     * default level.
     */
    @Nullable
    private static volatile java.util.logging.Logger quietApacheCookieLog;

    private final SpotifyWebValuesProvider values;
    private final SpotifyLogin login;
    private final SpotifyApiClient client;
    private final SpotifyMatchStore matches;
    private final SpotifyMatchResolver resolver;
    @Nullable
    private final SpotifyMatchPrompt prompts;
    @Nullable
    private volatile ScheduledExecutorService updaterScheduler;
    @Nullable
    private volatile SpotifyWebValuesUpdater updater;

    /**
     * A service without "pick a match" menus (unsure matches are skipped).
     */
    public SpotifyService(SpotifyWebValuesProvider values, SpotifyLogin login, SpotifyApiClient client,
                          SpotifyMatchStore matches, SpotifyMatchResolver resolver)
    {
        this(values, login, client, matches, resolver, null);
    }

    /**
     * @param values the web values in use
     * @param login the login, {@link SpotifyLogin#disabled()} when login is off
     * @param client the API client, built on {@code values} and {@code login}
     * @param matches the saved picks
     * @param resolver the YouTube match resolver, built on {@code matches}
     * @param prompts the "pick a match" menus, saving to {@code matches}; {@code null} for none
     */
    public SpotifyService(SpotifyWebValuesProvider values, SpotifyLogin login, SpotifyApiClient client,
                          SpotifyMatchStore matches, SpotifyMatchResolver resolver, @Nullable SpotifyMatchPrompt prompts)
    {
        this.values = values;
        this.login = login;
        this.client = client;
        this.matches = matches;
        this.resolver = resolver;
        this.prompts = prompts;
    }

    /**
     * Builds the service from the bot's config, the files next to the bot and its player manager
     * (which {@link Bot} creates first; the resolver only uses it when a song is about to play).
     */
    public static SpotifyService create(Bot bot)
    {
        return create(bot.getConfig(), OtherUtil.getPath(VALUES_OVERRIDE_FILE), OtherUtil.getPath(COOKIE_FILE),
                OtherUtil.getPath(MATCHES_FILE), bot.getPlayerManager(), bot);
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
        return create(config, valuesOverrideFile, cookieFile, matchesFile, players, null);
    }

    /**
     * As {@link #create(BotConfig, Path, Path, Path, AudioPlayerManager)}, with the "pick a match"
     * menus posted through {@code bot} (none when it is {@code null}). The menus only reach Discord
     * when one is posted, so {@code bot} may still be under construction.
     */
    public static SpotifyService create(BotConfig config, Path valuesOverrideFile, Path cookieFile, Path matchesFile,
                                        AudioPlayerManager players, @Nullable Bot bot)
    {
        return create(config, valuesOverrideFile, cookieFile, matchesFile, players, bot, VALUES_UPDATE_SOURCE);
    }

    /**
     * As {@link #create(BotConfig, Path, Path, Path, AudioPlayerManager, Bot)}, fetching
     * auto-updates from {@code valuesSource} instead of the repo's real URL. For tests, which
     * point it at a {@code MockWebServer} instead of the network.
     */
    public static SpotifyService create(BotConfig config, Path valuesOverrideFile, Path cookieFile, Path matchesFile,
                                         AudioPlayerManager players, @Nullable Bot bot, URI valuesSource)
    {
        if(config.isSpotifyEnabled())
            quietApacheCookieWarnings();

        SpotifyWebValuesProvider values = SpotifyWebValuesProvider.load(valuesOverrideFile);
        SpotifyLogin login = config.isSpotifyLoginEnabled()
                ? new SpotifyLogin(cookieFile, values)
                : SpotifyLogin.disabled();
        SpotifyApiClient client = new SpotifyApiClient(values, login, config.getSpotifyMaxTracks());
        SpotifyMatchStore matches = SpotifyMatchStore.load(matchesFile);
        SpotifyService service = new SpotifyService(values, login, client, matches, new SpotifyMatchResolver(players, matches),
                bot == null ? null : new SpotifyMatchPrompt(bot, matches));

        if(config.isSpotifyEnabled() && config.isSpotifyAutoUpdate())
            service.startAutoUpdate(config, valuesSource);

        return service;
    }

    /**
     * Keeps Apache HttpClient from printing a cookie it rejects (see {@link #APACHE_COOKIE_LOGGER}).
     */
    private static void quietApacheCookieWarnings()
    {
        java.util.logging.Logger logger = java.util.logging.Logger.getLogger(APACHE_COOKIE_LOGGER);
        logger.setLevel(java.util.logging.Level.SEVERE);
        quietApacheCookieLog = logger;
    }

    /**
     * Starts the daily (and early-on-stale-signal) fetch of {@code valuesSource}, on a single
     * named daemon thread this service owns and {@link #shutdown()} stops.
     */
    private void startAutoUpdate(BotConfig config, URI valuesSource)
    {
        Proxy proxy = config.proxyGithub() ? ProxyUtil.createProxy(config) : null;
        SpotifyWebValuesUpdater updater = new SpotifyWebValuesUpdater(values, valuesSource, proxy, System::currentTimeMillis);

        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r ->
        {
            Thread thread = new Thread(r, "spotify-values-updater");
            thread.setDaemon(true);
            return thread;
        });
        updaterScheduler = scheduler;
        this.updater = updater;
        updater.start(scheduler);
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
     * @return the "pick a match" menus, or {@code null} if this service has none
     */
    public @Nullable SpotifyMatchPrompt prompts()
    {
        return prompts;
    }

    /**
     * @return whether the login is on and its last known state is {@link SpotifyLogin.State#OK}
     */
    public boolean isLoginWorking()
    {
        return login.state() == SpotifyLogin.State.OK;
    }

    /**
     * Stops anything the service runs in the background: the open "pick a match" menus (each
     * answered as closed), the resolver's search threads, and the values auto-updater (if
     * {@code autoUpdate} started one) &mdash; including its refresh hook, so a stale-values
     * signal arriving after this call never reaches the (now shutting-down) scheduler. Safe to
     * call more than once.
     */
    public void shutdown()
    {
        if (prompts != null)
            prompts.shutdown();
        resolver.shutdown();

        SpotifyWebValuesUpdater updater = this.updater;
        if (updater != null)
            updater.stop();

        ScheduledExecutorService scheduler = updaterScheduler;
        if (scheduler != null)
            scheduler.shutdownNow();
    }
}
