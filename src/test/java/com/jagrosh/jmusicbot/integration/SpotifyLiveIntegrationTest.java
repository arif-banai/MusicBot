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
package com.jagrosh.jmusicbot.integration;

import com.jagrosh.jmusicbot.audio.spotify.SpotifyApiClient;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyCollection;
import com.jagrosh.jmusicbot.audio.spotify.SpotifySong;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyWebValues;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyWebValuesProvider;
import com.sedmelluq.discord.lavaplayer.tools.io.HttpClientTools;
import com.sedmelluq.discord.lavaplayer.tools.io.HttpInterface;
import com.sedmelluq.discord.lavaplayer.tools.io.HttpInterfaceManager;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Reads the fixture track, album and playlist from the live Spotify API, anonymously (no
 * login, no cookie).
 *
 * <p>Disabled unless {@code SPOTIFY_LIVE_TEST=1}, so CI stays offline and deterministic; plain
 * {@code mvn test} never selects it either, since surefire only includes {@code unit/}. Run with:
 * {@code SPOTIFY_LIVE_TEST=1 mvn test -Dtest=SpotifyLiveIntegrationTest -Dsurefire.failIfNoSpecifiedTests=false}
 *
 * @author Arif Banai (arif-banai)
 */
@EnabledIfEnvironmentVariable(named = "SPOTIFY_LIVE_TEST", matches = "1")
@DisplayName("Spotify Live API Integration")
class SpotifyLiveIntegrationTest
{
    @Test
    @DisplayName("reads a track, an 18-track album and a 303-song playlist")
    void readsRealCollections() throws Exception
    {
        SpotifyApiClient client = new SpotifyApiClient(
                new SpotifyWebValuesProvider(SpotifyWebValues.bundled()), null, 1000);

        try(HttpInterfaceManager manager = HttpClientTools.createDefaultThreadLocalManager();
            HttpInterface http = manager.getInterface())
        {
            SpotifySong song = client.track(http, "4cOdK2wGLETKBW3PvgPWqT");
            assertEquals("4cOdK2wGLETKBW3PvgPWqT", song.id());
            assertEquals("Never Gonna Give You Up", song.title());

            SpotifyCollection album = client.album(http, "4aawyAB9vmqN3uQ7FjRGTy");
            // 18 tracks; how many are playable depends on the requester's country.
            assertFalse(album.songs().isEmpty());
            assertTrue(album.songs().size() <= 18, "album songs: " + album.songs().size());

            SpotifyCollection playlist = client.playlist(http, "4YpAPlXAVfWMMAPwGoSSHf");
            assertTrue(playlist.songs().size() > 200, "should page past the first 200: " + playlist.songs().size());
            assertTrue(playlist.songs().size() <= 303, "playlist songs: " + playlist.songs().size());

            System.out.println("Spotify live: track=1 (" + song.title() + "), album="
                    + album.songs().size() + " (" + album.name() + "), playlist="
                    + playlist.songs().size() + " (" + playlist.name() + ")");
        }
    }
}
