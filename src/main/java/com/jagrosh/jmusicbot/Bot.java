/*
 * Copyright 2018 John Grosh <john.a.grosh@gmail.com>.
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
package com.jagrosh.jmusicbot;

import com.jagrosh.jdautilities.command.CommandClient;
import com.jagrosh.jdautilities.commons.waiter.EventWaiter;
import com.jagrosh.jmusicbot.audio.AloneInVoiceHandler;
import com.jagrosh.jmusicbot.audio.AudioHandler;
import com.jagrosh.jmusicbot.audio.AudioLoadWrapper;
import com.jagrosh.jmusicbot.audio.NowPlayingHandler;
import com.jagrosh.jmusicbot.audio.PlayerManager;
import com.jagrosh.jmusicbot.audio.TrackLoadingMonitor;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyService;
import com.jagrosh.jmusicbot.commands.v2.music.LocalBrowserManager;
import com.jagrosh.jmusicbot.entities.UserInteraction;
import javax.swing.JFrame;
import com.jagrosh.jmusicbot.playlist.PlaylistLoader;
import com.jagrosh.jmusicbot.settings.SettingsManager;
import com.jagrosh.jmusicbot.service.MusicService;
import com.jagrosh.jmusicbot.service.SearchService;
import com.jagrosh.jmusicbot.utils.InstanceLock;
import com.jagrosh.jmusicbot.utils.YoutubeOauth2TokenHandler;
import com.jagrosh.jmusicbot.ytdlp.YtDlpService;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.entities.Activity;
import net.dv8tion.jda.api.entities.Guild;

import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

/**
 *
 * @author John Grosh <john.a.grosh@gmail.com>
 */
public class Bot
{
    private final EventWaiter waiter;
    private final ScheduledExecutorService threadpool;
    private final BotConfig config;
    private final SettingsManager settings;
    private final PlayerManager players;
    private final PlaylistLoader playlists;
    private final NowPlayingHandler nowplaying;
    private final AloneInVoiceHandler aloneInVoiceHandler;
    private final MusicService musicService;
    private final SearchService searchService;
    private final YoutubeOauth2TokenHandler youTubeOauth2TokenHandler;
    private final UserInteraction userInteraction;
    private final Instant startTime;
    private final AudioLoadWrapper audioLoadWrapper;
    private final YtDlpService ytDlp;
    private final SpotifyService spotify;
    private final LocalBrowserManager localBrowserManager;

    private boolean shuttingDown = false;
    private JDA jda;
    private JFrame gui;
    private CommandClient commandClient;
    
    public Bot(EventWaiter waiter, BotConfig config, SettingsManager settings, UserInteraction userInteraction)
    {
        this.waiter = waiter;
        this.config = config;
        this.settings = settings;
        this.userInteraction = userInteraction;
        this.playlists = new PlaylistLoader(config);
        this.threadpool = Executors.newSingleThreadScheduledExecutor();
        this.startTime = Instant.now();
        this.youTubeOauth2TokenHandler = new YoutubeOauth2TokenHandler();
        this.youTubeOauth2TokenHandler.init();
        this.players = new PlayerManager(this);
        // Optional yt-dlp library: loads its index if the folder exists; does nothing more unless ytdlp.path is set
        this.ytDlp = YtDlpService.create(this);
        this.ytDlp.start();
        // Spotify links: null when off, so nothing Spotify-related is built (no files read, no network)
        this.spotify = config.isSpotifyEnabled() ? SpotifyService.create(this) : null;
        // Delay init of the PlayerManager until the GUI has started
        // this.players.init();
        this.nowplaying = new NowPlayingHandler(this);
        this.nowplaying.init();
        this.aloneInVoiceHandler = new AloneInVoiceHandler(this);
        this.aloneInVoiceHandler.init();
        this.musicService = new MusicService(this);
        this.searchService = new SearchService(this);
        
        // Initialize audio load wrapper - use NO_OP when GUI is disabled to avoid monitoring overhead
        this.audioLoadWrapper = isNoGUI() 
            ? AudioLoadWrapper.NO_OP 
            : TrackLoadingMonitor.getInstance();
        
        this.localBrowserManager = new LocalBrowserManager(this);
    }
    
    public BotConfig getConfig()
    {
        return config;
    }
    
    public SettingsManager getSettingsManager()
    {
        return settings;
    }
    
    public EventWaiter getWaiter()
    {
        return waiter;
    }
    
    public ScheduledExecutorService getThreadpool()
    {
        return threadpool;
    }
    
    public PlayerManager getPlayerManager()
    {
        return players;
    }
    
    public PlaylistLoader getPlaylistLoader()
    {
        return playlists;
    }
    
    public NowPlayingHandler getNowplayingHandler()
    {
        return nowplaying;
    }

    public AloneInVoiceHandler getAloneInVoiceHandler()
    {
        return aloneInVoiceHandler;
    }

    public MusicService getMusicService()
    {
        return musicService;
    }

    public SearchService getSearchService()
    {
        return searchService;
    }

    public YtDlpService getYtDlp()
    {
        return ytDlp;
    }

    /**
     * @return the Spotify service, or {@code null} when {@code playback.spotify.enabled} is off
     */
    public SpotifyService getSpotify()
    {
        return spotify;
    }

    /**
     * Gets the audio load wrapper for wrapping track load handlers.
     * Returns {@link AudioLoadWrapper#NO_OP} when GUI is disabled,
     * or {@link TrackLoadingMonitor} when GUI is enabled.
     *
     * @return the audio load wrapper
     */
    public AudioLoadWrapper getAudioLoadWrapper()
    {
        return audioLoadWrapper;
    }

    /**
     * Gets the TrackLoadingMonitor instance if monitoring is enabled.
     * Returns null when GUI is disabled (audioLoadWrapper is NO_OP).
     *
     * @return the TrackLoadingMonitor, or null if monitoring is disabled
     */
    public TrackLoadingMonitor getTrackLoadingMonitor()
    {
        return audioLoadWrapper instanceof TrackLoadingMonitor 
            ? (TrackLoadingMonitor) audioLoadWrapper 
            : null;
    }

    public UserInteraction getUserInteraction()
    {
        return userInteraction;
    }

    /**
     * Checks if running in no-GUI mode.
     * GUI is disabled when either the -Dnogui=true property is set,
     * or gui.enabled is set to false in the config.
     *
     * @return true if GUI is disabled, false if GUI is enabled
     */
    public boolean isNoGUI()
    {
        return userInteraction.isNoGUI() || !config.getGuiEnabled();
    }

    public JDA getJDA()
    {
        return jda;
    }
    
    public void closeAudioConnection(long guildId)
    {
        Guild guild = jda.getGuildById(guildId);
        if(guild!=null)
            threadpool.submit(() -> guild.getAudioManager().closeAudioConnection());
    }
    
    public void resetGame()
    {
        Activity game = config.getGame()==null || config.getGame().getName().equalsIgnoreCase("none") ? null : config.getGame();
        if(!Objects.equals(jda.getPresence().getActivity(), game))
            jda.getPresence().setActivity(game);
    }

    /**
     * Performs a full graceful shutdown with complete cleanup.
     * Use this for normal shutdowns (GUI close, /shutdown command).
     */
    public void shutdown()
    {
        if (shuttingDown)
            return;
        shuttingDown = true;

        // Clean up audio connections first (before shutting down thread pool, as these may trigger events that use it)
        if (jda != null && jda.getStatus() != JDA.Status.SHUTTING_DOWN)
        {
            jda.getGuilds().stream().forEach(g ->
            {
                AudioHandler ah = (AudioHandler) g.getAudioManager().getSendingHandler();
                if (ah != null)
                {
                    ah.stopAndClear();
                    ah.getPlayer().destroy();
                }
                g.getAudioManager().closeAudioConnection();
            });
            jda.shutdown();
        }

        // Shut down thread pool after audio cleanup to avoid RejectedExecutionException
        threadpool.shutdownNow();
        ytDlp.shutdown();
        if (spotify != null)
            spotify.shutdown();

        if (gui != null)
            gui.dispose();
        
        localBrowserManager.shutdown();
        
        InstanceLock.release();
        System.exit(0);
    }

    public void setJDA(JDA jda)
    {
        this.jda = jda;
    }
    
    public void setGUI(JFrame gui)
    {
        this.gui = gui;
    }

    public void setCommandClient(CommandClient commandClient)
    {
        this.commandClient = commandClient;
    }

    public CommandClient getCommandClient()
    {
        return commandClient;
    }

    public YoutubeOauth2TokenHandler getYouTubeOauth2Handler() {
        return youTubeOauth2TokenHandler;
    }
    
    public Instant getStartTime() {
        return startTime;
    }
    
    public LocalBrowserManager getLocalBrowserManager()
    {
        return localBrowserManager;
    }
}
