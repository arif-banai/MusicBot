package com.jagrosh.jmusicbot.unit.commands;

import com.jagrosh.jmusicbot.Bot;
import com.jagrosh.jmusicbot.audio.PlayerManager;
import com.jagrosh.jmusicbot.commands.MusicCommandValidator;
import com.jagrosh.jmusicbot.listener.interaction.InteractionGuards;
import com.jagrosh.jmusicbot.settings.Settings;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.GuildVoiceState;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.SelfMember;
import net.dv8tion.jda.api.entities.channel.concrete.VoiceChannel;
import net.dv8tion.jda.api.entities.channel.middleman.AudioChannel;
import net.dv8tion.jda.api.entities.channel.middleman.GuildMessageChannel;
import net.dv8tion.jda.api.entities.channel.unions.AudioChannelUnion;
import net.dv8tion.jda.api.events.interaction.component.ButtonInteractionEvent;
import net.dv8tion.jda.api.exceptions.InsufficientPermissionException;
import net.dv8tion.jda.api.managers.AudioManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * After a hard kill and a quick restart, Discord can still list the bot in a voice channel it has no
 * audio connection to. Joining voice must go by the audio connection, not the voice state, or the
 * song never plays (issue #106).
 */
@DisplayName("Voice rejoin after a restart")
class VoiceRejoinTest
{
    private Guild guild;
    private AudioManager audioManager;
    private GuildVoiceState selfState;
    private Member member;
    private GuildVoiceState userState;
    private AudioChannelUnion channel;
    private Bot bot;
    private Settings settings;
    private MusicCommandValidator.ErrorHandler errors;

    @BeforeEach
    void setUp()
    {
        guild = mock(Guild.class);
        audioManager = mock(AudioManager.class);
        when(guild.getAudioManager()).thenReturn(audioManager);

        SelfMember self = mock(SelfMember.class);
        selfState = mock(GuildVoiceState.class);
        when(guild.getSelfMember()).thenReturn(self);
        when(self.getVoiceState()).thenReturn(selfState);

        channel = mock(AudioChannelUnion.class);
        member = mock(Member.class);
        userState = mock(GuildVoiceState.class);
        when(member.getVoiceState()).thenReturn(userState);
        when(userState.getChannel()).thenReturn(channel);
        when(userState.inAudioChannel()).thenReturn(true);

        bot = mock(Bot.class);
        when(bot.getPlayerManager()).thenReturn(mock(PlayerManager.class));
        settings = mock(Settings.class);
        errors = mock(MusicCommandValidator.ErrorHandler.class);
    }

    /** Discord lists the bot in the user's channel, but the bot has no audio connection. */
    private void ghostInUsersChannel()
    {
        when(selfState.getChannel()).thenReturn(channel);
        when(audioManager.isConnected()).thenReturn(false);
    }

    private boolean validate()
    {
        return MusicCommandValidator.validate(guild, member, mock(GuildMessageChannel.class), settings, bot,
                mock(JDA.class), false, true, errors);
    }

    @Test
    @DisplayName("a command joins voice when Discord lists the bot there but it has no connection")
    void commandRejoinsGhostChannel()
    {
        ghostInUsersChannel();

        assertTrue(validate());

        verify(audioManager).openAudioConnection(channel);
        verifyNoInteractions(errors);
    }

    @Test
    @DisplayName("a command doesn't rejoin while the bot is really connected")
    void commandKeepsLiveConnection()
    {
        when(selfState.getChannel()).thenReturn(channel);
        when(audioManager.isConnected()).thenReturn(true);

        assertTrue(validate());

        verify(audioManager, never()).openAudioConnection(any());
    }

    @Test
    @DisplayName("a command still joins when the bot isn't in voice at all")
    void commandJoinsWhenNotInVoice()
    {
        when(selfState.getChannel()).thenReturn(null);
        when(audioManager.isConnected()).thenReturn(false);

        assertTrue(validate());

        verify(audioManager).openAudioConnection(channel);
    }

    @Test
    @DisplayName("a command reports a missing Connect permission when rejoining")
    void commandReportsPermissionError()
    {
        ghostInUsersChannel();
        VoiceChannel locked = mock(VoiceChannel.class);
        when(locked.getGuild()).thenReturn(guild);
        doThrow(new InsufficientPermissionException(locked, net.dv8tion.jda.api.Permission.VOICE_CONNECT))
                .when(audioManager).openAudioConnection(any(AudioChannel.class));

        assertFalse(validate());

        verify(errors).onVoiceConnectError(channel);
    }

    @Test
    @DisplayName("a button joins voice when Discord lists the bot there but it has no connection")
    void buttonRejoinsGhostChannel()
    {
        ghostInUsersChannel();
        ButtonInteractionEvent event = mock(ButtonInteractionEvent.class);
        when(event.getGuild()).thenReturn(guild);
        when(event.getMember()).thenReturn(member);

        assertTrue(InteractionGuards.ensureBotInUserVoiceChannel(event, bot));

        verify(audioManager).openAudioConnection(channel);
        verify(bot.getPlayerManager()).setUpHandler(guild);
        verify(event, never()).reply(anyString());
    }

    @Test
    @DisplayName("a button doesn't rejoin while the bot is really connected")
    void buttonKeepsLiveConnection()
    {
        when(selfState.getChannel()).thenReturn(channel);
        when(audioManager.isConnected()).thenReturn(true);
        ButtonInteractionEvent event = mock(ButtonInteractionEvent.class);
        when(event.getGuild()).thenReturn(guild);
        when(event.getMember()).thenReturn(member);

        assertTrue(InteractionGuards.ensureBotInUserVoiceChannel(event, bot));

        verify(audioManager, never()).openAudioConnection(any());
    }
}
