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

import org.jetbrains.annotations.Nullable;

/**
 * The Spotify song a picked YouTube track plays for. It travels in the track's
 * {@link com.jagrosh.jmusicbot.audio.RequestMetadata}, so the queue, history and now-playing show
 * and link the Spotify song while the player and the yt-dlp library see a YouTube track.
 *
 * @param title the Spotify song's title
 * @param artists the Spotify song's artists, joined with {@code ", "}
 * @param url the {@code open.spotify.com} link to the song
 * @param artworkUrl the cover art, or {@code null} if none
 *
 * @author Arif Banai (arif-banai)
 */
public record SpotifyOrigin(String title, String artists, String url, @Nullable String artworkUrl)
{
    /**
     * @param song the Spotify song
     * @return the origin to show for that song
     */
    public static SpotifyOrigin of(SpotifySong song)
    {
        return new SpotifyOrigin(song.title(), song.artistsJoined(), song.url(), song.artworkUrl());
    }
}
