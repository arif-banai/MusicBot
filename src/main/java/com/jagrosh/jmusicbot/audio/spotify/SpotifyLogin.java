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
import com.jagrosh.jmusicbot.audio.spotify.SpotifyException.Kind;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyWebValues.TotpSecret;
import com.sedmelluq.discord.lavaplayer.tools.io.HttpInterface;
import org.apache.http.client.CookieStore;
import org.apache.http.client.methods.HttpGet;
import org.apache.http.client.protocol.HttpClientContext;
import org.apache.http.impl.client.BasicCookieStore;
import org.apache.http.impl.cookie.BasicClientCookie;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.util.Locale;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

/**
 * The bot's logged-in Spotify session: exchanges the owner's {@code sp_dc} cookie for an
 * access token, which unlocks Liked Songs and private playlists.
 *
 * <p>The cookie lives in {@code spotifycookie.txt}, which holds only the cookie's value. The
 * exchange is {@code GET /api/token} on {@code open.spotify.com} with the cookie and two TOTP
 * codes, one from the local clock and one from Spotify's {@code /api/server-time}; see
 * {@code src/test/resources/spotify/README.md}. The TOTP secret is the newest one in the
 * current {@link SpotifyWebValues}.
 *
 * <p>{@link State}:
 * <ul>
 *     <li>{@link State#OFF}: built with {@link #disabled()}; never reads the file or calls
 *         Spotify.</li>
 *     <li>{@link State#NO_COOKIE}: the file is missing or blank. Checked again on every
 *         request for a token, so a file created by hand is picked up and a deleted one logs
 *         out at once, even with a token cached.</li>
 *     <li>{@link State#OK}: the last exchange worked, or a cookie file exists and has not been
 *         tried yet (a new instance with a file starts here).</li>
 *     <li>{@link State#COOKIE_REJECTED}: Spotify did not accept the cookie, or the file does
 *         not hold a usable cookie value. The same cookie is not sent again; a new one
 *         (through {@link #tryCookie} or by editing the file) is.</li>
 *     <li>{@link State#SECRET_OUTDATED}: Spotify said the TOTP secret's version has expired
 *         ({@code totpVerExpired: "error"}); the values need an update, not the cookie.
 *         Entering this state asks the values provider for an early refresh, and the exchange
 *         is tried again once the current values bring a different secret.</li>
 * </ul>
 *
 * <p>A transient failure (Spotify unreachable, rate limiting, a 5xx or an unreadable answer)
 * leaves the state alone. {@link #accessToken} then returns the cached token if it has not
 * actually expired yet, otherwise empty, and does not ask Spotify again for 30 seconds.
 *
 * <p>A bare HTTP 400 (a refused TOTP code without {@code totpVerExpired: "error"}) is tried
 * once more in the next 30-second TOTP window, with a fresh server time. If that is refused
 * too, the local clock may be wrong or the secret's bytes may have changed: it is logged, the
 * values provider is asked for an early refresh, and from then on it is treated as transient.
 *
 * <p>One instance is shared by every guild. Exchanges run one at a time; the cached token is
 * read without locking. The cookie, the token and the token endpoint's bodies are never logged
 * or put in exception messages. The cookie is sent only to the token endpoint's host: it goes
 * in a per-request cookie store scoped to that host, so a redirect elsewhere does not carry it.
 *
 * @author Arif Banai (arif-banai)
 */
public final class SpotifyLogin implements SpotifyTokenSource
{
    /**
     * Where a login stands.
     */
    public enum State
    {
        OFF,
        NO_COOKIE,
        OK,
        COOKIE_REJECTED,
        SECRET_OUTDATED
    }

    /**
     * The one warning logged each time Spotify says the TOTP secret has expired
     * ({@link State#SECRET_OUTDATED}), from the exchange or from {@link #tryCookie}.
     */
    public static final String SECRET_OUTDATED_LOG = "Spotify login needs updated Spotify values "
            + "(turn on playback.spotify.autoUpdate or update the bot); the cookie is fine.";

    /** Exchange for a new token this long before the old one expires. */
    private static final long TOKEN_REFRESH_MARGIN_MS = 60L * 1000;

    /** After a transient exchange failure, do not ask Spotify again for this long. */
    private static final long TRANSIENT_RETRY_MS = 30L * 1000;

    /** Used when the token response does not say when the token expires. */
    private static final long DEFAULT_TOKEN_LIFETIME_MS = 30L * 60 * 1000;

    /** RFC 6238 parameters, as the web-player bundle configures them. */
    private static final int TOTP_PERIOD_SECONDS = 30;
    private static final int TOTP_DIGITS_MODULUS = 1_000_000;

    /**
     * Visible ASCII without the characters that would end or split a cookie header. A real
     * {@code sp_dc} is base64url-like; this only keeps a pasted value from injecting headers.
     */
    private static final Pattern COOKIE_VALUE = Pattern.compile("[\\x21-\\x7E&&[^;,\"\\\\]]+");

    private static final String COOKIE_NAME = "sp_dc";
    private static final String COOKIE_NAME_PREFIX = COOKIE_NAME + "=";

    private static final Logger LOGGER = LoggerFactory.getLogger(SpotifyLogin.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Nullable
    private final Path cookieFile;
    @Nullable
    private final SpotifyWebValuesProvider values;
    private final String openBase;
    private final LongSupplier clockMs;

    private final Object exchangeLock = new Object();
    private volatile CachedToken token;
    private volatile State state;
    private volatile Consumer<State> listener;

    /** The cookie that put the login in {@link State#COOKIE_REJECTED}; guarded by {@link #exchangeLock}. */
    @Nullable
    private String rejectedCookie;

    /** The TOTP secret that put the login in {@link State#SECRET_OUTDATED}; guarded by {@link #exchangeLock}. */
    @Nullable
    private TotpSecret outdatedSecret;

    /** No exchange from {@link #accessToken} before this time (Unix ms); guarded by {@link #exchangeLock}. */
    private long retryAfterMs;

    /** Bare HTTP 400s in a row; guarded by {@link #exchangeLock}. */
    private int refusedCodes;

    /**
     * A login against the real {@code open.spotify.com}, using the system clock.
     *
     * @param cookieFile {@code spotifycookie.txt}; need not exist yet
     * @param values supplies the TOTP secret
     */
    public SpotifyLogin(Path cookieFile, SpotifyWebValuesProvider values)
    {
        this(cookieFile, values, SpotifyApiClient.OPEN_BASE, System::currentTimeMillis);
    }

    /**
     * @param cookieFile {@code spotifycookie.txt}; need not exist yet
     * @param values supplies the TOTP secret
     * @param openBase scheme and host of the server-time and token endpoints; tests point this
     *        at a local server
     * @param clockMs the current time in Unix milliseconds, for token expiry and the local
     *        TOTP code; tests pin it
     */
    public SpotifyLogin(Path cookieFile, SpotifyWebValuesProvider values, String openBase, LongSupplier clockMs)
    {
        this.cookieFile = cookieFile;
        this.values = values;
        this.openBase = openBase;
        this.clockMs = clockMs;
        this.state = Files.isRegularFile(cookieFile) ? State.OK : State.NO_COOKIE;
    }

    private SpotifyLogin()
    {
        this.cookieFile = null;
        this.values = null;
        this.openBase = SpotifyApiClient.OPEN_BASE;
        this.clockMs = System::currentTimeMillis;
        this.state = State.OFF;
    }

    /**
     * @return a login for {@code playback.spotify.login = false}: always {@link State#OFF},
     *         never a token, and it never reads or writes the cookie file or calls Spotify
     */
    public static SpotifyLogin disabled()
    {
        return new SpotifyLogin();
    }

    /**
     * @return where the login stands now; see the class description
     */
    public State state()
    {
        return state;
    }

    /**
     * @return {@code true} in {@link State#COOKIE_REJECTED} and {@link State#SECRET_OUTDATED}
     */
    @Override
    public boolean isRejected()
    {
        State current = state;
        return current == State.COOKIE_REJECTED || current == State.SECRET_OUTDATED;
    }

    /**
     * @param onChange called with the new state each time the state changes, on the thread
     *        that changed it and outside any lock; should return quickly. {@code null} for none.
     */
    public void setStateListener(@Nullable Consumer<State> onChange)
    {
        this.listener = onChange;
    }

    /**
     * Returns the cached token, or exchanges the saved cookie for a new one if there is none
     * or it expires within 60 seconds. If the cookie file has been deleted, the cached token is
     * dropped and the login is {@link State#NO_COOKIE} at once.
     *
     * @return the token, or empty if login is off, there is no cookie, the cookie or secret
     *         was rejected (now or earlier), or Spotify could not be reached and there is no
     *         unexpired cached token to fall back on
     */
    @Override
    public Optional<String> accessToken(HttpInterface http)
    {
        if(cookieFile == null)
            return Optional.empty();

        if(token != null && !Files.isRegularFile(cookieFile) && logOutForDeletedFile())
            return Optional.empty();

        CachedToken cached = token;
        if(cached != null && clockMs.getAsLong() < cached.refreshAt())
            return Optional.of(cached.value());

        State entered = null;
        boolean refreshValues = false;
        Optional<String> result;
        synchronized(exchangeLock)
        {
            long now = clockMs.getAsLong();
            cached = token;
            if(cached != null && now < cached.refreshAt())
                return Optional.of(cached.value());

            // Until a refresh succeeds, a token that has not actually expired is still usable.
            Optional<String> stillValid = cached != null && now < cached.expiresAt()
                    ? Optional.of(cached.value()) : Optional.empty();
            if(now < retryAfterMs)
                return stillValid;

            String cookie = readCookieFile();
            TotpSecret secret = values.current().latestTotp();
            if(cookie == null)
            {
                token = null;
                entered = setState(State.NO_COOKIE);
                result = Optional.empty();
            }
            else if(state == State.COOKIE_REJECTED && cookie.equals(rejectedCookie)
                    || state == State.SECRET_OUTDATED && secret.equals(outdatedSecret))
            {
                // Already refused; wait for a new cookie or different values.
                return Optional.empty();
            }
            else
            {
                try
                {
                    Exchange exchange = exchange(http, cookie, secret);
                    retryAfterMs = 0;
                    refusedCodes = 0;
                    entered = record(exchange, cookie, secret);
                    result = exchange.token() == null ? Optional.empty() : Optional.of(exchange.token().value());
                }
                catch(RefusedCodeException e)
                {
                    refreshValues = refusedCode(now, secret);
                    result = stillValid;
                }
                catch(SpotifyException e)
                {
                    retryAfterMs = now + TRANSIENT_RETRY_MS;
                    LOGGER.warn("Could not log in to Spotify right now (trying again in 30 seconds): {}", e.getMessage());
                    result = stillValid;
                }
            }
        }

        if(refreshValues)
            values.requestRefresh();
        announce(entered);
        return result;
    }

    /**
     * Logs out because the cookie file is gone: deleting it takes effect at once, rather than
     * when the cached token expires. Checked again under the lock, since {@link #tryCookie}
     * may have saved a new cookie meanwhile.
     *
     * @return {@code true} if the login was dropped, {@code false} if the file is back
     */
    private boolean logOutForDeletedFile()
    {
        State entered;
        synchronized(exchangeLock)
        {
            if(Files.isRegularFile(cookieFile))
                return false;

            token = null;
            retryAfterMs = 0;
            entered = setState(State.NO_COOKIE);
        }
        announce(entered);
        return true;
    }

    /**
     * Handles a bare HTTP 400: the first one waits for the next TOTP window and tries once
     * more; after that it is transient. Must hold {@link #exchangeLock}.
     *
     * @return {@code true} if the values provider should be asked for an early refresh
     */
    private boolean refusedCode(long now, TotpSecret secret)
    {
        refusedCodes++;
        if(refusedCodes == 1)
        {
            long windowMs = TOTP_PERIOD_SECONDS * 1000L;
            retryAfterMs = (Math.floorDiv(now, windowMs) + 1) * windowMs;
            LOGGER.info("Spotify refused the login code; trying once more in the next 30-second window");
            return false;
        }

        retryAfterMs = now + TRANSIENT_RETRY_MS;
        if(refusedCodes > 2)
        {
            LOGGER.debug("Spotify refused the login code again ({} in a row)", refusedCodes);
            return false;
        }
        LOGGER.warn("Spotify refused the login code twice in a row. Check that this computer's clock is right; "
                + "otherwise the TOTP secret (version {}) may need an update (update the bot, or turn on "
                + "playback.spotify.autoUpdate). Trying again every 30 seconds.", secret.version());
        return true;
    }

    /**
     * Drops {@code token} if it is still the cached one, so the next
     * {@link #accessToken(HttpInterface)} exchanges the cookie again.
     */
    @Override
    public void invalidate(String token)
    {
        synchronized(exchangeLock)
        {
            CachedToken cached = this.token;
            if(cached != null && cached.value().equals(token))
                this.token = null;
        }
    }

    /**
     * Tries a cookie the owner just supplied. The exchange comes first; only if it works is
     * the cookie saved (replacing any old one) and used from then on. If it fails, nothing is
     * saved and the current login carries on unchanged.
     *
     * @param spDc the {@code sp_dc} value; surrounding whitespace and a leading
     *        {@code sp_dc=} are ignored
     * @return {@link State#OK} if the cookie works and is saved; {@link State#COOKIE_REJECTED}
     *         if Spotify refused it or it cannot be a cookie value; {@link State#SECRET_OUTDATED}
     *         if the TOTP secret needs an update (the cookie may be fine); {@link State#OFF} if
     *         login is disabled
     * @throws SpotifyException if Spotify could not be reached or answered unexpectedly
     *         ({@link Kind#NETWORK}, {@link Kind#RATE_LIMITED}, {@link Kind#CHANGED}); a refused
     *         TOTP code (bare HTTP 400) is {@link Kind#CHANGED} too, with a message that
     *         mentions the clock. It is not retried here, so the owner is not kept waiting.
     * @throws IOException if the cookie worked but could not be saved
     */
    public State tryCookie(HttpInterface http, String spDc) throws IOException
    {
        if(cookieFile == null)
            return State.OFF;

        String cookie = normalize(spDc);
        State entered;
        synchronized(exchangeLock)
        {
            TotpSecret secret = values.current().latestTotp();
            Exchange exchange = exchange(http, cookie, secret);
            if(exchange.state() == State.COOKIE_REJECTED)
            {
                LOGGER.info("Spotify did not accept the cookie offered for login; nothing was saved");
                return State.COOKIE_REJECTED;
            }
            if(exchange.state() == State.SECRET_OUTDATED)
            {
                logSecretOutdated(secret);
                entered = State.SECRET_OUTDATED;
            }
            else
            {
                writeCookieFile(cookie);
                LOGGER.info("Saved the new Spotify login cookie to {}", cookieFile);
                retryAfterMs = 0;
                refusedCodes = 0;
                entered = record(exchange, cookie, secret);
            }
        }

        if(entered == State.SECRET_OUTDATED)
        {
            // The saved login is untouched, so there is no state change to announce.
            values.requestRefresh();
            return State.SECRET_OUTDATED;
        }
        announce(entered);
        return State.OK;
    }

    // ---- state ----

    /**
     * Applies an exchange's result. Must hold {@link #exchangeLock}.
     *
     * @return the state just entered, or {@code null} if the state did not change
     */
    @Nullable
    private State record(Exchange exchange, String cookie, TotpSecret secret)
    {
        switch(exchange.state())
        {
            case OK ->
            {
                token = exchange.token();
                rejectedCookie = null;
            }
            case COOKIE_REJECTED ->
            {
                token = null;
                rejectedCookie = cookie;
            }
            case SECRET_OUTDATED ->
            {
                token = null;
                outdatedSecret = secret;
            }
            default -> throw new IllegalStateException("not an exchange result: " + exchange.state());
        }

        State entered = setState(exchange.state());
        if(entered == State.COOKIE_REJECTED)
            LOGGER.warn("The saved Spotify login cookie in {} was rejected (or is not an sp_dc value). Log in again "
                    + "with /spotify login, or replace the file. Public Spotify links still work.", cookieFile);
        else if(entered == State.SECRET_OUTDATED)
            logSecretOutdated(secret);
        else if(entered == State.OK)
            LOGGER.info("Logged in to Spotify");
        return entered;
    }

    /**
     * Must hold {@link #exchangeLock}.
     *
     * @return {@code next} if the state changed to it, otherwise {@code null}
     */
    @Nullable
    private State setState(State next)
    {
        if(state == next)
            return null;

        state = next;
        if(next == State.NO_COOKIE)
            LOGGER.info("Spotify login is on, but {} is missing or empty", cookieFile);
        return next;
    }

    /**
     * Runs the effects of entering a state, outside the lock: an early values refresh for an
     * outdated secret, then the listener.
     */
    private void announce(@Nullable State entered)
    {
        if(entered == null)
            return;

        if(entered == State.SECRET_OUTDATED)
            values.requestRefresh();

        Consumer<State> onChange = listener;
        if(onChange == null)
            return;

        try
        {
            onChange.accept(entered);
        }
        catch(RuntimeException e)
        {
            LOGGER.warn("Spotify login state listener failed: {}", e.toString());
        }
    }

    private static void logSecretOutdated(TotpSecret secret)
    {
        LOGGER.warn(SECRET_OUTDATED_LOG);
        LOGGER.debug("Spotify says the TOTP secret version {} has expired", secret.version());
    }

    // ---- the exchange ----

    /**
     * The outcome of one exchange: {@link State#OK} with a token, or a rejection without one.
     */
    private record Exchange(State state, @Nullable CachedToken token)
    {
        static Exchange rejected(State state)
        {
            return new Exchange(state, null);
        }
    }

    /**
     * A bare HTTP 400 from the token endpoint: Spotify refused the TOTP code without saying the
     * secret's version has expired. A clock that is off, or a secret whose bytes changed, both
     * look like this.
     */
    private static final class RefusedCodeException extends SpotifyException
    {
        RefusedCodeException()
        {
            super(Kind.CHANGED, "Spotify refused the login code; this computer's clock may be wrong, "
                    + "or the Spotify values may need an update");
        }
    }

    /**
     * Exchanges {@code cookie} for a token. Classifies, in order: a malformed cookie (no
     * request), 429, 401 (cookie), 400 with {@code totpVerExpired:"error"} (secret outdated),
     * any other 400 ({@link RefusedCodeException}), any other non-200 (transient, a 403
     * included: it may be an IP block rather than the cookie), {@code totpVerExpired:"error"},
     * then {@code isAnonymous}.
     *
     * @throws SpotifyException for transient or unrecognised answers, which say nothing about
     *         the cookie
     */
    private Exchange exchange(HttpInterface http, String cookie, TotpSecret secret) throws SpotifyException
    {
        if(!COOKIE_VALUE.matcher(cookie).matches())
            return Exchange.rejected(State.COOKIE_REJECTED);

        String serverCode = serverTime(http).map(time -> totp(secret.secret(), time)).orElse("unavailable");
        String localCode = totp(secret.secret(), Math.floorDiv(clockMs.getAsLong(), 1000L));
        HttpGet request = new HttpGet(openBase + "/api/token?reason=init&productType=web-player"
                + "&totp=" + localCode + "&totpServer=" + serverCode + "&totpVer=" + secret.version());
        SpotifyApiClient.applyBrowserHeaders(request);

        LOGGER.debug("Exchanging the Spotify login cookie for a token (TOTP version {})", secret.version());
        SpotifyApiClient.Response response = executeWithoutSharedCookies(http, request, "a login token", cookie);
        int status = response.status();
        if(status == 429)
            throw SpotifyApiClient.rateLimited();
        if(status == 401)
            return Exchange.rejected(State.COOKIE_REJECTED);
        if(status == 400)
        {
            JsonNode error = readJson(response.body());
            if(error != null && "error".equals(error.path("totpVerExpired").asText()))
                return Exchange.rejected(State.SECRET_OUTDATED);
            throw new RefusedCodeException();
        }
        if(status != 200)
            throw SpotifyApiClient.network(status, "a login token");

        JsonNode root = readJson(response.body());
        if(root == null)
            throw new SpotifyException(Kind.CHANGED, "Spotify answered the login token request with something other than JSON");
        if("error".equals(root.path("totpVerExpired").asText()))
            return Exchange.rejected(State.SECRET_OUTDATED);

        JsonNode anonymous = root.path("isAnonymous");
        String accessToken = root.path("accessToken").asText("");
        if(!anonymous.isBoolean() || accessToken.isBlank())
            throw new SpotifyException(Kind.CHANGED, "Spotify's login token response is missing expected fields");
        if(anonymous.booleanValue())
            return Exchange.rejected(State.COOKIE_REJECTED);

        long expiry = root.path("accessTokenExpirationTimestampMs").asLong(0);
        if(expiry <= 0)
            expiry = clockMs.getAsLong() + DEFAULT_TOKEN_LIFETIME_MS;
        return new Exchange(State.OK, new CachedToken(accessToken, expiry - TOKEN_REFRESH_MARGIN_MS, expiry));
    }

    /**
     * @return Spotify's clock in Unix seconds, or empty if it could not be read; the exchange
     *         then sends {@code totpServer=unavailable}, as the web player does
     */
    private Optional<Long> serverTime(HttpInterface http)
    {
        HttpGet request = new HttpGet(openBase + "/api/server-time");
        SpotifyApiClient.applyBrowserHeaders(request);
        try
        {
            SpotifyApiClient.Response response = executeWithoutSharedCookies(http, request, "the server time", null);
            JsonNode root = response.status() == 200 ? readJson(response.body()) : null;
            long time = root == null ? 0 : root.path("serverTime").asLong(0);
            return time > 0 ? Optional.of(time) : Optional.empty();
        }
        catch(SpotifyException e)
        {
            LOGGER.debug("Could not read Spotify's server time: {}", e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * Runs a login request with a throwaway cookie store. lavaplayer shares one cookie store
     * between its HTTP clients, so otherwise cookies Spotify set earlier (e.g. {@code sp_t})
     * would be sent next to {@code sp_dc}, and cookies Spotify sets in reply to a logged-in
     * request would be kept and sent with unrelated requests. The context's own store is put
     * back afterwards; the request config (timeouts, proxy) is left alone.
     *
     * @param spDc if not {@code null}, put in the throwaway store as a host-only cookie for the
     *        request's host, rather than as a raw header, so a redirect to another host does
     *        not carry it
     */
    private static SpotifyApiClient.Response executeWithoutSharedCookies(HttpInterface http, HttpGet request, String what,
                                                                         @Nullable String spDc)
            throws SpotifyException
    {
        BasicCookieStore store = new BasicCookieStore();
        if(spDc != null)
        {
            BasicClientCookie cookie = new BasicClientCookie(COOKIE_NAME, spDc);
            cookie.setDomain(request.getURI().getHost());
            cookie.setPath("/");
            store.addCookie(cookie);
        }

        HttpClientContext context = http.getContext();
        CookieStore previous = context.getCookieStore();
        context.setCookieStore(store);
        try
        {
            return SpotifyApiClient.execute(http, request, what);
        }
        finally
        {
            context.setCookieStore(previous);
        }
    }

    @Nullable
    private static JsonNode readJson(String body)
    {
        try
        {
            JsonNode root = MAPPER.readTree(body);
            return root != null && root.isObject() ? root : null;
        }
        catch(JsonProcessingException e)
        {
            return null;
        }
    }

    /**
     * Computes a Spotify web-player TOTP code: RFC 6238 with HMAC-SHA1, 6 digits and a 30 s
     * period. The key is not the secret itself: each character's code, XOR {@code i % 33 + 9}
     * for its index {@code i}, is written out in decimal, and the key is the ASCII bytes of
     * those digits. Port of spotifyscraper's {@code auth/totp.py}.
     *
     * @param secret a TOTP secret from {@link SpotifyWebValues}, already JS-unescaped
     * @param unixSeconds the time to make the code for
     * @return six digits, zero-padded
     */
    public static String totp(String secret, long unixSeconds)
    {
        StringBuilder digits = new StringBuilder();
        for(int i = 0; i < secret.length(); i++)
            digits.append(secret.charAt(i) ^ (i % 33 + 9));
        byte[] key = digits.toString().getBytes(StandardCharsets.US_ASCII);
        byte[] counter = ByteBuffer.allocate(Long.BYTES).putLong(Math.floorDiv(unixSeconds, TOTP_PERIOD_SECONDS)).array();

        byte[] hash;
        try
        {
            Mac mac = Mac.getInstance("HmacSHA1");
            mac.init(new SecretKeySpec(key, "HmacSHA1"));
            hash = mac.doFinal(counter);
        }
        catch(GeneralSecurityException e)
        {
            throw new IllegalStateException("HmacSHA1 is unavailable", e);
        }

        int offset = hash[hash.length - 1] & 0x0f;
        int binary = (hash[offset] & 0x7f) << 24
                | (hash[offset + 1] & 0xff) << 16
                | (hash[offset + 2] & 0xff) << 8
                | (hash[offset + 3] & 0xff);
        return String.format(Locale.ROOT, "%06d", binary % TOTP_DIGITS_MODULUS);
    }

    // ---- the cookie file ----

    /**
     * @return the saved cookie, normalized, or {@code null} if the file is missing, blank or
     *         unreadable
     */
    @Nullable
    private String readCookieFile()
    {
        if(!Files.isRegularFile(cookieFile))
            return null;

        try
        {
            String cookie = normalize(Files.readString(cookieFile, StandardCharsets.UTF_8));
            return cookie.isEmpty() ? null : cookie;
        }
        catch(IOException e)
        {
            LOGGER.warn("Could not read the Spotify login cookie file {}: {}", cookieFile, e.getClass().getSimpleName());
            return null;
        }
    }

    private static String normalize(String spDc)
    {
        String value = spDc.strip();
        if(value.regionMatches(true, 0, COOKIE_NAME_PREFIX, 0, COOKIE_NAME_PREFIX.length()))
            value = value.substring(COOKIE_NAME_PREFIX.length()).strip();
        return value;
    }

    /**
     * Writes {@code cookie} as the whole file, through a temporary file in the same folder that
     * is created owner-only where POSIX permissions exist, then moved into place.
     */
    private void writeCookieFile(String cookie) throws IOException
    {
        Path target = cookieFile.toAbsolutePath();
        Path folder = target.getParent();
        Path temp = target.getFileSystem().supportedFileAttributeViews().contains("posix")
                ? Files.createTempFile(folder, ".spotifycookie", ".tmp",
                        PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
                : Files.createTempFile(folder, ".spotifycookie", ".tmp");
        try
        {
            Files.writeString(temp, cookie, StandardCharsets.UTF_8);
            try
            {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            }
            catch(AtomicMoveNotSupportedException e)
            {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        }
        finally
        {
            Files.deleteIfExists(temp);
        }
    }

    /**
     * @param refreshAt when to start exchanging for a new token (Unix ms)
     * @param expiresAt when the token stops working (Unix ms); it is still used until then if a
     *        refresh fails transiently
     */
    private record CachedToken(String value, long refreshAt, long expiresAt)
    {
        @Override
        public String toString()
        {
            return "CachedToken[refreshAt=" + refreshAt + ", expiresAt=" + expiresAt + "]";
        }
    }
}
