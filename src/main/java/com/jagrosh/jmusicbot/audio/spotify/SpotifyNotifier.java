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

/**
 * Posts a short message about a queued Spotify song (for example that it was skipped) in the
 * channel it was requested from.
 *
 * @author Arif Banai (arif-banai)
 */
@FunctionalInterface
public interface SpotifyNotifier
{
    /**
     * @param channelId the request channel's id (never 0)
     * @param text a readable sentence
     */
    void post(long channelId, String text);
}
