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

import java.util.List;

/**
 * One playable Spotify track, as read from a web-player response.
 *
 * <p>Spotify's web-player API does not return an ISRC anywhere this bot queries (not for a
 * track, an album, a playlist or Liked Songs), so {@code isrc} is always {@code null} today.
 * The field is kept so a future source for it does not need a schema change.
 *
 * @param id the 22-character base-62 track id
 * @param title the track's display name
 * @param artists the track's artists, in Spotify's order
 * @param lengthMs the track's length in milliseconds
 * @param isrc the track's ISRC, always {@code null} today
 * @param artworkUrl the largest available cover art URL, or {@code null} if none
 *
 * @author Arif Banai (arif-banai)
 */
public record SpotifySong(String id, String title, List<String> artists, long lengthMs,
                          @Nullable String isrc, @Nullable String artworkUrl)
{
    /**
     * @return the canonical {@code open.spotify.com} URL for this track
     */
    public String url()
    {
        return "https://open.spotify.com/track/" + id;
    }

    /**
     * @return this track's artists joined with {@code ", "}
     */
    public String artistsJoined()
    {
        return String.join(", ", artists);
    }
}
