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
package com.jagrosh.jmusicbot.unit.listener;

import com.jagrosh.jmusicbot.Bot;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyMatchPrompt;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyService;
import com.jagrosh.jmusicbot.listener.SpotifyPromptListener;
import com.jagrosh.jmusicbot.listener.interaction.ComponentIdParsers.SpotifyPickMenuId;
import net.dv8tion.jda.api.events.interaction.component.StringSelectInteractionEvent;
import net.dv8tion.jda.api.requests.restaction.interactions.ReplyCallbackAction;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Routing of Spotify "pick a match" menu selections to {@link SpotifyMatchPrompt}.
 *
 * @author Arif Banai (arif-banai)
 */
class SpotifyPromptListenerTest
{
    private Bot bot;
    private SpotifyService spotify;
    private SpotifyMatchPrompt prompts;

    @BeforeEach
    void setUp()
    {
        bot = mock(Bot.class);
        spotify = mock(SpotifyService.class);
        prompts = mock(SpotifyMatchPrompt.class);
        when(bot.getSpotify()).thenReturn(spotify);
        when(spotify.prompts()).thenReturn(prompts);
    }

    private static StringSelectInteractionEvent select(String componentId)
    {
        StringSelectInteractionEvent event = mock(StringSelectInteractionEvent.class);
        when(event.getComponentId()).thenReturn(componentId);
        when(event.reply(anyString())).thenReturn(mock(ReplyCallbackAction.class, RETURNS_SELF));
        return event;
    }

    @Test
    void pickMenu_goesToPrompt()
    {
        StringSelectInteractionEvent event = select("spotify_pick_77_3");

        new SpotifyPromptListener(bot).onStringSelectInteraction(event);

        verify(prompts).handleSelect(event, new SpotifyPickMenuId(77L, 3L));
        verify(event, never()).reply(anyString());
    }

    @Test
    void otherMenus_areIgnored()
    {
        StringSelectInteractionEvent event = select("queue_move_select_1_2_3");

        new SpotifyPromptListener(bot).onStringSelectInteraction(event);

        verify(prompts, never()).handleSelect(any(), any());
        verify(event, never()).reply(anyString());
    }

    @Test
    void garbledId_isExpired()
    {
        StringSelectInteractionEvent event = select("spotify_pick_77_x");

        new SpotifyPromptListener(bot).onStringSelectInteraction(event);

        verify(event).reply("This menu has expired.");
        verify(prompts, never()).handleSelect(any(), any());
    }

    @Test
    void spotifyOff_isExpired()
    {
        when(bot.getSpotify()).thenReturn(null);
        StringSelectInteractionEvent event = select("spotify_pick_77_3");

        new SpotifyPromptListener(bot).onStringSelectInteraction(event);

        verify(event).reply("This menu has expired.");
    }
}
