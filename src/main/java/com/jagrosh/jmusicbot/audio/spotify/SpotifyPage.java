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
 * One page of a Spotify album, playlist or Liked Songs listing.
 *
 * <p>{@code total} is Spotify's reported count for the whole collection, not the number of
 * songs on this page: a page can hold fewer raw items than {@code total} because it only
 * covers part of the collection, and {@code songs} can hold fewer still because unplayable,
 * local-file and podcast entries are dropped. A later page (e.g. {@code fetchPlaylistContents}
 * or {@code queryAlbumTracks}) carries no name or owner, so {@code name} is {@code ""} and
 * {@code owner} is {@code null} there.
 *
 * @param name the collection's display name, or {@code ""} if this page does not carry one
 * @param owner the collection's owner (a playlist owner, or an album's joined artists), or
 *        {@code null} if this page does not carry one or the collection has no owner
 * @param songs the playable songs found on this page, in Spotify's order
 * @param total Spotify's reported total count for the whole collection
 *
 * @author Arif Banai (arif-banai)
 */
public record SpotifyPage(String name, @Nullable String owner, List<SpotifySong> songs, int total)
{
}
