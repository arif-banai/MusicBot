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

import com.sedmelluq.discord.lavaplayer.tools.io.HttpInterface;

import java.util.Optional;

/**
 * Supplies a logged-in Spotify access token, for requests the anonymous token cannot make
 * (Liked Songs, private playlists).
 *
 * @author Arif Banai (arif-banai)
 */
@FunctionalInterface
public interface SpotifyTokenSource
{
    /**
     * @param http the HTTP interface to use if a token has to be fetched
     * @return a bearer token for a logged-in session, or empty if there is no working login;
     *         never logged by callers
     */
    Optional<String> accessToken(HttpInterface http);

    /**
     * Called when Spotify refused {@code token}, before the caller asks for a token again.
     * A source that caches tokens should drop {@code token} (only if it is still the cached
     * one), so the next {@link #accessToken(HttpInterface)} fetches a fresh one. The default
     * does nothing.
     *
     * @param token the refused token, as {@link #accessToken(HttpInterface)} returned it
     */
    default void invalidate(String token)
    {
    }

    /**
     * Says why {@link #accessToken(HttpInterface)} came back empty: {@code true} if Spotify
     * refused the login itself (a rejected cookie, an outdated secret), {@code false} if there
     * is no login or the failure may be temporary. The default is {@code false}.
     */
    default boolean isRejected()
    {
        return false;
    }
}
