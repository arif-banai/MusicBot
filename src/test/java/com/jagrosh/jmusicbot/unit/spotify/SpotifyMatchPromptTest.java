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

import com.jagrosh.jmusicbot.Bot;
import com.jagrosh.jmusicbot.BotConfig;
import com.jagrosh.jmusicbot.audio.RequestMetadata;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyApiClient;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyAudioSourceManager;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyAudioTrack;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyMatchMenu;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyMatchPrompt;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyMatchResolver;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyMatchResolver.Candidate;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyMatchResolver.Unsure;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyMatchStore;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyPlayback;
import com.jagrosh.jmusicbot.audio.spotify.SpotifySong;
import com.jagrosh.jmusicbot.commands.v1.DJCommand;
import com.jagrosh.jmusicbot.listener.interaction.ComponentIdParsers;
import com.jagrosh.jmusicbot.listener.interaction.ComponentIdParsers.SpotifyPickMenuId;
import com.jagrosh.jmusicbot.testutil.audio.FakeSourceTrack;
import com.sedmelluq.discord.lavaplayer.tools.FriendlyException;
import com.sedmelluq.discord.lavaplayer.track.AudioTrack;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.components.actionrow.ActionRow;
import net.dv8tion.jda.api.components.selections.SelectOption;
import net.dv8tion.jda.api.components.selections.StringSelectMenu;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.channel.middleman.GuildMessageChannel;
import net.dv8tion.jda.api.events.interaction.component.StringSelectInteractionEvent;
import net.dv8tion.jda.api.requests.restaction.MessageCreateAction;
import net.dv8tion.jda.api.requests.restaction.MessageEditAction;
import net.dv8tion.jda.api.requests.restaction.interactions.MessageEditCallbackAction;
import net.dv8tion.jda.api.requests.restaction.interactions.ReplyCallbackAction;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * Tests {@link SpotifyMatchPrompt}: the "pick a match" menu posted when the bot isn't sure which
 * YouTube video is a queued Spotify song.
 *
 * @author Arif Banai (arif-banai)
 */
@DisplayName("SpotifyMatchPrompt Tests")
class SpotifyMatchPromptTest
{
    private static final long GUILD = 77L;
    private static final long CHANNEL = 555L;
    private static final long REQUESTER = 42L;
    private static final long MESSAGE = 999L;
    private static final SpotifySong SONG = new SpotifySong("4cOdK2wGLETKBW3PvgPWqT", "Song", List.of("Artist"),
            200_000L, null, null);
    private static final SpotifySong OTHER = new SpotifySong("0VjIjW4GlUZAMYd2vXMi3b", "Other", List.of("Someone"),
            180_000L, null, null);

    @TempDir
    Path tempDir;

    private Bot bot;
    private Guild guild;
    private GuildMessageChannel channel;
    private MessageCreateAction createAction;
    private MessageEditAction editAction;
    private ScheduledExecutorService scheduler;
    private SpotifyMatchStore store;
    private SpotifyMatchPrompt prompt;
    private MockedStatic<DJCommand> djCommand;

    @BeforeEach
    void setUp()
    {
        bot = mock(Bot.class);
        when(bot.getConfig()).thenReturn(mock(BotConfig.class));
        JDA jda = mock(JDA.class);
        when(bot.getJDA()).thenReturn(jda);
        guild = mock(Guild.class);
        when(guild.getIdLong()).thenReturn(GUILD);
        when(jda.getGuildById(GUILD)).thenReturn(guild);
        channel = mock(GuildMessageChannel.class);
        when(channel.getIdLong()).thenReturn(CHANNEL);
        when(guild.getChannelById(GuildMessageChannel.class, CHANNEL)).thenReturn(channel);
        createAction = mock(MessageCreateAction.class, RETURNS_SELF);
        when(channel.sendMessage(any(CharSequence.class))).thenReturn(createAction);
        editAction = mock(MessageEditAction.class, RETURNS_SELF);
        when(channel.editMessageById(anyLong(), any(CharSequence.class))).thenReturn(editAction);

        scheduler = mock(ScheduledExecutorService.class);
        when(scheduler.schedule(any(Runnable.class), anyLong(), any(TimeUnit.class)))
                .thenAnswer(inv -> mock(ScheduledFuture.class));
        store = SpotifyMatchStore.load(tempDir.resolve("spotify-matches.json"));
        prompt = new SpotifyMatchPrompt(bot, store, scheduler);

        djCommand = mockStatic(DJCommand.class);
        djCommand.when(() -> DJCommand.checkDJPermission(any(Bot.class), any(Guild.class), any(Member.class)))
                .thenReturn(false);
    }

    @AfterEach
    void tearDown()
    {
        djCommand.close();
    }

    private static FakeSourceTrack video(String id, String title, String channelName, long lengthMs)
    {
        return FakeSourceTrack.youtube(id, title, channelName, lengthMs);
    }

    private static List<Candidate> candidates()
    {
        return List.of(
                new Candidate(video("cand0000000", "Song (Official Audio)", "Artist - Topic", 200_000L), 0.8, null),
                new Candidate(video("cand1111111", "Song (Live)", "Artist", 201_000L), 0.7, "live"));
    }

    private CompletableFuture<Optional<AudioTrack>> open(SpotifySong song, List<Candidate> candidates, Duration deadline)
    {
        return prompt.open(GUILD, CHANNEL, REQUESTER, song, candidates, deadline);
    }

    /** Completes the menu message send with {@link #MESSAGE} as its id. */
    @SuppressWarnings("unchecked")
    private Message sent(int sendIndex)
    {
        ArgumentCaptor<Consumer<Message>> success = ArgumentCaptor.forClass(Consumer.class);
        verify(createAction, atLeast(sendIndex + 1)).queue(success.capture(), any());
        Message message = mock(Message.class);
        when(message.getIdLong()).thenReturn(MESSAGE + sendIndex);
        when(message.editMessage(any(CharSequence.class))).thenReturn(mock(MessageEditAction.class, RETURNS_SELF));
        success.getAllValues().get(sendIndex).accept(message);
        return message;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private StringSelectMenu postedMenu()
    {
        ArgumentCaptor<Collection> rows = ArgumentCaptor.forClass(Collection.class);
        verify(createAction, atLeastOnce()).setComponents(rows.capture());
        ActionRow row = (ActionRow) rows.getValue().iterator().next();
        return (StringSelectMenu) row.getComponents().get(0);
    }

    private SpotifyPickMenuId menuId()
    {
        return ComponentIdParsers.parseSpotifyPickMenuId(postedMenu().getCustomId()).orElseThrow();
    }

    private Member member(long id)
    {
        Member member = mock(Member.class);
        when(member.getIdLong()).thenReturn(id);
        return member;
    }

    private StringSelectInteractionEvent select(Member member, String value)
    {
        return select(member, value, MESSAGE);
    }

    private StringSelectInteractionEvent select(Member member, String value, long messageId)
    {
        StringSelectInteractionEvent event = mock(StringSelectInteractionEvent.class);
        when(event.getMessageIdLong()).thenReturn(messageId);
        when(event.getGuild()).thenReturn(guild);
        when(event.getMember()).thenReturn(member);
        when(event.getValues()).thenReturn(List.of(value));
        when(event.reply(any(String.class))).thenReturn(mock(ReplyCallbackAction.class, RETURNS_SELF));
        when(event.editMessage(any(String.class))).thenReturn(mock(MessageEditCallbackAction.class, RETURNS_SELF));
        return event;
    }

    private static String failure(CompletableFuture<Optional<AudioTrack>> answer)
    {
        ExecutionException e = assertThrows(ExecutionException.class, () -> answer.get(2, TimeUnit.SECONDS));
        assertInstanceOf(FriendlyException.class, e.getCause());
        return e.getCause().getMessage();
    }

    @Test
    @DisplayName("posts the question and a menu of the candidates, best first, with Skip this song last")
    void postsMenu()
    {
        CompletableFuture<Optional<AudioTrack>> answer = open(SONG, candidates(), null);

        verify(channel).sendMessage("Not sure which YouTube video is **Song** by Artist. Pick one:");
        StringSelectMenu menu = postedMenu();
        SpotifyPickMenuId id = menuId();
        assertEquals(GUILD, id.guildId());
        List<SelectOption> options = menu.getOptions();
        assertEquals(List.of("Song (Official Audio)", "Song (Live)", "Skip this song"),
                options.stream().map(SelectOption::getLabel).toList());
        // Discord cuts long labels at the dropdown's width, so what tells the uploads apart goes on its own line
        assertEquals(Arrays.asList("3:20 · Artist - Topic", "3:21 · live · Artist", null),
                options.stream().map(SelectOption::getDescription).toList());
        assertEquals(List.of("c0", "c1", "skip"), options.stream().map(SelectOption::getValue).toList());
        assertTrue(prompt.isOpen(GUILD));
        assertFalse(answer.isDone());
        verifyNoInteractions(scheduler); // no deadline: asked one song ahead
    }

    @Test
    @DisplayName("long titles and channels are shortened to Discord's 100 characters, keeping length and tag; at most 5 candidates")
    void labelsFitDiscordLimits()
    {
        List<Candidate> many = new ArrayList<>();
        for (int i = 0; i < 7; i++)
            many.add(new Candidate(video("cand" + i + "aaaaaa", "A".repeat(150), "C".repeat(30), 200_000L), 0.5, "sped up"));

        open(SONG, many, null);

        List<SelectOption> options = postedMenu().getOptions();
        assertEquals(6, options.size());
        for (SelectOption option : options)
        {
            assertTrue(option.getLabel().length() <= 100, option.getLabel());
            assertTrue(option.getDescription() == null || option.getDescription().length() <= 100, option.getDescription());
        }
        assertEquals("A".repeat(99) + "…", options.get(0).getLabel());
        assertTrue(options.get(0).getDescription().startsWith("3:20 · sped up · CCC"), options.get(0).getDescription());
        assertEquals("c4", options.get(4).getValue());
        assertEquals("skip", options.get(5).getValue());
    }

    @Test
    @DisplayName("only the requester or a DJ can pick; anyone else is told so and the menu stays open")
    void onlyRequesterOrDj()
    {
        CompletableFuture<Optional<AudioTrack>> answer = open(SONG, candidates(), null);
        sent(0);
        StringSelectInteractionEvent stranger = select(member(8L), "c0");

        prompt.handleSelect(stranger, menuId());

        verify(stranger).reply("Only the person who queued this song, or a DJ, can pick.");
        assertFalse(answer.isDone());
        assertTrue(prompt.isOpen(GUILD));
        assertTrue(store.videoIdFor(SONG.id()).isEmpty());

        Member dj = member(9L);
        djCommand.when(() -> DJCommand.checkDJPermission(bot, guild, dj)).thenReturn(true);
        prompt.handleSelect(select(dj, "c1"), menuId());

        assertEquals("cand1111111", answer.join().orElseThrow().getIdentifier());
    }

    @Test
    @DisplayName("a pick is saved, completes the answer with that video, and the menu says what plays")
    void pickSavesAndCompletes()
    {
        List<Candidate> candidates = candidates();
        CompletableFuture<Optional<AudioTrack>> answer = open(SONG, candidates, null);
        sent(0);
        StringSelectInteractionEvent event = select(member(REQUESTER), "c1");

        prompt.handleSelect(event, menuId());

        assertSame(candidates.get(1).track(), answer.join().orElseThrow());
        assertEquals(Optional.of("cand1111111"), store.videoIdFor(SONG.id()));
        assertEquals(Optional.of("cand1111111"), SpotifyMatchStore.load(tempDir.resolve("spotify-matches.json"))
                .videoIdFor(SONG.id()), "saved to the file, so it survives a restart");
        verify(event).editMessage("Playing Song (Live) for Song.");
        assertFalse(prompt.isOpen(GUILD));
    }

    @Test
    @DisplayName("a pick still completes (and is acknowledged) when the video id can't be saved")
    void unsavablePickStillCompletes()
    {
        List<Candidate> odd = List.of(new Candidate(video("not a video id", "Song", "Artist", 200_000L), 0.6, null));
        CompletableFuture<Optional<AudioTrack>> answer = open(SONG, odd, null);
        sent(0);
        StringSelectInteractionEvent event = select(member(REQUESTER), "c0");

        prompt.handleSelect(event, menuId());

        assertTrue(answer.join().isPresent());
        verify(event).editMessage("Playing Song for Song.");
    }

    @Test
    @DisplayName("Skip this song completes the answer empty, saves nothing and says so")
    void skipCompletesEmpty()
    {
        CompletableFuture<Optional<AudioTrack>> answer = open(SONG, candidates(), null);
        sent(0);
        StringSelectInteractionEvent event = select(member(REQUESTER), "skip");

        prompt.handleSelect(event, menuId());

        assertEquals(Optional.empty(), answer.join());
        assertTrue(store.videoIdFor(SONG.id()).isEmpty());
        verify(event).editMessage("Skipped Song.");
        assertFalse(prompt.isOpen(GUILD));
    }

    @Test
    @DisplayName("a deadline passing fails the answer with \"No one picked\" and edits the menu")
    void deadlineExpires()
    {
        CompletableFuture<Optional<AudioTrack>> answer = open(SONG, candidates(), Duration.ofSeconds(60));
        sent(0);
        ArgumentCaptor<Runnable> expiry = ArgumentCaptor.forClass(Runnable.class);
        verify(scheduler).schedule(expiry.capture(), eq(60_000L), eq(TimeUnit.MILLISECONDS));
        assertFalse(answer.isDone());

        expiry.getValue().run();

        assertEquals("No one picked a match for Song, skipped.", failure(answer));
        verify(channel).editMessageById(MESSAGE, "No one picked a match for Song, skipped.");
        verify(editAction).setComponents(anyCollection());
        assertFalse(prompt.isOpen(GUILD));
    }

    @Test
    @DisplayName("a late select after the deadline is told the menu expired")
    void selectAfterDeadlineExpired()
    {
        CompletableFuture<Optional<AudioTrack>> answer = open(SONG, candidates(), Duration.ofSeconds(60));
        SpotifyPickMenuId id = menuId();
        ArgumentCaptor<Runnable> expiry = ArgumentCaptor.forClass(Runnable.class);
        verify(scheduler).schedule(expiry.capture(), anyLong(), any(TimeUnit.class));
        expiry.getValue().run();
        StringSelectInteractionEvent event = select(member(REQUESTER), "c0");

        prompt.handleSelect(event, id);

        verify(event).reply("This menu has expired.");
        assertTrue(store.videoIdFor(SONG.id()).isEmpty());
        assertTrue(answer.isCompletedExceptionally());
    }

    @Test
    @DisplayName("at most one menu per guild: opening a second closes the first as replaced")
    void onePerGuild()
    {
        CompletableFuture<Optional<AudioTrack>> first = open(SONG, candidates(), null);
        sent(0);
        SpotifyPickMenuId firstId = menuId();

        CompletableFuture<Optional<AudioTrack>> second = open(OTHER, candidates(), null);

        assertTrue(failure(first).contains("replaced"));
        verify(channel).editMessageById(eq(MESSAGE), any(CharSequence.class));
        assertFalse(second.isDone());
        assertTrue(prompt.isOpen(GUILD));
        SpotifyPickMenuId secondId = menuId();
        assertNotEquals(firstId.promptId(), secondId.promptId());

        StringSelectInteractionEvent late = select(member(REQUESTER), "c0");
        prompt.handleSelect(late, firstId);
        verify(late).reply("This menu has expired.");
        assertFalse(second.isDone());
    }

    @Test
    @DisplayName("close fails the answer with the reason and edits the menu message")
    void closeEditsMessage()
    {
        CompletableFuture<Optional<AudioTrack>> answer = open(SONG, candidates(), null);
        sent(0);

        prompt.close(GUILD, "Stopped.");

        assertEquals("Stopped.", failure(answer));
        verify(channel).editMessageById(MESSAGE, "**Song**: Stopped.");
        assertFalse(prompt.isOpen(GUILD));
        prompt.close(GUILD, "Stopped."); // nothing open: does nothing
        verify(channel, times(1)).editMessageById(anyLong(), any(CharSequence.class));
    }

    @Test
    @DisplayName("a menu closed before its message arrived is edited as soon as it does")
    void closedBeforeSent()
    {
        CompletableFuture<Optional<AudioTrack>> answer = open(SONG, candidates(), null);

        prompt.close(GUILD, "This song isn't next any more.");
        Message message = sent(0);

        assertTrue(answer.isCompletedExceptionally());
        verify(message).editMessage("**Song**: This song isn't next any more.");
        verify(channel, never()).editMessageById(anyLong(), any(CharSequence.class));
    }

    @Test
    @DisplayName("a menu that can't be posted fails at once, so the queue never waits on it")
    void unpostableFails()
    {
        when(guild.getChannelById(GuildMessageChannel.class, CHANNEL)).thenReturn(null);

        CompletableFuture<Optional<AudioTrack>> answer = open(SONG, candidates(), Duration.ofSeconds(60));

        assertEquals("Couldn't post the pick-a-match menu for Song, skipping.", failure(answer));
        ExecutionException e = assertThrows(ExecutionException.class, answer::get);
        assertInstanceOf(SpotifyMatchMenu.NotPostedException.class, e.getCause());
        assertFalse(prompt.isOpen(GUILD));
    }

    @Test
    @DisplayName("a failed send fails the answer")
    @SuppressWarnings("unchecked")
    void failedSendFails()
    {
        CompletableFuture<Optional<AudioTrack>> answer = open(SONG, candidates(), null);
        ArgumentCaptor<Consumer<Throwable>> failed = ArgumentCaptor.forClass(Consumer.class);
        verify(createAction).queue(any(), failed.capture());

        failed.getValue().accept(new RuntimeException("Missing permission"));

        ExecutionException e = assertThrows(ExecutionException.class, answer::get);
        assertInstanceOf(SpotifyMatchMenu.NotPostedException.class, e.getCause());
        assertFalse(prompt.isOpen(GUILD));
    }

    @Test
    @DisplayName("shutdown closes every open menu, completing its answer")
    void shutdownCompletesAll()
    {
        CompletableFuture<Optional<AudioTrack>> answer = open(SONG, candidates(), null);
        sent(0);

        prompt.shutdown();

        assertEquals("The bot is shutting down.", failure(answer));
        verify(channel).editMessageById(MESSAGE, "**Song**: The bot is shutting down.");
        assertFalse(prompt.isOpen(GUILD));
    }

    @Test
    @DisplayName("a select whose id names another guild is expired")
    void wrongGuildExpired()
    {
        CompletableFuture<Optional<AudioTrack>> answer = open(SONG, candidates(), null);
        SpotifyPickMenuId id = menuId();
        StringSelectInteractionEvent event = select(member(REQUESTER), "c0");

        prompt.handleSelect(event, new SpotifyPickMenuId(GUILD + 1, id.promptId()));

        verify(event).reply("This menu has expired.");
        assertFalse(answer.isDone());
    }

    @Test
    @DisplayName("menuClosedWhenSongNoLongerNext: a prefetch with a different head closes the menu posted for the old one")
    void menuClosedWhenSongNoLongerNext()
    {
        SpotifyAudioSourceManager source = new SpotifyAudioSourceManager(mock(SpotifyApiClient.class), 0);
        try
        {
            SpotifyMatchResolver resolver = mock(SpotifyMatchResolver.class);
            CompletableFuture<SpotifyMatchResolver.Resolution> unsure = CompletableFuture.completedFuture(new Unsure(candidates()));
            when(resolver.resolve(SONG)).thenReturn(unsure);
            when(resolver.resolve(OTHER)).thenReturn(new CompletableFuture<>());
            SpotifyPlayback playback = new SpotifyPlayback(GUILD, resolver, prompt, (c, text) -> { }, true);
            RequestMetadata rm = new RequestMetadata(new RequestMetadata.UserInfo(REQUESTER, "r", "0000", null),
                    new RequestMetadata.RequestInfo("q", "u"), CHANNEL);
            SpotifyAudioTrack head = new SpotifyAudioTrack(SONG, source);
            head.setUserData(rm);
            SpotifyAudioTrack next = new SpotifyAudioTrack(OTHER, source);
            next.setUserData(rm);

            playback.prefetch(head);
            assertTrue(prompt.isOpen(GUILD));
            sent(0);

            playback.prefetch(next);

            assertFalse(prompt.isOpen(GUILD));
            verify(channel).editMessageById(MESSAGE, "**Song**: This song isn't next any more.");
        }
        finally
        {
            source.shutdown();
        }
    }
    @Test
    @DisplayName("a select with the right menu id on a different message (e.g. from before a restart) is expired")
    void otherMessageExpired()
    {
        CompletableFuture<Optional<AudioTrack>> answer = open(SONG, candidates(), null);
        sent(0);
        StringSelectInteractionEvent event = select(member(REQUESTER), "c0", MESSAGE + 5);

        prompt.handleSelect(event, menuId());

        verify(event).reply(SpotifyMatchPrompt.EXPIRED);
        assertFalse(answer.isDone());
        assertTrue(prompt.isOpen(GUILD));
        assertTrue(store.videoIdFor(SONG.id()).isEmpty());
    }

    @Test
    @DisplayName("a select before the menu message is known is expired")
    void selectBeforeSentExpired()
    {
        CompletableFuture<Optional<AudioTrack>> answer = open(SONG, candidates(), null);
        StringSelectInteractionEvent event = select(member(REQUESTER), "c0");

        prompt.handleSelect(event, menuId());

        verify(event).reply(SpotifyMatchPrompt.EXPIRED);
        assertFalse(answer.isDone());
    }

    @Test
    @DisplayName("menu ids don't repeat across runs, so an old menu never matches a new one")
    void idsDifferAcrossRuns()
    {
        open(SONG, candidates(), null);
        long first = menuId().promptId();
        SpotifyMatchPrompt nextRun = new SpotifyMatchPrompt(bot, store, scheduler);
        clearInvocations(createAction);

        nextRun.open(GUILD, CHANNEL, REQUESTER, SONG, candidates(), null);

        assertNotEquals(first, menuId().promptId());
        assertTrue(first > 1 && menuId().promptId() > 1, "not counted from zero every run");
        assertTrue(postedMenu().getCustomId().length() <= 100);
    }

    @Test
    @DisplayName("an option value outside the menu is expired and changes nothing")
    void outOfRangeOptionExpired()
    {
        CompletableFuture<Optional<AudioTrack>> answer = open(SONG, candidates(), null);
        sent(0);
        StringSelectInteractionEvent event = select(member(REQUESTER), "c7");

        prompt.handleSelect(event, menuId());

        verify(event).reply(SpotifyMatchPrompt.EXPIRED);
        assertFalse(answer.isDone());
        assertTrue(prompt.isOpen(GUILD));
    }

    @Test
    @DisplayName("a select after the menu was closed is expired")
    void selectAfterCloseExpired()
    {
        open(SONG, candidates(), null);
        sent(0);
        SpotifyPickMenuId id = menuId();
        prompt.close(GUILD, "Stopped.");
        StringSelectInteractionEvent event = select(member(REQUESTER), "c0");

        prompt.handleSelect(event, id);

        verify(event).reply(SpotifyMatchPrompt.EXPIRED);
        assertTrue(store.videoIdFor(SONG.id()).isEmpty());
    }

    @Test
    @DisplayName("closing by a menu's own answer leaves a newer menu in the guild open")
    void closeByAnswerOnlyClosesThatMenu()
    {
        CompletableFuture<Optional<AudioTrack>> first = open(SONG, candidates(), null);
        CompletableFuture<Optional<AudioTrack>> second = open(OTHER, candidates(), null);

        prompt.close(GUILD, first, "Stopped.");
        assertTrue(prompt.isOpen(GUILD));
        assertFalse(second.isDone());

        prompt.close(GUILD, second, "Stopped.");
        assertFalse(prompt.isOpen(GUILD));
        assertEquals("Stopped.", failure(second));
    }

    @Test
    @DisplayName("the pick is acknowledged before it is saved to the file")
    void acknowledgedBeforeSaved()
    {
        SpotifyMatchStore mockStore = mock(SpotifyMatchStore.class);
        SpotifyMatchPrompt withMockStore = new SpotifyMatchPrompt(bot, mockStore, scheduler);
        withMockStore.open(GUILD, CHANNEL, REQUESTER, SONG, candidates(), null);
        sent(0);
        StringSelectInteractionEvent event = select(member(REQUESTER), "c0");

        withMockStore.handleSelect(event, menuId());

        org.mockito.InOrder order = inOrder(event, mockStore);
        order.verify(event).editMessage("Playing Song (Official Audio) for Song.");
        order.verify(mockStore).save(SONG.id(), "cand0000000");
    }

    @Test
    @DisplayName("titles are markdown-escaped in close and expiry text too")
    void closedTextEscapesTitle()
    {
        SpotifySong starred = new SpotifySong("2takcwOaAZWiXQijPHIx7B", "A*B*C", List.of("Artist"), 200_000L, null, null);
        CompletableFuture<Optional<AudioTrack>> answer = open(starred, candidates(), Duration.ofSeconds(60));
        sent(0);
        ArgumentCaptor<Runnable> expiry = ArgumentCaptor.forClass(Runnable.class);
        verify(scheduler).schedule(expiry.capture(), anyLong(), any(TimeUnit.class));

        expiry.getValue().run();

        assertEquals("No one picked a match for A*B*C, skipped.", failure(answer));
        verify(channel).editMessageById(MESSAGE, "No one picked a match for A\\*B\\*C, skipped.");
    }

    @Test
    @DisplayName("shortened labels never split a character made of two UTF-16 units")
    void labelsKeepSurrogatePairs()
    {
        String title = "A".repeat(48) + "\uD83D\uDE00".repeat(40); // the cut lands inside an emoji
        open(SONG, List.of(new Candidate(video("cand0aaaaaa", title, "C".repeat(30), 200_000L), 0.5, "sped up")), null);

        String label = postedMenu().getOptions().get(0).getLabel();

        assertTrue(label.length() <= 100, label);
        // codePoints() joins proper pairs, so any surrogate it still yields is a lone one
        assertTrue(label.codePoints().noneMatch(cp -> cp >= 0xD800 && cp <= 0xDFFF), "no lone surrogate: " + label);
        assertTrue(label.endsWith("…"), label);
    }
}
