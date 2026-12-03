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

import com.jagrosh.jmusicbot.audio.spotify.SpotifyLink;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyLink.Type;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Locale;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Ported from PR #77's {@code SpotifyParserTest}, adapted to {@link SpotifyLink}'s API.
 *
 * @author Arif Banai (arif-banai)
 * @author Fabrício (347fabricio)
 */
@DisplayName("SpotifyLink Parsing Tests")
class SpotifyLinkTest
{
    @Test
    @DisplayName("parses a valid track URL")
    void parsesValidTrackUrl()
    {
        SpotifyLink link = SpotifyLink.parse("https://open.spotify.com/track/4uLU6hMCjMI75M1A2tKUQC").orElseThrow();
        assertEquals(Type.TRACK, link.type());
        assertEquals("4uLU6hMCjMI75M1A2tKUQC", link.id());
    }

    @Test
    @DisplayName("parses a valid playlist URL")
    void parsesValidPlaylistUrl()
    {
        SpotifyLink link = SpotifyLink.parse("https://open.spotify.com/playlist/37i9dQZF1DXcBWIGoYBM5M").orElseThrow();
        assertEquals(Type.PLAYLIST, link.type());
        assertEquals("37i9dQZF1DXcBWIGoYBM5M", link.id());
    }

    @Test
    @DisplayName("parses a valid album URL")
    void parsesValidAlbumUrl()
    {
        SpotifyLink link = SpotifyLink.parse("https://open.spotify.com/album/4aawyAB9vmqN3uR72i224B").orElseThrow();
        assertEquals(Type.ALBUM, link.type());
        assertEquals("4aawyAB9vmqN3uR72i224B", link.id());
    }

    @Test
    @DisplayName("parses a Spotify URI (spotify:track:id)")
    void parsesSpotifyUri()
    {
        SpotifyLink link = SpotifyLink.parse("spotify:track:4uLU6hMCjMI75M1A2tKUQC").orElseThrow();
        assertEquals(Type.TRACK, link.type());
        assertEquals("4uLU6hMCjMI75M1A2tKUQC", link.id());
    }

    @Test
    @DisplayName("strips the ?si= tracking parameter and other query parameters")
    void stripsTrackingParameter()
    {
        String url = "https://open.spotify.com/track/4uLU6hMCjMI75M1A2tKUQC?si=1234567890abcdef&context=spotify%3Auser";
        SpotifyLink link = SpotifyLink.parse(url).orElseThrow();
        assertEquals(Type.TRACK, link.type());
        assertEquals("4uLU6hMCjMI75M1A2tKUQC", link.id());
    }

    @Test
    @DisplayName("parses a URL without an explicit scheme")
    void parsesUrlWithoutScheme()
    {
        SpotifyLink link = SpotifyLink.parse("open.spotify.com/track/4uLU6hMCjMI75M1A2tKUQC").orElseThrow();
        assertEquals(Type.TRACK, link.type());
        assertEquals("4uLU6hMCjMI75M1A2tKUQC", link.id());
    }

    @Test
    @DisplayName("parses a localized URL with an /intl-xx/ path prefix")
    void parsesLocalizedUrl()
    {
        SpotifyLink link = SpotifyLink.parse("https://open.spotify.com/intl-en/track/4uLU6hMCjMI75M1A2tKUQC").orElseThrow();
        assertEquals(Type.TRACK, link.type());
        assertEquals("4uLU6hMCjMI75M1A2tKUQC", link.id());
    }

    @Test
    @DisplayName("rejects a host-spoofing subdomain URL")
    void rejectsHostSpoofingSubdomain()
    {
        assertTrue(SpotifyLink.parse("https://open.spotify.com.attacker.com/track/4uLU6hMCjMI75M1A2tKUQC").isEmpty());
    }

    @Test
    @DisplayName("rejects a Spotify path embedded after a foreign host")
    void rejectsHostSpoofingEmbeddedPath()
    {
        assertTrue(SpotifyLink.parse("https://evil.com/open.spotify.com/track/4uLU6hMCjMI75M1A2tKUQC").isEmpty());
    }

    @Test
    @DisplayName("rejects a Spotify path embedded in another host's query string")
    void rejectsSpotifyPathInQueryParam()
    {
        assertTrue(SpotifyLink.parse("https://youtube.com/watch?v=x&r=open.spotify.com/track/4uLU6hMCjMI75M1A2tKUQC").isEmpty());
    }

    @Test
    @DisplayName("rejects null input")
    void rejectsNullInput()
    {
        assertTrue(SpotifyLink.parse(null).isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = { "https://youtube.com/watch?v=dQw4w9WgXcQ", "https://soundcloud.com/artist/track",
            "4uLU6hMCjMI75M1A2tKUQC", "", "   " })
    @DisplayName("rejects non-Spotify input formats")
    void rejectsNonSpotifyInput(String input)
    {
        assertTrue(SpotifyLink.parse(input).isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = { "https://open.spotify.com/track/123456789012345678901", // 21 chars (too short)
            "https://open.spotify.com/track/12345678901234567890123", // 23 chars (too long)
            "https://open.spotify.com/track/4uLU6hMCjMI75M1A2tKUQ!", // contains symbol (!)
            "https://open.spotify.com/track/4uLU6hMCjMI75M1A2_KUQC", // contains underscore (_)
            "https://open.spotify.com/track/4uLU6hMCjMI75M1A2 tKUQC", // contains space
            "spotify:track:invalidShortId", // short URI id
            "spotify:track:4uLU6hMCjMI75M1A2tKUQ@#" // special chars in URI
    })
    @DisplayName("rejects ids that fail Base62 22-character validation")
    void rejectsInvalidIds(String input)
    {
        assertTrue(SpotifyLink.parse(input).isEmpty());
    }

    @Test
    @DisplayName("spotify:liked parses to the LIKED type with an empty id")
    void parsesLikedUri()
    {
        assertEquals(new SpotifyLink(Type.LIKED, ""), SpotifyLink.parse("spotify:liked").orElseThrow());
    }

    @Test
    @DisplayName("recognised but unsupported entity types parse as UNSUPPORTED")
    void recognisesUnsupportedTypes()
    {
        assertEquals(Type.UNSUPPORTED,
                SpotifyLink.parse("https://open.spotify.com/episode/4rOoJ6Egrf8K2IrywzwOMk").orElseThrow().type());
        assertEquals(Type.UNSUPPORTED,
                SpotifyLink.parse("https://open.spotify.com/artist/0OdUWJ0sBjDrqHygGUXeCF").orElseThrow().type());
        assertEquals(Type.UNSUPPORTED,
                SpotifyLink.parse("spotify:show:4rOoJ6Egrf8K2IrywzwOMk").orElseThrow().type());
    }

    @Test
    @DisplayName("input that is not a Spotify link at all returns empty")
    void returnsEmptyForNonSpotifyInput()
    {
        assertTrue(SpotifyLink.parse("never gonna give you up").isEmpty());
    }

    @Test
    @DisplayName("canonicalUrl() rebuilds the open.spotify.com URL")
    void canonicalUrlRebuildsUrl()
    {
        SpotifyLink link = SpotifyLink.parse("spotify:track:4uLU6hMCjMI75M1A2tKUQC").orElseThrow();
        assertEquals("https://open.spotify.com/track/4uLU6hMCjMI75M1A2tKUQC", link.canonicalUrl());
    }

    @Test
    @DisplayName("canonicalUrl() for LIKED returns spotify:liked")
    void canonicalUrlForLiked()
    {
        assertEquals("spotify:liked", new SpotifyLink(Type.LIKED, "").canonicalUrl());
    }

    @Test
    @DisplayName("canonicalUrl() for ALBUM and PLAYLIST lowercase the type segment correctly")
    void canonicalUrlForAlbumAndPlaylist()
    {
        assertEquals("https://open.spotify.com/album/4aawyAB9vmqN3uR72i224B",
                new SpotifyLink(Type.ALBUM, "4aawyAB9vmqN3uR72i224B").canonicalUrl());
        assertEquals("https://open.spotify.com/playlist/37i9dQZF1DXcBWIGoYBM5M",
                new SpotifyLink(Type.PLAYLIST, "37i9dQZF1DXcBWIGoYBM5M").canonicalUrl());
    }

    @Test
    @DisplayName("canonicalUrl() and parsing stay locale-independent under a Turkish default locale")
    void localeIndependentUnderTurkishDefault()
    {
        Locale previous = Locale.getDefault();
        Locale.setDefault(new Locale("tr", "TR"));
        try
        {
            assertEquals("https://open.spotify.com/playlist/37i9dQZF1DXcBWIGoYBM5M",
                    new SpotifyLink(Type.PLAYLIST, "37i9dQZF1DXcBWIGoYBM5M").canonicalUrl());

            SpotifyLink link = SpotifyLink.parse("https://open.spotify.com/PLAYLIST/37i9dQZF1DXcBWIGoYBM5M").orElseThrow();
            assertEquals(Type.PLAYLIST, link.type());
        }
        finally
        {
            Locale.setDefault(previous);
        }
    }
}
