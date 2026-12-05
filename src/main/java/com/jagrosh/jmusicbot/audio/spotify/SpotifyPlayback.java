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
import com.jagrosh.jmusicbot.audio.RequestMetadata;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyMatchResolver.Confident;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyMatchResolver.Resolution;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyMatchResolver.Unsure;
import com.jagrosh.jmusicbot.utils.FormatUtil;
import com.sedmelluq.discord.lavaplayer.tools.FriendlyException;
import com.sedmelluq.discord.lavaplayer.tools.FriendlyException.Severity;
import com.sedmelluq.discord.lavaplayer.track.AudioTrack;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.channel.middleman.GuildMessageChannel;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * Picks the YouTube video for each queued Spotify song in one guild (spec section 3).
 *
 * <ul>
 *   <li><b>One song ahead</b> ({@link #prefetch}): when a song starts or the queue changes, the
 *       next queued song is searched in the background. Only that one song is searched, so pasting
 *       a playlist searches at most its first song, and a search for a song that stops being next
 *       is dropped (its menu closed).</li>
 *   <li><b>At its turn</b> ({@link #readyPick}, {@link #pickNow}): a song picked earlier in this run
 *       (ahead of time, by a person, or for an earlier play) is reused without searching. Otherwise
 *       the search runs now, bounded by {@link #SEARCH_TIMEOUT}.</li>
 *   <li><b>Can't play it:</b> the pick fails with a readable sentence, which is also posted in the
 *       request channel ("Couldn't find <i>Song</i> by <i>Artist</i> on YouTube, skipping."). Picks
 *       that are dropped or cancelled (skip, stop) fail quietly and post nothing.</li>
 * </ul>
 *
 * <p>Every track handed out is a fresh {@code makeClone()} of the picked YouTube track whose user
 * data is the queued song's {@link RequestMetadata} plus its {@link SpotifyOrigin}, so it plays
 * (and repeats) as an ordinary YouTube track while the bot shows the Spotify song.
 *
 * <p>The "pick a match" menu is reached through {@link SpotifyMatchMenu}. Without one (or with
 * {@code askWhenUnsure} off, or no request channel), an unsure match is skipped like a missing one.
 * "Skip this song" on a menu asked one song ahead hands the still-queued song to the
 * {@linkplain #setOnSkipChosen skip handler}, which removes it from the queue.
 *
 * <p>Thread safety: called from JDA threads, lavaplayer's event thread and the resolver's threads.
 * State is guarded by this object's monitor, and nothing calls out (menu, notifier, futures) while
 * holding it. Nothing here touches the audio player: the caller swaps the track in.
 *
 * @author Arif Banai (arif-banai)
 */
public class SpotifyPlayback
{
    /** How long a song's turn waits for its YouTube search before skipping it. */
    public static final Duration SEARCH_TIMEOUT = Duration.ofSeconds(30);
    /**
     * How long people have to answer a menu: one opened at the song's turn gets this from then;
     * one opened ahead gets at least this from when it was posted.
     */
    public static final Duration MENU_DEADLINE = Duration.ofSeconds(60);
    /** Songs whose pick is remembered for this run (repeat, re-queue), least recently used dropped first. */
    static final int MAX_REMEMBERED_PICKS = 2000;
    /** Turns replaced by another song's turn, kept until their placeholder's end settles them. */
    static final int MAX_ABANDONED_TURNS = 8;

    static final String STOPPED = "Stopped.";
    static final String NOT_NEXT = "This song isn't next any more.";
    static final String SKIPPED = "Skipped.";

    private static final Logger LOGGER = LoggerFactory.getLogger(SpotifyPlayback.class);

    private final long guildId;
    private final SpotifyMatchResolver resolver;
    @Nullable
    private final SpotifyMatchMenu prompts;
    private final SpotifyNotifier notifier;
    private final boolean askWhenUnsure;
    private final Duration searchTimeout;
    private final LongSupplier clockMs;
    private final MenuTimer menuTimer;

    /** Spotify song id to the YouTube track picked for it (never played itself; cloned per use). */
    private final Map<String, AudioTrack> picks = new LinkedHashMap<>(16, 0.75f, true)
    {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, AudioTrack> eldest)
        {
            return size() > MAX_REMEMBERED_PICKS;
        }
    };
    /** The search for the queue head, started one song ahead. Guarded by this. */
    private Lookup ahead;
    /** The song whose turn it is, while its pick is pending. Guarded by this. */
    private Turn turn;
    /**
     * Turns replaced by a newer turn ("play now" over a waiting song). Their placeholder is being
     * replaced, so their pick is only abandoned at first (see {@link #pickNow}); the placeholder's
     * own end ({@link #drop}) then cancels it, so its waiting {@code process} never blocks forever.
     * Guarded by this.
     */
    private final List<Turn> abandoned = new ArrayList<>();
    /** Removes a song from the queue when "Skip this song" is picked one song ahead. */
    private volatile Consumer<SpotifyAudioTrack> onSkipChosen = track -> { };

    /** One song's search, and the menu opened for it if any. Fields guarded by the outer monitor. */
    private static final class Lookup
    {
        final SpotifyAudioTrack track;
        final CompletableFuture<Resolution> resolution;
        /** Set (before the menu is posted) when a menu is opened for this song. */
        CompletableFuture<Optional<AudioTrack>> menu;
        /** The posted menu's own answer, once {@code open} returned: closes exactly that menu. */
        CompletableFuture<Optional<AudioTrack>> posted;
        /** When {@link #posted}'s menu was posted (Unix ms); 0 until {@code open} returned. */
        long postedAtMs;
        boolean dropped;
        String dropReason;

        Lookup(SpotifyAudioTrack track, CompletableFuture<Resolution> resolution)
        {
            this.track = track;
            this.resolution = resolution;
        }
    }

    /**
     * A song whose turn has come, waiting for its pick. {@code dropped} (guarded by the outer
     * monitor) is set once the turn is dropped or settled, so later outcomes do nothing.
     */
    private static final class Turn
    {
        final SpotifyAudioTrack track;
        final Lookup lookup;
        final CompletableFuture<AudioTrack> result;
        boolean dropped;
        /** Whether a menu was opened at this turn (so one that can't be posted isn't asked again). */
        boolean askedAtTurn;

        Turn(SpotifyAudioTrack track, Lookup lookup, CompletableFuture<AudioTrack> result)
        {
            this.track = track;
            this.lookup = lookup;
            this.result = result;
        }
    }

    /**
     * @param prompts the pick-a-match menu, or {@code null} for none (unsure matches are skipped)
     * @param askWhenUnsure {@code playback.spotify.askWhenUnsure}
     */
    public SpotifyPlayback(long guildId, SpotifyMatchResolver resolver, @Nullable SpotifyMatchMenu prompts,
                           SpotifyNotifier notifier, boolean askWhenUnsure)
    {
        this(guildId, resolver, prompts, notifier, askWhenUnsure, SEARCH_TIMEOUT);
    }

    /**
     * @param searchTimeout how long a song's turn waits for its search (tests use a short one)
     */
    public SpotifyPlayback(long guildId, SpotifyMatchResolver resolver, @Nullable SpotifyMatchMenu prompts,
                           SpotifyNotifier notifier, boolean askWhenUnsure, Duration searchTimeout)
    {
        this(guildId, resolver, prompts, notifier, askWhenUnsure, searchTimeout, System::currentTimeMillis,
                (delay, task) -> CompletableFuture.delayedExecutor(delay.toMillis(), TimeUnit.MILLISECONDS).execute(task));
    }

    /**
     * @param clockMs the current time in Unix milliseconds, for how long a menu has been open
     * @param menuTimer runs a menu's end-of-window check later; tests run it by hand
     */
    public SpotifyPlayback(long guildId, SpotifyMatchResolver resolver, @Nullable SpotifyMatchMenu prompts,
                           SpotifyNotifier notifier, boolean askWhenUnsure, Duration searchTimeout,
                           LongSupplier clockMs, MenuTimer menuTimer)
    {
        this.guildId = guildId;
        this.resolver = resolver;
        this.prompts = prompts;
        this.notifier = notifier;
        this.askWhenUnsure = askWhenUnsure;
        this.searchTimeout = searchTimeout;
        this.clockMs = clockMs;
        this.menuTimer = menuTimer;
    }

    /**
     * Runs a task once a delay has passed, off the caller's thread.
     */
    @FunctionalInterface
    public interface MenuTimer
    {
        void runAfter(Duration delay, Runnable task);
    }

    /**
     * @return the guild's playback, or {@code null} when Spotify is off (the bot has no service)
     */
    public static @Nullable SpotifyPlayback create(Bot bot, long guildId)
    {
        SpotifyService spotify = bot.getSpotify();
        if (spotify == null)
            return null;
        return new SpotifyPlayback(guildId, spotify.resolver(), spotify.prompts(), channelNotifier(bot, guildId),
                bot.getConfig().isSpotifyAskWhenUnsure());
    }

    /** Posts in the request channel through JDA, as a warning line. */
    static SpotifyNotifier channelNotifier(Bot bot, long guildId)
    {
        return (channelId, text) ->
        {
            try
            {
                JDA jda = bot.getJDA();
                Guild guild = jda == null ? null : jda.getGuildById(guildId);
                GuildMessageChannel channel = guild == null ? null
                        : guild.getChannelById(GuildMessageChannel.class, channelId);
                if (channel == null)
                {
                    LOGGER.debug("Spotify: request channel {} is gone, not posting: {}", channelId, text);
                    return;
                }
                String warning = bot.getConfig().getWarning();
                channel.sendMessage(FormatUtil.filter((warning == null ? "" : warning + " ") + text))
                        .queue(null, error -> LOGGER.debug("Spotify: couldn't post in channel {}: {}", channelId, error.toString()));
            }
            catch (RuntimeException ex)
            {
                LOGGER.debug("Spotify: couldn't post in channel {}: {}", channelId, ex.toString());
            }
        };
    }

    /**
     * Sets what happens to a queued song when "Skip this song" is picked on its menu before its
     * turn: the guild's player removes it from the queue (if it is still there; at its turn the
     * song is skipped anyway). Called outside this object's monitor, on the thread that answered.
     */
    public void setOnSkipChosen(Consumer<SpotifyAudioTrack> handler)
    {
        this.onSkipChosen = handler == null ? track -> { } : handler;
    }

    /**
     * A pick already made in this run for this song (ahead of time, by a person, or for an
     * earlier play), as a fresh clone carrying the song.
     *
     * @return the YouTube track to play, or empty if the song hasn't been picked yet
     */
    public Optional<AudioTrack> readyPick(SpotifyAudioTrack track)
    {
        AudioTrack template;
        synchronized (this)
        {
            template = picks.get(track.song().id());
        }
        return template == null ? Optional.empty() : Optional.of(cloneFor(track, template));
    }

    /**
     * Picks the YouTube track now that the song's turn has come. Never blocks.
     *
     * @param previousSongWasPlaying whether another song played before this one (so a menu
     *                               opened ahead of time had its chance). If so, an unanswered
     *                               menu is skipped now once it has been open
     *                               {@link #MENU_DEADLINE}, and otherwise kept open until then,
     *                               counted from its posting; if not, it gets
     *                               {@link #MENU_DEADLINE} from now
     * @return completes with the track to play (a fresh clone carrying the song), or fails with a
     *         readable sentence; cancelled if the pick is dropped
     */
    public CompletableFuture<AudioTrack> pickNow(SpotifyAudioTrack track, boolean previousSongWasPlaying)
    {
        CompletableFuture<AudioTrack> result = new CompletableFuture<>();
        AudioTrack template;
        Turn mine = null;
        Turn replaced;
        Turn evicted = null;
        Lookup stale = null;
        boolean menuWasOpen = false;
        synchronized (this)
        {
            replaced = turn;
            turn = null;
            if (replaced != null)
            {
                markDropped(replaced, SKIPPED);
                abandoned.add(replaced);
                if (abandoned.size() > MAX_ABANDONED_TURNS)
                    evicted = abandoned.remove(0); // its placeholder ended long ago
            }
            template = picks.get(track.song().id());
            if (template == null)
            {
                Lookup lookup;
                // A failed search ahead of time is searched again now, rather than skipping the song.
                if (ahead != null && sameSong(ahead.track, track) && !ahead.resolution.isCompletedExceptionally())
                {
                    lookup = ahead;
                }
                else
                {
                    stale = ahead;
                    if (stale != null)
                        markDropped(stale, NOT_NEXT);
                    lookup = startLookup(track);
                }
                ahead = null;
                menuWasOpen = lookup.menu != null;
                turn = mine = new Turn(track, lookup, result);
            }
        }
        // A turn replaced by a "play now": its placeholder is about to be replaced (REPLACED end,
        // interrupted), so its pick is only abandoned, not cancelled: a cancelled pick would fail
        // the placeholder, and that failure's end could pull the queue before the replace lands.
        // That REPLACED end reaches drop(), which cancels it then.
        if (replaced != null)
            closeMenu(replaced.lookup);
        if (evicted != null)
            evicted.result.cancel(false);
        if (stale != null)
            closeMenu(stale);
        if (template != null)
        {
            result.complete(cloneFor(track, template));
            return result;
        }

        Turn current = mine;
        boolean wasOpen = menuWasOpen;
        bounded(current.lookup.resolution, tooSlowMessage(track.song()))
                .whenComplete((resolution, error) -> onTurnResolved(current, resolution, error, wasOpen,
                        previousSongWasPlaying));
        return result;
    }

    /**
     * One song ahead: starts the search for the queue head if it is a Spotify song not picked
     * yet, and drops the pending search (closing its menu) for a song that is no longer next.
     *
     * @param next the queue head, or {@code null} if the queue is empty
     */
    public void prefetch(@Nullable AudioTrack next)
    {
        SpotifyAudioTrack song = next instanceof SpotifyAudioTrack spotifyTrack ? spotifyTrack : null;
        Lookup stale = null;
        Lookup started = null;
        synchronized (this)
        {
            if (ahead != null && (song == null || !sameSong(ahead.track, song)))
            {
                stale = ahead;
                markDropped(stale, NOT_NEXT);
                ahead = null;
            }
            // Nothing new while a song waits for its own pick: its menu is the guild's one menu.
            if (song != null && ahead == null && !picks.containsKey(song.song().id()) && turn == null)
            {
                ahead = started = startLookup(song);
            }
        }
        if (stale != null)
            closeMenu(stale);
        if (started != null)
        {
            Lookup lookup = started;
            lookup.resolution.whenComplete((resolution, error) -> onAheadResolved(lookup, resolution, error));
        }
    }

    /**
     * The song's turn ended without its pick being used (skipped, stopped, replaced): drops the
     * pending pick quietly, closing its menu. A pick abandoned when another song's turn replaced
     * this one is cancelled here too. Does nothing for any other track.
     */
    public void drop(SpotifyAudioTrack track)
    {
        Turn dropped = null;
        List<Turn> replaced = new ArrayList<>();
        synchronized (this)
        {
            if (turn != null && turn.track == track)
            {
                dropped = turn;
                turn = null;
                markDropped(dropped, SKIPPED);
            }
            abandoned.removeIf(old ->
            {
                boolean mine = old.track == track;
                if (mine)
                    replaced.add(old);
                return mine;
            });
        }
        if (dropped != null)
            settleDropped(dropped);
        for (Turn old : replaced)
            old.result.cancel(false); // its placeholder has ended: nothing can wait on it any more
    }

    /**
     * Stop, leave or clear: drops every pending pick quietly and closes any open menu.
     */
    public void cancelAll()
    {
        Turn dropped;
        Lookup stale;
        List<Turn> replaced;
        synchronized (this)
        {
            dropped = turn;
            stale = ahead;
            turn = null;
            ahead = null;
            if (dropped != null)
                markDropped(dropped, STOPPED);
            if (stale != null)
                markDropped(stale, STOPPED);
            replaced = new ArrayList<>(abandoned);
            abandoned.clear();
        }
        if (dropped != null)
            settleDropped(dropped);
        if (stale != null)
            closeMenu(stale);
        for (Turn old : replaced)
            old.result.cancel(false);
    }

    /** @return "Couldn't find <title> by <artists> on YouTube, skipping." */
    public static String notFoundMessage(SpotifySong song)
    {
        String artists = song.artistsJoined();
        return artists.isBlank()
                ? "Couldn't find " + song.title() + " on YouTube, skipping."
                : "Couldn't find " + song.title() + " by " + artists + " on YouTube, skipping.";
    }

    /** @return "No one picked a match for <title>, skipped." */
    public static String noPickMessage(SpotifySong song)
    {
        return "No one picked a match for " + song.title() + ", skipped.";
    }

    /** @return "Searching YouTube for <title> took too long, skipping." */
    public static String tooSlowMessage(SpotifySong song)
    {
        return "Searching YouTube for " + song.title() + " took too long, skipping.";
    }

    // ---- internals ----

    /** Starts the search. Caller holds the monitor; the resolver only queues work on its own threads. */
    private Lookup startLookup(SpotifyAudioTrack track)
    {
        CompletableFuture<Resolution> search;
        try
        {
            search = resolver.resolve(track.song());
        }
        catch (RuntimeException ex)
        {
            search = CompletableFuture.failedFuture(ex);
        }
        SpotifySong song = track.song();
        // Remember a confident pick as soon as it is known, so readyPick sees it at the song's turn.
        return new Lookup(track, search.thenApply(resolution ->
        {
            if (resolution instanceof Confident confident)
                remember(song, confident.track());
            return resolution;
        }));
    }

    private void onAheadResolved(Lookup lookup, Resolution resolution, Throwable error)
    {
        if (error != null || !(resolution instanceof Unsure unsure) || !asking(lookup.track))
            return; // NotFound and failures are reported at the song's turn, if it still comes
        boolean reserved;
        synchronized (this)
        {
            reserved = ahead == lookup && !lookup.dropped && lookup.menu == null;
            if (reserved)
                lookup.menu = new CompletableFuture<>();
        }
        if (reserved)
            postMenu(lookup, unsure, null);
    }

    private void onTurnResolved(Turn current, Resolution resolution, Throwable error, boolean menuWasOpen,
                                boolean previousSongWasPlaying)
    {
        SpotifySong song = current.track.song();
        if (error != null)
        {
            fail(current, readable(error, notFoundMessage(song)), true);
        }
        else if (resolution instanceof Confident confident)
        {
            succeed(current, confident.track());
        }
        else if (resolution instanceof Unsure unsure && asking(current.track))
        {
            askAtTurn(current, unsure, menuWasOpen, previousSongWasPlaying);
        }
        else
        {
            fail(current, notFoundMessage(song), true);
        }
    }

    private void askAtTurn(Turn current, Unsure unsure, boolean menuWasOpen, boolean previousSongWasPlaying)
    {
        SpotifySong song = current.track.song();
        CompletableFuture<Optional<AudioTrack>> menu;
        boolean reserved = false;
        synchronized (this)
        {
            if (current.dropped)
                return;
            menu = current.lookup.menu;
            if (!menuWasOpen && menu == null)
            {
                menu = current.lookup.menu = new CompletableFuture<>();
                current.askedAtTurn = true;
                reserved = true;
            }
        }
        if (reserved)
        {
            // Not asked ahead of time (e.g. nothing was playing): ask now, with a deadline.
            postMenu(current.lookup, unsure, MENU_DEADLINE);
        }
        else if (!menu.isDone())
        {
            // Open, but no song played meanwhile: give people the turn's deadline to answer.
            Duration left = MENU_DEADLINE;
            if (previousSongWasPlaying)
            {
                // Asked while the previous song played, and nobody answered by this song's turn.
                // Every menu gets its full window from posting: one posted just before the turn
                // (a song added while the last one ended) stays open for the rest of it.
                left = MENU_DEADLINE.minusMillis(openForMs(current.lookup));
                if (left.isZero() || left.isNegative())
                {
                    // Fail first: it marks the lookup dropped, so a menu still being posted is
                    // closed by postMenu once posted.
                    fail(current, noPickMessage(song), false);
                    closeMenu(current.lookup, noPickMessage(song));
                    return;
                }
            }
            CompletableFuture<Optional<AudioTrack>> open = menu;
            menuTimer.runAfter(left, () ->
            {
                if (isPending(current) && !open.isDone())
                {
                    fail(current, noPickMessage(song), false);
                    closeMenu(current.lookup, noPickMessage(song));
                }
            });
        }
        menu.whenComplete((choice, error) -> onAnswered(current, unsure, choice, error));
    }

    /**
     * @return how long the lookup's menu has been posted, or 0 while it is still being posted
     */
    private long openForMs(Lookup lookup)
    {
        long postedAt;
        synchronized (this)
        {
            postedAt = lookup.postedAtMs;
        }
        return postedAt == 0 ? 0 : Math.max(0, clockMs.getAsLong() - postedAt);
    }

    private void onAnswered(Turn current, Unsure unsure, Optional<AudioTrack> choice, Throwable error)
    {
        SpotifySong song = current.track.song();
        if (error != null && unwrap(error) instanceof SpotifyMatchMenu.NotPostedException)
        {
            // Nobody saw a menu. One asked ahead is asked again now, with the turn's deadline;
            // one asked at the turn skips the song, saying why (nothing else will).
            CompletableFuture<Optional<AudioTrack>> again = null;
            synchronized (this)
            {
                if (current.dropped)
                    return;
                if (!current.askedAtTurn)
                {
                    current.askedAtTurn = true;
                    again = current.lookup.menu = new CompletableFuture<>();
                    current.lookup.posted = null;
                }
            }
            if (again == null)
            {
                fail(current, readable(error, noPickMessage(song)), true);
                return;
            }
            postMenu(current.lookup, unsure, MENU_DEADLINE);
            again.whenComplete((next, nextError) -> onAnswered(current, unsure, next, nextError));
            return;
        }
        if (error != null)
            fail(current, readable(error, noPickMessage(song)), false); // the menu says why
        else if (choice != null && choice.isPresent())
            succeed(current, choice.get());
        else
            fail(current, "Skipped " + song.title() + ".", false); // "Skip this song" was picked
    }

    /**
     * Posts the menu reserved in {@code lookup.menu} and pipes its answer there. A chosen track
     * is remembered for the song. If the song was dropped while posting, the menu is closed.
     */
    private void postMenu(Lookup lookup, Unsure unsure, @Nullable Duration deadline)
    {
        CompletableFuture<Optional<AudioTrack>> reserved;
        String droppedBefore = null;
        synchronized (this)
        {
            reserved = lookup.menu;
            if (lookup.dropped)
                droppedBefore = lookup.dropReason == null ? STOPPED : lookup.dropReason;
        }
        if (droppedBefore != null)
        {
            // Dropped while the menu was being reserved: don't post it at all.
            reserved.completeExceptionally(new FriendlyException(droppedBefore, Severity.COMMON, null));
            return;
        }
        SpotifySong song = lookup.track.song();
        RequestMetadata rm = metadataOf(lookup.track);
        CompletableFuture<Optional<AudioTrack>> answer;
        long postingAt = clockMs.getAsLong();
        try
        {
            answer = prompts.open(guildId, rm.channelId, rm.getOwner(), song, unsure.candidates(), deadline);
        }
        catch (RuntimeException ex)
        {
            answer = CompletableFuture.failedFuture(ex);
        }
        answer.whenComplete((choice, error) ->
        {
            if (error != null)
            {
                reserved.completeExceptionally(unwrap(error));
                return;
            }
            if (choice != null && choice.isPresent())
            {
                remember(song, choice.get());
                reserved.complete(choice);
                return;
            }
            reserved.complete(Optional.empty());
            // "Skip this song": at its turn the turn fails quietly (onAnswered); one song ahead the
            // song is still queued, so it is removed. The handler ignores a song no longer queued.
            try
            {
                onSkipChosen.accept(lookup.track);
            }
            catch (RuntimeException ex)
            {
                LOGGER.debug("Spotify: couldn't remove the skipped song {}: {}", song.id(), ex.toString());
            }
        });
        boolean droppedMeanwhile;
        synchronized (this)
        {
            if (lookup.menu == reserved)
            {
                lookup.posted = answer;
                lookup.postedAtMs = postingAt;
            }
            droppedMeanwhile = lookup.dropped;
        }
        if (droppedMeanwhile)
            closeMenu(lookup);
    }

    private void succeed(Turn current, AudioTrack template)
    {
        remember(current.track.song(), template);
        synchronized (this)
        {
            if (current.dropped)
                return;
            if (turn == current)
                turn = null;
            current.dropped = true; // settled
            current.lookup.dropped = true; // a menu posted from now on is closed by postMenu
        }
        current.result.complete(cloneFor(current.track, template));
    }

    private void fail(Turn current, String message, boolean post)
    {
        synchronized (this)
        {
            if (current.dropped)
                return;
            if (turn == current)
                turn = null;
            current.dropped = true; // settled: a second outcome (e.g. a deadline timer) does nothing
            // A menu reserved for this song but posted only after this (the turn came while it was
            // being posted) is closed by postMenu with this sentence, instead of staying open.
            markDropped(current.lookup, message);
        }
        LOGGER.debug("Spotify: skipping {} in guild {}: {}", current.track.song().id(), guildId, message);
        if (post)
            post(current.track, message);
        current.result.completeExceptionally(new FriendlyException(message, Severity.COMMON, null));
    }

    private synchronized boolean isPending(Turn current)
    {
        return !current.dropped;
    }

    private void markDropped(Turn dropped, String reason)
    {
        dropped.dropped = true;
        markDropped(dropped.lookup, reason);
    }

    private void markDropped(Lookup lookup, String reason)
    {
        lookup.dropped = true;
        lookup.dropReason = reason;
    }

    /** Outside the monitor: closes the dropped turn's menu and cancels its pick (quietly). */
    private void settleDropped(Turn dropped)
    {
        closeMenu(dropped.lookup);
        dropped.result.cancel(false);
    }

    private void closeMenu(Lookup lookup)
    {
        String reason;
        synchronized (this)
        {
            reason = lookup.dropReason;
        }
        closeMenu(lookup, reason == null ? STOPPED : reason);
    }

    /**
     * Closes the lookup's menu if it has one that is posted and still unanswered, by its own
     * answer, so a newer menu in the guild is never closed instead. A menu not posted yet is
     * closed by {@link #postMenu} once posted: every caller marks the lookup dropped first.
     */
    private void closeMenu(Lookup lookup, String reason)
    {
        CompletableFuture<Optional<AudioTrack>> menu;
        CompletableFuture<Optional<AudioTrack>> posted;
        synchronized (this)
        {
            menu = lookup.menu;
            posted = lookup.posted;
        }
        if (prompts == null || menu == null || menu.isDone() || posted == null)
            return;
        try
        {
            prompts.close(guildId, posted, reason);
        }
        catch (RuntimeException ex)
        {
            LOGGER.debug("Spotify: couldn't close the pick-a-match menu: {}", ex.toString());
        }
    }

    private void remember(SpotifySong song, AudioTrack template)
    {
        synchronized (this)
        {
            picks.put(song.id(), template);
        }
    }

    private boolean asking(SpotifyAudioTrack track)
    {
        return prompts != null && askWhenUnsure && metadataOf(track).channelId != 0L;
    }

    private void post(SpotifyAudioTrack track, String message)
    {
        long channelId = metadataOf(track).channelId;
        if (channelId == 0L)
            return;
        try
        {
            notifier.post(channelId, message);
        }
        catch (RuntimeException ex)
        {
            LOGGER.debug("Spotify: couldn't post in channel {}: {}", channelId, ex.toString());
        }
    }

    /** {@code source}, or a readable failure if it hasn't answered within the search bound. */
    private CompletableFuture<Resolution> bounded(CompletableFuture<Resolution> source, String message)
    {
        CompletableFuture<Resolution> bounded = new CompletableFuture<>();
        source.whenComplete((resolution, error) ->
        {
            if (error != null)
                bounded.completeExceptionally(unwrap(error));
            else
                bounded.complete(resolution);
        });
        if (!bounded.isDone())
        {
            CompletableFuture.delayedExecutor(searchTimeout.toMillis(), TimeUnit.MILLISECONDS).execute(() ->
                    bounded.completeExceptionally(new FriendlyException(message, Severity.COMMON, null)));
        }
        return bounded;
    }

    private static AudioTrack cloneFor(SpotifyAudioTrack track, AudioTrack template)
    {
        AudioTrack clone = template.makeClone();
        clone.setUserData(metadataOf(track).withSpotify(SpotifyOrigin.of(track.song())));
        return clone;
    }

    private static RequestMetadata metadataOf(SpotifyAudioTrack track)
    {
        RequestMetadata rm = track.getUserData(RequestMetadata.class);
        return rm == null ? RequestMetadata.EMPTY : rm;
    }

    private static boolean sameSong(SpotifyAudioTrack a, SpotifyAudioTrack b)
    {
        return a == b || a.song().id().equals(b.song().id());
    }

    private static Throwable unwrap(Throwable error)
    {
        Throwable current = error;
        while ((current instanceof CompletionException || current instanceof ExecutionException)
                && current.getCause() != null)
            current = current.getCause();
        return current;
    }

    private static String readable(Throwable error, String fallback)
    {
        String message = unwrap(error).getMessage();
        return message == null || message.isBlank() ? fallback : message;
    }
}
