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
package com.jagrosh.jmusicbot.config.loader;

import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.jagrosh.jmusicbot.config.model.ConfigOption;
import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * Settings supplied through environment variables, for containers (Docker, Unraid) where editing
 * {@code config.txt} is awkward.
 * <ul>
 *   <li>{@code DISCORD_TOKEN} sets {@code discord.token}; {@code DISCORD_OWNER} sets {@code discord.owner}.</li>
 *   <li>{@code CONFIG_FORCE_<path>} sets any key, using the Typesafe Config naming rule: {@code _} is a
 *       {@code .}, {@code __} is a {@code -} and {@code ___} is a {@code _}. Names are case-sensitive, so
 *       {@code CONFIG_FORCE_playback_maxTrackSeconds} sets {@code playback.maxTrackSeconds}.</li>
 * </ul>
 * A {@code CONFIG_FORCE_} variable wins over {@code DISCORD_TOKEN}/{@code DISCORD_OWNER} for the same key.
 * Blank values are ignored, because container UIs such as Unraid pass an empty string for a field left empty.
 * <p>
 * These values only ever sit on top of the merged config. They are never written to {@code config.txt}.
 *
 * @author Arif Banai (arif-banai)
 */
public final class EnvironmentOverrides {
    private static final Logger LOGGER = LoggerFactory.getLogger(EnvironmentOverrides.class);

    public static final String TOKEN_VARIABLE = "DISCORD_TOKEN";
    public static final String OWNER_VARIABLE = "DISCORD_OWNER";
    public static final String FORCE_PREFIX = "CONFIG_FORCE_";

    private EnvironmentOverrides() {}

    /** Reads the overrides from this process's environment. */
    public static Config fromEnvironment() {
        return from(System.getenv());
    }

    /**
     * Builds the overrides from the given environment.
     *
     * @param env environment variables, name to value
     * @return a config holding only the overridden keys (empty if none)
     */
    public static Config from(Map<String, String> env) {
        Map<String, String> paths = new TreeMap<>();
        putIfSet(paths, ConfigOption.TOKEN.getKey(), env.get(TOKEN_VARIABLE));
        putIfSet(paths, ConfigOption.OWNER.getKey(), env.get(OWNER_VARIABLE));

        for (Map.Entry<String, String> e : new TreeMap<>(env).entrySet()) {
            String name = e.getKey();
            if (name == null || !name.startsWith(FORCE_PREFIX) || name.length() == FORCE_PREFIX.length()) {
                continue;
            }
            String path = toPath(name.substring(FORCE_PREFIX.length()));
            if (path == null) {
                LOGGER.warn("Ignoring environment variable {}: it can't be turned into a config key "
                        + "(use _ for '.', __ for '-' and ___ for '_')", name);
                continue;
            }
            putIfSet(paths, path, e.getValue());
        }
        if (paths.isEmpty()) {
            return ConfigFactory.empty();
        }
        return ConfigFactory.parseMap(paths, "environment variables");
    }

    /** The dotted key paths an overrides config sets, for logging (never the values). */
    public static Set<String> keys(Config overrides) {
        Set<String> keys = new TreeSet<>();
        overrides.entrySet().forEach(e -> keys.add(e.getKey()));
        return keys;
    }

    /**
     * Turns the part of a variable name after {@code CONFIG_FORCE_} into a config path, the same way
     * Typesafe Config does. Returns null for a name it can't map (4+ underscores in a row, or a leading or
     * trailing separator that would make an empty path element).
     */
    static String toPath(String name) {
        StringBuilder out = new StringBuilder();
        int underscores = 0;
        for (char c : name.toCharArray()) {
            if (c == '_') {
                underscores++;
                continue;
            }
            if (underscores > 3) {
                return null;
            }
            if (underscores > 0) {
                out.append(separator(underscores));
            }
            underscores = 0;
            out.append(c);
        }
        if (underscores > 3) {
            return null;
        }
        if (underscores > 0) {
            out.append(separator(underscores));
        }
        String path = out.toString();
        if (path.isEmpty() || path.startsWith(".") || path.endsWith(".") || path.contains("..")) {
            return null;
        }
        return path;
    }

    private static String separator(int underscores) {
        return switch (underscores) {
            case 1 -> ".";
            case 2 -> "-";
            default -> "_";
        };
    }

    private static void putIfSet(Map<String, String> paths, String path, String value) {
        if (value != null && !value.trim().isEmpty()) {
            paths.put(path, value.trim());
        }
    }
}
