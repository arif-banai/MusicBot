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

import java.io.IOException;

/**
 * Something about a Spotify request or response keeps it from being used, classified so
 * callers can react without parsing prose.
 *
 * @author Arif Banai (arif-banai)
 */
public class SpotifyException extends IOException
{
    /**
     * What kind of problem this is.
     *
     * <ul>
     *     <li>{@link #NOT_FOUND_OR_PRIVATE}: the id does not exist, or is private to the
     *         requester.</li>
     *     <li>{@link #RATE_LIMITED}: Spotify is throttling requests; back off and retry.</li>
     *     <li>{@link #CHANGED}: the response does not match the shape this parser expects,
     *         e.g. a rotated persisted-query hash or an unrecognized error envelope.</li>
     *     <li>{@link #LOGIN_REQUIRED}: the request needs a logged-in session (e.g. Liked
     *         Songs) and none was supplied.</li>
     *     <li>{@link #LOGIN_REJECTED}: a supplied {@code sp_dc} cookie was not accepted.</li>
     *     <li>{@link #NETWORK}: a transport-level problem, including a rejected or expired
     *         bearer token that the caller should refresh and retry.</li>
     * </ul>
     */
    public enum Kind
    {
        NOT_FOUND_OR_PRIVATE,
        RATE_LIMITED,
        CHANGED,
        LOGIN_REQUIRED,
        LOGIN_REJECTED,
        NETWORK
    }

    private final Kind kind;

    public SpotifyException(Kind kind, String message)
    {
        super(message);
        this.kind = kind;
    }

    public Kind kind()
    {
        return kind;
    }
}
