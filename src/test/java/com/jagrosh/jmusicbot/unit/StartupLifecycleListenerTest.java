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
package com.jagrosh.jmusicbot.unit;

import com.jagrosh.jmusicbot.audio.spotify.SpotifyAudioSourceManager;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyLogin;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyService;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyWebValues;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyWebValuesProvider;
import com.jagrosh.jmusicbot.entities.UserInteraction.Level;
import com.jagrosh.jmusicbot.listener.SpotifyLoginListener;
import com.jagrosh.jmusicbot.listener.StartupLifecycleListener;
import com.jagrosh.jmusicbot.testutil.listener.ListenerTestFixture;
import net.dv8tion.jda.api.entities.channel.concrete.PrivateChannel;
import net.dv8tion.jda.api.requests.CloseCode;
import net.dv8tion.jda.api.requests.RestAction;
import net.dv8tion.jda.api.requests.restaction.CacheRestAction;
import net.dv8tion.jda.api.requests.restaction.MessageCreateAction;
import net.dv8tion.jda.api.utils.messages.MessageCreateData;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@DisplayName("StartupLifecycleListener Tests")
public class StartupLifecycleListenerTest {

    private ListenerTestFixture fixture;
    private StartupLifecycleListener listener;

    @BeforeEach
    void setUp() {
        fixture = ListenerTestFixture.create();
        listener = new StartupLifecycleListener(fixture.getBot());
    }

    @Nested
    @DisplayName("onSessionDisconnect")
    class OnSessionDisconnectTests {
        @Test
        @DisplayName("shows error alert when close code is DISALLOWED_INTENTS")
        void onSessionDisconnect_showsAlertForDisallowedIntents() {
            fixture.withCloseCode(CloseCode.DISALLOWED_INTENTS);

            listener.onSessionDisconnect(fixture.getSessionDisconnectEvent());

            verify(fixture.getUserInteraction()).alert(
                    eq(Level.ERROR),
                    eq("JMusicBot"),
                    contains("missing required Discord intents")
            );
        }

        @Test
        @DisplayName("does not show alert for null close code")
        void onSessionDisconnect_doesNothingForNullCloseCode() {
            listener.onSessionDisconnect(fixture.getSessionDisconnectEvent());

            verify(fixture.getUserInteraction(), never()).alert(any(), any(), any());
        }

        @Test
        @DisplayName("does not show alert for other close codes")
        void onSessionDisconnect_doesNothingForOtherCloseCodes() {
            fixture.withCloseCode(CloseCode.GRACEFUL_CLOSE);

            listener.onSessionDisconnect(fixture.getSessionDisconnectEvent());

            verify(fixture.getUserInteraction(), never()).alert(any(), any(), any());
        }

        @Test
        @DisplayName("error message includes instructions for enabling intents")
        void onSessionDisconnect_messageIncludesInstructions() {
            fixture.withCloseCode(CloseCode.DISALLOWED_INTENTS);

            listener.onSessionDisconnect(fixture.getSessionDisconnectEvent());

            verify(fixture.getUserInteraction()).alert(
                    eq(Level.ERROR),
                    eq("JMusicBot"),
                    argThat(message ->
                            message.contains("discord.com/developers/applications") &&
                                    message.contains("MESSAGE CONTENT INTENT") &&
                                    message.contains("Privileged Gateway Intents")
                    )
            );
        }
    }

    @Nested
    @DisplayName("onReady Spotify login")
    class OnReadySpotifyLoginTests {
        @TempDir
        Path dir;

        private PrivateChannel dm;
        private SpotifyService spotify;

        @BeforeEach
        void setUpSpotify() {
            dm = mock(PrivateChannel.class);
            @SuppressWarnings("unchecked")
            CacheRestAction<PrivateChannel> open = mock(CacheRestAction.class);
            when(fixture.getJda().openPrivateChannelById(ListenerTestFixture.OWNER_ID)).thenReturn(open);
            when(open.flatMap(any())).thenAnswer(inv -> {
                Function<PrivateChannel, ?> then = inv.getArgument(0);
                then.apply(dm);
                return mock(RestAction.class);
            });
            when(dm.sendMessage(any(MessageCreateData.class))).thenReturn(mock(MessageCreateAction.class));
            spotify = mock(SpotifyService.class);
            when(fixture.getConfig().isSpotifyEnabled()).thenReturn(true);
            when(fixture.getConfig().isSpotifyLoginEnabled()).thenReturn(true);
            // No source manager: the startup check never reaches the network.
            when(fixture.getPlayerManager().source(SpotifyAudioSourceManager.class)).thenReturn(null);
            // The login check runs on the calling thread.
            listener = new StartupLifecycleListener(fixture.getBot(), new SpotifyLoginListener(fixture.getBot(), Runnable::run));
        }

        private SpotifyLogin login(Path cookieFile) {
            SpotifyLogin login = new SpotifyLogin(cookieFile,
                    new SpotifyWebValuesProvider(SpotifyWebValues.bundled()), "http://127.0.0.1:9", () -> 0L);
            when(spotify.login()).thenReturn(login);
            when(fixture.getBot().getSpotify()).thenReturn(spotify);
            return login;
        }

        @Test
        @DisplayName("DMs the owner the login message when login is on and there is no cookie")
        void onReady_dmsOwnerWithoutCookie() {
            login(dir.resolve("spotifycookie.txt"));

            listener.onReady(fixture.getReadyEvent());

            ArgumentCaptor<MessageCreateData> sent = ArgumentCaptor.forClass(MessageCreateData.class);
            verify(dm).sendMessage(sent.capture());
            assertEquals(SpotifyLoginListener.DM_TEXT, sent.getValue().getContent());
        }

        @Test
        @DisplayName("DMs through the ready event's JDA when Bot has none yet")
        void onReady_dmsBeforeBotHasJda() {
            login(dir.resolve("spotifycookie.txt"));
            when(fixture.getBot().getJDA()).thenReturn(null);

            listener.onReady(fixture.getReadyEvent());

            verify(dm).sendMessage(any(MessageCreateData.class));
        }

        @Test
        @DisplayName("sends no DM when the login has a cookie")
        void onReady_noDmWithCookie() throws Exception {
            Path cookieFile = dir.resolve("spotifycookie.txt");
            Files.writeString(cookieFile, "NOTAREALCOOKIE");
            login(cookieFile);

            listener.onReady(fixture.getReadyEvent());

            verify(dm, never()).sendMessage(any(MessageCreateData.class));
        }

        @Test
        @DisplayName("sends no DM when login is off")
        void onReady_noDmWhenLoginOff() {
            when(fixture.getConfig().isSpotifyLoginEnabled()).thenReturn(false);
            when(spotify.login()).thenReturn(SpotifyLogin.disabled());
            when(fixture.getBot().getSpotify()).thenReturn(spotify);

            listener.onReady(fixture.getReadyEvent());

            verify(fixture.getJda(), never()).openPrivateChannelById(anyLong());
        }

        @Test
        @DisplayName("sends no DM when Spotify is off")
        void onReady_noDmWhenSpotifyOff() {
            when(fixture.getConfig().isSpotifyEnabled()).thenReturn(false);
            when(fixture.getBot().getSpotify()).thenReturn(null);

            listener.onReady(fixture.getReadyEvent());

            verify(fixture.getJda(), never()).openPrivateChannelById(anyLong());
        }
    }

    @Nested
    @DisplayName("onShutdown")
    class OnShutdownTests {
        @Test
        @DisplayName("calls bot.shutdown()")
        void onShutdown_callsBotShutdown() {
            listener.onShutdown(fixture.getShutdownEvent());

            verify(fixture.getBot()).shutdown();
        }

        @Test
        @DisplayName("stops the Spotify login worker")
        void onShutdown_stopsSpotifyLogin() {
            SpotifyLoginListener spotifyLogin = mock(SpotifyLoginListener.class);

            new StartupLifecycleListener(fixture.getBot(), spotifyLogin).onShutdown(fixture.getShutdownEvent());

            verify(spotifyLogin).shutdown();
        }
    }
}
