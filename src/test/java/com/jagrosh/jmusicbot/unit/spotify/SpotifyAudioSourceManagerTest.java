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
import com.jagrosh.jmusicbot.audio.spotify.SpotifyCollection;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyDisabledSourceManager;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyException;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyException.Kind;
import com.jagrosh.jmusicbot.audio.spotify.SpotifySong;
import com.sedmelluq.discord.lavaplayer.player.AudioPlayerManager;
import com.sedmelluq.discord.lavaplayer.player.DefaultAudioPlayerManager;
import com.sedmelluq.discord.lavaplayer.tools.FriendlyException;
import com.sedmelluq.discord.lavaplayer.tools.io.HttpConfigurable;
import com.sedmelluq.discord.lavaplayer.tools.io.HttpInterface;
import com.sedmelluq.discord.lavaplayer.tools.io.MessageInput;
import com.sedmelluq.discord.lavaplayer.tools.io.MessageOutput;
import com.sedmelluq.discord.lavaplayer.track.AudioItem;
import com.sedmelluq.discord.lavaplayer.track.AudioPlaylist;
import com.sedmelluq.discord.lavaplayer.track.AudioReference;
import com.sedmelluq.discord.lavaplayer.track.AudioTrack;
import com.sedmelluq.discord.lavaplayer.track.AudioTrackInfo;
import com.sedmelluq.discord.lavaplayer.track.BasicAudioPlaylist;
import com.sedmelluq.discord.lavaplayer.track.DecodedTrackHolder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * Tests {@link SpotifyAudioSourceManager} and {@link SpotifyDisabledSourceManager} against a
 * mocked {@link SpotifyApiClient}, so no request ever leaves the machine.
 *
 * @author Arif Banai (arif-banai)
 */
@DisplayName("SpotifyAudioSourceManager Tests")
class SpotifyAudioSourceManagerTest
{
    private static final String TRACK_ID = "4cOdK2wGLETKBW3PvgPWqT";
    private static final String ALBUM_ID = "1DFixLWuPkv3KT3TnV35m3";
    private static final String PLAYLIST_ID = "37i9dQZF1DXcBWIGoYBM5M";
    private static final String TRACK_URL = "https://open.spotify.com/track/" + TRACK_ID;
    private static final String ALBUM_URL = "https://open.spotify.com/album/" + ALBUM_ID;
    private static final String PLAYLIST_URL = "https://open.spotify.com/playlist/" + PLAYLIST_ID + "?si=abc";
    private static final String ARTIST_URL = "https://open.spotify.com/artist/0OdUWJ0sBjDrqHygGUXeCF";

    private SpotifyApiClient client;
    private AudioPlayerManager playerManager;
    private SpotifyAudioSourceManager manager;

    @BeforeEach
    void setUp()
    {
        client = mock(SpotifyApiClient.class);
        playerManager = mock(AudioPlayerManager.class);
        manager = new SpotifyAudioSourceManager(client, 0);
    }

    @AfterEach
    void tearDown()
    {
        manager.shutdown();
    }

    private static SpotifySong song(String id, long lengthMs)
    {
        return new SpotifySong(id, "Song " + id, List.of("Artist A", "Artist B"), lengthMs, null,
                "https://i.scdn.co/image/" + id);
    }

    private static String id(int n)
    {
        return String.format("%022d", n);
    }

    private AudioItem load(SpotifyAudioSourceManager source, String identifier)
    {
        return source.loadItem(playerManager, new AudioReference(identifier, null));
    }

    private FriendlyException loadFails(SpotifyAudioSourceManager source, String identifier)
    {
        return assertThrows(FriendlyException.class, () -> load(source, identifier));
    }

    @Test
    @DisplayName("source name is spotify")
    void sourceName()
    {
        assertEquals("spotify", manager.getSourceName());
    }

    @Test
    @DisplayName("is HttpConfigurable, so the bot's lavaplayer proxy settings reach Spotify requests")
    void proxyConfigurable()
    {
        assertInstanceOf(HttpConfigurable.class, manager);
    }

    @Nested
    @DisplayName("Loading")
    class Loading
    {
        @Test
        @DisplayName("a track link loads one SpotifyAudioTrack with the song's info")
        void trackLink() throws Exception
        {
            SpotifySong song = new SpotifySong(TRACK_ID, "Title", List.of("One", "Two"), 215_000L, null,
                    "https://i.scdn.co/image/abc");
            when(client.track(any(HttpInterface.class), eq(TRACK_ID))).thenReturn(song);

            SpotifyAudioTrack track = assertInstanceOf(SpotifyAudioTrack.class, load(manager, TRACK_URL));

            assertEquals(song, track.song());
            assertEquals("Title", track.getInfo().title);
            assertEquals("One, Two", track.getInfo().author);
            assertEquals(215_000L, track.getInfo().length);
            assertEquals(TRACK_ID, track.getInfo().identifier);
            assertEquals(TRACK_URL, track.getInfo().uri);
            assertEquals("https://i.scdn.co/image/abc", track.getInfo().artworkUrl);
            assertSame(manager, track.getSourceManager());
        }

        @Test
        @DisplayName("an album link loads a BasicAudioPlaylist of SpotifyAudioTracks, in order")
        void albumLink() throws Exception
        {
            when(client.album(any(HttpInterface.class), eq(ALBUM_ID))).thenReturn(
                    new SpotifyCollection("The Album", "Artist A", List.of(song(id(1), 1000), song(id(2), 2000))));

            BasicAudioPlaylist playlist = assertInstanceOf(BasicAudioPlaylist.class, load(manager, ALBUM_URL));

            assertEquals("The Album", playlist.getName());
            assertFalse(playlist.isSearchResult());
            assertNull(playlist.getSelectedTrack());
            assertEquals(List.of(id(1), id(2)), playlist.getTracks().stream()
                    .map(t -> assertInstanceOf(SpotifyAudioTrack.class, t).song().id()).toList());
        }

        @Test
        @DisplayName("a playlist link (with tracking query) loads a BasicAudioPlaylist")
        void playlistLink() throws Exception
        {
            when(client.playlist(any(HttpInterface.class), eq(PLAYLIST_ID))).thenReturn(
                    new SpotifyCollection("Mix", "someone", List.of(song(id(1), 1000), song(id(2), 2000), song(id(3), 3000))));

            AudioPlaylist playlist = assertInstanceOf(BasicAudioPlaylist.class, load(manager, PLAYLIST_URL));

            assertEquals("Mix", playlist.getName());
            assertEquals(3, playlist.getTracks().size());
        }

        @Test
        @DisplayName("spotify:liked loads the Liked Songs as a BasicAudioPlaylist")
        void likedSongs() throws Exception
        {
            when(client.likedSongs(any(HttpInterface.class))).thenReturn(
                    new SpotifyCollection("Liked Songs", null, List.of(song(id(1), 1000), song(id(2), 2000))));

            AudioPlaylist playlist = assertInstanceOf(BasicAudioPlaylist.class, load(manager, "spotify:liked"));

            assertEquals("Liked Songs", playlist.getName());
            assertEquals(2, playlist.getTracks().size());
        }

        @ParameterizedTest
        @ValueSource(strings = {"https://www.youtube.com/watch?v=dQw4w9WgXcQ", "ytsearch:some song",
                "never gonna give you up", "https://open.spotify.com.evil.example/track/4cOdK2wGLETKBW3PvgPWqT"})
        @DisplayName("non-Spotify input returns null and never touches the client")
        void nonSpotifyInput(String identifier)
        {
            assertNull(load(manager, identifier));
            verifyNoInteractions(client);
        }

        @Test
        @DisplayName("an artist link fails with the unsupported message, without asking Spotify")
        void unsupportedLink()
        {
            FriendlyException e = loadFails(manager, ARTIST_URL);

            assertEquals("Spotify podcasts and artist pages aren't supported yet. Paste a track, album or playlist.",
                    e.getMessage());
            assertEquals(FriendlyException.Severity.COMMON, e.severity);
            verifyNoInteractions(client);
        }

        @Test
        @DisplayName("loading a playlist makes no call to the player manager (no YouTube search) and one Spotify call")
        void noOtherNetwork() throws Exception
        {
            when(client.playlist(any(HttpInterface.class), eq(PLAYLIST_ID))).thenReturn(
                    new SpotifyCollection("Mix", "someone", List.of(song(id(1), 1000), song(id(2), 2000))));

            load(manager, PLAYLIST_URL);

            verifyNoInteractions(playerManager);
            verify(client).playlist(any(HttpInterface.class), eq(PLAYLIST_ID));
            verifyNoMoreInteractions(client);
        }
    }

    @Nested
    @DisplayName("Too-long songs")
    class TooLong
    {
        @Test
        @DisplayName("songs longer than maxTrackSeconds are dropped from a collection, rounding like BotConfig.isTooLong")
        void overlongDropped() throws Exception
        {
            SpotifyAudioSourceManager limited = new SpotifyAudioSourceManager(client, 300);
            try
            {
                when(client.playlist(any(HttpInterface.class), eq(PLAYLIST_ID))).thenReturn(new SpotifyCollection("Mix", null,
                        List.of(song(id(1), 200_000), song(id(2), 301_000), song(id(3), 300_400))));

                AudioPlaylist playlist = assertInstanceOf(BasicAudioPlaylist.class, load(limited, PLAYLIST_URL));

                assertEquals(List.of(id(1), id(3)), playlist.getTracks().stream()
                        .map(t -> ((SpotifyAudioTrack) t).song().id()).toList());
            }
            finally
            {
                limited.shutdown();
            }
        }

        @Test
        @DisplayName("maxTrackSeconds 0 keeps every song")
        void noLimit() throws Exception
        {
            when(client.playlist(any(HttpInterface.class), eq(PLAYLIST_ID))).thenReturn(new SpotifyCollection("Mix", null,
                    List.of(song(id(1), 200_000), song(id(2), 99_999_000))));

            AudioPlaylist playlist = assertInstanceOf(BasicAudioPlaylist.class, load(manager, PLAYLIST_URL));

            assertEquals(2, playlist.getTracks().size());
        }

        @Test
        @DisplayName("a collection with no songs left loads as NO_TRACK, not an empty playlist")
        void allDropped() throws Exception
        {
            SpotifyAudioSourceManager limited = new SpotifyAudioSourceManager(client, 60);
            try
            {
                when(client.album(any(HttpInterface.class), eq(ALBUM_ID))).thenReturn(new SpotifyCollection("Long", null,
                        List.of(song(id(1), 200_000))));

                assertSame(AudioReference.NO_TRACK, load(limited, ALBUM_URL));
            }
            finally
            {
                limited.shutdown();
            }
        }

        @Test
        @DisplayName("a single overlong track link still loads, so the normal flow rejects it with its too-long reply")
        void singleTrackKept() throws Exception
        {
            SpotifyAudioSourceManager limited = new SpotifyAudioSourceManager(client, 60);
            try
            {
                when(client.track(any(HttpInterface.class), eq(TRACK_ID))).thenReturn(song(TRACK_ID, 200_000));

                assertInstanceOf(SpotifyAudioTrack.class, load(limited, TRACK_URL));
            }
            finally
            {
                limited.shutdown();
            }
        }
    }

    @Nested
    @DisplayName("Errors")
    class Errors
    {
        private static final String PLAYLIST_PRIVATE =
                "That Spotify playlist is private or doesn't exist. Make it public, or the bot owner can turn on Spotify login.";
        private static final String PLAYLIST_HIDDEN =
                "The bot's Spotify account can't see that playlist. Share it with that account or make it public.";
        private static final String TRACK_MISSING = "That Spotify track doesn't exist or isn't available.";
        private static final String ALBUM_MISSING = "That Spotify album doesn't exist or isn't available.";

        private final List<SpotifyAudioSourceManager> extra = new ArrayList<>();

        @AfterEach
        void shutDownExtra()
        {
            extra.forEach(SpotifyAudioSourceManager::shutdown);
        }

        private SpotifyAudioSourceManager withLogin(boolean working)
        {
            return withLogin(() -> working);
        }

        private SpotifyAudioSourceManager withLogin(BooleanSupplier working)
        {
            SpotifyAudioSourceManager source = new SpotifyAudioSourceManager(client, working, 0);
            extra.add(source);
            return source;
        }

        private FriendlyException playlistFails(SpotifyAudioSourceManager source, Kind kind) throws Exception
        {
            SpotifyException cause = new SpotifyException(kind, "detail");
            when(client.playlist(any(HttpInterface.class), eq(PLAYLIST_ID))).thenThrow(cause);
            FriendlyException e = loadFails(source, PLAYLIST_URL);
            assertEquals(FriendlyException.Severity.COMMON, e.severity);
            assertSame(cause, e.getCause());
            return e;
        }

        @Test
        @DisplayName("private or missing playlist, login off")
        void privatePlaylistLoginOff() throws Exception
        {
            assertEquals(PLAYLIST_PRIVATE, playlistFails(manager, Kind.NOT_FOUND_OR_PRIVATE).getMessage());
        }

        @Test
        @DisplayName("private or missing playlist, login on but not working")
        void privatePlaylistLoginBroken() throws Exception
        {
            assertEquals(PLAYLIST_PRIVATE, playlistFails(withLogin(false), Kind.NOT_FOUND_OR_PRIVATE).getMessage());
        }

        @Test
        @DisplayName("private playlist, login on and working, still not readable")
        void privatePlaylistLoginWorking() throws Exception
        {
            assertEquals(PLAYLIST_HIDDEN, playlistFails(withLogin(true), Kind.NOT_FOUND_OR_PRIVATE).getMessage());
        }

        @Test
        @DisplayName("login state is read after the failed call, since the call is what updates it")
        void loginStateReadAfterCall() throws Exception
        {
            AtomicBoolean working = new AtomicBoolean(false);
            SpotifyAudioSourceManager source = withLogin(working::get);
            when(client.playlist(any(HttpInterface.class), eq(PLAYLIST_ID))).thenAnswer(inv ->
            {
                working.set(true);
                throw new SpotifyException(Kind.NOT_FOUND_OR_PRIVATE, "detail");
            });

            assertEquals(PLAYLIST_HIDDEN, loadFails(source, PLAYLIST_URL).getMessage());
        }

        private void trackAndAlbumThrow(Kind kind) throws Exception
        {
            when(client.track(any(HttpInterface.class), eq(TRACK_ID))).thenThrow(new SpotifyException(kind, "detail"));
            when(client.album(any(HttpInterface.class), eq(ALBUM_ID))).thenThrow(new SpotifyException(kind, "detail"));
        }

        @Test
        @DisplayName("missing track and album, login off: no mention of login")
        void missingTrackAndAlbumLoginOff() throws Exception
        {
            trackAndAlbumThrow(Kind.NOT_FOUND_OR_PRIVATE);

            assertEquals(TRACK_MISSING, loadFails(manager, TRACK_URL).getMessage());
            assertEquals(ALBUM_MISSING, loadFails(manager, ALBUM_URL).getMessage());
        }

        @Test
        @DisplayName("missing track and album, login working: same reply, and the login state is not consulted")
        void missingTrackAndAlbumLoginWorking() throws Exception
        {
            trackAndAlbumThrow(Kind.NOT_FOUND_OR_PRIVATE);
            AtomicBoolean consulted = new AtomicBoolean();
            SpotifyAudioSourceManager source = withLogin(() ->
            {
                consulted.set(true);
                return true;
            });

            assertEquals(TRACK_MISSING, loadFails(source, TRACK_URL).getMessage());
            assertEquals(ALBUM_MISSING, loadFails(source, ALBUM_URL).getMessage());
            assertFalse(consulted.get(), "track and album replies must not depend on the login");
        }

        @Test
        @DisplayName("LOGIN_REQUIRED on a playlist uses the playlist wording for the login state")
        void loginRequiredPlaylist() throws Exception
        {
            assertEquals(PLAYLIST_PRIVATE, playlistFails(manager, Kind.LOGIN_REQUIRED).getMessage());
        }

        @Test
        @DisplayName("LOGIN_REQUIRED on a playlist with a working login")
        void loginRequiredPlaylistLoginWorking() throws Exception
        {
            assertEquals(PLAYLIST_HIDDEN, playlistFails(withLogin(true), Kind.LOGIN_REQUIRED).getMessage());
        }

        @Test
        @DisplayName("LOGIN_REQUIRED on a track or album uses the track/album wording")
        void loginRequiredTrackAndAlbum() throws Exception
        {
            trackAndAlbumThrow(Kind.LOGIN_REQUIRED);

            assertEquals(TRACK_MISSING, loadFails(manager, TRACK_URL).getMessage());
            assertEquals(ALBUM_MISSING, loadFails(manager, ALBUM_URL).getMessage());
        }

        @Test
        @DisplayName("an unexpected exception becomes a FAULT with the changed-link reply")
        void unexpectedExceptionIsFault() throws Exception
        {
            IllegalStateException cause = new IllegalStateException("boom");
            when(client.track(any(HttpInterface.class), eq(TRACK_ID))).thenThrow(cause);

            FriendlyException e = loadFails(manager, TRACK_URL);

            assertEquals("Couldn't read that Spotify link right now.", e.getMessage());
            assertEquals(FriendlyException.Severity.FAULT, e.severity);
            assertSame(cause, e.getCause());
        }

        @Test
        @DisplayName("rate limit")
        void rateLimited() throws Exception
        {
            assertEquals("Spotify is rate-limiting the bot, try again in a minute.",
                    playlistFails(manager, Kind.RATE_LIMITED).getMessage());
        }

        @Test
        @DisplayName("Spotify changed something")
        void changed() throws Exception
        {
            assertEquals("Couldn't read that Spotify link right now.",
                    playlistFails(manager, Kind.CHANGED).getMessage());
        }

        @Test
        @DisplayName("network failure")
        void network() throws Exception
        {
            assertEquals("Couldn't reach Spotify right now, try again in a minute.",
                    playlistFails(manager, Kind.NETWORK).getMessage());
        }

        @Test
        @DisplayName("login rejected")
        void loginRejected() throws Exception
        {
            assertEquals("Spotify login stopped working. The bot owner needs to log in again.",
                    playlistFails(manager, Kind.LOGIN_REJECTED).getMessage());
        }

        @Test
        @DisplayName("Liked Songs without a working login")
        void likedWithoutLogin() throws Exception
        {
            SpotifyException cause = new SpotifyException(Kind.LOGIN_REQUIRED, "detail");
            when(client.likedSongs(any(HttpInterface.class))).thenThrow(cause);

            FriendlyException e = loadFails(manager, "spotify:liked");

            assertEquals("Liked Songs needs Spotify login, which isn't set up on this bot.", e.getMessage());
            assertEquals(FriendlyException.Severity.COMMON, e.severity);
            assertSame(cause, e.getCause());
        }
    }

    @Nested
    @DisplayName("Encoding")
    class Encoding
    {
        private SpotifyAudioTrack roundTrip(SpotifySong song) throws Exception
        {
            DefaultAudioPlayerManager players = new DefaultAudioPlayerManager();
            try
            {
                players.registerSourceManager(manager);
                assertTrue(manager.isTrackEncodable(new SpotifyAudioTrack(song, manager)));

                ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                players.encodeTrack(new MessageOutput(bytes), new SpotifyAudioTrack(song, manager));
                DecodedTrackHolder holder = players.decodeTrack(new MessageInput(new ByteArrayInputStream(bytes.toByteArray())));

                return assertInstanceOf(SpotifyAudioTrack.class, holder.decodedTrack);
            }
            finally
            {
                players.shutdown();
            }
        }

        @Test
        @DisplayName("encode/decode round-trips every field of the song")
        void roundTripFull() throws Exception
        {
            SpotifySong song = new SpotifySong(TRACK_ID, "Title", List.of("Tyler, The Creator", "Kali Uchis"),
                    238_000L, "USRC17607839", "https://i.scdn.co/image/abc");

            SpotifyAudioTrack decoded = roundTrip(song);

            assertEquals(song, decoded.song());
            assertEquals(song.artistsJoined(), decoded.getInfo().author);
        }

        @ParameterizedTest
        @ValueSource(ints = {-1, 1001, Integer.MAX_VALUE})
        @DisplayName("decode rejects an out-of-range artist count before allocating")
        void decodeRejectsBadArtistCount(int count) throws Exception
        {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            DataOutputStream out = new DataOutputStream(bytes);
            out.writeByte(1);
            out.writeInt(count);
            AudioTrackInfo info = new AudioTrackInfo("Title", "A", 1000L, TRACK_ID, false, TRACK_URL);

            assertThrows(IOException.class, () -> manager.decodeTrack(info,
                    new DataInputStream(new ByteArrayInputStream(bytes.toByteArray()))));
        }

        @Test
        @DisplayName("encode/decode round-trips a song with no ISRC and no artwork")
        void roundTripNulls() throws Exception
        {
            SpotifySong song = new SpotifySong(TRACK_ID, "Title", List.of("Solo"), 1000L, null, null);

            assertEquals(song, roundTrip(song).song());
        }
    }

    @Nested
    @DisplayName("Disabled stub")
    class Disabled
    {
        private final SpotifyDisabledSourceManager stub = new SpotifyDisabledSourceManager();

        @ParameterizedTest
        @ValueSource(strings = {TRACK_URL, PLAYLIST_URL, "spotify:liked", ARTIST_URL})
        @DisplayName("any Spotify link fails with the turned-off message")
        void spotifyLinkTurnedOff(String identifier)
        {
            FriendlyException e = assertThrows(FriendlyException.class,
                    () -> stub.loadItem(playerManager, new AudioReference(identifier, null)));

            assertEquals("Spotify links are turned off on this bot.", e.getMessage());
            assertEquals(FriendlyException.Severity.COMMON, e.severity);
            verifyNoInteractions(playerManager);
        }

        @Test
        @DisplayName("non-Spotify input returns null")
        void nonSpotify()
        {
            assertNull(stub.loadItem(playerManager, new AudioReference("https://example.com/song.mp3", null)));
        }

        @Test
        @DisplayName("source name is spotify and nothing is encodable")
        void nameAndEncoding()
        {
            assertEquals("spotify", stub.getSourceName());
            assertFalse(stub.isTrackEncodable(mock(AudioTrack.class)));
        }
    }
}
