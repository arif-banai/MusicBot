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

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Parses user input into a Spotify request descriptor.
 *
 * <p>This class performs no I/O, which keeps URL handling fully unit-testable. It
 * recognizes {@code open.spotify.com} URLs and {@code spotify:} URIs, strips tracking
 * query parameters and {@code /intl-xx/} path prefixes, and validates ids as 22-character
 * base-62 strings. A host must match {@code open.spotify.com} exactly: lookalike hosts
 * such as {@code open.spotify.com.attacker.com} or a Spotify path embedded in another
 * host's path or query string are not recognized as Spotify links.
 *
 * <p>Based on Fabrício (347fabricio)'s parser in PR #77.
 *
 * @author Arif Banai (arif-banai)
 * @author Fabrício (347fabricio)
 */
public record SpotifyLink(Type type, String id)
{
    public enum Type { TRACK, ALBUM, PLAYLIST, LIKED, UNSUPPORTED }

    private static final String HOST = "open.spotify.com";
    private static final Pattern ID = Pattern.compile("^[0-9A-Za-z]{22}$");
    private static final Pattern INTL_SEGMENT = Pattern.compile("^intl-[A-Za-z]{2}$");
    private static final Pattern SPOTIFY_URI = Pattern.compile("^spotify:([A-Za-z]+):(.+)$");

    /**
     * Parses the given input.
     *
     * @param input raw user input, may be null
     * @return the parsed link, or empty if the input is not a Spotify link at all
     */
    public static Optional<SpotifyLink> parse(String input)
    {
        if(input == null)
            return Optional.empty();

        String trimmed = input.trim();
        if(trimmed.isEmpty())
            return Optional.empty();

        if(trimmed.equalsIgnoreCase("spotify:liked"))
            return Optional.of(new SpotifyLink(Type.LIKED, ""));

        Matcher uri = SPOTIFY_URI.matcher(trimmed);
        if(uri.matches())
        {
            String id = uri.group(2);
            return ID.matcher(id).matches()
                    ? Optional.of(new SpotifyLink(resolveType(uri.group(1)), id))
                    : Optional.empty();
        }

        URI parsed = toUri(trimmed);
        if(parsed == null)
            return Optional.empty();

        String host = parsed.getHost();
        if(host == null || !host.equalsIgnoreCase(HOST))
            return Optional.empty();

        String path = parsed.getPath();
        if(path == null)
            return Optional.empty();

        String[] segments = path.replaceFirst("^/+", "").split("/");
        int offset = segments.length > 0 && INTL_SEGMENT.matcher(segments[0]).matches() ? 1 : 0;
        if(segments.length != offset + 2)
            return Optional.empty();

        String id = segments[offset + 1];
        if(!ID.matcher(id).matches())
            return Optional.empty();

        return Optional.of(new SpotifyLink(resolveType(segments[offset]), id));
    }

    /**
     * Parses {@code input} as a URI, assuming an {@code https} scheme when none is given
     * (e.g. {@code open.spotify.com/track/id}) so host validation still applies.
     */
    private static URI toUri(String input)
    {
        try
        {
            return input.contains("://") ? new URI(input) : new URI("https://" + input);
        }
        catch(URISyntaxException | IllegalArgumentException e)
        {
            return null;
        }
    }

    private static Type resolveType(String segment)
    {
        return switch(segment.toLowerCase(Locale.ROOT))
        {
            case "track" -> Type.TRACK;
            case "album" -> Type.ALBUM;
            case "playlist" -> Type.PLAYLIST;
            default -> Type.UNSUPPORTED;
        };
    }

    /**
     * Rebuilds the canonical {@code open.spotify.com} URL for this link, or
     * {@code spotify:liked} for {@link Type#LIKED}.
     *
     * @return the canonical URL
     */
    public String canonicalUrl()
    {
        if(type == Type.LIKED)
            return "spotify:liked";

        return "https://" + HOST + "/" + type.name().toLowerCase(Locale.ROOT) + "/" + id;
    }
}
