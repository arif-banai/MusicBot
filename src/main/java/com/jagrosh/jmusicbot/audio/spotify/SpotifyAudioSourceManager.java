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

import java.io.DataInput;
import java.io.DataOutput;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;

import com.sedmelluq.discord.lavaplayer.player.AudioPlayerManager;
import com.sedmelluq.discord.lavaplayer.source.AudioSourceManager;
import com.sedmelluq.discord.lavaplayer.tools.ExceptionTools;
import com.sedmelluq.discord.lavaplayer.tools.FriendlyException;
import com.sedmelluq.discord.lavaplayer.tools.FriendlyException.Severity;
import com.sedmelluq.discord.lavaplayer.tools.io.HttpClientTools;
import com.sedmelluq.discord.lavaplayer.tools.io.HttpConfigurable;
import com.sedmelluq.discord.lavaplayer.tools.io.HttpInterface;
import com.sedmelluq.discord.lavaplayer.tools.io.HttpInterfaceManager;
import com.sedmelluq.discord.lavaplayer.track.AudioItem;
import com.sedmelluq.discord.lavaplayer.track.AudioReference;
import com.sedmelluq.discord.lavaplayer.track.AudioTrack;
import com.sedmelluq.discord.lavaplayer.track.AudioTrackInfo;
import com.sedmelluq.discord.lavaplayer.track.BasicAudioPlaylist;
import org.apache.http.client.config.RequestConfig;
import org.apache.http.impl.client.HttpClientBuilder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Loads Spotify tracks, albums, playlists and Liked Songs as {@link SpotifyAudioTrack}
 * placeholders.
 *
 * <p>Loading only talks to Spotify, through the {@link SpotifyApiClient}: it never searches
 * YouTube, so pasting a 300-song playlist costs a couple of Spotify requests and nothing more.
 * The YouTube video for each song is picked later, just before it plays.
 *
 * <p>Input that is not a Spotify link returns {@code null} without any I/O, so every other
 * source still gets it. This manager must be registered before any source that would claim
 * the URL (the HTTP source especially).
 *
 * <p>Songs longer than {@code maxTrackSeconds} are dropped from albums, playlists and Liked
 * Songs at load, rounding the way {@code BotConfig.isTooLong} does. A single track link is
 * returned whatever its length, so the normal play flow rejects it with its usual reply. A
 * collection left with no songs loads as {@link AudioReference#NO_TRACK}.
 *
 * <p>Implements {@link HttpConfigurable}, so the bot's lavaplayer proxy settings apply to every
 * Spotify request.
 *
 * @author Arif Banai (arif-banai)
 */
public class SpotifyAudioSourceManager implements AudioSourceManager, HttpConfigurable
{
    private static final Logger LOGGER = LoggerFactory.getLogger(SpotifyAudioSourceManager.class);

    private static final String SOURCE_NAME = "spotify";
    private static final int ENCODING_VERSION = 1;

    static final String UNSUPPORTED =
            "Spotify podcasts and artist pages aren't supported yet. Paste a track, album or playlist.";
    static final String RATE_LIMITED = "Spotify is rate-limiting the bot, try again in a minute.";
    static final String CHANGED = "Couldn't read that Spotify link right now.";
    static final String LIKED_NEEDS_LOGIN = "Liked Songs needs Spotify login, which isn't set up on this bot.";
    static final String LOGIN_REJECTED = "Spotify login stopped working. The bot owner needs to log in again.";
    static final String NETWORK = "Couldn't reach Spotify right now, try again in a minute.";
    static final String PLAYLIST_PRIVATE_OR_MISSING =
            "That Spotify playlist is private or doesn't exist. Make it public, or the bot owner can turn on Spotify login.";
    static final String PLAYLIST_HIDDEN_FROM_LOGIN =
            "The bot's Spotify account can't see that playlist. Share it with that account or make it public.";

    /** Spotify caps a track's artists far below this; more means a corrupt encoding. */
    private static final int MAX_ENCODED_ARTISTS = 1000;

    private final SpotifyApiClient client;
    private final BooleanSupplier loginWorking;
    private final long maxTrackSeconds;
    private final HttpInterfaceManager httpInterfaceManager;

    /**
     * A manager that treats the login as off when choosing error messages.
     *
     * @param client reads Spotify
     * @param maxTrackSeconds songs longer than this are dropped from collections; 0 or less for no limit
     */
    public SpotifyAudioSourceManager(SpotifyApiClient client, long maxTrackSeconds)
    {
        this(client, () -> false, maxTrackSeconds);
    }

    /**
     * @param client reads Spotify
     * @param loginWorking whether the login is on and working right now; read after a failed
     *        request (which is what updates the login's state) to word a private/missing reply
     * @param maxTrackSeconds songs longer than this are dropped from collections; 0 or less for no limit
     */
    public SpotifyAudioSourceManager(SpotifyApiClient client, BooleanSupplier loginWorking, long maxTrackSeconds)
    {
        this.client = client;
        this.loginWorking = loginWorking;
        this.maxTrackSeconds = maxTrackSeconds;
        this.httpInterfaceManager = HttpClientTools.createDefaultThreadLocalManager();
    }

    @Override
    public String getSourceName()
    {
        return SOURCE_NAME;
    }

    /**
     * Gets an HTTP interface for Spotify requests, with the bot's proxy settings applied. The
     * caller closes it.
     */
    public HttpInterface getHttpInterface()
    {
        return httpInterfaceManager.getInterface();
    }

    @Override
    public AudioItem loadItem(AudioPlayerManager manager, AudioReference reference)
    {
        SpotifyLink link = SpotifyLink.parse(reference.identifier).orElse(null);
        if(link == null)
            return null;
        if(link.type() == SpotifyLink.Type.UNSUPPORTED)
            throw new FriendlyException(UNSUPPORTED, Severity.COMMON, null);

        try(HttpInterface http = getHttpInterface())
        {
            return switch(link.type())
            {
                case TRACK -> new SpotifyAudioTrack(client.track(http, link.id()), this);
                case ALBUM -> collection(client.album(http, link.id()));
                case PLAYLIST -> collection(client.playlist(http, link.id()));
                case LIKED -> collection(client.likedSongs(http));
                case UNSUPPORTED -> throw new IllegalStateException("handled above");
            };
        }
        catch(SpotifyException e)
        {
            throw new FriendlyException(message(e.kind(), link.type()), Severity.COMMON, e);
        }
        catch(FriendlyException e)
        {
            throw e;
        }
        catch(Exception e)
        {
            throw ExceptionTools.wrapUnfriendlyExceptions(CHANGED, Severity.FAULT, e);
        }
    }

    private AudioItem collection(SpotifyCollection collection)
    {
        List<AudioTrack> tracks = new ArrayList<>(collection.songs().size());
        for(SpotifySong song : collection.songs())
        {
            if(isTooLong(song))
                LOGGER.debug("Dropping Spotify song {} from {}: longer than {}s", song.id(), collection.name(), maxTrackSeconds);
            else
                tracks.add(new SpotifyAudioTrack(song, this));
        }
        if(tracks.isEmpty())
            return AudioReference.NO_TRACK;
        return new BasicAudioPlaylist(collection.name(), tracks, null, false);
    }

    private boolean isTooLong(SpotifySong song)
    {
        return maxTrackSeconds > 0 && Math.round(song.lengthMs() / 1000.0) > maxTrackSeconds;
    }

    /**
     * Words a failed load for the user (spec section 5).
     */
    private String message(SpotifyException.Kind kind, SpotifyLink.Type type)
    {
        return switch(kind)
        {
            case NOT_FOUND_OR_PRIVATE -> notFound(type);
            case LOGIN_REQUIRED -> type == SpotifyLink.Type.LIKED ? LIKED_NEEDS_LOGIN : notFound(type);
            case RATE_LIMITED -> RATE_LIMITED;
            case CHANGED -> CHANGED;
            case LOGIN_REJECTED -> LOGIN_REJECTED;
            case NETWORK -> NETWORK;
        };
    }

    /**
     * Tracks and albums are only ever read anonymously, so the login can't help and isn't
     * mentioned. Playlists (and Liked Songs) are retried with a working login, so their reply
     * depends on whether there is one.
     */
    private String notFound(SpotifyLink.Type type)
    {
        return switch(type)
        {
            case TRACK, ALBUM -> "That Spotify " + type.name().toLowerCase(Locale.ROOT)
                    + " doesn't exist or isn't available.";
            default -> loginWorking.getAsBoolean() ? PLAYLIST_HIDDEN_FROM_LOGIN : PLAYLIST_PRIVATE_OR_MISSING;
        };
    }

    @Override
    public boolean isTrackEncodable(AudioTrack track)
    {
        return track instanceof SpotifyAudioTrack;
    }

    /**
     * Writes what the track info does not already carry: the artists as a list (joined names
     * can contain ", " themselves). Title, length, id, artwork and ISRC travel in the info.
     */
    @Override
    public void encodeTrack(AudioTrack track, DataOutput output) throws IOException
    {
        List<String> artists = ((SpotifyAudioTrack) track).song().artists();
        output.writeByte(ENCODING_VERSION);
        output.writeInt(artists.size());
        for(String artist : artists)
            output.writeUTF(artist);
    }

    @Override
    public AudioTrack decodeTrack(AudioTrackInfo trackInfo, DataInput input) throws IOException
    {
        int version = input.readUnsignedByte();
        if(version != ENCODING_VERSION)
            throw new IOException("Unknown Spotify track encoding version " + version);

        int count = input.readInt();
        if(count < 0 || count > MAX_ENCODED_ARTISTS)
            throw new IOException("Invalid Spotify track artist count " + count);
        List<String> artists = new ArrayList<>(count);
        for(int i = 0; i < count; i++)
            artists.add(input.readUTF());

        SpotifySong song = new SpotifySong(trackInfo.identifier, trackInfo.title, List.copyOf(artists),
                trackInfo.length, trackInfo.isrc, trackInfo.artworkUrl);
        return new SpotifyAudioTrack(song, this);
    }

    @Override
    public void configureRequests(Function<RequestConfig, RequestConfig> configurator)
    {
        httpInterfaceManager.configureRequests(configurator);
    }

    @Override
    public void configureBuilder(Consumer<HttpClientBuilder> configurator)
    {
        httpInterfaceManager.configureBuilder(configurator);
    }

    @Override
    public void shutdown()
    {
        try
        {
            httpInterfaceManager.close();
        }
        catch(IOException e)
        {
            LOGGER.debug("Failed to close the Spotify HTTP interface manager", e);
        }
    }
}
