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

import com.sedmelluq.discord.lavaplayer.player.AudioPlayerManager;
import com.sedmelluq.discord.lavaplayer.source.AudioSourceManager;
import com.sedmelluq.discord.lavaplayer.tools.FriendlyException;
import com.sedmelluq.discord.lavaplayer.tools.FriendlyException.Severity;
import com.sedmelluq.discord.lavaplayer.track.AudioItem;
import com.sedmelluq.discord.lavaplayer.track.AudioReference;
import com.sedmelluq.discord.lavaplayer.track.AudioTrack;
import com.sedmelluq.discord.lavaplayer.track.AudioTrackInfo;

/**
 * Stands in for {@link SpotifyAudioSourceManager} when {@code playback.spotify.enabled} is
 * off. It only recognises Spotify links, so they get a clear reply instead of reaching the
 * HTTP source; it never makes a network call.
 *
 * @author Arif Banai (arif-banai)
 */
public class SpotifyDisabledSourceManager implements AudioSourceManager
{
    static final String TURNED_OFF = "Spotify links are turned off on this bot.";

    @Override
    public String getSourceName()
    {
        return "spotify";
    }

    @Override
    public AudioItem loadItem(AudioPlayerManager manager, AudioReference reference)
    {
        if(SpotifyLink.parse(reference.identifier).isEmpty())
            return null;
        throw new FriendlyException(TURNED_OFF, Severity.COMMON, null);
    }

    @Override
    public boolean isTrackEncodable(AudioTrack track)
    {
        return false;
    }

    @Override
    public void encodeTrack(AudioTrack track, DataOutput output)
    {
        throw new UnsupportedOperationException("Spotify is turned off");
    }

    /**
     * A saved Spotify track can't be played with Spotify off, so it decodes to nothing.
     */
    @Override
    public AudioTrack decodeTrack(AudioTrackInfo trackInfo, DataInput input)
    {
        return null;
    }

    @Override
    public void shutdown()
    {
    }
}
