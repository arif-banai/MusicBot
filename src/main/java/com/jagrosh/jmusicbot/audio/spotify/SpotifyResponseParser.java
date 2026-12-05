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

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Converts Spotify's pathfinder (GraphQL) and embed-page responses into typed values.
 *
 * <p>Every method here is a pure function of its {@link JsonNode} (or, for
 * {@link #anonymousToken(String)}, raw HTML) input, so the whole class is tested offline
 * against responses captured from the real web player. Fields are read with
 * {@link JsonNode#path(String)} rather than {@code get}, so an absent or renamed field never
 * throws a {@link NullPointerException}: it surfaces as a {@link SpotifyException} with
 * {@link SpotifyException.Kind#CHANGED} instead, naming the response shape as the likely
 * cause. See {@code src/test/resources/spotify/README.md} for where every
 * {@link SpotifySong} field lives in each response.
 *
 * <p>On album, playlist and Liked Songs pages, one malformed song (say, a missing length or an
 * empty artist list) is dropped with a DEBUG line and the rest of the page is kept. The page is
 * {@link SpotifyException.Kind#CHANGED} only when its structure (the items array or the total
 * count) is missing, or when every playable item on it is malformed.
 *
 * @author Arif Banai (arif-banai)
 */
public final class SpotifyResponseParser
{
    private static final Logger LOGGER = LoggerFactory.getLogger(SpotifyResponseParser.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Pattern NEXT_DATA = Pattern.compile(
            "<script id=\"__NEXT_DATA__\" type=\"application/json\">(.*?)</script>", Pattern.DOTALL);

    private SpotifyResponseParser() {}

    /**
     * Extracts the anonymous bearer token embedded in an {@code open.spotify.com/embed/...}
     * page.
     *
     * @param embedHtml the embed page's raw HTML
     * @return the bearer token for pathfinder requests
     * @throws SpotifyException with {@link SpotifyException.Kind#CHANGED} if the page does
     *         not carry the expected {@code __NEXT_DATA__} script, or it has no token
     */
    public static String anonymousToken(String embedHtml) throws SpotifyException
    {
        Matcher matcher = NEXT_DATA.matcher(embedHtml);
        if(!matcher.find())
            throw changed("embed page is missing the __NEXT_DATA__ script");

        JsonNode root;
        try
        {
            root = MAPPER.readTree(matcher.group(1));
        }
        catch(JsonProcessingException e)
        {
            throw changed("embed page's __NEXT_DATA__ script is not valid JSON");
        }

        String token = root.path("props").path("pageProps").path("state").path("settings")
                .path("session").path("accessToken").asText("");
        if(token.isBlank())
            throw changed("embed page is missing an access token");

        return token;
    }

    /**
     * Reads when the embed page's anonymous token expires.
     *
     * @param embedHtml the embed page's raw HTML
     * @return the expiry as Unix milliseconds, or {@code 0} if the page does not say; callers
     *         then pick their own lifetime
     */
    public static long anonymousTokenExpiry(String embedHtml)
    {
        Matcher matcher = NEXT_DATA.matcher(embedHtml);
        if(!matcher.find())
            return 0L;

        try
        {
            JsonNode expiry = MAPPER.readTree(matcher.group(1)).path("props").path("pageProps").path("state")
                    .path("settings").path("session").path("accessTokenExpirationTimestampMs");
            return expiry.isNumber() ? expiry.asLong() : 0L;
        }
        catch(JsonProcessingException e)
        {
            return 0L;
        }
    }

    /**
     * Parses a {@code getTrack} response.
     *
     * <p>Returned even when {@code playability.playable} is {@code false}: the caller asked
     * for this exact track, so the parser does not decide whether an unplayable result is
     * still worth surfacing.
     */
    public static SpotifySong track(JsonNode root) throws SpotifyException
    {
        throwIfError(root);
        JsonNode trackUnion = root.path("data").path("trackUnion");

        String id = requireText(trackUnion, "id");
        String title = requireText(trackUnion, "name");
        List<String> artists = new ArrayList<>(artistNames(trackUnion.path("firstArtist"), "items"));
        artists.addAll(artistNames(trackUnion.path("otherArtists"), "items"));
        artists = requireArtists(artists);
        long lengthMs = requireLong(trackUnion.path("duration"), "totalMilliseconds");
        String artworkUrl = largestArtwork(trackUnion.path("albumOfTrack").path("coverArt"));

        return new SpotifySong(id, title, artists, lengthMs, null, artworkUrl);
    }

    /**
     * Parses a {@code getAlbum} response's first page: the album's metadata plus up to its
     * {@code limit} requested tracks.
     */
    public static SpotifyPage album(JsonNode root) throws SpotifyException
    {
        throwIfError(root);
        JsonNode albumUnion = root.path("data").path("albumUnion");

        String name = requireText(albumUnion, "name");
        String owner = joinArtists(albumUnion.path("artists"));
        String artworkUrl = largestArtwork(albumUnion.path("coverArt"));
        JsonNode tracksV2 = albumUnion.path("tracksV2");
        int total = requireInt(tracksV2, "totalCount");
        List<SpotifySong> songs = buildAlbumTracks(tracksV2, artworkUrl);

        return new SpotifyPage(name, owner, songs, total);
    }

    /**
     * Parses a {@code queryAlbumTracks} response: a later album page, which carries only
     * {@code playability} and {@code tracksV2} (no name, owner or cover art).
     */
    public static SpotifyPage albumTracksPage(JsonNode root) throws SpotifyException
    {
        throwIfError(root);
        JsonNode tracksV2 = root.path("data").path("albumUnion").path("tracksV2");
        int total = requireInt(tracksV2, "totalCount");
        List<SpotifySong> songs = buildAlbumTracks(tracksV2, null);

        return new SpotifyPage("", null, songs, total);
    }

    /**
     * Parses a {@code fetchPlaylist} or {@code fetchPlaylistContents} response. The first
     * page ({@code fetchPlaylist}) carries the playlist's name and owner; later pages do not,
     * so {@code name} comes back {@code ""} and {@code owner} {@code null} for those.
     *
     * <p>Local files, unavailable tracks, podcast episodes and any other non-{@code Track}
     * item are dropped silently; they never throw. A malformed track is dropped too, unless
     * every playable item on the page is malformed (see the class description).
     */
    public static SpotifyPage playlistPage(JsonNode root) throws SpotifyException
    {
        throwIfError(root);
        JsonNode playlist = root.path("data").path("playlistV2");

        String name = playlist.path("name").asText("");
        String owner = blankToNull(playlist.path("ownerV2").path("data").path("name").asText(""));
        JsonNode content = playlist.path("content");
        int total = requireInt(content, "totalCount");

        List<SpotifySong> songs = buildItems(requireArray(content, "items"), "playlist",
                SpotifyResponseParser::buildPlaylistTrack);

        return new SpotifyPage(name, owner, songs, total);
    }

    /**
     * Parses a {@code fetchLibraryTracks} ("Liked Songs") response. Non-{@code Track} items
     * (e.g. a {@code NotFound} placeholder) are dropped silently.
     */
    public static SpotifyPage likedPage(JsonNode root) throws SpotifyException
    {
        throwIfError(root);
        JsonNode tracks = root.path("data").path("me").path("library").path("tracks");
        int total = requireInt(tracks, "totalCount");

        List<SpotifySong> songs = buildItems(requireArray(tracks, "items"), "Liked Songs",
                SpotifyResponseParser::buildLikedTrack);

        return new SpotifyPage("", null, songs, total);
    }

    /**
     * Throws a classified {@link SpotifyException} when {@code root} is one of Spotify's
     * known error shapes. A clean response returns normally.
     *
     * <p>Checked, in order:
     * <ol>
     *     <li>A rejected bearer token ({@code {"error":{"status":...}}}, the shape returned
     *         for a plain HTTP 401) &rarr; {@link SpotifyException.Kind#NETWORK}. The API
     *         client is expected to catch this earlier from the HTTP status itself and retry
     *         with a fresh token; this is a defensive fallback.</li>
     *     <li>A top-level {@code errors[]} entry naming {@code PersistedQueryNotFound} or
     *         {@code GRAPHQL_UNKNOWN_OPERATION_NAME} &rarr; {@link SpotifyException.Kind#CHANGED}
     *         (the persisted-query hash rotated).</li>
     *     <li>{@code errors[]} alongside a null {@code data.me}, or any error message
     *         mentioning "not authorized" &rarr; {@link SpotifyException.Kind#LOGIN_REQUIRED}
     *         (e.g. Liked Songs without a logged-in session).</li>
     *     <li>Any other non-empty {@code errors[]} &rarr; {@link SpotifyException.Kind#CHANGED}.</li>
     *     <li>A direct child of {@code data} (e.g. {@code trackUnion}, {@code albumUnion},
     *         {@code playlistV2}) whose {@code __typename} is {@code NotFound} or
     *         {@code GenericError} &rarr; {@link SpotifyException.Kind#NOT_FOUND_OR_PRIVATE}.
     *         Only direct children are checked, since a playlist's own items can legitimately
     *         contain a nested {@code NotFound} entry that should simply be skipped.</li>
     * </ol>
     */
    public static void throwIfError(JsonNode root) throws SpotifyException
    {
        JsonNode statusError = root.path("error");
        if(statusError.has("status"))
        {
            throw new SpotifyException(SpotifyException.Kind.NETWORK,
                    "Spotify returned HTTP " + statusError.path("status").asInt() + ": "
                            + statusError.path("message").asText("unknown error"));
        }

        JsonNode errors = root.path("errors");
        if(errors.isArray() && !errors.isEmpty())
        {
            for(JsonNode error : errors)
            {
                String message = error.path("message").asText("");
                String code = error.path("extensions").path("code").asText("");
                if(message.equals("PersistedQueryNotFound") || code.equals("GRAPHQL_UNKNOWN_OPERATION_NAME"))
                    throw changed("Spotify API shape changed: " + message);
            }

            boolean meIsNull = root.path("data").path("me").isNull();
            boolean notAuthorized = false;
            for(JsonNode error : errors)
                if(error.path("message").asText("").toLowerCase(Locale.ROOT).contains("not authorized"))
                    notAuthorized = true;

            if(meIsNull || notAuthorized)
                throw new SpotifyException(SpotifyException.Kind.LOGIN_REQUIRED,
                        "Spotify requires a logged-in session for this request");

            throw changed("Spotify returned an error: " + errors.get(0).path("message").asText("unknown error"));
        }

        JsonNode data = root.path("data");
        if(data.isObject())
        {
            Iterator<String> fields = data.fieldNames();
            while(fields.hasNext())
            {
                JsonNode child = data.path(fields.next());
                String typename = child.path("__typename").asText("");
                if(typename.equals("NotFound") || typename.equals("GenericError"))
                    throw new SpotifyException(SpotifyException.Kind.NOT_FOUND_OR_PRIVATE,
                            "Spotify reported " + typename + " for this request");
            }
        }
    }

    // ---- album/playlist/liked item builders ----

    /**
     * Builds one song from a page item, or returns {@code null} for an item that is not a
     * playable track.
     */
    @FunctionalInterface
    private interface ItemBuilder
    {
        @Nullable
        SpotifySong build(JsonNode item) throws SpotifyException;
    }

    /**
     * Builds every playable song in {@code items}. A playable item that is malformed is dropped
     * with a DEBUG line, so one odd entry does not cost the whole page.
     *
     * @param listing names the page in log lines and the exception message
     * @throws SpotifyException with {@link SpotifyException.Kind#CHANGED} if there were playable
     *         items and every one of them was malformed: then the response shape, not one
     *         entry, is the likely cause
     */
    private static List<SpotifySong> buildItems(JsonNode items, String listing, ItemBuilder builder) throws SpotifyException
    {
        List<SpotifySong> songs = new ArrayList<>();
        SpotifyException firstFailure = null;
        int failures = 0;
        int index = 0;
        for(JsonNode item : items)
        {
            try
            {
                SpotifySong song = builder.build(item);
                if(song != null)
                    songs.add(song);
            }
            catch(SpotifyException e)
            {
                failures++;
                if(firstFailure == null)
                    firstFailure = e;
                LOGGER.debug("Skipping malformed {} item {}: {}", listing, index, e.getMessage());
            }
            index++;
        }

        if(firstFailure != null && songs.isEmpty())
            throw changed("every playable " + listing + " item is malformed (" + failures + ", first: "
                    + firstFailure.getMessage() + ")");

        return songs;
    }

    /**
     * Builds every playable song from an {@code albumUnion.tracksV2} node, shared by
     * {@link #album(JsonNode)} (which has a cover art URL to attach) and
     * {@link #albumTracksPage(JsonNode)} (which does not).
     */
    private static List<SpotifySong> buildAlbumTracks(JsonNode tracksV2, @Nullable String artworkUrl) throws SpotifyException
    {
        return buildItems(requireArray(tracksV2, "items"), "album", item -> buildAlbumTrack(item, artworkUrl));
    }

    /**
     * Builds a song from an {@code albumUnion.tracksV2.items[]} entry, or returns {@code null}
     * for a missing or unplayable track. The id comes from the track's {@code uri}, since album
     * track items carry no {@code id} field of their own.
     */
    @Nullable
    private static SpotifySong buildAlbumTrack(JsonNode item, @Nullable String artworkUrl) throws SpotifyException
    {
        JsonNode track = item.path("track");
        if(track.isMissingNode() || track.isNull() || !isPlayable(track))
            return null;

        String id = idFromUri(track, "uri");
        String title = requireText(track, "name");
        List<String> artists = requireArtists(artistNames(track.path("artists"), "items"));
        long lengthMs = requireLong(track.path("duration"), "totalMilliseconds");

        return new SpotifySong(id, title, artists, lengthMs, null, artworkUrl);
    }

    /**
     * Builds a song from a {@code playlistV2.content.items[]} entry, or returns {@code null}
     * for anything that is not a playable track: a local file, an unavailable track, a
     * podcast episode, an unknown wrapper type, or a {@code null} {@code itemV2}.
     */
    @Nullable
    private static SpotifySong buildPlaylistTrack(JsonNode item) throws SpotifyException
    {
        JsonNode itemV2 = item.path("itemV2");
        if(itemV2.isMissingNode() || itemV2.isNull())
            return null;
        if(!"TrackResponseWrapper".equals(itemV2.path("__typename").asText("")))
            return null;

        JsonNode data = itemV2.path("data");
        if(!"Track".equals(data.path("__typename").asText("")) || !isPlayable(data))
            return null;

        String id = idFromUri(data, "uri");
        String title = requireText(data, "name");
        List<String> artists = requireArtists(artistNames(data.path("artists"), "items"));
        long lengthMs = requireLong(data.path("trackDuration"), "totalMilliseconds");
        String artworkUrl = largestArtwork(data.path("albumOfTrack").path("coverArt"));

        return new SpotifySong(id, title, artists, lengthMs, null, artworkUrl);
    }

    /**
     * Builds a song from a {@code me.library.tracks.items[]} entry, or returns {@code null}
     * for anything that is not a playable track (e.g. a {@code NotFound} placeholder). The id
     * comes from the wrapping {@code track._uri}, since {@code track.data} carries no
     * {@code uri} of its own here.
     */
    @Nullable
    private static SpotifySong buildLikedTrack(JsonNode item) throws SpotifyException
    {
        JsonNode track = item.path("track");
        JsonNode data = track.path("data");
        if(!"Track".equals(data.path("__typename").asText("")) || !isPlayable(data))
            return null;

        String id = idFromUri(track, "_uri");
        String title = requireText(data, "name");
        List<String> artists = requireArtists(artistNames(data.path("artists"), "items"));
        long lengthMs = requireLong(data.path("duration"), "totalMilliseconds");
        String artworkUrl = largestArtwork(data.path("albumOfTrack").path("coverArt"));

        return new SpotifySong(id, title, artists, lengthMs, null, artworkUrl);
    }

    // ---- small shared helpers ----

    /**
     * @return {@code false} only when {@code node.playability.playable} is explicitly
     *         {@code false}; a missing {@code playability} is treated as playable
     */
    private static boolean isPlayable(JsonNode node)
    {
        JsonNode playable = node.path("playability").path("playable");
        return !(playable.isBoolean() && !playable.asBoolean());
    }

    /**
     * Reads a {@code <container>.items[].profile.name}-shaped list, skipping any entry
     * without a usable name.
     *
     * @throws SpotifyException with {@link SpotifyException.Kind#CHANGED} if {@code items}
     *         is missing or not an array; an empty array is legitimate (e.g. {@code
     *         otherArtists} on a single-artist track) and returns an empty list
     */
    private static List<String> artistNames(JsonNode container, String itemsField) throws SpotifyException
    {
        List<String> names = new ArrayList<>();
        for(JsonNode item : requireArray(container, itemsField))
        {
            String name = item.path("profile").path("name").asText("");
            if(!name.isBlank())
                names.add(name);
        }
        return names;
    }

    private static String joinArtists(JsonNode container) throws SpotifyException
    {
        return blankToNull(String.join(", ", artistNames(container, "items")));
    }

    /**
     * Combines a track's artist lists and requires at least one name: every real Spotify
     * track has an artist, so an empty result means parsing missed something, not that the
     * track genuinely has none.
     */
    private static List<String> requireArtists(List<String> artists) throws SpotifyException
    {
        if(artists.isEmpty())
            throw changed("missing artists");

        return artists;
    }

    /**
     * Picks the cover art URL with the largest {@code width}, or the first source when sizes
     * are absent (ties keep whichever source was seen first).
     *
     * @return the largest artwork URL, or {@code null} if {@code coverArt} has no sources
     */
    @Nullable
    private static String largestArtwork(JsonNode coverArt)
    {
        JsonNode sources = coverArt.path("sources");
        if(!sources.isArray() || sources.isEmpty())
            return null;

        JsonNode best = null;
        for(JsonNode source : sources)
            if(best == null || source.path("width").asInt(-1) > best.path("width").asInt(-1))
                best = source;

        return blankToNull(best.path("url").asText(""));
    }

    /**
     * Derives a track id from a {@code spotify:track:<id>}-shaped uri read from {@code field},
     * for the item shapes (album and playlist tracks) that carry no {@code id} field.
     */
    private static String idFromUri(JsonNode node, String field) throws SpotifyException
    {
        String uri = requireText(node, field);
        int separator = uri.lastIndexOf(':');
        if(separator < 0 || separator == uri.length() - 1)
            throw changed("malformed uri: " + uri);

        return uri.substring(separator + 1);
    }

    @Nullable
    private static String blankToNull(String value)
    {
        return value.isBlank() ? null : value;
    }

    private static String requireText(JsonNode node, String field) throws SpotifyException
    {
        String value = node.path(field).asText(null);
        if(value == null || value.isBlank())
            throw changed("missing \"" + field + "\"");

        return value;
    }

    private static long requireLong(JsonNode node, String field) throws SpotifyException
    {
        JsonNode value = node.path(field);
        if(!value.isNumber())
            throw changed("missing \"" + field + "\"");

        return value.asLong();
    }

    private static int requireInt(JsonNode node, String field) throws SpotifyException
    {
        JsonNode value = node.path(field);
        if(!value.isNumber())
            throw changed("missing \"" + field + "\"");

        return value.asInt();
    }

    /**
     * @throws SpotifyException with {@link SpotifyException.Kind#CHANGED} if {@code field}
     *         is absent or not an array; an empty array (present, zero elements) passes, so
     *         a genuinely empty collection is not mistaken for a renamed or dropped field
     */
    private static JsonNode requireArray(JsonNode node, String field) throws SpotifyException
    {
        JsonNode value = node.path(field);
        if(!value.isArray())
            throw changed("missing \"" + field + "\"");

        return value;
    }

    private static SpotifyException changed(String message)
    {
        return new SpotifyException(SpotifyException.Kind.CHANGED, message);
    }
}
