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

import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Holds the {@link SpotifyWebValues} currently in use and lets newer ones replace them.
 *
 * <p>At startup a valid override file next to the bot wins over the bundled values, whatever
 * its version: it is the owner's local fix. After that, {@link #offer(SpotifyWebValues)} only
 * accepts values with a higher version, so an auto-update never rolls the bot back. A GitHub
 * update that supersedes override-sourced values is expected (a newer repo version means the
 * override is stale) and is noted at INFO, once.
 *
 * <p>When a request shows the values have gone stale (e.g. a rotated persisted-query hash),
 * the API client calls {@link #requestRefresh()}, which runs the hook set by the auto-updater
 * so it can check for new values early. {@link #claimChangedWarning()} lets the client warn about
 * such a failure once per values version rather than once per request.
 *
 * @author Arif Banai (arif-banai)
 */
public final class SpotifyWebValuesProvider
{
    private static final Logger LOGGER = LoggerFactory.getLogger(SpotifyWebValuesProvider.class);

    private volatile SpotifyWebValues current;
    private volatile Runnable refreshHook;
    /** Whether {@link #current} came from the local override file (so a GitHub update replacing it is worth a note). */
    private volatile boolean currentIsOverride;
    /** The values version the last "Spotify changed" warning was claimed for; 0 for none (versions start at 1). */
    private final AtomicInteger changedWarnedVersion = new AtomicInteger();

    public SpotifyWebValuesProvider(SpotifyWebValues initial)
    {
        this(initial, false);
    }

    private SpotifyWebValuesProvider(SpotifyWebValues initial, boolean fromOverride)
    {
        this.current = initial;
        this.currentIsOverride = fromOverride;
    }

    /**
     * Loads the override file if it is present and valid, otherwise the bundled values. An
     * invalid override is logged once, here, and ignored.
     *
     * @param overrideFile the optional {@code spotify-values.json}, or {@code null} for none
     */
    public static SpotifyWebValuesProvider load(@Nullable Path overrideFile)
    {
        Optional<SpotifyWebValues> override = readOverride(overrideFile);
        return new SpotifyWebValuesProvider(override.orElseGet(SpotifyWebValues::bundled), override.isPresent());
    }

    private static Optional<SpotifyWebValues> readOverride(@Nullable Path overrideFile)
    {
        if(overrideFile == null || !Files.isRegularFile(overrideFile))
            return Optional.empty();

        try
        {
            Optional<SpotifyWebValues> values = SpotifyWebValues.parse(Files.readString(overrideFile, StandardCharsets.UTF_8));
            if(values.isEmpty())
                LOGGER.warn("Ignoring {}: it is not a valid Spotify values file; using the bundled values", overrideFile);
            return values;
        }
        catch(IOException e)
        {
            LOGGER.warn("Ignoring {}: could not read it ({}); using the bundled values", overrideFile, e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * @return the values to use for the next request
     */
    public SpotifyWebValues current()
    {
        return current;
    }

    /**
     * Replaces the current values if {@code candidate} is newer. If the values being replaced
     * came from the local override file, logs one INFO line noting that the override is now
     * stale (a newer repo version is expected to win).
     *
     * @return {@code true} if {@code candidate}'s version is higher and it is now current
     */
    public synchronized boolean offer(SpotifyWebValues candidate)
    {
        if(candidate.version() <= current.version())
            return false;

        if(currentIsOverride)
            LOGGER.info("Spotify values v{} from GitHub replace the local spotify-values.json (v{})",
                    candidate.version(), current.version());

        current = candidate;
        currentIsOverride = false;
        return true;
    }

    /**
     * Claims the one "Spotify changed" warning for the current values. Accepting newer values
     * in {@link #offer(SpotifyWebValues)} raises the version, which makes the next claim succeed
     * again.
     *
     * @return {@code true} for the first call per values version, {@code false} after that
     */
    public boolean claimChangedWarning()
    {
        int version = current.version();
        int warned = changedWarnedVersion.get();
        return warned != version && changedWarnedVersion.compareAndSet(warned, version);
    }

    /**
     * @param earlyRefresh run when a request finds the values stale; should return quickly
     *        (start a check, not perform it)
     */
    public void setRefreshHook(@Nullable Runnable earlyRefresh)
    {
        this.refreshHook = earlyRefresh;
    }

    /**
     * Runs the refresh hook, if any. A failing hook is logged and swallowed, so it never
     * replaces the error that prompted the refresh.
     */
    public void requestRefresh()
    {
        Runnable hook = refreshHook;
        if(hook == null)
            return;

        try
        {
            hook.run();
        }
        catch(RuntimeException e)
        {
            LOGGER.warn("Spotify values refresh hook failed: {}", e.getMessage());
        }
    }
}
