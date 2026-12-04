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

import com.jagrosh.jmusicbot.audio.spotify.SpotifyMatchResolver.Candidate;
import com.sedmelluq.discord.lavaplayer.tools.FriendlyException;
import com.sedmelluq.discord.lavaplayer.track.AudioTrack;
import org.jetbrains.annotations.Nullable;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

/**
 * The "pick a match" menu as {@link SpotifyPlayback} uses it: the seam the Discord menu
 * ({@code SpotifyMatchPrompt}) implements. At most one menu is open per guild.
 *
 * @author Arif Banai (arif-banai)
 */
public interface SpotifyMatchMenu
{
    /**
     * The menu couldn't be posted at all (request channel gone, send refused). Unlike the other
     * failures nobody saw a menu, so the caller may ask again, or must say why the song is skipped.
     */
    final class NotPostedException extends FriendlyException
    {
        public NotPostedException(String message)
        {
            super(message, Severity.COMMON, null);
        }
    }

    /**
     * Posts the menu in the request channel.
     *
     * @param deadline how long people have to answer, or {@code null} for no deadline (asked one
     *                 song ahead; the song's turn decides)
     * @return completes with the chosen track, with empty for "Skip this song", or fails with a
     *         readable sentence (for example the deadline passing); the menu message says so itself.
     *         A menu that couldn't be posted fails with {@link NotPostedException}.
     */
    CompletableFuture<Optional<AudioTrack>> open(long guildId, long channelId, long requesterId, SpotifySong song,
                                                 List<Candidate> candidates, @Nullable Duration deadline);

    /**
     * Closes the guild's open menu, if any, showing {@code reason}.
     */
    void close(long guildId, String reason);

    /**
     * Closes the menu {@code open} returned {@code answer} for, if it is still open, showing
     * {@code reason}; a newer menu in the guild is left alone.
     */
    default void close(long guildId, CompletableFuture<Optional<AudioTrack>> answer, String reason)
    {
        close(guildId, reason);
    }
}
