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
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyMatchStore;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests {@link SpotifyMatchStore}: the saved "pick a match" choices in {@code spotify-matches.json}.
 *
 * @author Arif Banai (arif-banai)
 */
@DisplayName("SpotifyMatchStore Tests")
class SpotifyMatchStoreTest
{
    private static final String SONG_A = "4cOdK2wGLETKBW3PvgPWqT";
    private static final String SONG_B = "0VjIjW4GlUZAMYd2vXMi3b";
    private static final String VIDEO_A = "dQw4w9WgXcQ";
    private static final String VIDEO_B = "4NRXx6U8ABQ";

    @TempDir
    Path dir;

    @Test
    @DisplayName("a saved pick survives a reload")
    void roundTrip()
    {
        Path file = dir.resolve("spotify-matches.json");
        SpotifyMatchStore store = SpotifyMatchStore.load(file);
        store.save(SONG_A, VIDEO_A);

        assertEquals(Optional.of(VIDEO_A), store.videoIdFor(SONG_A));
        SpotifyMatchStore reloaded = SpotifyMatchStore.load(file);
        assertEquals(Optional.of(VIDEO_A), reloaded.videoIdFor(SONG_A));
        assertEquals(Optional.empty(), reloaded.videoIdFor(SONG_B));
    }

    @Test
    @DisplayName("the file is a plain JSON object of Spotify id to video id")
    void fileFormat() throws Exception
    {
        Path file = dir.resolve("spotify-matches.json");
        SpotifyMatchStore store = SpotifyMatchStore.load(file);
        store.save(SONG_A, VIDEO_A);
        store.save(SONG_B, VIDEO_B);
        store.save(SONG_A, VIDEO_B);

        JsonNode json = new ObjectMapper().readTree(file.toFile());
        assertTrue(json.isObject());
        assertEquals(2, json.size());
        assertEquals(VIDEO_B, json.get(SONG_A).asText());
        assertEquals(VIDEO_B, json.get(SONG_B).asText());
        try(var files = Files.list(dir))
        {
            assertEquals(List.of(file), files.toList(), "no temp file is left behind");
        }
    }

    @Test
    @DisplayName("a missing file loads as empty and is not created")
    void missingFile()
    {
        Path file = dir.resolve("spotify-matches.json");
        SpotifyMatchStore store = SpotifyMatchStore.load(file);

        assertEquals(Optional.empty(), store.videoIdFor(SONG_A));
        assertFalse(Files.exists(file));
    }

    @Test
    @DisplayName("two threads saving different songs 100 times each: the file keeps both")
    void concurrentSavesKeepBoth() throws Exception
    {
        Path file = dir.resolve("spotify-matches.json");
        SpotifyMatchStore store = SpotifyMatchStore.load(file);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try
        {
            Future<?> a = pool.submit(() -> saveMany(store, start, SONG_A, VIDEO_A));
            Future<?> b = pool.submit(() -> saveMany(store, start, SONG_B, VIDEO_B));
            start.countDown();
            a.get(30, TimeUnit.SECONDS);
            b.get(30, TimeUnit.SECONDS);
        }
        finally
        {
            pool.shutdownNow();
        }

        SpotifyMatchStore reloaded = SpotifyMatchStore.load(file);
        assertEquals(Optional.of(VIDEO_A), reloaded.videoIdFor(SONG_A));
        assertEquals(Optional.of(VIDEO_B), reloaded.videoIdFor(SONG_B));
    }

    private static Void saveMany(SpotifyMatchStore store, CountDownLatch start, String song, String video)
            throws InterruptedException
    {
        start.await();
        for(int i = 0; i < 100; i++)
        {
            store.save(song, video);
        }
        return null;
    }

    @Test
    @DisplayName("a corrupt file is copied aside and ignored with one warning; the next save doesn't touch the copy")
    void corruptFileIgnored() throws Exception
    {
        Path file = dir.resolve("spotify-matches.json");
        Files.writeString(file, "{ this is not json");
        ch.qos.logback.classic.Logger logger =
                (ch.qos.logback.classic.Logger) LoggerFactory.getLogger(SpotifyMatchStore.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        SpotifyMatchStore store;
        try
        {
            store = SpotifyMatchStore.load(file);
        }
        finally
        {
            logger.detachAppender(appender);
        }

        assertEquals(Optional.empty(), store.videoIdFor(SONG_A));
        List<ILoggingEvent> warnings = appender.list.stream().filter(e -> e.getLevel() == Level.WARN).toList();
        assertEquals(1, warnings.size());
        assertTrue(warnings.get(0).getFormattedMessage().contains("spotify-matches.json.bad"),
                warnings.get(0).getFormattedMessage());
        Path backup = dir.resolve("spotify-matches.json.bad");
        assertEquals("{ this is not json", Files.readString(backup));

        store.save(SONG_A, VIDEO_A);
        assertEquals(Optional.of(VIDEO_A), SpotifyMatchStore.load(file).videoIdFor(SONG_A));
        assertEquals("{ this is not json", Files.readString(backup));
    }

    @Test
    @DisplayName("an older .bad copy is never overwritten: a second corrupt file gets its own copy")
    void earlierBackupKept() throws Exception
    {
        Path file = dir.resolve("spotify-matches.json");
        Path older = dir.resolve("spotify-matches.json.bad");
        Files.writeString(older, "older broken file");
        Files.writeString(file, "newer broken file");

        SpotifyMatchStore store = SpotifyMatchStore.load(file);
        store.save(SONG_A, VIDEO_A);

        assertEquals("older broken file", Files.readString(older));
        try(var files = Files.list(dir))
        {
            List<Path> copies = files.filter(p -> !p.equals(file) && !p.equals(older)).toList();
            assertEquals(1, copies.size(), copies::toString);
            assertTrue(copies.get(0).getFileName().toString().startsWith("spotify-matches.json.bad"));
            assertEquals("newer broken file", Files.readString(copies.get(0)));
        }
    }

    @Test
    @DisplayName("a file that is JSON but not an object is ignored too")
    void notAnObjectIgnored() throws Exception
    {
        Path file = dir.resolve("spotify-matches.json");
        Files.writeString(file, "[\"" + VIDEO_A + "\"]");

        assertEquals(Optional.empty(), SpotifyMatchStore.load(file).videoIdFor(SONG_A));
    }

    @Test
    @DisplayName("entries without an 11-character video id are dropped on load; good ones are kept")
    void badEntriesDropped() throws Exception
    {
        Path file = dir.resolve("spotify-matches.json");
        Files.writeString(file, "{\"" + SONG_A + "\": \"" + VIDEO_A + "\", \"" + SONG_B + "\": \"short\","
                + " \"0000000000000000000001\": 5, \"0000000000000000000002\": \"https://youtu.be/x\"}");

        SpotifyMatchStore store = SpotifyMatchStore.load(file);
        assertEquals(Optional.of(VIDEO_A), store.videoIdFor(SONG_A));
        assertEquals(Optional.empty(), store.videoIdFor(SONG_B));
        assertEquals(Optional.empty(), store.videoIdFor("0000000000000000000001"));
        assertEquals(Optional.empty(), store.videoIdFor("0000000000000000000002"));
    }

    @Test
    @DisplayName("saving something that isn't a YouTube video id or a Spotify id is refused")
    void saveRejectsBadIds()
    {
        SpotifyMatchStore store = SpotifyMatchStore.load(dir.resolve("spotify-matches.json"));

        assertThrows(IllegalArgumentException.class, () -> store.save(SONG_A, "not-an-id"));
        assertThrows(IllegalArgumentException.class, () -> store.save("short", VIDEO_A));
        assertEquals(Optional.empty(), store.videoIdFor(SONG_A));
    }
}
