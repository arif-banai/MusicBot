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

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * The values Spotify's web player bakes into its JavaScript bundle and rotates from time to
 * time: the persisted-query hash for each pathfinder operation, and the TOTP secrets used to
 * exchange an {@code sp_dc} cookie for a token.
 *
 * <p>A copy ships in {@code src/main/resources/spotify/web-values.json}. A local override file
 * or an auto-update can replace it; see {@link SpotifyWebValuesProvider}. Every instance has
 * passed {@link #parse(String)}, so every required operation is present.
 *
 * @param version increases each time the values are refreshed; newer replaces older
 * @param operations operation name to its 64-hex-character persisted-query hash
 * @param totp the TOTP secrets, newest first as listed in the bundle
 *
 * @author Arif Banai (arif-banai)
 */
public record SpotifyWebValues(int version, Map<String, String> operations, List<TotpSecret> totp)
{
    /** The pathfinder operations the bot calls; a document missing any of these is rejected. */
    public static final List<String> REQUIRED_OPERATIONS = List.of(
            "getTrack", "getAlbum", "queryAlbumTracks", "fetchPlaylist", "fetchPlaylistContents", "fetchLibraryTracks");

    private static final String BUNDLED_RESOURCE = "/spotify/web-values.json";
    private static final Pattern HASH = Pattern.compile("[0-9a-f]{64}");
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /**
     * One TOTP secret, as the web player lists it.
     *
     * @param version the {@code totpVer} sent alongside codes made with this secret
     * @param secret the raw secret string, already JS-unescaped
     */
    public record TotpSecret(int version, String secret)
    {
    }

    public SpotifyWebValues
    {
        operations = Map.copyOf(operations);
        totp = List.copyOf(totp);
    }

    /**
     * Parses a values document, strictly.
     *
     * @param json the document, shaped like the bundled {@code web-values.json}
     * @return the values, or empty unless {@code version} is at least 1, every
     *         {@link #REQUIRED_OPERATIONS required operation} has a 64-hex hash, and there is at
     *         least one TOTP entry with a version and a non-empty secret
     */
    public static Optional<SpotifyWebValues> parse(String json)
    {
        JsonNode root;
        try
        {
            root = MAPPER.readTree(json);
        }
        catch(IOException e)
        {
            return Optional.empty();
        }
        if(root == null || !root.isObject())
            return Optional.empty();

        JsonNode version = root.path("version");
        if(!version.isInt() || version.asInt() < 1)
            return Optional.empty();

        JsonNode operationsNode = root.path("operations");
        if(!operationsNode.isObject())
            return Optional.empty();
        Map<String, String> operations = new LinkedHashMap<>();
        Iterator<Map.Entry<String, JsonNode>> fields = operationsNode.fields();
        while(fields.hasNext())
        {
            Map.Entry<String, JsonNode> field = fields.next();
            if(field.getValue().isTextual())
                operations.put(field.getKey(), field.getValue().asText());
        }
        for(String required : REQUIRED_OPERATIONS)
        {
            String hash = operations.get(required);
            if(hash == null || !HASH.matcher(hash).matches())
                return Optional.empty();
        }

        JsonNode totpNode = root.path("totp");
        if(!totpNode.isArray() || totpNode.isEmpty())
            return Optional.empty();
        List<TotpSecret> totp = new ArrayList<>();
        for(JsonNode entry : totpNode)
        {
            JsonNode v = entry.path("v");
            String secret = entry.path("secret").asText("");
            if(!v.isInt() || secret.isEmpty())
                return Optional.empty();
            totp.add(new TotpSecret(v.asInt(), secret));
        }

        return Optional.of(new SpotifyWebValues(version.asInt(), operations, totp));
    }

    /**
     * @return the values shipped inside the jar
     * @throws IllegalStateException if the bundled document is missing or invalid, which is a
     *         build error rather than something to recover from
     */
    public static SpotifyWebValues bundled()
    {
        try(InputStream in = SpotifyWebValues.class.getResourceAsStream(BUNDLED_RESOURCE))
        {
            if(in == null)
                throw new IllegalStateException("missing bundled resource " + BUNDLED_RESOURCE);

            return parse(new String(in.readAllBytes(), StandardCharsets.UTF_8))
                    .orElseThrow(() -> new IllegalStateException("invalid bundled resource " + BUNDLED_RESOURCE));
        }
        catch(IOException e)
        {
            throw new IllegalStateException("could not read bundled resource " + BUNDLED_RESOURCE, e);
        }
    }

    /**
     * @param name a pathfinder operation name, e.g. {@code getTrack}
     * @return its persisted-query hash
     * @throws IllegalArgumentException if these values do not list that operation
     */
    public String operation(String name)
    {
        String hash = operations.get(name);
        if(hash == null)
            throw new IllegalArgumentException("unknown Spotify operation: " + name);

        return hash;
    }

    /**
     * @return the TOTP secret with the highest version, which is the one the web player uses
     */
    public TotpSecret latestTotp()
    {
        return totp.stream().max(Comparator.comparingInt(TotpSecret::version)).orElseThrow();
    }
}
