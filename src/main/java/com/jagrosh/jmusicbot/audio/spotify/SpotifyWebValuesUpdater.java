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

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.net.Proxy;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * Fetches the repo's copy of {@link SpotifyWebValues} once a day and, early, whenever Spotify
 * signals the current values are stale (a rotated persisted-query hash or TOTP secret).
 *
 * <p>The fetched document is validated the same strict way as the bundled and override copies
 * ({@link SpotifyWebValues#parse(String)}), and a body over 512 KB is rejected; an
 * invalid, oversized or unreachable response leaves the previous values in place.
 * {@link SpotifyWebValuesProvider#offer(SpotifyWebValues)} only takes a higher {@code version},
 * so a fetch can never roll the bot back.
 *
 * <p>{@link #start(ScheduledExecutorService)} also registers {@link #refreshSoon()} as the
 * provider's refresh hook, so {@link SpotifyWebValuesProvider#requestRefresh()} (called by the
 * API client and {@link SpotifyLogin} on a stale-values signal, possibly once per failed
 * request) triggers at most one extra fetch every 10 minutes, scheduled rather than run inline.
 * {@link #stop()} undoes that wiring, so a signal arriving after the caller stops this updater
 * never reaches a scheduler the caller is about to (or already did) shut down.
 *
 * @author Arif Banai (arif-banai)
 */
public final class SpotifyWebValuesUpdater
{
    private static final Logger LOGGER = LoggerFactory.getLogger(SpotifyWebValuesUpdater.class);

    /** How often the daily check runs once started. */
    public static final long FETCH_INTERVAL_HOURS = 24L;

    /** The largest values document accepted; the real one is about 1 KB. */
    public static final int MAX_BODY_BYTES = 512 * 1024;

    /** The shortest gap between two fetches triggered by {@link #refreshSoon()}. */
    public static final long REFRESH_COOLDOWN_MS = TimeUnit.MINUTES.toMillis(10);

    private final SpotifyWebValuesProvider provider;
    private final URI source;
    private final LongSupplier clockMs;
    private final OkHttpClient httpClient;

    private volatile ScheduledExecutorService scheduler;
    private long lastRefreshRequestMs = Long.MIN_VALUE;

    /**
     * @param provider the values this updater offers fetched documents to
     * @param source the raw document URL (the repo's {@code web-values.json})
     * @param proxy the proxy to fetch through, or {@code null} for a direct connection
     * @param clockMs the current time in Unix milliseconds, for rate-limiting {@link #refreshSoon()}
     */
    public SpotifyWebValuesUpdater(SpotifyWebValuesProvider provider, URI source, @Nullable Proxy proxy, LongSupplier clockMs)
    {
        this.provider = Objects.requireNonNull(provider, "provider");
        this.source = Objects.requireNonNull(source, "source");
        this.clockMs = Objects.requireNonNull(clockMs, "clockMs");

        OkHttpClient.Builder builder = new OkHttpClient.Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(10, TimeUnit.SECONDS)
                .writeTimeout(10, TimeUnit.SECONDS);
        if(proxy != null)
            builder.proxy(proxy);
        this.httpClient = builder.build();
    }

    /**
     * Fetches now, then every {@value #FETCH_INTERVAL_HOURS} hours on {@code scheduler}, and
     * wires {@link #refreshSoon()} as the provider's early-refresh hook. Call at most once.
     *
     * @param scheduler a scheduler owned (and later shut down) by the caller
     */
    public void start(ScheduledExecutorService scheduler)
    {
        this.scheduler = Objects.requireNonNull(scheduler, "scheduler");
        provider.setRefreshHook(this::refreshSoon);
        scheduler.scheduleAtFixedRate(this::fetchSafely, 0, FETCH_INTERVAL_HOURS, TimeUnit.HOURS);
    }

    /**
     * Stops this updater: clears the provider's refresh hook and this updater's scheduler
     * reference, so neither a late stale-values signal nor an in-flight {@link #refreshSoon()}
     * call reaches an executor the caller is about to shut down. Does not shut the scheduler
     * down itself &mdash; the caller still owns (and stops) that.
     */
    public void stop()
    {
        provider.setRefreshHook(null);
        scheduler = null;
    }

    /**
     * Asks for an early fetch, as soon as the scheduler can run it. A no-op before
     * {@link #start(ScheduledExecutorService)} or after {@link #stop()}, and rate-limited to at
     * most one fetch per {@link #REFRESH_COOLDOWN_MS} &mdash; counting the scheduled daily fetch
     * (and the one at startup) as well, not just earlier calls to this method; returns
     * immediately either way.
     */
    public void refreshSoon()
    {
        ScheduledExecutorService currentScheduler = scheduler;
        if(currentScheduler == null || !reserveRefreshSlot())
            return;

        try
        {
            currentScheduler.execute(this::fetchSafely);
        }
        catch(RejectedExecutionException e)
        {
            // stopped (or its scheduler shut down) between the checks above and submitting here;
            // nothing left to do.
        }
    }

    private synchronized boolean reserveRefreshSlot()
    {
        long now = clockMs.getAsLong();
        if(lastRefreshRequestMs != Long.MIN_VALUE && now - lastRefreshRequestMs < REFRESH_COOLDOWN_MS)
            return false;
        lastRefreshRequestMs = now;
        return true;
    }

    private void fetchSafely()
    {
        // Every fetch - scheduled or early - counts toward the cooldown, so a stale-values
        // signal arriving just after any fetch doesn't trigger an immediate extra one.
        synchronized(this)
        {
            lastRefreshRequestMs = clockMs.getAsLong();
        }
        try
        {
            fetchOnce();
        }
        catch(RuntimeException e)
        {
            LOGGER.warn("Spotify web values fetch failed unexpectedly: {}", e.getMessage());
        }
    }

    /**
     * Fetches the document at {@code source} once, synchronously.
     *
     * @return whether the fetched values were valid, newer than current, and are now current
     */
    public boolean fetchOnce()
    {
        Request request = new Request.Builder().url(source.toString()).get().build();
        try(Response response = httpClient.newCall(request).execute())
        {
            if(!response.isSuccessful())
            {
                LOGGER.warn("Could not fetch Spotify web values from {}: HTTP {}", source, response.code());
                return false;
            }

            ResponseBody body = response.body();
            String json = body == null ? "" : readCapped(body);
            if(json == null)
            {
                LOGGER.warn("Ignoring fetched Spotify web values from {}: larger than {} KB", source, MAX_BODY_BYTES / 1024);
                return false;
            }

            Optional<SpotifyWebValues> parsed = SpotifyWebValues.parse(json);
            if(parsed.isEmpty())
            {
                LOGGER.warn("Ignoring fetched Spotify web values from {}: not a valid values file", source);
                return false;
            }

            boolean accepted = provider.offer(parsed.get());
            if(accepted)
                LOGGER.info("Updated Spotify web values to version {}", parsed.get().version());
            return accepted;
        }
        catch(IOException e)
        {
            LOGGER.warn("Could not fetch Spotify web values from {}: {}", source, e.getMessage());
            return false;
        }
    }

    /**
     * Reads at most {@value #MAX_BODY_BYTES} bytes of {@code body} as UTF-8, without trusting
     * its stated length.
     *
     * @return the text, or {@code null} if the body is longer than that
     */
    @Nullable
    private static String readCapped(ResponseBody body) throws IOException
    {
        try(InputStream in = body.byteStream())
        {
            byte[] bytes = in.readNBytes(MAX_BODY_BYTES + 1);
            return bytes.length > MAX_BODY_BYTES ? null : new String(bytes, StandardCharsets.UTF_8);
        }
    }
}
