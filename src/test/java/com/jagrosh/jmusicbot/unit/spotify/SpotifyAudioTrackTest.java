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
package com.jagrosh.jmusicbot.unit.spotify;

import com.jagrosh.jmusicbot.audio.spotify.SpotifyApiClient;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyAudioSourceManager;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyAudioTrack;
import com.jagrosh.jmusicbot.audio.spotify.SpotifySong;
import com.sedmelluq.discord.lavaplayer.tools.FriendlyException;
import com.sedmelluq.discord.lavaplayer.track.AudioTrack;
import com.sedmelluq.discord.lavaplayer.track.AudioTrackInfo;
import com.sedmelluq.discord.lavaplayer.track.InternalAudioTrack;
import com.sedmelluq.discord.lavaplayer.track.playback.AudioFrameBuffer;
import com.sedmelluq.discord.lavaplayer.track.playback.LocalAudioTrackExecutor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * Tests {@link SpotifyAudioTrack}: the placeholder that plays whichever YouTube track was
 * picked for it, and fails loudly (never returns quietly) when there is none.
 *
 * @author Arif Banai (arif-banai)
 */
@DisplayName("SpotifyAudioTrack Tests")
class SpotifyAudioTrackTest
{
    private static final String NOT_MATCHED = "Spotify song wasn't matched to YouTube.";

    private SpotifyAudioSourceManager source;
    private SpotifySong song;
    private SpotifyAudioTrack track;
    private LocalAudioTrackExecutor executor;

    @BeforeEach
    void setUp()
    {
        source = new SpotifyAudioSourceManager(mock(SpotifyApiClient.class), 0);
        song = new SpotifySong("4cOdK2wGLETKBW3PvgPWqT", "Title", List.of("One", "Two"), 215_000L,
                "USRC17607839", "https://i.scdn.co/image/abc");
        track = new SpotifyAudioTrack(song, source);
        executor = mock(LocalAudioTrackExecutor.class);
    }

    @AfterEach
    void tearDown()
    {
        source.shutdown();
    }

    @Test
    @DisplayName("info comes from the Spotify song")
    void info()
    {
        AudioTrackInfo info = track.getInfo();

        assertEquals("Title", info.title);
        assertEquals("One, Two", info.author);
        assertEquals(215_000L, info.length);
        assertEquals("4cOdK2wGLETKBW3PvgPWqT", info.identifier);
        assertFalse(info.isStream);
        assertEquals("https://open.spotify.com/track/4cOdK2wGLETKBW3PvgPWqT", info.uri);
        assertEquals("https://i.scdn.co/image/abc", info.artworkUrl);
        assertEquals("USRC17607839", info.isrc);
        assertSame(song, track.song());
        assertSame(source, track.getSourceManager());
    }

    @Test
    @DisplayName("a completed pick is played through processDelegate")
    void completedPickDelegates() throws Exception
    {
        InternalAudioTrack picked = mock(InternalAudioTrack.class);
        track.attachPick(CompletableFuture.completedFuture(picked));

        track.process(executor);

        verify(picked).assignExecutor(executor, false);
        verify(picked).process(executor);
    }

    @Test
    @DisplayName("process waits for the pick to complete")
    void waitsForPick() throws Exception
    {
        CompletableFuture<AudioTrack> pick = new CompletableFuture<>();
        track.attachPick(pick);
        InternalAudioTrack picked = mock(InternalAudioTrack.class);

        AtomicReference<Throwable> thrown = new AtomicReference<>();
        CountDownLatch done = new CountDownLatch(1);
        Thread t = new Thread(() ->
        {
            try
            {
                track.process(executor);
            }
            catch(Throwable e)
            {
                thrown.set(e);
            }
            finally
            {
                done.countDown();
            }
        });
        t.start();

        assertFalse(done.await(150, TimeUnit.MILLISECONDS), "process returned before the pick completed");
        pick.complete(picked);

        assertTrue(done.await(2, TimeUnit.SECONDS));
        assertNull(thrown.get());
        verify(picked).process(executor);
    }

    @Test
    @DisplayName("an interrupt while waiting (track stopped) returns quietly with the flag restored")
    void interruptReturnsQuietly() throws Exception
    {
        CompletableFuture<AudioTrack> pick = new CompletableFuture<>();
        track.attachPick(pick);

        AtomicReference<Throwable> thrown = new AtomicReference<>();
        AtomicBoolean interruptRestored = new AtomicBoolean();
        CountDownLatch done = new CountDownLatch(1);
        Thread t = new Thread(() ->
        {
            try
            {
                track.process(executor);
                interruptRestored.set(Thread.currentThread().isInterrupted());
            }
            catch(Throwable e)
            {
                thrown.set(e);
            }
            finally
            {
                done.countDown();
            }
        });
        t.start();
        assertFalse(done.await(100, TimeUnit.MILLISECONDS));
        t.interrupt();

        assertTrue(done.await(2, TimeUnit.SECONDS));
        assertNull(thrown.get(), () -> "expected a quiet return, got " + thrown.get());
        assertTrue(interruptRestored.get(), "the interrupt flag must be restored after a quiet return");
        assertFalse(pick.isDone(), "the pick future must not be cancelled or completed by the track");
    }

    @Test
    @DisplayName("a failed pick throws a COMMON FriendlyException carrying the failure's message")
    void failedPickThrows()
    {
        IllegalStateException cause = new IllegalStateException("Couldn't find Title by One on YouTube, skipping.");
        track.attachPick(CompletableFuture.failedFuture(cause));

        FriendlyException e = assertThrows(FriendlyException.class, () -> track.process(executor));

        assertEquals("Couldn't find Title by One on YouTube, skipping.", e.getMessage());
        assertEquals(FriendlyException.Severity.COMMON, e.severity);
        assertSame(cause, e.getCause());
    }

    @Test
    @DisplayName("a failure without a message still gets a readable one")
    void failedPickWithoutMessage()
    {
        track.attachPick(CompletableFuture.failedFuture(new RuntimeException()));

        FriendlyException e = assertThrows(FriendlyException.class, () -> track.process(executor));

        assertEquals(NOT_MATCHED, e.getMessage());
    }

    @Test
    @DisplayName("a cancelled pick throws a COMMON FriendlyException")
    void cancelledPickThrows()
    {
        CompletableFuture<AudioTrack> pick = new CompletableFuture<>();
        pick.cancel(false);
        track.attachPick(pick);

        FriendlyException e = assertThrows(FriendlyException.class, () -> track.process(executor));

        assertEquals(NOT_MATCHED, e.getMessage());
        assertEquals(FriendlyException.Severity.COMMON, e.severity);
    }

    @Test
    @DisplayName("no pick attached throws, rather than returning without playing")
    void noPickThrows()
    {
        FriendlyException e = assertThrows(FriendlyException.class, () -> track.process(executor));

        assertEquals(NOT_MATCHED, e.getMessage());
        assertEquals(FriendlyException.Severity.COMMON, e.severity);
    }

    @Test
    @DisplayName("a pick that completes with null throws")
    void nullPickThrows()
    {
        track.attachPick(CompletableFuture.completedFuture(null));

        FriendlyException e = assertThrows(FriendlyException.class, () -> track.process(executor));

        assertEquals(NOT_MATCHED, e.getMessage());
    }

    @Test
    @DisplayName("a pick that can't be delegated to throws")
    void nonInternalPickThrows()
    {
        track.attachPick(CompletableFuture.completedFuture(mock(AudioTrack.class)));

        assertThrows(FriendlyException.class, () -> track.process(executor));
    }

    @Test
    @DisplayName("makeClone keeps the song but not the pick")
    void cloneKeepsSongNotPick()
    {
        track.attachPick(CompletableFuture.completedFuture(mock(InternalAudioTrack.class)));
        track.setUserData("data");

        SpotifyAudioTrack clone = assertInstanceOf(SpotifyAudioTrack.class, track.makeClone());

        assertSame(song, clone.song());
        assertEquals("data", clone.getUserData());
        FriendlyException e = assertThrows(FriendlyException.class, () -> clone.process(executor));
        assertEquals(NOT_MATCHED, e.getMessage());
    }

    // ---- hand-off: the player's owner swaps the placeholder for the pick ----

    @Test
    @DisplayName("hand-off: a completed pick ends the placeholder without audio instead of playing the pick")
    void handoffEndsWithoutAudio() throws Exception
    {
        InternalAudioTrack picked = mock(InternalAudioTrack.class);
        AudioFrameBuffer buffer = mock(AudioFrameBuffer.class);
        when(executor.getAudioBuffer()).thenReturn(buffer);
        assertTrue(track.completedPick().isEmpty());
        track.attachHandoff(CompletableFuture.completedFuture(picked));

        track.process(executor);

        verify(buffer).setTerminateOnEmpty();
        verifyNoInteractions(picked);
        assertSame(picked, track.completedPick().orElseThrow());
    }

    @Test
    @DisplayName("hand-off: process waits for the pick, a failure throws its message, an interrupt returns quietly")
    void handoffWaitsAndFails() throws Exception
    {
        CompletableFuture<AudioTrack> pick = new CompletableFuture<>();
        track.attachHandoff(pick);
        AtomicReference<Throwable> thrown = new AtomicReference<>();
        CountDownLatch done = new CountDownLatch(1);
        Thread t = new Thread(() ->
        {
            try
            {
                track.process(executor);
            }
            catch(Throwable e)
            {
                thrown.set(e);
            }
            finally
            {
                done.countDown();
            }
        });
        t.start();
        assertFalse(done.await(100, TimeUnit.MILLISECONDS));

        pick.completeExceptionally(new IllegalStateException("Couldn't find Title by One on YouTube, skipping."));

        assertTrue(done.await(2, TimeUnit.SECONDS));
        assertInstanceOf(FriendlyException.class, thrown.get());
        assertEquals("Couldn't find Title by One on YouTube, skipping.", thrown.get().getMessage());
        assertTrue(track.completedPick().isEmpty());
    }

    @Test
    @DisplayName("hand-off: clones drop it like a pick")
    void handoffNotCloned()
    {
        track.attachHandoff(CompletableFuture.completedFuture(mock(InternalAudioTrack.class)));

        SpotifyAudioTrack clone = (SpotifyAudioTrack) track.makeClone();

        assertTrue(clone.completedPick().isEmpty());
        assertThrows(FriendlyException.class, () -> clone.process(executor));
    }
}
