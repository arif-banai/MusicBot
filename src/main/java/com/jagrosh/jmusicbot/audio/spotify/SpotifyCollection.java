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
 * A fully-assembled Spotify album, playlist or Liked Songs listing, after every
 * {@link SpotifyPage} has been fetched and concatenated.
 *
 * <p>Unlike {@link SpotifyPage}, there is no {@code total} here: {@code songs} already holds
 * every playable song the caller decided to keep (e.g. up to {@code playback.spotify.maxTracks}),
 * so the paging count no longer matters once the pages are merged.
 *
 * @param name the collection's display name
 * @param owner the collection's owner (a playlist owner, or an album's joined artists), or
 *        {@code null} if the collection has no owner
 * @param songs every playable song collected across all pages, in Spotify's order
 *
 * @author Arif Banai (arif-banai)
 */
public record SpotifyCollection(String name, @Nullable String owner, List<SpotifySong> songs)
{
}
