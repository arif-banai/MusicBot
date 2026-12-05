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
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyException.Kind;
import com.sedmelluq.discord.lavaplayer.tools.io.HttpInterface;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.client.methods.HttpGet;
import org.apache.http.util.EntityUtils;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.LongSupplier;

/**
 * Reads tracks, albums, playlists and Liked Songs from Spotify's web-player API.
 *
 * <p>Two endpoints are involved (see {@code src/test/resources/spotify/README.md}):
 * <ul>
 *     <li>An {@code open.spotify.com/embed/track/...} page, which carries an anonymous bearer
 *         token. It is cached until shortly before its stated expiry.</li>
 *     <li>The pathfinder GraphQL endpoint, which answers persisted queries named by the
 *         hashes in {@link SpotifyWebValues}.</li>
 * </ul>
 *
 * <p>Errors come back as a {@link SpotifyException}:
 * <ul>
 *     <li>A 401 drops the token and retries once with a fresh one. A second 401 is
 *         {@link Kind#CHANGED} and asks the values provider for an early refresh.</li>
 *     <li>For the login token, "drops" means {@link SpotifyTokenSource#invalidate(String)}.
 *         If the login then has no token to give, the request is {@link Kind#LOGIN_REJECTED}
 *         when {@link SpotifyTokenSource#isRejected()} (cookie rejected, secret outdated; the
 *         login itself asks for new values when the secret is the problem, so the client does
 *         not), otherwise {@link Kind#NETWORK}.</li>
 *     <li>A 429 is {@link Kind#RATE_LIMITED}.</li>
 *     <li>A rotated hash (or any other {@link Kind#CHANGED} error body) also asks the values
 *         provider for an early refresh.</li>
 * </ul>
 *
 * <p>Any {@link Kind#CHANGED} failure, whether from an error body, a response that no longer
 * parses or a fresh token refused twice, is logged at WARN with the operation and a hint
 * (update the bot, or turn on {@code playback.spotify.autoUpdate}), once per values version
 * rather than once per request.
 *
 * <p>Tokens are never logged or put in exception messages.
 *
 * @author Arif Banai (arif-banai)
 */
public class SpotifyApiClient
{
    /** Where the embed page (and its anonymous token) lives. */
    public static final String OPEN_BASE = "https://open.spotify.com";

    /** Where the pathfinder API lives. */
    public static final String API_BASE = "https://api-partner.spotify.com";

    /** Albums and playlists: 303 songs is two requests. Spotify accepted up to 1000 in tests. */
    static final int PAGE_SIZE = 200;

    /** Liked Songs: the web player's own page size; larger values are untested. */
    static final int LIKED_PAGE_SIZE = 50;

    private static final String USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36";

    /** Any public track's embed page carries a token; this one is long-lived. */
    private static final String EMBED_TRACK_ID = "4cOdK2wGLETKBW3PvgPWqT";

    /** Used when the embed page does not say when its token expires. */
    private static final long DEFAULT_TOKEN_LIFETIME_MS = 30L * 60 * 1000;

    /** Fetch a new token this long before the old one expires. */
    private static final long TOKEN_REFRESH_MARGIN_MS = 60L * 1000;

    private static final Logger LOGGER = LoggerFactory.getLogger(SpotifyApiClient.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final SpotifyWebValuesProvider values;
    @Nullable
    private final SpotifyTokenSource login;
    private final String openBase;
    private final String apiBase;
    private final int maxTracks;
    private final LongSupplier clock;

    private final Object tokenLock = new Object();
    private volatile CachedToken anonymousToken;

    private final Bearer anonymous = new Bearer()
    {
        @Override
        public String token(HttpInterface http, @Nullable String operationAfterRejection) throws SpotifyException
        {
            return anonymousToken(http);
        }

        @Override
        public void rejected(String token)
        {
            synchronized(tokenLock)
            {
                CachedToken cached = anonymousToken;
                if(cached != null && cached.value().equals(token))
                    anonymousToken = null;
            }
        }

        @Override
        public SpotifyException rejectedTwice(String operation)
        {
            // A freshly fetched anonymous token should always work, so a second refusal
            // means the protocol moved. Check for new values early; query() logs it.
            values.requestRefresh();
            return new SpotifyException(Kind.CHANGED, "Spotify rejected a freshly fetched anonymous token");
        }
    };

    private final Bearer loggedIn = new Bearer()
    {
        @Override
        public String token(HttpInterface http, @Nullable String operationAfterRejection) throws SpotifyException
        {
            Optional<String> token = loginToken(http);
            if(token.isPresent())
                return token.get();
            if(operationAfterRejection == null)
                throw loginRequired();

            // The login dropped the refused token and could not get a new one. If Spotify refused
            // the login itself (cookie rejected, secret outdated), the login has logged which and,
            // for an outdated secret, asked for new values. Otherwise it could not reach Spotify.
            if(login != null && login.isRejected())
            {
                LOGGER.warn("Spotify refused the login token for {}, and then the login itself", operationAfterRejection);
                throw new SpotifyException(Kind.LOGIN_REJECTED, "Spotify no longer accepts the saved login");
            }
            LOGGER.warn("Spotify refused the login token for {}, and a new one could not be fetched right now", operationAfterRejection);
            throw new SpotifyException(Kind.NETWORK, "Couldn't reach Spotify's login right now");
        }

        @Override
        public void rejected(String token)
        {
            if(login != null)
                login.invalidate(token);
        }

        @Override
        public SpotifyException rejectedTwice(String operation)
        {
            // The login handed over a fresh token (or one it could not drop) and Spotify refused
            // that too, so the cookie is not the obvious culprit: treat it like the anonymous
            // token and check for new values early. query() logs it.
            values.requestRefresh();
            return new SpotifyException(Kind.CHANGED, "Spotify rejected the logged-in session's token twice");
        }
    };

    /**
     * @param values the persisted-query hashes to use
     * @param login the logged-in session, or {@code null} for anonymous access only
     * @param maxTracks the most songs to return from one album, playlist or Liked Songs
     */
    public SpotifyApiClient(SpotifyWebValuesProvider values, @Nullable SpotifyTokenSource login, int maxTracks)
    {
        this(values, login, OPEN_BASE, API_BASE, maxTracks);
    }

    /**
     * @param openBase the embed page's scheme and host; tests point this at a local server
     * @param apiBase the pathfinder API's scheme and host; tests point this at a local server
     */
    public SpotifyApiClient(SpotifyWebValuesProvider values, @Nullable SpotifyTokenSource login,
                            String openBase, String apiBase, int maxTracks)
    {
        this(values, login, openBase, apiBase, maxTracks, System::currentTimeMillis);
    }

    /**
     * @param clock the current time in Unix milliseconds, for token expiry; tests pin it
     */
    public SpotifyApiClient(SpotifyWebValuesProvider values, @Nullable SpotifyTokenSource login,
                            String openBase, String apiBase, int maxTracks, LongSupplier clock)
    {
        this.values = values;
        this.login = login;
        this.openBase = openBase;
        this.apiBase = apiBase;
        this.maxTracks = Math.max(1, maxTracks);
        this.clock = clock;
    }

    /**
     * Loads one track. Returned even if Spotify marks it unplayable in this region: the
     * caller asked for this exact track.
     *
     * @param id the 22-character track id
     */
    public SpotifySong track(HttpInterface http, String id) throws SpotifyException
    {
        ObjectNode variables = MAPPER.createObjectNode().put("uri", "spotify:track:" + id);
        JsonNode root = query(http, anonymous, "getTrack", variables);
        try
        {
            return SpotifyResponseParser.track(root);
        }
        catch(SpotifyException e)
        {
            throw logIfChanged("getTrack", e);
        }
    }

    /**
     * Loads an album's playable songs, up to {@code maxTracks}.
     *
     * @param id the 22-character album id
     */
    public SpotifyCollection album(HttpInterface http, String id) throws SpotifyException
    {
        return collect(http, anonymous, Listing.ALBUM, "spotify:album:" + id);
    }

    /**
     * Loads a playlist's playable songs, up to {@code maxTracks}. Tries anonymously first;
     * if Spotify reports it missing or private and a login is working, tries once more with
     * the login token (the playlist may be private to that account).
     *
     * @param id the 22-character playlist id
     */
    public SpotifyCollection playlist(HttpInterface http, String id) throws SpotifyException
    {
        String uri = "spotify:playlist:" + id;
        try
        {
            return collect(http, anonymous, Listing.PLAYLIST, uri);
        }
        catch(SpotifyException e)
        {
            if(e.kind() != Kind.NOT_FOUND_OR_PRIVATE || loginToken(http).isEmpty())
                throw e;

            return collect(http, loggedIn, Listing.PLAYLIST, uri);
        }
    }

    /**
     * Loads the logged-in account's Liked Songs, up to {@code maxTracks}.
     *
     * @throws SpotifyException with {@link Kind#LOGIN_REQUIRED}, before any request, if there
     *         is no working login
     */
    public SpotifyCollection likedSongs(HttpInterface http) throws SpotifyException
    {
        if(loginToken(http).isEmpty())
            throw loginRequired();

        return collect(http, loggedIn, Listing.LIKED, null);
    }

    // ---- paging ----

    /**
     * The three paged listings, and how each one's requests and responses are shaped.
     */
    private enum Listing
    {
        ALBUM("getAlbum", "queryAlbumTracks", PAGE_SIZE),
        PLAYLIST("fetchPlaylist", "fetchPlaylistContents", PAGE_SIZE),
        LIKED("fetchLibraryTracks", "fetchLibraryTracks", LIKED_PAGE_SIZE);

        final String firstOperation;
        final String nextOperation;
        final int pageSize;

        Listing(String firstOperation, String nextOperation, int pageSize)
        {
            this.firstOperation = firstOperation;
            this.nextOperation = nextOperation;
            this.pageSize = pageSize;
        }

        ObjectNode variables(@Nullable String uri, boolean first, int offset)
        {
            ObjectNode variables = MAPPER.createObjectNode();
            if(uri != null)
                variables.put("uri", uri);
            if(this == ALBUM && first)
                variables.put("locale", "");
            variables.put("offset", offset);
            variables.put("limit", pageSize);
            if(this == PLAYLIST && first)
                variables.put("enableWatchFeedEntrypoint", false);
            return variables;
        }

        SpotifyPage parse(JsonNode root, boolean first) throws SpotifyException
        {
            return switch(this)
            {
                case ALBUM -> first ? SpotifyResponseParser.album(root) : SpotifyResponseParser.albumTracksPage(root);
                case PLAYLIST -> SpotifyResponseParser.playlistPage(root);
                case LIKED -> SpotifyResponseParser.likedPage(root);
            };
        }

        /**
         * @return how many items the page held, counting the ones the parser skipped
         */
        int rawItemCount(JsonNode root)
        {
            JsonNode data = root.path("data");
            JsonNode items = switch(this)
            {
                case ALBUM -> data.path("albumUnion").path("tracksV2").path("items");
                case PLAYLIST -> data.path("playlistV2").path("content").path("items");
                case LIKED -> data.path("me").path("library").path("tracks").path("items");
            };
            return items.size();
        }
    }

    /**
     * Fetches pages until the listing ends or {@code maxTracks} songs are collected. The
     * offset advances by each page's raw item count, including skipped local, unavailable
     * and podcast items, so no item is fetched twice or missed.
     */
    private SpotifyCollection collect(HttpInterface http, Bearer bearer, Listing listing, @Nullable String uri)
            throws SpotifyException
    {
        List<SpotifySong> songs = new ArrayList<>();
        String name = "";
        String owner = null;
        String albumCover = null;
        int offset = 0;
        boolean first = true;

        while(true)
        {
            String operation = first ? listing.firstOperation : listing.nextOperation;
            JsonNode root = query(http, bearer, operation, listing.variables(uri, first, offset));
            SpotifyPage page;
            try
            {
                page = listing.parse(root, first);
            }
            catch(SpotifyException e)
            {
                throw logIfChanged(operation, e);
            }

            if(first)
            {
                name = listing == Listing.LIKED ? "Liked Songs" : page.name();
                owner = page.owner();
                if(listing == Listing.ALBUM && !page.songs().isEmpty())
                    albumCover = page.songs().get(0).artworkUrl();
            }

            for(SpotifySong song : page.songs())
            {
                if(songs.size() >= maxTracks)
                    break;
                // Later album pages carry no cover art; every track shares the album's.
                songs.add(song.artworkUrl() == null && albumCover != null ? withArtwork(song, albumCover) : song);
            }

            int raw = listing.rawItemCount(root);
            offset += raw;
            first = false;
            if(songs.size() >= maxTracks || raw == 0 || offset >= page.total())
                break;
        }

        return new SpotifyCollection(name, owner, List.copyOf(songs));
    }

    private static SpotifySong withArtwork(SpotifySong song, String artworkUrl)
    {
        return new SpotifySong(song.id(), song.title(), song.artists(), song.lengthMs(), song.isrc(), artworkUrl);
    }

    // ---- requests ----

    /**
     * A bearer token and how to react when Spotify refuses it.
     */
    private interface Bearer
    {
        /**
         * @param operationAfterRejection {@code null} on the first attempt; on the retry after
         *        a 401, the operation that was refused
         */
        String token(HttpInterface http, @Nullable String operationAfterRejection) throws SpotifyException;

        /** Forget {@code token} so the retry gets a fresh one. */
        void rejected(String token);

        /** Logs and returns the error once a fresh token has been refused too. */
        SpotifyException rejectedTwice(String operation);
    }

    /**
     * Runs one pathfinder query, retrying once with a fresh token on a 401.
     *
     * @return the response body, already checked for Spotify's error shapes
     */
    private JsonNode query(HttpInterface http, Bearer bearer, String operation, ObjectNode variables)
            throws SpotifyException
    {
        try
        {
            return queryOnce(http, bearer, operation, variables);
        }
        catch(SpotifyException e)
        {
            throw logIfChanged(operation, e);
        }
    }

    /**
     * Logs a {@link Kind#CHANGED} failure at WARN, once per values version.
     *
     * @return {@code e}, for the caller to throw
     */
    private SpotifyException logIfChanged(String operation, SpotifyException e)
    {
        if(e.kind() == Kind.CHANGED && values.claimChangedWarning())
        {
            LOGGER.warn("Spotify {} failed: {}. Spotify may have changed its web player; update the bot, "
                    + "or turn on playback.spotify.autoUpdate. Not repeated for Spotify values v{}.",
                    operation, e.getMessage(), values.current().version());
        }
        return e;
    }

    private JsonNode queryOnce(HttpInterface http, Bearer bearer, String operation, ObjectNode variables)
            throws SpotifyException
    {
        String url = apiBase + "/pathfinder/v1/query"
                + "?operationName=" + encode(operation)
                + "&variables=" + encode(variables.toString())
                + "&extensions=" + encode(extensions(values.current().operation(operation)));

        for(int attempt = 0; attempt < 2; attempt++)
        {
            String token = bearer.token(http, attempt == 0 ? null : operation);
            HttpGet request = new HttpGet(url);
            request.setHeader("Authorization", "Bearer " + token);
            request.setHeader("app-platform", "WebPlayer");
            request.setHeader("Accept", "application/json");
            applyBrowserHeaders(request);

            Response response = execute(http, request, operation);
            if(response.status() == 401)
            {
                bearer.rejected(token);
                continue;
            }

            return checkBody(response, operation);
        }

        throw bearer.rejectedTwice(operation);
    }

    /**
     * Classifies a non-401 pathfinder response: 429 first, then Spotify's own error shapes
     * (which also arrive with HTTP 400), then any other non-200 status.
     */
    private JsonNode checkBody(Response response, String operation) throws SpotifyException
    {
        if(response.status() == 429)
            throw rateLimited();

        JsonNode root;
        try
        {
            root = MAPPER.readTree(response.body());
        }
        catch(JsonProcessingException e)
        {
            root = null;
        }

        if(root == null || !root.isObject())
        {
            if(response.status() == 200)
                throw new SpotifyException(Kind.CHANGED, "Spotify answered " + operation + " with something other than JSON");
            throw network(response.status(), operation);
        }

        try
        {
            SpotifyResponseParser.throwIfError(root);
        }
        catch(SpotifyException e)
        {
            if(e.kind() == Kind.CHANGED)
                values.requestRefresh();
            throw e;
        }

        if(response.status() != 200)
            throw network(response.status(), operation);

        return root;
    }

    /**
     * @return the cached anonymous token, or a freshly fetched one if it is missing or about
     *         to expire. A fresh token is used as-is even if its expiry already looks close.
     */
    private String anonymousToken(HttpInterface http) throws SpotifyException
    {
        CachedToken cached = anonymousToken;
        if(cached != null && clock.getAsLong() < cached.refreshAt())
            return cached.value();

        synchronized(tokenLock)
        {
            cached = anonymousToken;
            if(cached != null && clock.getAsLong() < cached.refreshAt())
                return cached.value();

            HttpGet request = new HttpGet(openBase + "/embed/track/" + EMBED_TRACK_ID);
            applyBrowserHeaders(request);
            Response response = execute(http, request, "the embed page");
            if(response.status() == 429)
                throw rateLimited();
            if(response.status() != 200)
                throw network(response.status(), "the embed page");

            String token = SpotifyResponseParser.anonymousToken(response.body());
            long expiry = SpotifyResponseParser.anonymousTokenExpiry(response.body());
            if(expiry <= 0)
                expiry = clock.getAsLong() + DEFAULT_TOKEN_LIFETIME_MS;

            anonymousToken = new CachedToken(token, expiry - TOKEN_REFRESH_MARGIN_MS);
            return token;
        }
    }

    private Optional<String> loginToken(HttpInterface http)
    {
        if(login == null)
            return Optional.empty();

        return login.accessToken(http).filter(token -> !token.isBlank());
    }

    private record CachedToken(String value, long refreshAt)
    {
        @Override
        public String toString()
        {
            return "CachedToken[refreshAt=" + refreshAt + "]";
        }
    }

    record Response(int status, String body)
    {
        @Override
        public String toString()
        {
            return "Response[status=" + status + "]";
        }
    }

    /**
     * Runs {@code request} and reads the whole body. Never puts the request's headers or the
     * body in the exception message.
     *
     * @param what names the request in error messages
     */
    static Response execute(HttpInterface http, HttpGet request, String what) throws SpotifyException
    {
        try(CloseableHttpResponse response = http.execute(request))
        {
            int status = response.getStatusLine().getStatusCode();
            String body = response.getEntity() == null ? "" : EntityUtils.toString(response.getEntity(), StandardCharsets.UTF_8);
            return new Response(status, body);
        }
        catch(InterruptedIOException e)
        {
            // lavaplayer interrupts the loading thread to cancel; keep that visible.
            Thread.currentThread().interrupt();
            throw new SpotifyException(Kind.NETWORK, "Interrupted while asking Spotify for " + what);
        }
        catch(IOException e)
        {
            // The class only: an I/O error's text can name hosts, ports and proxy details.
            throw new SpotifyException(Kind.NETWORK, "Could not reach Spotify for " + what + " ("
                    + e.getClass().getSimpleName() + ")");
        }
    }

    static void applyBrowserHeaders(HttpGet request)
    {
        request.setHeader("Accept-Language", "en");
        request.setHeader("User-Agent", USER_AGENT);
    }

    private static String extensions(String hash)
    {
        ObjectNode persistedQuery = MAPPER.createObjectNode().put("version", 1).put("sha256Hash", hash);
        ObjectNode extensions = MAPPER.createObjectNode();
        extensions.set("persistedQuery", persistedQuery);
        return extensions.toString();
    }

    private static String encode(String value)
    {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    static SpotifyException rateLimited()
    {
        return new SpotifyException(Kind.RATE_LIMITED, "Spotify is limiting requests right now");
    }

    static SpotifyException network(int status, String what)
    {
        return new SpotifyException(Kind.NETWORK, "Spotify answered HTTP " + status + " for " + what);
    }

    private static SpotifyException loginRequired()
    {
        return new SpotifyException(Kind.LOGIN_REQUIRED, "This needs a logged-in Spotify session");
    }
}
