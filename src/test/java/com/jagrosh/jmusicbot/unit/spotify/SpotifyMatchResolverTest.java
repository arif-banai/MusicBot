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

import com.jagrosh.jmusicbot.audio.spotify.SpotifyMatchResolver;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyMatchResolver.Candidate;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyMatchResolver.Confident;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyMatchResolver.NotFound;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyMatchResolver.Resolution;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyMatchResolver.Unsure;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyMatchStore;
import com.jagrosh.jmusicbot.audio.spotify.SpotifySong;
import com.sedmelluq.discord.lavaplayer.player.AudioLoadResultHandler;
import com.sedmelluq.discord.lavaplayer.player.AudioPlayerManager;
import com.sedmelluq.discord.lavaplayer.player.DefaultAudioPlayerManager;
import com.sedmelluq.discord.lavaplayer.source.AudioSourceManager;
import com.sedmelluq.discord.lavaplayer.tools.FriendlyException;
import com.sedmelluq.discord.lavaplayer.track.AudioReference;
import com.sedmelluq.discord.lavaplayer.track.AudioTrack;
import com.sedmelluq.discord.lavaplayer.track.AudioTrackInfo;
import com.sedmelluq.discord.lavaplayer.track.BasicAudioPlaylist;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.*;

/**
 * Tests {@link SpotifyMatchResolver}: deciding which YouTube result is a Spotify song, and the
 * search/saved-pick flow around it. The PR #77 scenarios are based on Fabrício's
 * {@code SpotifyTrackMatcherTest} from his PR #77 work, ported to this resolver's outcomes.
 *
 * @author Arif Banai (arif-banai)
 * @author Fabrício (347fabricio)
 */
@DisplayName("SpotifyMatchResolver Tests")
class SpotifyMatchResolverTest
{
    private static final String SONG_ID = "4cOdK2wGLETKBW3PvgPWqT";
    private static final AtomicInteger VIDEO_IDS = new AtomicInteger();

    private static SpotifySong spotify(String title, long lengthMs, String... artists)
    {
        return new SpotifySong(SONG_ID, title, Arrays.asList(artists), lengthMs, null, null);
    }

    private static AudioTrack yt(String title, String author, long lengthMs)
    {
        String id = String.format("vid%08d", VIDEO_IDS.incrementAndGet());
        return yt(title, author, lengthMs, id);
    }

    private static AudioTrack yt(String title, String author, long lengthMs, String videoId)
    {
        AudioTrack track = mock(AudioTrack.class);
        AudioTrackInfo info = new AudioTrackInfo(title, author, lengthMs, videoId, false,
                "https://www.youtube.com/watch?v=" + videoId);
        when(track.getInfo()).thenReturn(info);
        when(track.getDuration()).thenReturn(lengthMs);
        when(track.getIdentifier()).thenReturn(videoId);
        return track;
    }

    private static AudioTrack confident(Resolution resolution)
    {
        return assertInstanceOf(Confident.class, resolution, () -> "expected Confident, got " + resolution).track();
    }

    private static List<Candidate> unsure(Resolution resolution)
    {
        List<Candidate> candidates = assertInstanceOf(Unsure.class, resolution,
                () -> "expected Unsure, got " + resolution).candidates();
        assertFalse(candidates.isEmpty());
        assertTrue(candidates.size() <= 5);
        return candidates;
    }

    @Nested
    @DisplayName("decide")
    class Decide
    {
        @Test
        @DisplayName("a '- Topic' upload beats the music video of the same song")
        void topicUploadBeatsMusicVideo()
        {
            SpotifySong song = spotify("Rebel Rebel", 274_000L, "David Bowie");
            AudioTrack video = yt("David Bowie - Rebel Rebel (Official Video)", "David Bowie", 276_000L);
            AudioTrack lyrics = yt("Rebel Rebel (Lyrics)", "LyricsVault", 274_000L);
            AudioTrack topic = yt("Rebel Rebel (2016 Remaster)", "David Bowie - Topic", 274_000L);

            assertSame(topic, confident(SpotifyMatchResolver.decide(song, List.of(video, lyrics, topic))));
        }

        @Test
        @DisplayName("the artist's own channel beats a fan upload when there is no Topic upload")
        void artistChannelBeatsFanUpload()
        {
            SpotifySong song = spotify("Hungry Like the Wolf", 221_000L, "Duran Duran");
            AudioTrack fan = yt("Duran Duran - Hungry Like the Wolf", "80s Forever", 221_000L);
            AudioTrack official = yt("Duran Duran - Hungry Like The Wolf (Official Music Video)",
                    "DuranDuranVEVO", 223_000L);

            assertSame(official, confident(SpotifyMatchResolver.decide(song, List.of(fan, official))));
        }

        @ParameterizedTest(name = "{0} by {1} -> [{2}]")
        @DisplayName("live, sped up, nightcore, cover and karaoke versions are never picked for a studio song, but are offered tagged")
        @CsvSource(delimiter = '|', value = {
                "The Weeknd - Blinding Lights (Live at the Grammys) | The Weeknd   | live",
                "Blinding Lights (Sped Up)                         | Sped Up Hub  | sped up",
                "Nightcore - Blinding Lights                       | Nightcore TV | nightcore",
                "Blinding Lights (Acoustic Cover)                  | Some Singer  | cover",
                "Blinding Lights (Karaoke Version)                 | Sing King    | karaoke",
        })
        void versionsRejectedButOfferedTagged(String title, String author, String tag)
        {
            SpotifySong song = spotify("Blinding Lights", 200_000L, "The Weeknd");
            AudioTrack version = yt(title, author, 201_000L);

            List<Candidate> candidates = unsure(SpotifyMatchResolver.decide(song, List.of(version)));
            assertSame(version, candidates.get(0).track());
            assertTrue(candidates.get(0).versionTag() != null && candidates.get(0).versionTag().contains(tag),
                    () -> "tag was " + candidates.get(0).versionTag());
        }

        @Test
        @DisplayName("a version named after the artist in a 'Title - Artist (Nightcore)' upload is still caught")
        void versionAfterArtistCaught()
        {
            SpotifySong song = spotify("Blinding Lights", 200_000L, "The Weeknd");
            AudioTrack nightcore = yt("Blinding Lights - The Weeknd (Nightcore)", "Fan Channel", 200_000L);

            List<Candidate> candidates = unsure(SpotifyMatchResolver.decide(song, List.of(nightcore)));
            assertEquals("nightcore", candidates.get(0).versionTag());
        }

        @Test
        @DisplayName("a Topic upload a little further from the title still beats the music video")
        void topicWithinLeadBeatsCloserVideo()
        {
            SpotifySong song = spotify("The Long and Winding Road to the Sea", 240_000L, "The Rivers");
            AudioTrack video = yt("The Rivers - The Long and Winding Road to the Sea (Official Video)",
                    "The Rivers", 242_000L);
            AudioTrack topic = yt("The Long and Winding Road to the Sea (Stereo)", "The Rivers - Topic", 240_000L);

            assertSame(topic, confident(SpotifyMatchResolver.decide(song, List.of(video, topic))));
        }

        @Test
        @DisplayName("two uploads of the same kind less than the lead apart are unsure")
        void sameKindWithinLeadUnsure()
        {
            SpotifySong song = spotify("The Long and Winding Road to the Sea", 240_000L, "The Rivers");
            AudioTrack exact = yt("The Long and Winding Road to the Sea", "The Rivers - Topic", 240_000L);
            AudioTrack stereo = yt("The Long and Winding Road to the Sea (Stereo)", "The Rivers - Topic", 240_000L);

            List<Candidate> candidates = unsure(SpotifyMatchResolver.decide(song, List.of(stereo, exact)));
            assertSame(exact, candidates.get(0).track());
            assertEquals(2, candidates.size());
        }

        @Test
        @DisplayName("an upload of the same kind more than the lead behind doesn't compete")
        void sameKindBeyondLeadConfident()
        {
            SpotifySong song = spotify("Don't Stop Me Now", 209_000L, "Queen");
            AudioTrack exact = yt("Don't Stop Me Now", "Queen - Topic", 209_000L);
            AudioTrack longer = yt("Don't Stop Me Now (Live at Wembley Stadium)", "Queen - Topic", 215_000L);
            AudioTrack other = yt("Don't Stop Me Now Medley", "Queen - Topic", 210_000L);

            assertSame(exact, confident(SpotifyMatchResolver.decide(song, List.of(longer, other, exact))));
        }

        @Test
        @DisplayName("a tagged version next to the studio upload doesn't stop a confident pick")
        void taggedVersionDoesNotBlockStudio()
        {
            SpotifySong song = spotify("Blinding Lights", 200_000L, "The Weeknd");
            AudioTrack live = yt("The Weeknd - Blinding Lights (Live)", "The Weeknd", 200_000L);
            AudioTrack topic = yt("Blinding Lights", "The Weeknd - Topic", 200_000L);

            assertSame(topic, confident(SpotifyMatchResolver.decide(song, List.of(live, topic))));
        }

        @Test
        @DisplayName("a Spotify title naming a version after ' - ' matches that version, not a split 'Artist - Title'")
        void spotifyVersionTitleMatchesSameVersion()
        {
            SpotifySong song = spotify("Hey Jude - Live at Wembley", 300_000L, "Paul McCartney");
            AudioTrack studio = yt("Hey Jude", "Paul McCartney - Topic", 300_000L);
            AudioTrack live = yt("Hey Jude (Live at Wembley)", "Paul McCartney - Topic", 301_000L);

            assertSame(live, confident(SpotifyMatchResolver.decide(song, List.of(studio, live))));
        }

        @Test
        @DisplayName("same title by a different artist is not confident")
        void wrongArtistSameTitleNotConfident()
        {
            SpotifySong song = spotify("Hello", 295_000L, "Adele");
            AudioTrack other = yt("Hello", "Lionel Richie - Topic", 293_000L);

            List<Candidate> candidates = unsure(SpotifyMatchResolver.decide(song, List.of(other)));
            assertSame(other, candidates.get(0).track());
            assertNull(candidates.get(0).versionTag());
        }

        @Test
        @DisplayName("the right artist is confident even when a same-title song by someone else is also found")
        void rightArtistBeatsSameTitle()
        {
            SpotifySong song = spotify("Hello", 295_000L, "Adele");
            AudioTrack other = yt("Hello", "Lionel Richie - Topic", 293_000L);
            AudioTrack adele = yt("Adele - Hello (Official Music Video)", "AdeleVEVO", 296_000L);

            assertSame(adele, confident(SpotifyMatchResolver.decide(song, List.of(other, adele))));
        }

        @Test
        @DisplayName("a result three times the song's length is nothing found")
        void lengthThreeTimesNotFound()
        {
            SpotifySong song = spotify("Blinding Lights", 200_000L, "The Weeknd");
            AudioTrack mix = yt("Blinding Lights", "The Weeknd - Topic", 600_000L);

            assertInstanceOf(NotFound.class, SpotifyMatchResolver.decide(song, List.of(mix)));
        }

        @Test
        @DisplayName("PR #77: a short preview clip is nothing found")
        void previewClipNotFound()
        {
            SpotifySong song = spotify("Track Title", 200_000L, "Artist Name");
            AudioTrack preview = yt("Track Title", "Artist Name", 30_000L);

            assertInstanceOf(NotFound.class, SpotifyMatchResolver.decide(song, List.of(preview)));
        }

        @Test
        @DisplayName("PR #77: a result far over the song's length is nothing found")
        void farTooLongNotFound()
        {
            SpotifySong song = spotify("Track Title", 200_000L, "Artist Name");
            AudioTrack extended = yt("Track Title", "Artist Name", 600_000L);

            assertInstanceOf(NotFound.class, SpotifyMatchResolver.decide(song, List.of(extended)));
        }

        @Test
        @DisplayName("an Unsure list never includes a result whose length is way off")
        void unsureExcludesWrongLengths()
        {
            SpotifySong song = spotify("Hello", 295_000L, "Adele");
            AudioTrack other = yt("Hello", "Lionel Richie - Topic", 293_000L);
            AudioTrack hourLong = yt("Adele - Hello (1 Hour Loop)", "Loops", 3_600_000L);
            AudioTrack liveStream = mock(AudioTrack.class);
            when(liveStream.getInfo()).thenReturn(new AudioTrackInfo("Adele - Hello", "Adele radio",
                    Long.MAX_VALUE, "live0000000", true, "https://www.youtube.com/watch?v=live0000000"));

            List<Candidate> candidates = unsure(SpotifyMatchResolver.decide(song, List.of(hourLong, other, liveStream)));
            assertEquals(List.of(other), candidates.stream().map(Candidate::track).toList());
        }

        @Test
        @DisplayName("remastered, featuring and accented titles are still confident")
        void remasterAndFeatTitlesStillConfident()
        {
            AudioTrack wolf = yt("Hungry Like the Wolf (2009 Remaster)", "Duran Duran - Topic", 221_000L);
            assertSame(wolf, confident(SpotifyMatchResolver.decide(
                    spotify("Hungry Like the Wolf - 2009 Remaster", 221_000L, "Duran Duran"), List.of(wolf))));

            AudioTrack plain = yt("Song", "The Artist - Topic", 180_000L);
            assertSame(plain, confident(SpotifyMatchResolver.decide(
                    spotify("Song (feat. X)", 180_000L, "The Artist", "X"), List.of(plain))));

            AudioTrack halo = yt("Beyonce - Halo", "BeyonceVEVO", 262_000L);
            assertSame(halo, confident(SpotifyMatchResolver.decide(
                    spotify("Halo", 261_000L, "Beyoncé"), List.of(halo))));
        }

        @Test
        @DisplayName("two near-equal results that aren't told apart by channel are unsure")
        void nearEqualResultsUnsure()
        {
            SpotifySong song = spotify("Under the Bridge Tonight", 240_000L, "The Rivers");
            AudioTrack again = yt("Under the Bridge Tonight Again", "The Rivers - Topic", 240_000L);
            AudioTrack forever = yt("Under the Bridge Tonight Forever", "The Rivers - Topic", 241_000L);

            List<Candidate> candidates = unsure(SpotifyMatchResolver.decide(song, List.of(again, forever)));
            assertEquals(2, candidates.size());
        }

        @Test
        @DisplayName("no results is nothing found")
        void emptyResultsNotFound()
        {
            assertInstanceOf(NotFound.class,
                    SpotifyMatchResolver.decide(spotify("Song Title", 180_000L, "Artist Name"), List.of()));
        }

        @Test
        @DisplayName("PR #77: the closest result in title and artist wins over an unrelated one")
        void bestOfSeveral()
        {
            SpotifySong song = spotify("Blinding Lights", 180_000L, "The Weeknd");
            AudioTrack bad = yt("Random Cover", "Other Band", 180_000L);
            AudioTrack exact = yt("Blinding Lights", "The Weeknd", 182_000L);

            assertSame(exact, confident(SpotifyMatchResolver.decide(song, List.of(bad, exact))));
        }

        @Test
        @DisplayName("PR #77: the Topic channel wins over a generic channel")
        void officialChannelPrioritized()
        {
            SpotifySong song = spotify("Blinding Lights", 180_000L, "The Weeknd");
            AudioTrack generic = yt("Blinding Lights", "Random User", 180_000L);
            AudioTrack topic = yt("Blinding Lights", "The Weeknd - Topic", 180_000L);

            assertSame(topic, confident(SpotifyMatchResolver.decide(song, List.of(generic, topic))));
        }

        @Test
        @DisplayName("PR #77: an 'Official Audio' upload wins over a plain one from the same channel")
        void officialAudioPrioritized()
        {
            SpotifySong song = spotify("Blinding Lights", 180_000L, "The Weeknd");
            AudioTrack fallback = yt("Blinding Lights - The Weeknd", "Fan Channel", 180_000L);
            AudioTrack keyword = yt("Blinding Lights (Official Audio) - The Weeknd", "Fan Channel", 180_000L);

            assertSame(keyword, confident(SpotifyMatchResolver.decide(song, List.of(fallback, keyword))));
        }

        @Test
        @DisplayName("PR #77: a Spotify song with no artists still matches on its title")
        void noArtists()
        {
            AudioTrack candidate = yt("Bohemian Rhapsody", "Queen", 210_000L);

            assertSame(candidate, confident(SpotifyMatchResolver.decide(
                    spotify("Bohemian Rhapsody", 210_000L), List.of(candidate))));
            assertSame(candidate, confident(SpotifyMatchResolver.decide(
                    spotify("Bohemian Rhapsody", 210_000L, ""), List.of(candidate))));
        }

        @Test
        @DisplayName("PR #77: a missing or blank Spotify title is nothing found")
        void blankTitleNotFound()
        {
            AudioTrack candidate = yt("Track 01", "Unknown Artist", 180_000L);

            assertInstanceOf(NotFound.class, SpotifyMatchResolver.decide(
                    spotify(null, 180_000L, "Unknown Artist"), List.of(candidate)));
            assertInstanceOf(NotFound.class, SpotifyMatchResolver.decide(
                    spotify("", 180_000L, "Unknown Artist"), List.of(candidate)));
            assertInstanceOf(NotFound.class, SpotifyMatchResolver.decide(
                    spotify("   ", 180_000L, "Unknown Artist"), List.of(candidate)));
        }

        @Test
        @DisplayName("PR #77: with no Spotify length, nothing is picked or offered")
        void unknownLengthNotFound()
        {
            AudioTrack candidate = yt("Some Track", "Artist - Topic", 500_000L);

            assertInstanceOf(NotFound.class, SpotifyMatchResolver.decide(
                    spotify("Some Track", 0L, "Artist"), List.of(candidate)));
        }

        @Test
        @DisplayName("a song by two artists matches the first artist's Topic upload")
        void collaborationMatchesFirstArtist()
        {
            SpotifySong song = spotify("Under Pressure", 248_000L, "Queen", "David Bowie");
            AudioTrack bowie = yt("Under Pressure", "David Bowie - Topic", 248_000L);
            AudioTrack queen = yt("Under Pressure (Remastered 2011)", "Queen - Topic", 248_000L);

            assertSame(queen, confident(SpotifyMatchResolver.decide(song, List.of(bowie, queen))));
        }

        @Test
        @DisplayName("the Unsure list has at most 5 candidates, best first")
        void unsureCappedBestFirst()
        {
            SpotifySong song = spotify("Hello", 295_000L, "Adele");
            List<AudioTrack> results = new ArrayList<>();
            AudioTrack partial = yt("Hello Goodbye", "Singer 5", 295_000L);
            results.add(partial);
            for(int i = 1; i <= 4; i++)
            {
                results.add(yt("Hello", "Singer " + i, 295_000L));
            }
            AudioTrack topic = yt("Hello", "Lionel Richie - Topic", 293_000L);
            results.add(topic);

            List<Candidate> candidates = unsure(SpotifyMatchResolver.decide(song, results));
            assertEquals(5, candidates.size());
            assertSame(topic, candidates.get(0).track());
            assertFalse(candidates.stream().anyMatch(c -> c.track() == partial), "the weakest is dropped");
            for(int i = 1; i < candidates.size(); i++)
            {
                assertTrue(candidates.get(i - 1).score() >= candidates.get(i).score());
            }
        }

        @Test
        @DisplayName("results sharing (almost) nothing with the song are never offered")
        void unrelatedNotOffered()
        {
            SpotifySong song = spotify("Hello", 295_000L, "Adele");
            AudioTrack unrelated = yt("Unrelated Song", "Some Channel", 295_000L);
            AudioTrack otherSong = yt("Adele - Rolling in the Deep", "AdeleVEVO", 294_000L);
            AudioTrack mostlyOther = yt("Hello Goodbye Again", "Singer", 295_000L);

            assertInstanceOf(NotFound.class,
                    SpotifyMatchResolver.decide(song, List.of(unrelated, otherSong, mostlyOther)));
            AudioTrack sameTitle = yt("Hello", "Lionel Richie - Topic", 293_000L);
            List<Candidate> candidates = unsure(
                    SpotifyMatchResolver.decide(song, List.of(unrelated, sameTitle, otherSong, mostlyOther)));
            assertEquals(List.of(sameTitle), candidates.stream().map(Candidate::track).toList());
        }

        @Test
        @DisplayName("two identical Topic uploads of the song are confident: the one closest in length")
        void identicalTopicUploadsConfident()
        {
            SpotifySong song = spotify("Rebel Rebel", 274_000L, "David Bowie");
            AudioTrack album = yt("Rebel Rebel", "David Bowie - Topic", 276_000L);
            AudioTrack deluxe = yt("Rebel Rebel", "David Bowie - Topic", 274_500L);
            AudioTrack again = yt("Rebel Rebel (2016 Remaster)", "David Bowie - Topic", 274_500L);

            assertSame(deluxe, confident(SpotifyMatchResolver.decide(song, List.of(album, deluxe, again))));
            AudioTrack shorter = yt("Rebel Rebel", "David Bowie - Topic", 272_000L);
            assertSame(album, confident(SpotifyMatchResolver.decide(song, List.of(album, shorter))),
                    "equally close: the first in search order");
        }

        @Test
        @DisplayName("a fan upload is only confident when its length is within 3 seconds")
        void fanUploadNeedsCloseLength()
        {
            SpotifySong song = spotify("Blinding Lights", 200_000L, "The Weeknd");
            AudioTrack close = yt("Blinding Lights - The Weeknd", "Fan Channel", 203_000L);
            AudioTrack off = yt("Blinding Lights - The Weeknd", "Fan Channel", 210_000L);

            assertSame(close, confident(SpotifyMatchResolver.decide(song, List.of(close))));
            assertSame(off, unsure(SpotifyMatchResolver.decide(song, List.of(off))).get(0).track());
            AudioTrack topic = yt("Blinding Lights", "The Weeknd - Topic", 210_000L);
            assertSame(topic, confident(SpotifyMatchResolver.decide(song, List.of(topic))),
                    "a Topic upload keeps the normal length tolerance");
        }
    }

    @Nested
    @DisplayName("resolve")
    class Resolve
    {
        @TempDir
        Path dir;

        private AudioPlayerManager players;
        private SpotifyMatchStore store;
        private SpotifyMatchResolver resolver;

        @BeforeEach
        void setUp()
        {
            players = mock(AudioPlayerManager.class);
            store = SpotifyMatchStore.load(dir.resolve("spotify-matches.json"));
            resolver = new SpotifyMatchResolver(players, store);
        }

        @AfterEach
        void tearDown()
        {
            resolver.shutdown();
        }

        private void answer(String identifier, List<AudioTrack> results)
        {
            doAnswer(inv ->
            {
                AudioLoadResultHandler handler = inv.getArgument(1);
                if(results.isEmpty())
                {
                    handler.noMatches();
                }
                else
                {
                    handler.playlistLoaded(new BasicAudioPlaylist("Search results for: x", results, null, true));
                }
                return null;
            }).when(players).loadItemSync(eq(identifier), any(AudioLoadResultHandler.class));
        }

        private void failSearch(String identifier)
        {
            doAnswer(inv ->
            {
                AudioLoadResultHandler handler = inv.getArgument(1);
                handler.loadFailed(new FriendlyException("Something broke: HTTP 429", FriendlyException.Severity.SUSPICIOUS, null));
                return null;
            }).when(players).loadItemSync(eq(identifier), any(AudioLoadResultHandler.class));
        }

        private Resolution resolve(SpotifySong song) throws Exception
        {
            return resolver.resolve(song).get(10, TimeUnit.SECONDS);
        }

        @Test
        @DisplayName("a saved pick wins without searching")
        void savedPickWinsWithoutSearching() throws Exception
        {
            store.save(SONG_ID, "dQw4w9WgXcQ");
            AudioTrack saved = yt("Whatever it's called", "Someone", 212_000L, "dQw4w9WgXcQ");
            doAnswer(inv ->
            {
                inv.<AudioLoadResultHandler>getArgument(1).trackLoaded(saved);
                return null;
            }).when(players).loadItemSync(eq("https://www.youtube.com/watch?v=dQw4w9WgXcQ"),
                    any(AudioLoadResultHandler.class));

            assertSame(saved, confident(resolve(spotify("Blinding Lights", 200_000L, "The Weeknd"))));
            verify(players, never()).loadItemSync(startsWith("ytsearch:"), any(AudioLoadResultHandler.class));
            verify(players, never()).loadItem(anyString(), any(AudioLoadResultHandler.class));
        }

        @Test
        @DisplayName("a saved pick whose video is gone falls back to searching, and stays saved")
        void savedPickGoneFallsBack() throws Exception
        {
            store.save(SONG_ID, "dQw4w9WgXcQ");
            answer("https://www.youtube.com/watch?v=dQw4w9WgXcQ", List.of());
            AudioTrack topic = yt("Blinding Lights", "The Weeknd - Topic", 200_000L);
            answer("ytsearch:The Weeknd - Blinding Lights", List.of(topic));

            assertSame(topic, confident(resolve(spotify("Blinding Lights", 200_000L, "The Weeknd"))));
            assertEquals(Optional.of("dQw4w9WgXcQ"), store.videoIdFor(SONG_ID));
        }

        @Test
        @DisplayName("searches '<first artist> - <title>' and stops there when it finds something")
        void firstSearch() throws Exception
        {
            AudioTrack topic = yt("Under Pressure", "Queen - Topic", 248_000L);
            answer("ytsearch:Queen - Under Pressure", List.of(topic));

            assertSame(topic, confident(resolve(spotify("Under Pressure", 248_000L, "Queen", "David Bowie"))));
            verify(players, times(1)).loadItemSync(anyString(), any(AudioLoadResultHandler.class));
        }

        @Test
        @DisplayName("an unsure first search is returned without searching again")
        void unsureFirstSearchNotRetried() throws Exception
        {
            AudioTrack other = yt("Hello", "Lionel Richie - Topic", 293_000L);
            answer("ytsearch:Adele - Hello", List.of(other));

            unsure(resolve(spotify("Hello", 295_000L, "Adele")));
            verify(players, times(1)).loadItemSync(anyString(), any(AudioLoadResultHandler.class));
        }

        @Test
        @DisplayName("when the first search finds nothing, searches '<title> <all artists>' once more")
        void secondSearch() throws Exception
        {
            answer("ytsearch:Queen - Under Pressure", List.of(yt("Under Pressure", "Queen - Topic", 999_000L)));
            AudioTrack topic = yt("Under Pressure", "Queen - Topic", 248_000L);
            answer("ytsearch:Under Pressure Queen David Bowie", List.of(topic));

            assertSame(topic, confident(resolve(spotify("Under Pressure", 248_000L, "Queen", "David Bowie"))));
            verify(players, times(2)).loadItemSync(anyString(), any(AudioLoadResultHandler.class));
        }

        @Test
        @DisplayName("both searches finding nothing is NotFound")
        void bothSearchesEmpty() throws Exception
        {
            answer("ytsearch:Adele - Hello", List.of());
            answer("ytsearch:Hello Adele", List.of());

            assertInstanceOf(NotFound.class, resolve(spotify("Hello", 295_000L, "Adele")));
        }

        @Test
        @DisplayName("a failed first search counts as no results")
        void oneSearchFails() throws Exception
        {
            failSearch("ytsearch:Adele - Hello");
            AudioTrack adele = yt("Hello", "Adele - Topic", 295_000L);
            answer("ytsearch:Hello Adele", List.of(adele));

            assertSame(adele, confident(resolve(spotify("Hello", 295_000L, "Adele"))));
        }

        @Test
        @DisplayName("one search failing and the other empty is NotFound, not an error")
        void oneFailsOtherEmpty() throws Exception
        {
            answer("ytsearch:Adele - Hello", List.of());
            failSearch("ytsearch:Hello Adele");

            assertInstanceOf(NotFound.class, resolve(spotify("Hello", 295_000L, "Adele")));
        }

        @Test
        @DisplayName("both searches failing gives a readable error")
        void bothSearchesFail()
        {
            failSearch("ytsearch:Adele - Hello");
            failSearch("ytsearch:Hello Adele");

            ExecutionException e = assertThrows(ExecutionException.class,
                    () -> resolver.resolve(spotify("Hello", 295_000L, "Adele")).get(10, TimeUnit.SECONDS));
            assertEquals("Couldn't search YouTube for Hello.", e.getCause().getMessage());
        }

        @Test
        @DisplayName("a search that throws counts as failed")
        void searchThrows()
        {
            doThrow(new IllegalStateException("boom")).when(players).loadItemSync(anyString(),
                    any(AudioLoadResultHandler.class));

            ExecutionException e = assertThrows(ExecutionException.class,
                    () -> resolver.resolve(spotify("Hello", 295_000L, "Adele")).get(10, TimeUnit.SECONDS));
            assertEquals("Couldn't search YouTube for Hello.", e.getCause().getMessage());
        }

        @Test
        @DisplayName("a blank title is NotFound without searching")
        void blankTitleNoSearch() throws Exception
        {
            assertInstanceOf(NotFound.class, resolve(spotify(" ", 200_000L, "Adele")));
            verifyNoInteractions(players);
        }

        @Test
        @DisplayName("with no artists, the title is searched once")
        void noArtistsSearchesTitle() throws Exception
        {
            answer("ytsearch:Bohemian Rhapsody", List.of());

            assertInstanceOf(NotFound.class, resolve(spotify("Bohemian Rhapsody", 210_000L)));
            verify(players, times(1)).loadItemSync(anyString(), any(AudioLoadResultHandler.class));
        }

        @Test
        @DisplayName("searches run on the resolver's own daemon threads")
        void runsOnOwnThreads() throws Exception
        {
            AtomicReference<Thread> thread = new AtomicReference<>();
            doAnswer(inv ->
            {
                thread.set(Thread.currentThread());
                inv.<AudioLoadResultHandler>getArgument(1).noMatches();
                return null;
            }).when(players).loadItemSync(anyString(), any(AudioLoadResultHandler.class));

            resolve(spotify("Hello", 295_000L, "Adele"));
            assertNotSame(Thread.currentThread(), thread.get());
            assertTrue(thread.get().getName().startsWith("spotify-match-"), thread.get().getName());
            assertTrue(thread.get().isDaemon());
        }

        @Test
        @DisplayName("after shutdown, resolve fails instead of hanging")
        void afterShutdown()
        {
            resolver.shutdown();

            ExecutionException e = assertThrows(ExecutionException.class,
                    () -> resolver.resolve(spotify("Hello", 295_000L, "Adele")).get(10, TimeUnit.SECONDS));
            assertEquals("Couldn't search YouTube for Hello.", e.getCause().getMessage());
        }

        @Test
        @DisplayName("searches still waiting when the resolver shuts down fail readably instead of hanging")
        void queuedSearchesFailOnShutdown() throws Exception
        {
            CountDownLatch started = new CountDownLatch(2);
            CountDownLatch release = new CountDownLatch(1);
            doAnswer(inv ->
            {
                started.countDown();
                try
                {
                    release.await();
                }
                catch(InterruptedException e)
                {
                    Thread.currentThread().interrupt();
                }
                inv.<AudioLoadResultHandler>getArgument(1).noMatches();
                return null;
            }).when(players).loadItemSync(anyString(), any(AudioLoadResultHandler.class));

            resolver.resolve(spotify("Hello", 295_000L, "Adele"));
            resolver.resolve(spotify("Halo", 261_000L, "Beyonce"));
            assertTrue(started.await(10, TimeUnit.SECONDS), "both threads busy");
            CompletableFuture<Resolution> queued = resolver.resolve(spotify("Rebel Rebel", 274_000L, "David Bowie"));
            resolver.shutdown();
            release.countDown();

            ExecutionException e = assertThrows(ExecutionException.class, () -> queued.get(10, TimeUnit.SECONDS));
            assertEquals("Couldn't search YouTube for Rebel Rebel.", e.getCause().getMessage());
        }

        @Test
        @DisplayName("with a real player manager: search results arrive on the resolver thread, and a source failure is a failed search")
        void realPlayerManager() throws Exception
        {
            AudioTrack topic = yt("Hello", "Adele - Topic", 295_000L);
            List<String> loaderThreads = new CopyOnWriteArrayList<>();
            AudioSourceManager youtube = mock(AudioSourceManager.class);
            when(youtube.getSourceName()).thenReturn("fake-youtube");
            when(youtube.loadItem(any(), any())).thenAnswer(inv ->
            {
                loaderThreads.add(Thread.currentThread().getName());
                String id = inv.<AudioReference>getArgument(1).identifier;
                if(id.equals("ytsearch:Adele - Hello"))
                {
                    return new BasicAudioPlaylist("Search results for: Adele - Hello", List.of(topic), null, true);
                }
                throw new FriendlyException("Something broke", FriendlyException.Severity.SUSPICIOUS, null);
            });
            DefaultAudioPlayerManager real = new DefaultAudioPlayerManager();
            real.registerSourceManager(youtube);
            SpotifyMatchResolver realResolver = new SpotifyMatchResolver(real, store);
            try
            {
                assertSame(topic, confident(realResolver.resolve(spotify("Hello", 295_000L, "Adele"))
                        .get(10, TimeUnit.SECONDS)));
                ExecutionException e = assertThrows(ExecutionException.class, () -> realResolver
                        .resolve(spotify("Halo", 261_000L, "Beyonce")).get(10, TimeUnit.SECONDS));
                assertEquals("Couldn't search YouTube for Halo.", e.getCause().getMessage());
                assertEquals(3, loaderThreads.size(), loaderThreads::toString);
                assertTrue(loaderThreads.stream().allMatch(name -> name.startsWith("spotify-match-")),
                        loaderThreads::toString);
            }
            finally
            {
                realResolver.shutdown();
                real.shutdown();
            }
        }
    }
}
