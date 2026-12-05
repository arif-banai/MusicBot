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

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyWebValues;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyWebValuesProvider;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Pins how the bundled and override Spotify web values are parsed, chosen and updated.
 *
 * @author Arif Banai (arif-banai)
 */
@DisplayName("SpotifyWebValues Tests")
class SpotifyWebValuesTest
{
    private static final String HASH_A = "a".repeat(64);
    private static final String HASH_B = "0123456789abcdef".repeat(4);

    @TempDir
    Path dir;

    /**
     * Builds a values document with every required operation set to {@code hash}.
     */
    private static String values(int version, String hash)
    {
        return "{\"version\":" + version + ",\"operations\":{"
                + "\"getTrack\":\"" + hash + "\","
                + "\"getAlbum\":\"" + hash + "\","
                + "\"queryAlbumTracks\":\"" + hash + "\","
                + "\"fetchPlaylist\":\"" + hash + "\","
                + "\"fetchPlaylistContents\":\"" + hash + "\","
                + "\"fetchLibraryTracks\":\"" + hash + "\"},"
                + "\"totp\":[{\"v\":61,\"secret\":\"abc\"},{\"v\":62,\"secret\":\"newest\"}]}";
    }

    private Path write(String json) throws Exception
    {
        Path file = dir.resolve("spotify-values.json");
        Files.writeString(file, json, StandardCharsets.UTF_8);
        return file;
    }

    @Test
    @DisplayName("the bundled values parse, with every operation and the newest TOTP secret")
    void bundledParses()
    {
        SpotifyWebValues values = SpotifyWebValues.bundled();

        assertEquals(1, values.version());
        assertEquals("e7b1bf4e95cb3d733d48b442f93006e9712fd504e8b88d7a82e6e3bac9306a6b", values.operation("getTrack"));
        assertEquals(values.operation("getAlbum"), values.operation("queryAlbumTracks"));
        assertEquals(values.operation("fetchPlaylist"), values.operation("fetchPlaylistContents"));
        assertNotNull(values.operation("fetchLibraryTracks"));
        assertEquals(3, values.totp().size());
        assertEquals(61, values.latestTotp().version());
        assertEquals(",7/*F(\"rLJ2oxaKL^f+E1xvP@N", values.latestTotp().secret());
    }

    @Test
    @DisplayName("latestTotp picks the highest version, not the first listed")
    void latestTotpIsHighestVersion()
    {
        SpotifyWebValues values = SpotifyWebValues.parse(values(1, HASH_A)).orElseThrow();

        assertEquals(62, values.latestTotp().version());
        assertEquals("newest", values.latestTotp().secret());
    }

    @Test
    @DisplayName("a valid override with a higher version wins over the bundled values")
    void overrideWithHigherVersionWins() throws Exception
    {
        SpotifyWebValuesProvider provider = SpotifyWebValuesProvider.load(write(values(7, HASH_A)));

        assertEquals(7, provider.current().version());
        assertEquals(HASH_A, provider.current().operation("getTrack"));
    }

    @Test
    @DisplayName("a valid override wins even when its version is not higher (it's local)")
    void overrideWithLowerVersionStillWins() throws Exception
    {
        // Bundled is version 1 and parse() rejects anything below 1, so "lower" here means
        // not higher: the override still replaces the bundled hashes.
        SpotifyWebValuesProvider provider = SpotifyWebValuesProvider.load(write(values(1, HASH_B)));

        assertEquals(1, provider.current().version());
        assertEquals(HASH_B, provider.current().operation("getTrack"));
    }

    @Test
    @DisplayName("an invalid override is ignored in favour of the bundled values")
    void invalidOverrideIgnored() throws Exception
    {
        SpotifyWebValuesProvider provider = SpotifyWebValuesProvider.load(write("{ not json"));

        assertEquals(SpotifyWebValues.bundled(), provider.current());
    }

    @Test
    @DisplayName("a missing override file falls back to the bundled values")
    void missingOverrideUsesBundled()
    {
        SpotifyWebValuesProvider provider = SpotifyWebValuesProvider.load(dir.resolve("absent.json"));

        assertEquals(SpotifyWebValues.bundled(), provider.current());
    }

    @Test
    @DisplayName("offer takes newer values and rejects older or equal ones")
    void offerTakesOnlyNewer()
    {
        SpotifyWebValuesProvider provider = new SpotifyWebValuesProvider(SpotifyWebValues.parse(values(2, HASH_A)).orElseThrow());

        assertFalse(provider.offer(SpotifyWebValues.parse(values(2, HASH_B)).orElseThrow()), "equal version");
        assertFalse(provider.offer(SpotifyWebValues.parse(values(1, HASH_B)).orElseThrow()), "older version");
        assertEquals(HASH_A, provider.current().operation("getTrack"));

        assertTrue(provider.offer(SpotifyWebValues.parse(values(3, HASH_B)).orElseThrow()), "newer version");
        assertEquals(3, provider.current().version());
        assertEquals(HASH_B, provider.current().operation("getTrack"));
    }

    @Test
    @DisplayName("offer logs once, naming both versions, when an accepted update replaces override-sourced values")
    void offerLogsOnlyWhenReplacingOverride() throws Exception
    {
        SpotifyWebValuesProvider provider = SpotifyWebValuesProvider.load(write(values(3, HASH_A)));
        assertEquals(3, provider.current().version());

        ch.qos.logback.classic.Logger logger =
                (ch.qos.logback.classic.Logger) LoggerFactory.getLogger(SpotifyWebValuesProvider.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try
        {
            // Replaces the override: logged.
            assertTrue(provider.offer(SpotifyWebValues.parse(values(4, HASH_B)).orElseThrow()));
            // Replaces an already-remote value: not logged again.
            assertTrue(provider.offer(SpotifyWebValues.parse(values(5, HASH_A)).orElseThrow()));
        }
        finally
        {
            logger.detachAppender(appender);
        }

        List<ILoggingEvent> infos = appender.list.stream().filter(e -> e.getLevel() == Level.INFO).toList();
        assertEquals(1, infos.size(), "only the override replacement should log");
        String message = infos.get(0).getFormattedMessage();
        assertTrue(message.contains("4"), "should name the new version: " + message);
        assertTrue(message.contains("3"), "should name the replaced version: " + message);
        assertTrue(message.contains("spotify-values.json"), "should name the override file: " + message);
    }

    @Test
    @DisplayName("requestRefresh runs the hook, and is safe with no hook or a failing one")
    void refreshHook()
    {
        SpotifyWebValuesProvider provider = new SpotifyWebValuesProvider(SpotifyWebValues.bundled());
        provider.requestRefresh();

        AtomicInteger calls = new AtomicInteger();
        provider.setRefreshHook(calls::incrementAndGet);
        provider.requestRefresh();
        assertEquals(1, calls.get());

        provider.setRefreshHook(() -> { throw new IllegalStateException("boom"); });
        assertDoesNotThrow(provider::requestRefresh);
    }

    @Test
    @DisplayName("parse rejects a document missing a required operation")
    void parseRejectsMissingOperation()
    {
        String json = values(1, HASH_A).replace("\"fetchLibraryTracks\":\"" + HASH_A + "\"", "\"other\":\"" + HASH_A + "\"");

        assertTrue(SpotifyWebValues.parse(json).isEmpty());
    }

    @Test
    @DisplayName("parse rejects a hash that is not 64 hex characters")
    void parseRejectsNonHexHash()
    {
        String bad = "g".repeat(64);
        String json = values(1, HASH_A).replaceFirst(HASH_A, bad);

        assertTrue(SpotifyWebValues.parse(json).isEmpty());
        assertTrue(SpotifyWebValues.parse(values(1, "abc")).isEmpty(), "too short");
    }

    @Test
    @DisplayName("parse rejects version below 1, no TOTP entries, and malformed JSON")
    void parseRejectsOtherInvalidDocuments()
    {
        assertTrue(SpotifyWebValues.parse(values(0, HASH_A)).isEmpty());
        assertTrue(SpotifyWebValues.parse(values(1, HASH_A).replaceAll("\"totp\":\\[.*]", "\"totp\":[]")).isEmpty());
        assertTrue(SpotifyWebValues.parse("{ not json").isEmpty());
        assertTrue(SpotifyWebValues.parse("[]").isEmpty());
    }
}
