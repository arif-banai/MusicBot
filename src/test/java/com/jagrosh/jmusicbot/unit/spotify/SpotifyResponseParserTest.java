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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyException;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyException.Kind;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyPage;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyResponseParser;
import com.jagrosh.jmusicbot.audio.spotify.SpotifySong;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Pins {@link SpotifyResponseParser} against the captured Spotify web-player fixtures in
 * {@code src/test/resources/spotify/}. See that folder's {@code README.md} for where every
 * field lives in each response.
 *
 * @author Arif Banai (arif-banai)
 */
@DisplayName("SpotifyResponseParser Tests")
class SpotifyResponseParserTest
{
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static JsonNode fixture(String name) throws Exception
    {
        try(InputStream in = SpotifyResponseParserTest.class.getResourceAsStream("/spotify/" + name))
        {
            assertNotNull(in, "missing fixture: " + name);
            return MAPPER.readTree(in);
        }
    }

    private static String fixtureText(String name) throws Exception
    {
        try(InputStream in = SpotifyResponseParserTest.class.getResourceAsStream("/spotify/" + name))
        {
            assertNotNull(in, "missing fixture: " + name);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @Test
    @DisplayName("parses a track's title, artists and length exactly")
    void parsesTrack() throws Exception
    {
        SpotifySong song = SpotifyResponseParser.track(fixture("track.json"));

        assertEquals("4cOdK2wGLETKBW3PvgPWqT", song.id());
        assertEquals("Never Gonna Give You Up", song.title());
        assertEquals(List.of("Rick Astley"), song.artists());
        assertEquals("Rick Astley", song.artistsJoined());
        assertEquals(213573L, song.lengthMs());
        assertNull(song.isrc());
        assertEquals("https://i.scdn.co/image/ab67616d0000b273baf89eb11ec7c657805d2da0", song.artworkUrl(),
                "should pick the 640-wide source, not just sources[0] (300-wide)");
        assertEquals("https://open.spotify.com/track/4cOdK2wGLETKBW3PvgPWqT", song.url());
    }

    @Test
    @DisplayName("parses an album's name and song count")
    void parsesAlbum() throws Exception
    {
        SpotifyPage page = SpotifyResponseParser.album(fixture("album.json"));

        assertEquals("Global Warming", page.name());
        assertEquals("Pitbull", page.owner());
        assertEquals(18, page.total());
        assertEquals(16, page.songs().size(), "two tracks in this fixture are not playable");
    }

    @Test
    @DisplayName("album track pages report the album's total, not the page size")
    void parsesAlbumTracksPage() throws Exception
    {
        SpotifyPage page = SpotifyResponseParser.albumTracksPage(fixture("album-tracks-page.json"));

        assertEquals(36, page.total());
        assertEquals(6, page.songs().size());
        for(SpotifySong song : page.songs())
            assertNull(song.artworkUrl(), "later album pages carry no cover");
    }

    @Test
    @DisplayName("playlist page reports Spotify's total separately from the songs on this page")
    void playlistPageTotalVsSongCount() throws Exception
    {
        SpotifyPage first = SpotifyResponseParser.playlistPage(fixture("playlist-page1.json"));
        assertEquals("Millennial Nostalgia Road Trip", first.name());
        assertEquals("124192786", first.owner());
        assertEquals(303, first.total());
        assertEquals(200, first.songs().size());

        SpotifyPage second = SpotifyResponseParser.playlistPage(fixture("playlist-page2.json"));
        assertEquals(303, second.total());
        assertEquals(103, second.songs().size());
    }

    @Test
    @DisplayName("skips local files, unavailable tracks and podcast entries, keeping the rest in order")
    void skipsLocalAndUnavailable() throws Exception
    {
        SpotifyPage page = SpotifyResponseParser.playlistPage(fixture("playlist-with-local-and-unavailable.json"));

        assertEquals(916, page.total(), "total is Spotify's reported count, not this page's size");
        assertEquals(3, page.songs().size());
        assertEquals(
                List.of("On The Regular", "Karma - Skit", "Out My Way"),
                page.songs().stream().map(SpotifySong::title).toList());
    }

    @Test
    @DisplayName("liked songs page skips non-Track items")
    void parsesLikedPage() throws Exception
    {
        SpotifyPage page = SpotifyResponseParser.likedPage(fixture("liked-page.json"));

        assertEquals(4, page.total());
        assertEquals(
                List.of("All The Small Things", "Sk8er Boi", "Ocean Avenue"),
                page.songs().stream().map(SpotifySong::title).toList());
    }

    @Test
    @DisplayName("extracts the anonymous bearer token from the embed page")
    void parsesAnonymousToken() throws Exception
    {
        String token = SpotifyResponseParser.anonymousToken(fixtureText("embed-track.html"));
        assertFalse(token.isBlank());
        assertEquals("TEST_ACCESS_TOKEN", token);
    }

    @Test
    @DisplayName("reads the anonymous token's expiry from the embed page, or 0 when absent")
    void parsesAnonymousTokenExpiry() throws Exception
    {
        assertEquals(1796265087949L, SpotifyResponseParser.anonymousTokenExpiry(fixtureText("embed-track.html")));
        assertEquals(0L, SpotifyResponseParser.anonymousTokenExpiry("<html>no data</html>"));
        assertEquals(0L, SpotifyResponseParser.anonymousTokenExpiry(
                "<script id=\"__NEXT_DATA__\" type=\"application/json\">{\"props\":{}}</script>"));
    }

    @Test
    @DisplayName("throwIfError maps a rotated persisted-query hash to CHANGED")
    void throwIfErrorMapsPersistedQueryNotFound() throws Exception
    {
        SpotifyException ex = assertThrows(SpotifyException.class,
                () -> SpotifyResponseParser.throwIfError(fixture("error-persisted-query-not-found.json")));
        assertEquals(Kind.CHANGED, ex.kind());
    }

    @Test
    @DisplayName("throwIfError maps a not-found playlist to NOT_FOUND_OR_PRIVATE")
    void throwIfErrorMapsNotFoundPlaylist() throws Exception
    {
        SpotifyException ex = assertThrows(SpotifyException.class,
                () -> SpotifyResponseParser.throwIfError(fixture("error-not-found.json")));
        assertEquals(Kind.NOT_FOUND_OR_PRIVATE, ex.kind());
    }

    @Test
    @DisplayName("throwIfError maps a not-found track to NOT_FOUND_OR_PRIVATE")
    void throwIfErrorMapsNotFoundTrack() throws Exception
    {
        SpotifyException ex = assertThrows(SpotifyException.class,
                () -> SpotifyResponseParser.throwIfError(fixture("error-not-found-track.json")));
        assertEquals(Kind.NOT_FOUND_OR_PRIVATE, ex.kind());
    }

    @Test
    @DisplayName("throwIfError maps a not-found album (no message field) to NOT_FOUND_OR_PRIVATE")
    void throwIfErrorMapsNotFoundAlbum() throws Exception
    {
        SpotifyException ex = assertThrows(SpotifyException.class,
                () -> SpotifyResponseParser.throwIfError(fixture("error-not-found-album.json")));
        assertEquals(Kind.NOT_FOUND_OR_PRIVATE, ex.kind());
    }

    @Test
    @DisplayName("throwIfError maps a generic error to NOT_FOUND_OR_PRIVATE, same as NotFound")
    void throwIfErrorMapsGenericError() throws Exception
    {
        // The fixtures' README says the web player treats GenericError the same as NotFound
        // (e.g. a malformed id, or a private playlist while anonymous), so this parser does too.
        SpotifyException ex = assertThrows(SpotifyException.class,
                () -> SpotifyResponseParser.throwIfError(fixture("error-generic.json")));
        assertEquals(Kind.NOT_FOUND_OR_PRIVATE, ex.kind());
    }

    @Test
    @DisplayName("throwIfError maps an anonymous library fetch to LOGIN_REQUIRED")
    void throwIfErrorMapsLibraryAnonymous() throws Exception
    {
        SpotifyException ex = assertThrows(SpotifyException.class,
                () -> SpotifyResponseParser.throwIfError(fixture("error-library-anonymous.json")));
        assertEquals(Kind.LOGIN_REQUIRED, ex.kind());
    }

    @Test
    @DisplayName("throwIfError does not pass a rejected bearer token through silently")
    void throwIfErrorMapsUnauthorized() throws Exception
    {
        SpotifyException ex = assertThrows(SpotifyException.class,
                () -> SpotifyResponseParser.throwIfError(fixture("error-unauthorized.json")));
        assertEquals(Kind.NETWORK, ex.kind());
    }

    @Test
    @DisplayName("a missing required field raises SpotifyException(CHANGED), never NPE")
    void missingFieldRaisesChangedNotNpe() throws Exception
    {
        JsonNode malformed = MAPPER.readTree(
                "{\"data\":{\"trackUnion\":{\"__typename\":\"Track\",\"id\":\"x\",\"name\":\"y\"}}}");

        SpotifyException ex = assertThrows(SpotifyException.class, () -> SpotifyResponseParser.track(malformed));
        assertEquals(Kind.CHANGED, ex.kind());
    }

    @Test
    @DisplayName("a missing artists list raises SpotifyException(CHANGED), never NPE or an empty artist list")
    void missingArtistsRaisesChanged() throws Exception
    {
        // id, name and duration are all present and well-formed; only firstArtist/otherArtists
        // are absent (as opposed to present-but-empty, which is legitimate for otherArtists).
        JsonNode malformed = MAPPER.readTree("""
                {"data":{"trackUnion":{"__typename":"Track","id":"x","name":"y",
                "duration":{"totalMilliseconds":1000}}}}
                """);

        SpotifyException ex = assertThrows(SpotifyException.class, () -> SpotifyResponseParser.track(malformed));
        assertEquals(Kind.CHANGED, ex.kind());
    }

    @Test
    @DisplayName("a missing items array on a page raises SpotifyException(CHANGED), never an empty page")
    void missingItemsArrayRaisesChanged() throws Exception
    {
        // totalCount is present (303), but "items" itself is absent, not just empty: a renamed
        // or dropped field, which must not look the same as a genuinely empty collection.
        JsonNode malformed = MAPPER.readTree("""
                {"data":{"playlistV2":{"__typename":"Playlist","name":"X",
                "ownerV2":{"data":{"name":"Y"}},"content":{"totalCount":303}}}}
                """);

        SpotifyException ex = assertThrows(SpotifyException.class,
                () -> SpotifyResponseParser.playlistPage(malformed));
        assertEquals(Kind.CHANGED, ex.kind());
    }

    @Test
    @DisplayName("a present but empty items array is a legitimate empty page, not an error")
    void emptyItemsArrayIsNotAnError() throws Exception
    {
        JsonNode emptyPlaylist = MAPPER.readTree("""
                {"data":{"playlistV2":{"__typename":"Playlist","name":"X",
                "ownerV2":{"data":{"name":"Y"}},"content":{"totalCount":0,"items":[]}}}}
                """);

        SpotifyPage page = SpotifyResponseParser.playlistPage(emptyPlaylist);
        assertEquals(0, page.total());
        assertTrue(page.songs().isEmpty());
    }
}
