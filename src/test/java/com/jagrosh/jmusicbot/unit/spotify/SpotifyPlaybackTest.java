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

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jagrosh.jmusicbot.audio.RequestMetadata;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyApiClient;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyAudioSourceManager;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyAudioTrack;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyMatchMenu;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyMatchResolver;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyMatchResolver.Candidate;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyMatchResolver.Confident;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyMatchResolver.NotFound;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyMatchResolver.Resolution;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyMatchResolver.Unsure;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyOrigin;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyPlayback;
import com.jagrosh.jmusicbot.audio.spotify.SpotifySong;
import com.jagrosh.jmusicbot.testutil.audio.FakeSourceTrack;
import com.jagrosh.jmusicbot.utils.FormatUtil;
import com.sedmelluq.discord.lavaplayer.tools.FriendlyException;
import com.sedmelluq.discord.lavaplayer.track.AudioTrack;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * Tests {@link SpotifyPlayback}: picking the YouTube video for a queued Spotify song one song
 * ahead, at its turn, and dropping picks that are no longer wanted.
 *
 * @author Arif Banai (arif-banai)
 */
@DisplayName("SpotifyPlayback Tests")
class SpotifyPlaybackTest
{
    private static final long GUILD_ID = 99L;
    private static final long CHANNEL_ID = 42L;
    private static final long REQUESTER_ID = 7L;

    private SpotifyAudioSourceManager source;
    private SpotifyMatchResolver resolver;
    private List<String> posts;
    private FakeMenu menu;
    /** The playback's clock, in Unix ms, for the menu window; tests move it by hand. */
    private final java.util.concurrent.atomic.AtomicLong now = new java.util.concurrent.atomic.AtomicLong(1_000_000L);
    /** Menu-window timers the playback asked for, run by hand. */
    private final List<Timer> timers = new CopyOnWriteArrayList<>();

    private record Timer(Duration delay, Runnable task) {}

    @BeforeEach
    void setUp()
    {
        source = new SpotifyAudioSourceManager(mock(SpotifyApiClient.class), 0);
        resolver = mock(SpotifyMatchResolver.class);
        posts = new CopyOnWriteArrayList<>();
        menu = new FakeMenu();
    }

    @AfterEach
    void tearDown()
    {
        source.shutdown();
    }

    private static SpotifySong song(String id, String title, String... artists)
    {
        return new SpotifySong(id, title, List.of(artists), 200_000L, null, "https://i.scdn.co/image/" + id);
    }

    private static final SpotifySong SONG = song("4cOdK2wGLETKBW3PvgPWqT", "Song", "Artist");
    private static final SpotifySong OTHER = song("0VjIjW4GlUZAMYd2vXMi3b", "Other", "Someone");

    private SpotifyAudioTrack queued(SpotifySong song)
    {
        SpotifyAudioTrack track = new SpotifyAudioTrack(song, source);
        track.setUserData(requestMetadata());
        return track;
    }

    private static RequestMetadata requestMetadata()
    {
        return new RequestMetadata(new RequestMetadata.UserInfo(REQUESTER_ID, "requester", "0000", null),
                new RequestMetadata.RequestInfo("https://open.spotify.com/track/x", "https://open.spotify.com/track/x"),
                CHANNEL_ID);
    }

    private SpotifyPlayback playback()
    {
        return playback(null, true, Duration.ofSeconds(30));
    }

    private SpotifyPlayback playback(SpotifyMatchMenu prompts, boolean ask, Duration searchTimeout)
    {
        return new SpotifyPlayback(GUILD_ID, resolver, prompts, (channel, text) -> posts.add(channel + ":" + text),
                ask, searchTimeout, now::get, (delay, task) -> timers.add(new Timer(delay, task)));
    }

    private void resolves(SpotifySong song, CompletableFuture<Resolution> result)
    {
        when(resolver.resolve(song)).thenReturn(result);
    }

    private static FakeSourceTrack video(String id)
    {
        return FakeSourceTrack.youtube(id, "Song (Official Audio)", "Artist - Topic", 200_000L);
    }

    private static String failureMessage(CompletableFuture<AudioTrack> pick)
    {
        ExecutionException e = assertThrows(ExecutionException.class, () -> pick.get(2, TimeUnit.SECONDS));
        return e.getCause().getMessage();
    }

    private static void assertCarriesOrigin(AudioTrack track, SpotifySong song)
    {
        RequestMetadata rm = track.getUserData(RequestMetadata.class);
        assertNotNull(rm);
        assertEquals(SpotifyOrigin.of(song), rm.spotify);
        assertEquals(CHANNEL_ID, rm.channelId);
        assertEquals(REQUESTER_ID, rm.getOwner());
    }

    @Nested
    @DisplayName("Picking at the song's turn")
    class PickNow
    {
        @Test
        @DisplayName("a confident match completes with a fresh YouTube clone that carries the Spotify song")
        void confidentGivesClone() throws Exception
        {
            FakeSourceTrack yt = video("dQw4w9WgXcQ");
            resolves(SONG, CompletableFuture.completedFuture(new Confident(yt)));
            SpotifyPlayback playback = playback();

            AudioTrack picked = playback.pickNow(queued(SONG), false).get(2, TimeUnit.SECONDS);

            assertNotSame(yt, picked);
            assertEquals("youtube", picked.getSourceManager().getSourceName());
            assertEquals("dQw4w9WgXcQ", picked.getIdentifier());
            assertCarriesOrigin(picked, SONG);
            assertTrue(posts.isEmpty());
        }

        @Test
        @DisplayName("readyPick is empty before a pick, then gives a fresh clone each time without searching again")
        void readyPickReusesPick() throws Exception
        {
            resolves(SONG, CompletableFuture.completedFuture(new Confident(video("dQw4w9WgXcQ"))));
            SpotifyPlayback playback = playback();
            SpotifyAudioTrack first = queued(SONG);
            assertTrue(playback.readyPick(first).isEmpty());

            playback.pickNow(first, false).get(2, TimeUnit.SECONDS);
            AudioTrack again = playback.readyPick(queued(SONG)).orElseThrow();
            AudioTrack third = playback.readyPick(queued(SONG)).orElseThrow();

            assertNotSame(again, third);
            assertCarriesOrigin(again, SONG);
            verify(resolver, times(1)).resolve(any());
        }

        @Test
        @DisplayName("NotFound fails the pick and tells the request channel")
        void notFoundSkips()
        {
            resolves(SONG, CompletableFuture.completedFuture(new NotFound()));

            CompletableFuture<AudioTrack> pick = playback().pickNow(queued(SONG), true);

            assertEquals("Couldn't find Song by Artist on YouTube, skipping.", failureMessage(pick));
            assertEquals(List.of(CHANNEL_ID + ":Couldn't find Song by Artist on YouTube, skipping."), posts);
        }

        @Test
        @DisplayName("Unsure with no menu yet (Task 10) skips like NotFound")
        void unsureWithoutMenuSkips()
        {
            resolves(SONG, CompletableFuture.completedFuture(unsure()));

            CompletableFuture<AudioTrack> pick = playback().pickNow(queued(SONG), true);

            assertEquals("Couldn't find Song by Artist on YouTube, skipping.", failureMessage(pick));
            assertEquals(1, posts.size());
        }

        @Test
        @DisplayName("Unsure with askWhenUnsure off skips like NotFound and opens no menu")
        void unsureAskOffSkips()
        {
            resolves(SONG, CompletableFuture.completedFuture(unsure()));

            CompletableFuture<AudioTrack> pick = playback(menu, false, Duration.ofSeconds(30)).pickNow(queued(SONG), true);

            assertEquals("Couldn't find Song by Artist on YouTube, skipping.", failureMessage(pick));
            assertTrue(menu.opened.isEmpty());
        }

        @Test
        @DisplayName("a failed search passes its readable message on")
        void searchFailureMessage()
        {
            resolves(SONG, CompletableFuture.failedFuture(
                    new FriendlyException("Couldn't search YouTube for Song.", FriendlyException.Severity.COMMON, null)));

            CompletableFuture<AudioTrack> pick = playback().pickNow(queued(SONG), true);

            assertEquals("Couldn't search YouTube for Song.", failureMessage(pick));
            assertEquals(List.of(CHANNEL_ID + ":Couldn't search YouTube for Song."), posts);
        }

        @Test
        @DisplayName("a search that never answers fails readably after the bound")
        void searchTimesOut()
        {
            resolves(SONG, new CompletableFuture<>());

            CompletableFuture<AudioTrack> pick = playback(null, true, Duration.ofMillis(50)).pickNow(queued(SONG), true);

            assertEquals("Searching YouTube for Song took too long, skipping.", failureMessage(pick));
            assertEquals(List.of(CHANNEL_ID + ":Searching YouTube for Song took too long, skipping."), posts);
        }

        @Test
        @DisplayName("a song with no request channel fails without posting")
        void noChannelNoPost()
        {
            resolves(SONG, CompletableFuture.completedFuture(new NotFound()));
            SpotifyAudioTrack track = new SpotifyAudioTrack(SONG, source); // no user data, as from a default playlist

            CompletableFuture<AudioTrack> pick = playback().pickNow(track, true);

            assertEquals("Couldn't find Song by Artist on YouTube, skipping.", failureMessage(pick));
            assertTrue(posts.isEmpty());
        }

        @Test
        @DisplayName("a pick dropped while searching is cancelled, and its late result neither posts nor caches")
        void droppedPickIsSilent()
        {
            CompletableFuture<Resolution> search = new CompletableFuture<>();
            resolves(SONG, search);
            SpotifyPlayback playback = playback();
            SpotifyAudioTrack track = queued(SONG);
            CompletableFuture<AudioTrack> pick = playback.pickNow(track, true);

            playback.drop(track);
            search.complete(new NotFound());

            assertTrue(pick.isCompletedExceptionally());
            assertTrue(posts.isEmpty());
        }

        @Test
        @DisplayName("cancelAll cancels the pending pick quietly")
        void cancelAllIsSilent()
        {
            CompletableFuture<Resolution> search = new CompletableFuture<>();
            resolves(SONG, search);
            SpotifyPlayback playback = playback();
            CompletableFuture<AudioTrack> pick = playback.pickNow(queued(SONG), true);

            playback.cancelAll();
            search.complete(new NotFound());

            assertTrue(pick.isCompletedExceptionally());
            assertTrue(posts.isEmpty());
        }
    }

    @Nested
    @DisplayName("One song ahead")
    class Prefetch
    {
        @Test
        @DisplayName("queuing Spotify songs searches nothing; prefetch searches the queue head only, once")
        void prefetchHeadOnly()
        {
            resolves(SONG, new CompletableFuture<>());
            SpotifyPlayback playback = playback();
            SpotifyAudioTrack head = queued(SONG);
            List<SpotifyAudioTrack> playlist = new ArrayList<>();
            for (int i = 0; i < 300; i++)
                playlist.add(queued(OTHER));
            verifyNoInteractions(resolver);

            playback.prefetch(head);
            playback.prefetch(head);

            verify(resolver, times(1)).resolve(SONG);
            verifyNoMoreInteractions(resolver);
        }

        @Test
        @DisplayName("prefetch ignores a non-Spotify head and an empty queue")
        void prefetchIgnoresOthers()
        {
            SpotifyPlayback playback = playback();

            playback.prefetch(null);
            playback.prefetch(video("dQw4w9WgXcQ"));

            verifyNoInteractions(resolver);
        }

        @Test
        @DisplayName("a prefetched confident pick is ready at the song's turn without a second search")
        void prefetchedPickReady() throws Exception
        {
            resolves(SONG, CompletableFuture.completedFuture(new Confident(video("dQw4w9WgXcQ"))));
            SpotifyPlayback playback = playback();
            SpotifyAudioTrack head = queued(SONG);

            playback.prefetch(head);
            AudioTrack ready = playback.readyPick(head).orElseThrow();

            assertCarriesOrigin(ready, SONG);
            verify(resolver, times(1)).resolve(SONG);
        }

        @Test
        @DisplayName("a pending pick for a song that's no longer next is dropped: its turn searches afresh")
        void noLongerNextDropped()
        {
            CompletableFuture<Resolution> first = new CompletableFuture<>();
            when(resolver.resolve(SONG)).thenReturn(first, new CompletableFuture<>());
            resolves(OTHER, new CompletableFuture<>());
            SpotifyPlayback playback = playback();
            SpotifyAudioTrack a = queued(SONG);

            playback.prefetch(a);
            playback.prefetch(queued(OTHER));
            playback.pickNow(a, true);

            verify(resolver, times(2)).resolve(SONG);
            verify(resolver, times(1)).resolve(OTHER);
        }

        @Test
        @DisplayName("a prefetched NotFound is only reported at the song's turn")
        void prefetchedNotFoundReportedAtTurn()
        {
            resolves(SONG, CompletableFuture.completedFuture(new NotFound()));
            SpotifyPlayback playback = playback();
            SpotifyAudioTrack head = queued(SONG);

            playback.prefetch(head);
            assertTrue(posts.isEmpty());
            CompletableFuture<AudioTrack> pick = playback.pickNow(head, true);

            assertEquals("Couldn't find Song by Artist on YouTube, skipping.", failureMessage(pick));
            assertEquals(1, posts.size());
            verify(resolver, times(1)).resolve(SONG);
        }
    }

    @Nested
    @DisplayName("Pick-a-match menu seam (Task 10)")
    class Menu
    {
        @Test
        @DisplayName("Unsure ahead of time opens the menu with no deadline; open 60 s or more and unanswered at the turn, it's skipped and closed")
        void unansweredAtTurnSkipped()
        {
            resolves(SONG, CompletableFuture.completedFuture(unsure()));
            SpotifyPlayback playback = playback(menu, true, Duration.ofSeconds(30));
            SpotifyAudioTrack head = queued(SONG);

            playback.prefetch(head);
            assertEquals(1, menu.opened.size());
            assertNull(menu.opened.get(0).deadline);
            assertEquals(CHANNEL_ID, menu.opened.get(0).channelId);
            assertEquals(REQUESTER_ID, menu.opened.get(0).requesterId);

            now.addAndGet(61_000L);
            CompletableFuture<AudioTrack> pick = playback.pickNow(head, true);

            assertEquals("No one picked a match for Song, skipped.", failureMessage(pick));
            assertEquals(List.of("No one picked a match for Song, skipped."), menu.closed);
            assertTrue(posts.isEmpty()); // the closed menu says it
        }

        @Test
        @DisplayName("an ahead menu open exactly 60 s at the turn is skipped then too")
        void aheadMenuOpenExactlyFullWindowSkipped()
        {
            resolves(SONG, CompletableFuture.completedFuture(unsure()));
            SpotifyPlayback playback = playback(menu, true, Duration.ofSeconds(30));
            SpotifyAudioTrack head = queued(SONG);
            playback.prefetch(head);

            now.addAndGet(60_000L);
            CompletableFuture<AudioTrack> pick = playback.pickNow(head, true);

            assertEquals("No one picked a match for Song, skipped.", failureMessage(pick));
            assertTrue(timers.isEmpty());
        }

        @Test
        @DisplayName("an ahead menu open less than 60 s at the turn stays open; an answer after the turn plays the pick")
        void shortAheadWindowStaysOpen() throws Exception
        {
            resolves(SONG, CompletableFuture.completedFuture(unsure()));
            SpotifyPlayback playback = playback(menu, true, Duration.ofSeconds(30));
            SpotifyAudioTrack head = queued(SONG);
            playback.prefetch(head);

            now.addAndGet(5_000L); // the song before it ended 5 s after the menu was posted
            CompletableFuture<AudioTrack> pick = playback.pickNow(head, true);

            assertFalse(pick.isDone(), "the placeholder waits, as for a menu asked at the turn");
            assertTrue(menu.closed.isEmpty());
            assertEquals(1, menu.opened.size(), "the same menu, not a second one");
            assertEquals(List.of(Duration.ofSeconds(55)), timers.stream().map(Timer::delay).toList(),
                    "the rest of its 60 s, counted from posting");

            menu.opened.get(0).answer.complete(Optional.of(video("chosen00000")));

            AudioTrack picked = pick.get(2, TimeUnit.SECONDS);
            assertEquals("chosen00000", picked.getIdentifier());
            assertCarriesOrigin(picked, SONG);
            timers.get(0).task().run(); // the window ending later does nothing
            assertTrue(menu.closed.isEmpty());
            assertTrue(posts.isEmpty());
        }

        @Test
        @DisplayName("an ahead menu kept open past its turn expires at posting + 60 s: skipped and closed")
        void shortAheadWindowExpiresAtPostingPlus60s()
        {
            resolves(SONG, CompletableFuture.completedFuture(unsure()));
            SpotifyPlayback playback = playback(menu, true, Duration.ofSeconds(30));
            SpotifyAudioTrack head = queued(SONG);
            playback.prefetch(head);
            now.addAndGet(20_000L);
            CompletableFuture<AudioTrack> pick = playback.pickNow(head, true);
            assertEquals(Duration.ofSeconds(40), timers.get(0).delay());

            now.addAndGet(40_000L);
            timers.get(0).task().run();

            assertEquals("No one picked a match for Song, skipped.", failureMessage(pick));
            assertEquals(List.of("No one picked a match for Song, skipped."), menu.closed);
            assertTrue(posts.isEmpty()); // the closed menu says it
            menu.opened.get(0).answer.complete(Optional.of(video("tooLate0000")));
            assertTrue(pick.isCompletedExceptionally(), "a late answer changes nothing");
        }

        @Test
        @DisplayName("an ahead menu still being posted when the turn comes gets its full 60 s")
        void aheadMenuPostedAfterTurnGetsFullWindow()
        {
            resolves(SONG, CompletableFuture.completedFuture(unsure()));
            SpotifyPlayback playback = playback(menu, true, Duration.ofSeconds(30));
            SpotifyAudioTrack head = queued(SONG);
            CompletableFuture<AudioTrack>[] pick = new CompletableFuture[1];
            menu.beforeOpen = () -> pick[0] = playback.pickNow(head, true);

            playback.prefetch(head);

            assertFalse(pick[0].isDone());
            assertEquals(List.of(Duration.ofSeconds(60)), timers.stream().map(Timer::delay).toList());
        }

        @Test
        @DisplayName("Unsure at the turn with no earlier menu asks now with a 60 s deadline, and the choice plays")
        void askAtTurn() throws Exception
        {
            resolves(SONG, CompletableFuture.completedFuture(unsure()));
            SpotifyPlayback playback = playback(menu, true, Duration.ofSeconds(30));
            SpotifyAudioTrack track = queued(SONG);

            CompletableFuture<AudioTrack> pick = playback.pickNow(track, false);
            assertEquals(Duration.ofSeconds(60), menu.opened.get(0).deadline);
            assertFalse(pick.isDone());
            FakeSourceTrack chosen = video("chosen00000");
            menu.opened.get(0).answer.complete(Optional.of(chosen));

            AudioTrack picked = pick.get(2, TimeUnit.SECONDS);
            assertEquals("chosen00000", picked.getIdentifier());
            assertNotSame(chosen, picked);
            assertCarriesOrigin(picked, SONG);
            assertTrue(playback.readyPick(queued(SONG)).isPresent());
        }

        @Test
        @DisplayName("an answer given ahead of time is ready at the turn")
        void answeredAhead()
        {
            resolves(SONG, CompletableFuture.completedFuture(unsure()));
            SpotifyPlayback playback = playback(menu, true, Duration.ofSeconds(30));
            SpotifyAudioTrack head = queued(SONG);

            playback.prefetch(head);
            menu.opened.get(0).answer.complete(Optional.of(video("chosen00000")));

            assertEquals("chosen00000", playback.readyPick(head).orElseThrow().getIdentifier());
        }

        @Test
        @DisplayName("Skip this song fails the pick without posting")
        void skipChosen()
        {
            resolves(SONG, CompletableFuture.completedFuture(unsure()));
            SpotifyPlayback playback = playback(menu, true, Duration.ofSeconds(30));

            CompletableFuture<AudioTrack> pick = playback.pickNow(queued(SONG), false);
            menu.opened.get(0).answer.complete(Optional.empty());

            assertTrue(pick.isCompletedExceptionally());
            assertTrue(posts.isEmpty());
        }

        @Test
        @DisplayName("a menu deadline passing fails the pick with the menu's message, without posting")
        void deadlinePassed()
        {
            resolves(SONG, CompletableFuture.completedFuture(unsure()));
            SpotifyPlayback playback = playback(menu, true, Duration.ofSeconds(30));

            CompletableFuture<AudioTrack> pick = playback.pickNow(queued(SONG), false);
            menu.opened.get(0).answer.completeExceptionally(new FriendlyException(
                    "No one picked a match for Song, skipped.", FriendlyException.Severity.COMMON, null));

            assertEquals("No one picked a match for Song, skipped.", failureMessage(pick));
            assertTrue(posts.isEmpty());
        }

        @Test
        @DisplayName("a menu for a song that's no longer next is closed")
        void menuClosedWhenNoLongerNext()
        {
            resolves(SONG, CompletableFuture.completedFuture(unsure()));
            resolves(OTHER, new CompletableFuture<>());
            SpotifyPlayback playback = playback(menu, true, Duration.ofSeconds(30));

            playback.prefetch(queued(SONG));
            playback.prefetch(queued(OTHER));

            assertEquals(1, menu.closed.size());
        }

        @Test
        @DisplayName("cancelAll closes an open menu")
        void cancelAllClosesMenu()
        {
            resolves(SONG, CompletableFuture.completedFuture(unsure()));
            SpotifyPlayback playback = playback(menu, true, Duration.ofSeconds(30));

            playback.prefetch(queued(SONG));
            playback.cancelAll();

            assertEquals(List.of("Stopped."), menu.closed);
        }
    }

    @Nested
    @DisplayName("Carried from the Task 9 review")
    class Carried
    {
        @Test
        @DisplayName("a turn replaced by another song's turn is only abandoned, then settled by its own drop")
        void abandonedTurnSettledOnDrop()
        {
            resolves(SONG, new CompletableFuture<>());
            resolves(OTHER, new CompletableFuture<>());
            SpotifyPlayback playback = playback();
            SpotifyAudioTrack first = queued(SONG);
            CompletableFuture<AudioTrack> abandoned = playback.pickNow(first, true);

            CompletableFuture<AudioTrack> replacing = playback.pickNow(queued(OTHER), true);
            assertFalse(abandoned.isDone(), "not failed while the replace is still landing");

            playback.drop(first); // the replaced placeholder's REPLACED end
            assertTrue(abandoned.isDone(), "its waiting placeholder must never block forever");
            assertFalse(replacing.isDone());
            assertTrue(posts.isEmpty());
        }

        @Test
        @DisplayName("cancelAll also settles abandoned turns")
        void cancelAllSettlesAbandoned()
        {
            resolves(SONG, new CompletableFuture<>());
            resolves(OTHER, new CompletableFuture<>());
            SpotifyPlayback playback = playback();
            CompletableFuture<AudioTrack> abandoned = playback.pickNow(queued(SONG), true);
            CompletableFuture<AudioTrack> replacing = playback.pickNow(queued(OTHER), true);

            playback.cancelAll();

            assertTrue(abandoned.isDone());
            assertTrue(replacing.isDone());
        }

        @Test
        @DisplayName("a menu posted after its song's turn already settled is closed, not left open")
        void lateMenuClosedAfterTurnSettled()
        {
            resolves(SONG, CompletableFuture.completedFuture(unsure()));
            SpotifyPlayback playback = playback(menu, true, Duration.ofSeconds(30));
            SpotifyAudioTrack head = queued(SONG);
            List<CompletableFuture<AudioTrack>> pick = new ArrayList<>();
            // The song's turn arrives, and is skipped, between reserving the menu and posting it.
            menu.beforeOpen = () ->
            {
                pick.add(playback.pickNow(head, true));
                playback.drop(head);
            };

            playback.prefetch(head);

            assertTrue(pick.get(0).isCancelled());
            assertEquals(1, menu.opened.size());
            assertEquals("close:Skipped.", menu.events.get(menu.events.size() - 1),
                    "the menu posted late must be closed after it was posted: " + menu.events);
        }

        @Test
        @DisplayName("a failed ahead-of-time search is searched again at the song's turn")
        void failedAheadSearchRetried() throws Exception
        {
            CompletableFuture<Resolution> failed = CompletableFuture.failedFuture(new FriendlyException(
                    "Couldn't search YouTube for Song.", FriendlyException.Severity.COMMON, null));
            CompletableFuture<Resolution> found = CompletableFuture.completedFuture(new Confident(video("dQw4w9WgXcQ")));
            when(resolver.resolve(SONG)).thenReturn(failed, found);
            SpotifyPlayback playback = playback();
            SpotifyAudioTrack head = queued(SONG);

            playback.prefetch(head);
            AudioTrack picked = playback.pickNow(head, true).get(2, TimeUnit.SECONDS);

            assertEquals("dQw4w9WgXcQ", picked.getIdentifier());
            verify(resolver, times(2)).resolve(SONG);
            assertTrue(posts.isEmpty());
        }

        @Test
        @DisplayName("Skip this song on a menu asked one song ahead hands the queued song to the skip handler")
        void skipAheadRemovesQueuedSong()
        {
            resolves(SONG, CompletableFuture.completedFuture(unsure()));
            SpotifyPlayback playback = playback(menu, true, Duration.ofSeconds(30));
            List<SpotifyAudioTrack> skipped = new CopyOnWriteArrayList<>();
            playback.setOnSkipChosen(skipped::add);
            SpotifyAudioTrack head = queued(SONG);

            playback.prefetch(head);
            menu.opened.get(0).answer.complete(Optional.empty());

            assertEquals(List.of(head), skipped);
            assertTrue(playback.readyPick(head).isEmpty());
            assertTrue(posts.isEmpty());
        }

        @Test
        @DisplayName("Skip this song landing after the song was pulled for its turn skips it quietly, without asking again")
        void skipAfterPulledSkipsQuietly()
        {
            resolves(SONG, CompletableFuture.completedFuture(unsure()));
            SpotifyPlayback playback = playback(menu, true, Duration.ofSeconds(30));
            List<SpotifyAudioTrack> skipped = new CopyOnWriteArrayList<>();
            playback.setOnSkipChosen(skipped::add);
            SpotifyAudioTrack head = queued(SONG);
            playback.prefetch(head);
            CompletableFuture<AudioTrack> pick = playback.pickNow(head, false); // pulled; no song played meanwhile

            menu.opened.get(0).answer.complete(Optional.empty()); // Skip this song lands at its turn

            assertEquals("Skipped Song.", failureMessage(pick));
            assertTrue(posts.isEmpty());
            assertEquals(1, menu.opened.size(), "never asked again");
            verify(resolver, times(1)).resolve(SONG);
        }
    }

    @Nested
    @DisplayName("Fix round 1")
    class FixRound1
    {
        @Test
        @DisplayName("no ahead search (or second menu) starts while a song waits for its own pick")
        void noPrefetchDuringTurn()
        {
            resolves(SONG, CompletableFuture.completedFuture(unsure()));
            resolves(OTHER, CompletableFuture.completedFuture(unsure()));
            SpotifyPlayback playback = playback(menu, true, Duration.ofSeconds(30));
            playback.pickNow(queued(SONG), false); // its turn: menu with a 60 s deadline

            playback.prefetch(queued(OTHER));

            verify(resolver, never()).resolve(OTHER);
            assertEquals(1, menu.opened.size());
            assertTrue(menu.closed.isEmpty());
        }

        @Test
        @DisplayName("a menu is closed by its own answer, not whatever menu the guild has open")
        void closesByOwnAnswer()
        {
            resolves(SONG, CompletableFuture.completedFuture(unsure()));
            resolves(OTHER, new CompletableFuture<>());
            SpotifyPlayback playback = playback(menu, true, Duration.ofSeconds(30));

            playback.prefetch(queued(SONG));
            playback.prefetch(queued(OTHER));

            assertEquals(List.of(menu.opened.get(0).answer), menu.closedHandles);
        }

        @Test
        @DisplayName("a menu asked ahead that couldn't be posted is asked again at the song's turn, with a deadline")
        void unpostedAheadMenuReaskedAtTurn() throws Exception
        {
            resolves(SONG, CompletableFuture.completedFuture(unsure()));
            SpotifyPlayback playback = playback(menu, true, Duration.ofSeconds(30));
            menu.nextAnswers.add(CompletableFuture.failedFuture(new SpotifyMatchMenu.NotPostedException(
                    "Couldn't post the pick-a-match menu for Song, skipping.")));
            SpotifyAudioTrack head = queued(SONG);
            playback.prefetch(head);

            CompletableFuture<AudioTrack> pick = playback.pickNow(head, true);

            assertEquals(2, menu.opened.size());
            assertEquals(Duration.ofSeconds(60), menu.opened.get(1).deadline);
            assertFalse(pick.isDone());
            menu.opened.get(1).answer.complete(Optional.of(video("chosen00000")));
            assertEquals("chosen00000", pick.get(2, TimeUnit.SECONDS).getIdentifier());
            assertTrue(posts.isEmpty());
        }

        @Test
        @DisplayName("an ahead menu whose post fails after the turn began is asked again too")
        void lateUnpostedAheadMenuReasked()
        {
            resolves(SONG, CompletableFuture.completedFuture(unsure()));
            SpotifyPlayback playback = playback(menu, true, Duration.ofSeconds(30));
            SpotifyAudioTrack head = queued(SONG);
            playback.prefetch(head);
            CompletableFuture<AudioTrack> pick = playback.pickNow(head, false);

            menu.opened.get(0).answer.completeExceptionally(new SpotifyMatchMenu.NotPostedException(
                    "Couldn't post the pick-a-match menu for Song, skipping."));

            assertEquals(2, menu.opened.size());
            assertFalse(pick.isDone());
        }

        @Test
        @DisplayName("if asking again can't be posted either, the song is skipped with a channel message")
        void reaskUnpostedSkipsWithMessage()
        {
            resolves(SONG, CompletableFuture.completedFuture(unsure()));
            SpotifyPlayback playback = playback(menu, true, Duration.ofSeconds(30));
            String cantPost = "Couldn't post the pick-a-match menu for Song, skipping.";
            menu.nextAnswers.add(CompletableFuture.failedFuture(new SpotifyMatchMenu.NotPostedException(cantPost)));
            menu.nextAnswers.add(CompletableFuture.failedFuture(new SpotifyMatchMenu.NotPostedException(cantPost)));
            SpotifyAudioTrack head = queued(SONG);
            playback.prefetch(head);

            CompletableFuture<AudioTrack> pick = playback.pickNow(head, true);

            assertEquals(cantPost, failureMessage(pick));
            assertEquals(List.of(CHANNEL_ID + ":" + cantPost), posts);
            assertEquals(2, menu.opened.size());
        }

        @Test
        @DisplayName("a turn menu that can't be posted skips the song with a channel message (no endless re-asking)")
        void turnMenuUnpostedSkipsWithMessage()
        {
            resolves(SONG, CompletableFuture.completedFuture(unsure()));
            SpotifyPlayback playback = playback(menu, true, Duration.ofSeconds(30));
            String cantPost = "Couldn't post the pick-a-match menu for Song, skipping.";
            menu.nextAnswers.add(CompletableFuture.failedFuture(new SpotifyMatchMenu.NotPostedException(cantPost)));

            CompletableFuture<AudioTrack> pick = playback.pickNow(queued(SONG), false);

            assertEquals(cantPost, failureMessage(pick));
            assertEquals(List.of(CHANNEL_ID + ":" + cantPost), posts);
            assertEquals(1, menu.opened.size());
        }
    }

    @Nested
    @DisplayName("Display and metadata")
    class Display
    {
        @Test
        @DisplayName("RequestMetadata JSON round-trips with and without a Spotify origin; older JSON loads with none")
        void requestMetadataJson() throws Exception
        {
            ObjectMapper mapper = new ObjectMapper();
            RequestMetadata plain = requestMetadata();
            RequestMetadata withOrigin = plain.withSpotify(SpotifyOrigin.of(SONG));

            RequestMetadata plainBack = mapper.readValue(plain.toString(), RequestMetadata.class);
            RequestMetadata originBack = mapper.readValue(withOrigin.toString(), RequestMetadata.class);
            RequestMetadata older = mapper.readValue(
                    "{\"user\":{\"id\":7,\"username\":\"requester\",\"discrim\":\"0000\",\"avatar\":null},"
                            + "\"requestInfo\":{\"query\":\"q\",\"url\":\"u\",\"startTimestamp\":0},\"channelId\":42}",
                    RequestMetadata.class);

            assertFalse(plain.toString().contains("\"spotify\""), "no spotify field when there is no origin");
            assertNull(plainBack.spotify);
            assertEquals(SpotifyOrigin.of(SONG), originBack.spotify);
            assertEquals(CHANNEL_ID, originBack.channelId);
            assertEquals(REQUESTER_ID, originBack.getOwner());
            assertEquals("q", older.requestInfo.query);
            assertNull(older.spotify);
            assertEquals(CHANNEL_ID, older.channelId);
        }

        @Test
        @DisplayName("withSpotify keeps the requester, request and channel")
        void withSpotifyKeepsFields()
        {
            RequestMetadata plain = requestMetadata();
            RequestMetadata withOrigin = plain.withSpotify(SpotifyOrigin.of(SONG));

            assertSame(plain.user, withOrigin.user);
            assertSame(plain.requestInfo, withOrigin.requestInfo);
            assertEquals(plain.channelId, withOrigin.channelId);
            assertNull(plain.spotify);
        }

        @Test
        @DisplayName("FormatUtil shows the Spotify song for a picked YouTube track, and the YouTube title as 'playing from'")
        void formatUtilHelpers()
        {
            FakeSourceTrack yt = video("dQw4w9WgXcQ");
            yt.setUserData(requestMetadata().withSpotify(SpotifyOrigin.of(SONG)));

            assertEquals("Song", FormatUtil.getTrackTitle(yt));
            assertEquals("Artist", FormatUtil.getTrackAuthor(yt));
            assertEquals("https://open.spotify.com/track/4cOdK2wGLETKBW3PvgPWqT", FormatUtil.getTrackUrl(yt));
            assertEquals("playing from YouTube: Song (Official Audio)", FormatUtil.getPlayingFromLine(yt));
        }

        @Test
        @DisplayName("FormatUtil leaves other tracks unchanged")
        void formatUtilPlainTracks()
        {
            FakeSourceTrack yt = video("dQw4w9WgXcQ");
            yt.setUserData(requestMetadata());

            assertEquals("Song (Official Audio)", FormatUtil.getTrackTitle(yt));
            assertEquals("Artist - Topic", FormatUtil.getTrackAuthor(yt));
            assertEquals("https://www.youtube.com/watch?v=dQw4w9WgXcQ", FormatUtil.getTrackUrl(yt));
            assertNull(FormatUtil.getPlayingFromLine(yt));
            AudioTrack mocked = mock(AudioTrack.class);
            when(mocked.getInfo()).thenReturn(yt.getInfo());
            assertEquals("Song (Official Audio)", FormatUtil.getTrackTitle(mocked));
            assertNull(FormatUtil.getPlayingFromLine(mocked));
        }
    }

    private static Unsure unsure()
    {
        return new Unsure(List.of(new Candidate(video("cand0000000"), 0.8, null),
                new Candidate(video("cand1111111"), 0.7, "live")));
    }

    /** Records what SpotifyPlayback asks of the menu; answers are completed by each test. */
    private static final class FakeMenu implements SpotifyMatchMenu
    {
        record Opened(long channelId, long requesterId, SpotifySong song, Duration deadline,
                      CompletableFuture<Optional<AudioTrack>> answer) {}

        final List<Opened> opened = new CopyOnWriteArrayList<>();
        final List<String> closed = new CopyOnWriteArrayList<>();
        /** "open" and "close:<reason>", in order. */
        final List<String> events = new CopyOnWriteArrayList<>();
        /** Runs once, inside the next open, before the menu counts as posted. */
        volatile Runnable beforeOpen;
        /** Answers handed out by the next opens, in order; a fresh pending one when empty. */
        final java.util.Deque<CompletableFuture<Optional<AudioTrack>>> nextAnswers =
                new java.util.concurrent.ConcurrentLinkedDeque<>();
        /** The answer each close-by-handle named, in order. */
        final List<CompletableFuture<Optional<AudioTrack>>> closedHandles = new CopyOnWriteArrayList<>();

        @Override
        public CompletableFuture<Optional<AudioTrack>> open(long guildId, long channelId, long requesterId,
                                                            SpotifySong song, List<Candidate> candidates,
                                                            Duration deadline)
        {
            assertEquals(GUILD_ID, guildId);
            Runnable hook = beforeOpen;
            beforeOpen = null;
            if (hook != null)
                hook.run();
            CompletableFuture<Optional<AudioTrack>> queuedAnswer = nextAnswers.poll();
            CompletableFuture<Optional<AudioTrack>> answer = queuedAnswer != null ? queuedAnswer : new CompletableFuture<>();
            events.add("open");
            opened.add(new Opened(channelId, requesterId, song, deadline, answer));
            return answer;
        }

        @Override
        public void close(long guildId, String reason)
        {
            events.add("close:" + reason);
            closed.add(reason);
        }

        @Override
        public void close(long guildId, CompletableFuture<Optional<AudioTrack>> answer, String reason)
        {
            closedHandles.add(answer);
            close(guildId, reason);
        }
    }
}
