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

import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;

import com.sedmelluq.discord.lavaplayer.source.AudioSourceManager;
import com.sedmelluq.discord.lavaplayer.tools.FriendlyException;
import com.sedmelluq.discord.lavaplayer.tools.FriendlyException.Severity;
import com.sedmelluq.discord.lavaplayer.track.AudioTrack;
import com.sedmelluq.discord.lavaplayer.track.AudioTrackInfo;
import com.sedmelluq.discord.lavaplayer.track.DelegatedAudioTrack;
import com.sedmelluq.discord.lavaplayer.track.InternalAudioTrack;
import com.sedmelluq.discord.lavaplayer.track.playback.LocalAudioTrackExecutor;

/**
 * A queued Spotify song: a placeholder that shows the Spotify song's title, artists, length,
 * link and artwork, and plays whichever YouTube track was picked for it.
 *
 * <p>Loading never searches YouTube. The pick is made elsewhere, just before the song plays,
 * and handed over with {@link #attachPick}. {@link #process} only waits for that pick and
 * delegates to it. If no pick was attached, or the pick failed or was cancelled, it throws a
 * COMMON {@link FriendlyException}: a normal return without playing would leave the player on
 * a track that never ends. An interrupt while waiting means the track was stopped, so
 * {@code process} returns quietly with the interrupt flag restored.
 *
 * <p>{@link #attachHandoff} is the variant the bot's player uses: instead of playing the pick
 * itself, {@code process} ends this placeholder without audio once the pick is ready, and the
 * player's owner starts the pick (through the yt-dlp library) from the placeholder's FINISHED
 * end event. That event comes from lavaplayer under its track-switch lock, and only while this
 * placeholder is still the active track, so a pick that arrives after a skip or stop can never
 * start playing.
 *
 * @author Arif Banai (arif-banai)
 */
public class SpotifyAudioTrack extends DelegatedAudioTrack
{
    static final String NOT_MATCHED = "Spotify song wasn't matched to YouTube.";

    private final SpotifySong song;
    private final SpotifyAudioSourceManager sourceManager;
    private volatile CompletableFuture<AudioTrack> pick;
    private volatile boolean handoff;

    /**
     * @param song the Spotify song this track stands for
     * @param sourceManager the manager that created this track
     */
    public SpotifyAudioTrack(SpotifySong song, SpotifyAudioSourceManager sourceManager)
    {
        super(new AudioTrackInfo(song.title(), song.artistsJoined(), song.lengthMs(), song.id(), false,
                song.url(), song.artworkUrl(), song.isrc()));
        this.song = song;
        this.sourceManager = sourceManager;
    }

    /**
     * @return the Spotify song this track stands for
     */
    public SpotifySong song()
    {
        return song;
    }

    /**
     * Hands over the YouTube track picked for this song. {@link #process} waits for it. A
     * failure's message is shown to the user, so it should be a readable sentence.
     *
     * @param pick completes with the track to play, or fails if none could be picked
     */
    public void attachPick(CompletableFuture<AudioTrack> pick)
    {
        this.handoff = false;
        this.pick = pick;
    }

    /**
     * Hands over the pick for the player's owner to swap in. {@link #process} waits for it like
     * {@link #attachPick}, and a failure is thrown the same way; but on success the placeholder
     * ends without audio (FINISHED) instead of playing the pick, and the owner reads the pick
     * with {@link #completedPick} when that end arrives.
     *
     * @param pick completes with the track to swap in, or fails if none could be picked
     */
    public void attachHandoff(CompletableFuture<AudioTrack> pick)
    {
        this.handoff = true;
        this.pick = pick;
    }

    /**
     * @return the attached pick if it has completed successfully, otherwise empty (none attached,
     *         still pending, failed or cancelled)
     */
    public Optional<AudioTrack> completedPick()
    {
        CompletableFuture<AudioTrack> future = pick;
        if(future == null || !future.isDone() || future.isCompletedExceptionally())
            return Optional.empty();
        return Optional.ofNullable(future.getNow(null));
    }

    @Override
    public void process(LocalAudioTrackExecutor executor) throws Exception
    {
        CompletableFuture<AudioTrack> future = pick;
        if(future == null)
            throw new FriendlyException(NOT_MATCHED, Severity.COMMON, null);

        AudioTrack picked;
        try
        {
            picked = future.get();
        }
        catch(InterruptedException e)
        {
            Thread.currentThread().interrupt(); // stopped while waiting
            return;
        }
        catch(CancellationException e)
        {
            throw new FriendlyException(NOT_MATCHED, Severity.COMMON, e);
        }
        catch(ExecutionException e)
        {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            String message = cause.getMessage() != null ? cause.getMessage() : NOT_MATCHED;
            throw new FriendlyException(message, Severity.COMMON, cause);
        }

        if(picked == null)
            throw new FriendlyException(NOT_MATCHED, Severity.COMMON, null);

        if(handoff)
        {
            // End without audio: the player reports FINISHED and its owner starts the pick.
            executor.getAudioBuffer().setTerminateOnEmpty();
            return;
        }

        if(!(picked instanceof InternalAudioTrack delegate))
            throw new FriendlyException(NOT_MATCHED, Severity.COMMON, null);

        processDelegate(delegate, executor);
    }

    /**
     * The clone keeps the song but not the pick: a pick future is single-use, and the caller
     * attaches a fresh one (reusing the picked video) when the clone is about to play.
     */
    @Override
    protected AudioTrack makeShallowClone()
    {
        return new SpotifyAudioTrack(song, sourceManager);
    }

    @Override
    public AudioSourceManager getSourceManager()
    {
        return sourceManager;
    }
}
