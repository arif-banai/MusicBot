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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * The saved "pick a match" choices: Spotify song id to YouTube video id, kept in
 * {@code spotify-matches.json} next to the bot as one JSON object ({@code {"<spotifyId>":
 * "<videoId>", ...}}). Only picks people make are saved, never automatic ones. Deleting the
 * file forgets them all.
 *
 * <p>A missing file is an empty store and is not created until the first save. A file that can't
 * be read as a JSON object is first copied aside to {@code spotify-matches.json.bad} (or a
 * time-stamped {@code .bad-...} name when that exists already, so no earlier copy is overwritten),
 * then ignored with one warning; the next save replaces it. If no copy can be made, the file is
 * left alone and picks are kept only in memory. Entries whose ids don't look right are dropped.
 * Saves are serialised and written to a temporary file that then replaces the real one, so a
 * crash mid-write never leaves half a file.
 *
 * @author Arif Banai (arif-banai)
 */
public class SpotifyMatchStore
{
    private static final Logger LOG = LoggerFactory.getLogger(SpotifyMatchStore.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Pattern SPOTIFY_ID = Pattern.compile("[0-9A-Za-z]{22}");
    private static final Pattern VIDEO_ID = Pattern.compile("[A-Za-z0-9_-]{11}");

    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");

    private final Path file;
    private final Map<String, String> picks;
    /** False when the file couldn't be read or copied aside: then it is never overwritten. */
    private final boolean writable;

    private SpotifyMatchStore(Path file, Map<String, String> picks, boolean writable)
    {
        this.file = file.toAbsolutePath();
        this.picks = new ConcurrentHashMap<>(picks);
        this.writable = writable;
    }

    /**
     * Reads the saved picks from {@code file}. Never throws, and never creates the file (only a
     * {@code .bad} copy of one that can't be read).
     */
    public static SpotifyMatchStore load(Path file)
    {
        Map<String, String> picks = new TreeMap<>();
        boolean writable = true;
        try
        {
            JsonNode root = MAPPER.readTree(Files.readString(file));
            if(root == null || !root.isObject())
            {
                throw new IOException("not a JSON object");
            }
            int dropped = 0;
            for(Map.Entry<String, JsonNode> entry : root.properties())
            {
                JsonNode value = entry.getValue();
                if(value.isTextual() && isSpotifyId(entry.getKey()) && isVideoId(value.asText()))
                {
                    picks.put(entry.getKey(), value.asText());
                }
                else
                {
                    dropped++;
                }
            }
            if(dropped > 0)
            {
                LOG.warn("Ignored {} entr{} in {} that weren't a Spotify song id and a YouTube video id", dropped,
                        dropped == 1 ? "y" : "ies", file.getFileName());
            }
        }
        catch(NoSuchFileException e)
        {
            // no picks saved yet
        }
        catch(IOException | RuntimeException e)
        {
            picks.clear();
            try
            {
                Path copy = copyAside(file);
                LOG.warn("Couldn't read {} ({}); kept a copy as {} and started with no saved Spotify picks",
                        file.getFileName(), e.getMessage(), copy.getFileName());
            }
            catch(IOException | RuntimeException copyFailure)
            {
                writable = false;
                LOG.warn("Couldn't read {} ({}) or keep a copy of it ({}); it is left as it is, and Spotify picks"
                        + " made until the bot restarts are not saved", file.getFileName(), e.getMessage(),
                        copyFailure.getMessage());
            }
        }
        return new SpotifyMatchStore(file, picks, writable);
    }

    /** Copies an unreadable file to a {@code .bad} name that doesn't exist yet. */
    private static Path copyAside(Path file) throws IOException
    {
        Path absolute = file.toAbsolutePath();
        String name = absolute.getFileName() + ".bad";
        Path copy = absolute.resolveSibling(name);
        if(Files.exists(copy))
        {
            String stamped = name + "-" + LocalDateTime.now().format(STAMP);
            copy = absolute.resolveSibling(stamped);
            for(int n = 2; Files.exists(copy); n++)
            {
                copy = absolute.resolveSibling(stamped + "-" + n);
            }
        }
        return Files.copy(absolute, copy);
    }

    /**
     * @return the YouTube video id someone picked for this Spotify song, if any
     */
    public Optional<String> videoIdFor(String spotifyId)
    {
        return Optional.ofNullable(spotifyId == null ? null : picks.get(spotifyId));
    }

    /**
     * Saves a pick and writes the file. A failed write is logged and the pick is still used for
     * the rest of this run; so is a pick made while an unreadable file couldn't be copied aside.
     *
     * @throws IllegalArgumentException if either id doesn't look like one
     */
    public synchronized void save(String spotifyId, String videoId)
    {
        if(!isSpotifyId(spotifyId))
        {
            throw new IllegalArgumentException("Not a Spotify song id: " + spotifyId);
        }
        if(!isVideoId(videoId))
        {
            throw new IllegalArgumentException("Not a YouTube video id: " + videoId);
        }
        picks.put(spotifyId, videoId);
        if(!writable)
        {
            return;
        }
        try
        {
            write();
        }
        catch(IOException | RuntimeException e)
        {
            LOG.warn("Couldn't save the Spotify pick to {}; it is kept until the bot restarts ({})",
                    file.getFileName(), e.getMessage());
        }
    }

    private void write() throws IOException
    {
        ObjectNode root = MAPPER.createObjectNode();
        new TreeMap<>(picks).forEach(root::put);
        Path dir = file.getParent();
        Files.createDirectories(dir);
        Path temp = Files.createTempFile(dir, file.getFileName().toString(), ".tmp");
        try
        {
            Files.writeString(temp, MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(root));
            try
            {
                Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            }
            catch(AtomicMoveNotSupportedException e)
            {
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        }
        finally
        {
            Files.deleteIfExists(temp);
        }
    }

    private static boolean isSpotifyId(String id)
    {
        return id != null && SPOTIFY_ID.matcher(id).matches();
    }

    private static boolean isVideoId(String id)
    {
        return id != null && VIDEO_ID.matcher(id).matches();
    }
}
