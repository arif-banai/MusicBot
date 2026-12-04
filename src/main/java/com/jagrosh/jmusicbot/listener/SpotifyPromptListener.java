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
package com.jagrosh.jmusicbot.listener;

import java.util.Optional;

import com.jagrosh.jmusicbot.Bot;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyMatchPrompt;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyService;
import com.jagrosh.jmusicbot.listener.interaction.ComponentIdParsers;
import net.dv8tion.jda.api.events.interaction.component.StringSelectInteractionEvent;
import net.dv8tion.jda.api.hooks.ListenerAdapter;
import org.jetbrains.annotations.NotNull;

/**
 * Routes Spotify "pick a match" menu selections ({@code spotify_pick_*}) to {@link SpotifyMatchPrompt}.
 *
 * @author Arif Banai (arif-banai)
 */
public class SpotifyPromptListener extends ListenerAdapter
{
    private final Bot bot;

    public SpotifyPromptListener(Bot bot)
    {
        this.bot = bot;
    }

    @Override
    public void onStringSelectInteraction(@NotNull StringSelectInteractionEvent event)
    {
        if (!event.getComponentId().startsWith(ComponentIdParsers.SPOTIFY_PICK_PREFIX))
            return;
        Optional<ComponentIdParsers.SpotifyPickMenuId> parsed =
                ComponentIdParsers.parseSpotifyPickMenuId(event.getComponentId());
        SpotifyService spotify = bot.getSpotify();
        SpotifyMatchPrompt prompts = spotify == null ? null : spotify.prompts();
        if (parsed.isEmpty() || prompts == null)
        {
            // Garbled, or left over from before a restart or from while Spotify was on.
            event.reply(SpotifyMatchPrompt.EXPIRED).setEphemeral(true).queue(null, error -> { });
            return;
        }
        prompts.handleSelect(event, parsed.get());
    }
}
