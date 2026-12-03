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
package com.jagrosh.jmusicbot.unit.spotify;

import com.jagrosh.jmusicbot.config.model.ConfigOption;
import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies the default values of the {@code playback.spotify} config block in
 * {@code reference.conf}.
 *
 * @author Arif Banai (arif-banai)
 */
@DisplayName("Spotify config defaults Tests")
class SpotifyConfigDefaultsTest
{
    private final Config reference = ConfigFactory.parseResources("reference.conf");

    @Test
    @DisplayName("Spotify is off by default")
    void offByDefault()
    {
        assertFalse(ConfigOption.SPOTIFY_ENABLED.getBoolean(reference));
    }

    @Test
    @DisplayName("Spotify login is off by default")
    void loginOffByDefault()
    {
        assertFalse(ConfigOption.SPOTIFY_LOGIN.getBoolean(reference));
    }

    @Test
    @DisplayName("Spotify maxTracks defaults to 1000")
    void maxTracksDefault()
    {
        assertEquals(1000, ConfigOption.SPOTIFY_MAX_TRACKS.getInt(reference));
    }

    @Test
    @DisplayName("Spotify askWhenUnsure defaults to true")
    void askWhenUnsureOn()
    {
        assertTrue(ConfigOption.SPOTIFY_ASK_WHEN_UNSURE.getBoolean(reference));
    }

    @Test
    @DisplayName("Spotify autoUpdate defaults to false")
    void autoUpdateOff()
    {
        assertFalse(ConfigOption.SPOTIFY_AUTO_UPDATE.getBoolean(reference));
    }

    @Test
    @DisplayName("There is no audioSources.spotify key")
    void noAudioSourcesKey()
    {
        assertFalse(reference.hasPath("playback.audioSources.spotify"));
    }
}
