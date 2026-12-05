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

import com.jagrosh.jmusicbot.Bot;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyMatchResolver.Candidate;
import com.jagrosh.jmusicbot.listener.interaction.ComponentIdParsers;
import com.jagrosh.jmusicbot.listener.interaction.ComponentIdParsers.SpotifyPickMenuId;
import com.jagrosh.jmusicbot.listener.interaction.InteractionGuards;
import com.jagrosh.jmusicbot.utils.FormatUtil;
import com.jagrosh.jmusicbot.ytdlp.YtDlpPrompt;
import com.sedmelluq.discord.lavaplayer.tools.FriendlyException;
import com.sedmelluq.discord.lavaplayer.tools.FriendlyException.Severity;
import com.sedmelluq.discord.lavaplayer.track.AudioTrack;
import com.sedmelluq.discord.lavaplayer.track.AudioTrackInfo;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.components.actionrow.ActionRow;
import net.dv8tion.jda.api.components.selections.StringSelectMenu;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.channel.middleman.GuildMessageChannel;
import net.dv8tion.jda.api.events.interaction.component.StringSelectInteractionEvent;
import net.dv8tion.jda.api.utils.MarkdownSanitizer;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The "pick a match" menu (spec section 3.4): when the bot isn't sure which YouTube video is a
 * queued Spotify song, it posts a select menu of the candidates in the request channel, and the
 * person who queued the song (or a DJ) picks one, or "Skip this song". A pick is saved to
 * {@link SpotifyMatchStore}, so the same song never asks again.
 *
 * <p>At most one menu is open per guild: opening another closes the first as replaced. Every
 * menu's answer completes exactly once, whatever ends it: a pick (the chosen track), "Skip this
 * song" (empty), or a failure with a readable sentence for the deadline passing, a close, being
 * replaced, a menu that couldn't be posted, or the bot shutting down. The menu message is edited
 * to say which, and loses its select menu. Each of those paths claims the menu first, and only
 * the one that wins acts.
 *
 * <p>Discord calls are queued, never awaited. Answers are completed outside any lock, since their
 * callbacks reach back into {@link SpotifyPlayback} (and through it the guild's queue).
 *
 * @author Arif Banai (arif-banai)
 */
public class SpotifyMatchPrompt implements SpotifyMatchMenu
{
    /**
     * Discord's limits: a select option's label or description, and options per menu (5 candidates
     * plus Skip fit).
     */
    static final int MAX_LABEL = 100;
    static final int MAX_CANDIDATES = 5;

    static final String SKIP_LABEL = "Skip this song";
    static final String ONLY_REQUESTER = "Only the person who queued this song, or a DJ, can pick.";
    /** The ephemeral reply to a selection on a menu that is no longer open. */
    public static final String EXPIRED = "This menu has expired.";
    static final String REPLACED = "A newer pick-a-match menu replaced this one.";
    static final String SHUTTING_DOWN = "The bot is shutting down.";

    private static final Logger LOGGER = LoggerFactory.getLogger(SpotifyMatchPrompt.class);

    private final Bot bot;
    private final SpotifyMatchStore store;
    /** Null until the first deadline, unless given; created lazily so building the service starts no thread. */
    private ScheduledExecutorService scheduler;
    private final boolean ownsScheduler;
    private final ConcurrentHashMap<Long, Menu> menus = new ConcurrentHashMap<>();
    /**
     * Menu ids, starting from a random point each run: the id rides in the component id, and a
     * menu left over from an earlier run (a crash, or a shutdown before its edit landed) must
     * never match one posted in this run. {@link #handleSelect} also checks the message itself.
     */
    private final AtomicLong nextId = new AtomicLong(ThreadLocalRandom.current().nextLong(1L << 20, 1L << 52));

    /** One posted menu. */
    private static final class Menu
    {
        final long id;
        final long guildId;
        final long channelId;
        final long requesterId;
        final SpotifySong song;
        final List<Candidate> candidates;
        final CompletableFuture<Optional<AudioTrack>> answer = new CompletableFuture<>();
        final AtomicBoolean settled = new AtomicBoolean();
        volatile ScheduledFuture<?> timer;
        /** Guarded by this: the posted message, and the text it should show once settled. */
        long messageId;
        String finalText;

        Menu(long id, long guildId, long channelId, long requesterId, SpotifySong song, List<Candidate> candidates)
        {
            this.id = id;
            this.guildId = guildId;
            this.channelId = channelId;
            this.requesterId = requesterId;
            this.song = song;
            this.candidates = candidates;
        }
    }

    /**
     * @param store where picks are saved
     */
    public SpotifyMatchPrompt(Bot bot, SpotifyMatchStore store)
    {
        this(bot, store, null, true);
    }

    /**
     * @param scheduler runs the menu deadlines (tests pass one they control); not shut down here
     */
    public SpotifyMatchPrompt(Bot bot, SpotifyMatchStore store, ScheduledExecutorService scheduler)
    {
        this(bot, store, scheduler, false);
    }

    private SpotifyMatchPrompt(Bot bot, SpotifyMatchStore store, @Nullable ScheduledExecutorService scheduler,
                               boolean ownsScheduler)
    {
        this.bot = bot;
        this.store = store;
        this.scheduler = scheduler;
        this.ownsScheduler = ownsScheduler;
    }

    /**
     * Posts the menu: "Not sure which YouTube video is <b>Song</b> by Artist. Pick one:", with up
     * to {@value #MAX_CANDIDATES} candidates (best first) and "Skip this song". Closes the guild's
     * open menu, if any, as replaced. Never blocks.
     */
    @Override
    public CompletableFuture<Optional<AudioTrack>> open(long guildId, long channelId, long requesterId, SpotifySong song,
                                                        List<Candidate> candidates, @Nullable Duration deadline)
    {
        List<Candidate> shown = List.copyOf(candidates.subList(0, Math.min(candidates.size(), MAX_CANDIDATES)));
        Menu menu = new Menu(nextId.incrementAndGet(), guildId, channelId, requesterId, song, shown);
        // Registered before anything is sent, so a close that comes while posting still finds it.
        Menu previous = menus.put(guildId, menu);
        if (previous != null)
            settleFailed(previous, closedText(previous.song, REPLACED), REPLACED);

        GuildMessageChannel channel = channel(guildId, channelId);
        if (channel == null)
        {
            settleNotPosted(menu);
            return menu.answer;
        }
        if (deadline != null && !scheduleDeadline(menu, deadline))
            return menu.answer;
        try
        {
            channel.sendMessage(questionText(song))
                    .setComponents(List.of(ActionRow.of(selectMenu(menu))))
                    .queue(message -> onSent(menu, message), error -> onSendFailed(menu, error));
        }
        catch (RuntimeException ex)
        {
            onSendFailed(menu, ex);
        }
        return menu.answer;
    }

    /**
     * Closes the guild's open menu, if any: its answer fails with {@code reason}, and the message
     * says it (prefixed with the song's title unless the reason already names it).
     */
    @Override
    public void close(long guildId, String reason)
    {
        Menu menu = menus.get(guildId);
        if (menu != null)
            settleFailed(menu, closedText(menu.song, reason), reason);
    }

    /**
     * Closes the menu whose answer is {@code answer}, if it is still the guild's open menu.
     */
    @Override
    public void close(long guildId, CompletableFuture<Optional<AudioTrack>> answer, String reason)
    {
        Menu menu = menus.get(guildId);
        if (menu != null && menu.answer == answer)
            settleFailed(menu, closedText(menu.song, reason), reason);
    }

    /**
     * @return whether the guild has a menu open
     */
    public boolean isOpen(long guildId)
    {
        return menus.containsKey(guildId);
    }

    /**
     * Handles a selection: only the requester or a DJ may pick. A candidate is saved and becomes
     * the answer; "Skip this song" answers empty. A selection on a menu that is no longer open is
     * told it expired.
     */
    public void handleSelect(StringSelectInteractionEvent event, SpotifyPickMenuId id)
    {
        if (!InteractionGuards.requireGuildAndMember(event))
            return;
        Guild guild = event.getGuild();
        Member member = event.getMember();
        Menu menu = menus.get(id.guildId());
        if (menu == null || menu.id != id.promptId() || guild.getIdLong() != id.guildId()
                || !isMessageOf(menu, event.getMessageIdLong()))
        {
            event.reply(EXPIRED).setEphemeral(true).queue(null, error -> { });
            return;
        }
        if (!YtDlpPrompt.canPress(bot, guild, member, menu.requesterId))
        {
            event.reply(ONLY_REQUESTER).setEphemeral(true).queue(null, error -> { });
            return;
        }

        String value = event.getValues().isEmpty() ? null : event.getValues().get(0);
        Optional<Integer> index = ComponentIdParsers.parseSpotifyPickOption(value);
        boolean skip = ComponentIdParsers.SPOTIFY_PICK_SKIP.equals(value);
        boolean valid = skip || index.filter(i -> i < menu.candidates.size()).isPresent();
        if (!valid || !claim(menu))
        {
            event.reply(EXPIRED).setEphemeral(true).queue(null, error -> { });
            return;
        }

        if (skip)
        {
            acknowledge(event, menu, "Skipped " + escaped(menu.song.title()) + ".");
            menu.answer.complete(Optional.empty());
            return;
        }
        AudioTrack chosen = menu.candidates.get(index.get()).track();
        // Acknowledge first: Discord wants an answer within 3 s, and saving writes a file.
        acknowledge(event, menu, "Playing " + escaped(title(chosen)) + " for " + escaped(menu.song.title()) + ".");
        save(menu.song, chosen);
        menu.answer.complete(Optional.of(chosen));
    }

    /**
     * Bot shutdown: closes every open menu (each answer fails) and stops the deadline timer.
     */
    public void shutdown()
    {
        for (Menu menu : List.copyOf(menus.values()))
            settleFailed(menu, closedText(menu.song, SHUTTING_DOWN), SHUTTING_DOWN);
        ScheduledExecutorService timer;
        synchronized (this)
        {
            timer = ownsScheduler ? scheduler : null;
        }
        if (timer != null)
            timer.shutdownNow();
    }

    // ---- message text ----

    /** @return "Not sure which YouTube video is **Song** by Artist. Pick one:" */
    static String questionText(SpotifySong song)
    {
        String artists = song.artistsJoined();
        return "Not sure which YouTube video is **" + escaped(song.title()) + "**"
                + (artists.isBlank() ? "" : " by " + escaped(artists)) + ". Pick one:";
    }

    /**
     * "**Song**: reason", or just "No one picked a match for Song, skipped.", which names the song
     * itself. The title is markdown-escaped either way.
     */
    static String closedText(SpotifySong song, String reason)
    {
        if (reason.equals(SpotifyPlayback.noPickMessage(song)))
            return "No one picked a match for " + escaped(song.title()) + ", skipped.";
        return "**" + escaped(song.title()) + "**: " + FormatUtil.filter(reason);
    }

    private static String cantPostMessage(SpotifySong song)
    {
        return "Couldn't post the pick-a-match menu for " + song.title() + ", skipping.";
    }

    private static StringSelectMenu selectMenu(Menu menu)
    {
        StringSelectMenu.Builder builder = StringSelectMenu.create(ComponentIdParsers.spotifyPickMenuId(menu.guildId, menu.id))
                .setPlaceholder("Pick the right video")
                .setMinValues(1)
                .setMaxValues(1);
        for (int i = 0; i < menu.candidates.size(); i++)
            builder.addOption(label(menu.candidates.get(i)), ComponentIdParsers.spotifyPickOptionValue(i),
                    description(menu.candidates.get(i)));
        builder.addOption(SKIP_LABEL, ComponentIdParsers.SPOTIFY_PICK_SKIP);
        return builder.build();
    }

    /**
     * The video's title, shortened to Discord's limit. What tells the uploads apart goes in
     * {@link #description}: Discord cuts a long label at the dropdown's width, so a channel or
     * length at its end would never show.
     */
    static String label(Candidate candidate)
    {
        AudioTrackInfo info = candidate.track().getInfo();
        return shortened(plain(info == null ? null : info.title, "Unknown title"));
    }

    /** "m:ss · tag · Channel", the tag only when the version differs, shortened to Discord's limit. */
    static String description(Candidate candidate)
    {
        AudioTrackInfo info = candidate.track().getInfo();
        String channel = plain(info == null ? null : info.author, "");
        String tag = candidate.versionTag() == null ? "" : candidate.versionTag().strip();
        String text = length(info == null ? 0L : info.length)
                + (tag.isEmpty() ? "" : " · " + tag)
                + (channel.isEmpty() ? "" : " · " + channel);
        return shortened(text);
    }

    private static String shortened(String text)
    {
        return text.length() <= MAX_LABEL ? text : cut(text, MAX_LABEL - 1).stripTrailing() + "…";
    }

    /** At most {@code max} UTF-16 units of {@code text}, never splitting a surrogate pair. */
    static String cut(String text, int max)
    {
        if (text.length() <= max)
            return text;
        int end = max;
        if (end > 0 && Character.isHighSurrogate(text.charAt(end - 1)))
            end--;
        return text.substring(0, end);
    }

    /** m:ss, or h:mm:ss for an hour or more. */
    static String length(long ms)
    {
        if (ms <= 0 || ms == Long.MAX_VALUE)
            return "?:??";
        long seconds = Math.round(ms / 1000.0);
        long hours = seconds / 3600;
        long minutes = (seconds % 3600) / 60;
        long secs = seconds % 60;
        return hours > 0
                ? String.format("%d:%02d:%02d", hours, minutes, secs)
                : String.format("%d:%02d", minutes, secs);
    }

    private static String plain(@Nullable String text, String fallback)
    {
        if (text == null || text.isBlank())
            return fallback;
        return text.strip().replaceAll("\\s+", " ");
    }

    private static String title(AudioTrack track)
    {
        AudioTrackInfo info = track.getInfo();
        return plain(info == null ? null : info.title, "this video");
    }

    private static String escaped(String text)
    {
        return MarkdownSanitizer.escape(FormatUtil.filter(text));
    }

    // ---- settling ----

    /** Claims the menu for one outcome; false if another outcome already won. */
    private boolean claim(Menu menu)
    {
        if (!menu.settled.compareAndSet(false, true))
            return false;
        menus.remove(menu.guildId, menu);
        ScheduledFuture<?> timer = menu.timer;
        if (timer != null)
            timer.cancel(false);
        return true;
    }

    /**
     * Fails the menu's answer with {@code message} if nothing else answered it yet, editing its
     * message to {@code text} (now, or when the message arrives); {@code null} leaves it as is.
     */
    private void settleFailed(Menu menu, @Nullable String text, String message)
    {
        if (!claim(menu))
            return;
        if (text != null)
            showFinal(menu, text);
        menu.answer.completeExceptionally(new FriendlyException(message, Severity.COMMON, null));
    }

    /** Edits the select interaction's own message (acknowledging it) and records the final text. */
    private void acknowledge(StringSelectInteractionEvent event, Menu menu, String text)
    {
        synchronized (menu)
        {
            menu.finalText = text;
        }
        try
        {
            event.editMessage(text).setComponents(List.of()).queue(null,
                    error -> LOGGER.debug("Spotify: couldn't update the pick-a-match menu: {}", error.toString()));
        }
        catch (RuntimeException ex)
        {
            LOGGER.debug("Spotify: couldn't update the pick-a-match menu: {}", ex.toString());
        }
    }

    private void showFinal(Menu menu, String text)
    {
        long messageId;
        synchronized (menu)
        {
            menu.finalText = text;
            messageId = menu.messageId;
        }
        if (messageId != 0L)
            edit(menu, messageId, text); // otherwise onSent edits it once it arrives
    }

    private void onSent(Menu menu, Message message)
    {
        String text;
        synchronized (menu)
        {
            menu.messageId = message.getIdLong();
            text = menu.finalText;
        }
        if (text == null)
            return;
        // Closed while posting: don't leave a live menu behind.
        try
        {
            message.editMessage(text).setComponents(List.of()).queue(null, error -> { });
        }
        catch (RuntimeException ex)
        {
            LOGGER.debug("Spotify: couldn't update the pick-a-match menu: {}", ex.toString());
        }
    }

    private void onSendFailed(Menu menu, Throwable error)
    {
        LOGGER.warn("Spotify: couldn't post the pick-a-match menu for {}: {}", menu.song.id(), error.toString());
        settleNotPosted(menu);
    }

    /** Nobody saw this menu: fails it with {@link SpotifyMatchMenu.NotPostedException}, so the caller can ask again. */
    private void settleNotPosted(Menu menu)
    {
        if (!claim(menu))
            return;
        menu.answer.completeExceptionally(new NotPostedException(cantPostMessage(menu.song)));
    }

    /** Whether {@code messageId} is the menu's posted message (never while it isn't known yet). */
    private static boolean isMessageOf(Menu menu, long messageId)
    {
        synchronized (menu)
        {
            return menu.messageId != 0L && menu.messageId == messageId;
        }
    }

    private boolean scheduleDeadline(Menu menu, Duration deadline)
    {
        try
        {
            String noPick = SpotifyPlayback.noPickMessage(menu.song);
            menu.timer = timer().schedule(() -> settleFailed(menu, closedText(menu.song, noPick), noPick),
                    deadline.toMillis(), TimeUnit.MILLISECONDS);
            if (menu.settled.get())
                menu.timer.cancel(false); // settled while scheduling
            return true;
        }
        catch (RuntimeException ex)
        {
            // Shut down: nobody could ever answer in time, so don't make the queue wait.
            settleFailed(menu, null, SpotifyPlayback.noPickMessage(menu.song));
            return false;
        }
    }

    private synchronized ScheduledExecutorService timer()
    {
        if (scheduler == null)
        {
            scheduler = Executors.newSingleThreadScheduledExecutor(runnable ->
            {
                Thread thread = new Thread(runnable, "spotify-pick-menu-timer");
                thread.setDaemon(true);
                return thread;
            });
        }
        return scheduler;
    }

    private void save(SpotifySong song, AudioTrack chosen)
    {
        try
        {
            store.save(song.id(), chosen.getIdentifier());
        }
        catch (RuntimeException ex)
        {
            // Still played for this run (SpotifyPlayback remembers it); just not saved to the file.
            LOGGER.warn("Spotify: couldn't save the pick for {}: {}", song.id(), ex.getMessage());
        }
    }

    // ---- Discord ----

    private @Nullable GuildMessageChannel channel(long guildId, long channelId)
    {
        try
        {
            JDA jda = bot.getJDA();
            Guild guild = jda == null ? null : jda.getGuildById(guildId);
            return guild == null ? null : guild.getChannelById(GuildMessageChannel.class, channelId);
        }
        catch (RuntimeException ex)
        {
            LOGGER.debug("Spotify: request channel {} can't be reached: {}", channelId, ex.toString());
            return null;
        }
    }

    /** Edits a posted menu message and removes its select menu. Does nothing if it can't be reached. */
    private void edit(Menu menu, long messageId, String text)
    {
        GuildMessageChannel channel = channel(menu.guildId, menu.channelId);
        if (channel == null)
            return;
        try
        {
            channel.editMessageById(messageId, text).setComponents(List.of()).queue(null,
                    error -> LOGGER.debug("Spotify: couldn't update the pick-a-match menu: {}", error.toString()));
        }
        catch (RuntimeException ex)
        {
            LOGGER.debug("Spotify: couldn't update the pick-a-match menu: {}", ex.toString());
        }
    }
}
