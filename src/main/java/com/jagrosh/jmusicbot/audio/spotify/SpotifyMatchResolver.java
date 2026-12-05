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

import com.jagrosh.jmusicbot.ytdlp.SongMatcher;
import com.sedmelluq.discord.lavaplayer.player.AudioLoadResultHandler;
import com.sedmelluq.discord.lavaplayer.player.AudioPlayerManager;
import com.sedmelluq.discord.lavaplayer.tools.FriendlyException;
import com.sedmelluq.discord.lavaplayer.track.AudioPlaylist;
import com.sedmelluq.discord.lavaplayer.track.AudioTrack;
import com.sedmelluq.discord.lavaplayer.track.AudioTrackInfo;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Finds the YouTube video for a Spotify song, just before it plays: a saved pick if someone made
 * one, otherwise a YouTube search scored with {@link SongMatcher}. The outcome is a confident pick,
 * a short list of candidates for a person to choose from, or nothing found.
 *
 * <p>Searches go through the bot's player manager ({@code ytsearch:}), so the YouTube source's
 * own client and login setup apply. They run on this resolver's own two daemon threads, never on
 * a JDA or lavaplayer event thread.
 *
 * <p>Decision rules ({@link #decide}):
 * <ul>
 *   <li>A result is considered only when its length is within {@link SongMatcher#toleranceMs}
 *       of the song's (a {@value #DURATION_FLOOR_MS} ms floor, widened to 10% of the shorter).</li>
 *   <li>It <em>passes</em> when it names no version the song doesn't ("live", "sped up",
 *       "nightcore", "cover", "karaoke", ...) and scores at least {@link #CONFIDENT_MIN_SCORE}
 *       against the song's title and first artist.</li>
 *   <li>Passing results within {@link #CONFIDENT_LEAD} of the best one are the contenders. Several
 *       uploads of the same song usually all score near 1.0, so the contenders are told apart by
 *       their upload: a "- Topic" channel, then the artist's own channel, then "Official Audio",
 *       then anything that isn't a music video. A single best contender is a confident pick, and
 *       so is a group of best-kind contenders that all read as the same song (same title words,
 *       versions and score): the one closest in length, then the first found. A pick that is
 *       neither a Topic upload nor the artist's channel must also be within
 *       {@value #FAN_UPLOAD_LENGTH_MS} ms of the song's length.</li>
 *   <li>Otherwise every considered result that shares more than the artist with the song
 *       (raw score above {@value #UNSURE_MIN_RAW_SCORE}), tagged when it names a different version,
 *       is offered (at most {@value #MAX_CANDIDATES}, closest first). None at all is nothing found,
 *       and so is a song whose length Spotify didn't give.</li>
 * </ul>
 *
 * @author Arif Banai (arif-banai)
 */
public class SpotifyMatchResolver
{
    /** The score (title 70%, artist 30%) a result needs to be picked without asking. */
    public static final double CONFIDENT_MIN_SCORE = 0.85;
    /** How far below the best passing result another one must be to stop competing with it. */
    public static final double CONFIDENT_LEAD = 0.10;
    /** The length floor for {@link SongMatcher#toleranceMs}; the same default as yt-dlp matching. */
    public static final long DURATION_FLOOR_MS = 10_000L;
    /** The most candidates an {@link Unsure} carries (the menu adds a "Skip this song" option). */
    public static final int MAX_CANDIDATES = 5;
    /**
     * How close in length a confident pick must be when it is neither a "- Topic" upload nor the
     * artist's own channel (a fan upload could be an unlabelled cover or edit).
     */
    public static final long FAN_UPLOAD_LENGTH_MS = 3_000L;
    /**
     * The raw score a result must beat to be offered: 0.3 is the artist alone (another song by the
     * same artist), so an offered result shares at least some of the title.
     */
    public static final double UNSURE_MIN_RAW_SCORE = 0.3;

    static final String SEARCH_PREFIX = "ytsearch:";
    static final String WATCH_URL = "https://www.youtube.com/watch?v=";

    private static final Logger LOG = LoggerFactory.getLogger(SpotifyMatchResolver.class);
    private static final double EPSILON = 1e-9;
    /** Scores this close are "equal" when deciding whether two uploads are the same song. */
    private static final double SAME_SCORE_EPSILON = 1e-3;
    /** How version classes from {@link SongMatcher} are shown to people. */
    private static final Map<String, String> VERSION_LABELS = Map.of(
            "sped", "sped up", "acappella", "a cappella", "8d", "8D");

    /** The outcome of matching one Spotify song. */
    public sealed interface Resolution permits Confident, Unsure, NotFound
    {
    }

    /** Play this video without asking. */
    public record Confident(AudioTrack track) implements Resolution
    {
    }

    /**
     * Ask a person: 1 to {@value #MAX_CANDIDATES} candidates, best first.
     */
    public record Unsure(List<Candidate> candidates) implements Resolution
    {
        public Unsure
        {
            candidates = List.copyOf(candidates);
        }
    }

    /** Nothing on YouTube is even close in length; skip the song. */
    public record NotFound() implements Resolution
    {
    }

    /**
     * One video offered in the "pick a match" menu.
     *
     * @param score how alike its title and artist are to the song's, 0.0-1.0, ignoring version words
     * @param versionTag the versions it names that the song doesn't ("live", "sped up", ...), joined
     *                   with ", ", or {@code null} when none
     */
    public record Candidate(AudioTrack track, double score, @Nullable String versionTag)
    {
    }

    private final AudioPlayerManager players;
    private final SpotifyMatchStore store;
    private final ExecutorService executor;

    /**
     * @param players the bot's player manager, used for {@code ytsearch:} and saved-pick loads
     * @param store the saved picks
     */
    public SpotifyMatchResolver(AudioPlayerManager players, SpotifyMatchStore store)
    {
        this.players = Objects.requireNonNull(players, "players");
        this.store = Objects.requireNonNull(store, "store");
        this.executor = Executors.newFixedThreadPool(2, daemonThreads());
    }

    private static ThreadFactory daemonThreads()
    {
        AtomicInteger count = new AtomicInteger();
        return runnable ->
        {
            Thread thread = new Thread(runnable, "spotify-match-" + count.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
    }

    /**
     * Finds the YouTube video for {@code song} in the background: a saved pick (loaded, not
     * searched), else a search for {@code "<first artist> - <title>"}, and when that finds nothing
     * even close, one more search for {@code "<title> <all artists>"}. A failed search counts as
     * no results; if every search failed, the future fails with a {@link FriendlyException} whose
     * message is fit to show ({@code "Couldn't search YouTube for <title>."}).
     */
    public CompletableFuture<Resolution> resolve(SpotifySong song)
    {
        Job job = new Job(song);
        try
        {
            executor.execute(job);
        }
        catch(RejectedExecutionException e)
        {
            job.result.completeExceptionally(searchFailed(song, e));
        }
        return job.result;
    }

    /**
     * Stops the search threads. Searches still waiting for a thread, and later {@link #resolve}
     * calls, fail with the readable message; a search already running finishes or is interrupted.
     */
    public void shutdown()
    {
        for(Runnable waiting : executor.shutdownNow())
        {
            if(waiting instanceof Job job)
            {
                job.result.completeExceptionally(searchFailed(job.song,
                        new RejectedExecutionException("Spotify matching shut down")));
            }
        }
    }

    /** One {@link #resolve} call, kept as its own type so {@link #shutdown} can fail the waiting ones. */
    private final class Job implements Runnable
    {
        private final SpotifySong song;
        private final CompletableFuture<Resolution> result = new CompletableFuture<>();

        private Job(SpotifySong song)
        {
            this.song = song;
        }

        @Override
        public void run()
        {
            try
            {
                result.complete(resolveNow(song));
            }
            catch(Throwable t)
            {
                result.completeExceptionally(t);
            }
        }
    }

    private Resolution resolveNow(SpotifySong song)
    {
        Optional<String> saved = store.videoIdFor(song.id());
        if(saved.isPresent())
        {
            AudioTrack track = loadSaved(saved.get());
            if(track != null)
            {
                return new Confident(track);
            }
            LOG.info("Saved YouTube pick {} for Spotify song {} didn't load; searching instead", saved.get(), song.id());
        }
        String title = song.title() == null ? "" : song.title().strip();
        if(title.isEmpty())
        {
            return new NotFound();
        }
        String first = firstArtist(song);
        String firstQuery = first.isEmpty() ? title : first + " - " + title;
        String secondQuery = (title + " " + String.join(" ", song.artists() == null ? List.of() : song.artists()))
                .strip().replaceAll("\\s+", " ");

        Search firstSearch = search(SEARCH_PREFIX + firstQuery);
        Resolution resolution = decide(song, firstSearch.tracks());
        if(!(resolution instanceof NotFound) || secondQuery.equals(firstQuery))
        {
            if(firstSearch.failure() != null)
            {
                throw searchFailed(song, firstSearch.failure());
            }
            return resolution;
        }
        Search secondSearch = search(SEARCH_PREFIX + secondQuery);
        if(firstSearch.failure() != null && secondSearch.failure() != null)
        {
            throw searchFailed(song, secondSearch.failure());
        }
        return decide(song, secondSearch.tracks());
    }

    private static FriendlyException searchFailed(SpotifySong song, Throwable cause)
    {
        return new FriendlyException("Couldn't search YouTube for " + song.title() + ".",
                FriendlyException.Severity.COMMON, cause);
    }

    /** The results of one load, or why it failed. */
    private record Search(List<AudioTrack> tracks, @Nullable Throwable failure)
    {
    }

    private Search search(String identifier)
    {
        try
        {
            Collector collector = new Collector();
            players.loadItemSync(identifier, collector);
            if(collector.failure != null)
            {
                LOG.warn("YouTube search failed for {}: {}", identifier, collector.failure.getMessage());
            }
            return new Search(collector.tracks, collector.failure);
        }
        catch(RuntimeException e)
        {
            LOG.warn("YouTube search failed for {}", identifier, e);
            return new Search(List.of(), e);
        }
    }

    @Nullable
    private AudioTrack loadSaved(String videoId)
    {
        try
        {
            Collector collector = new Collector();
            players.loadItemSync(WATCH_URL + videoId, collector);
            return collector.tracks.isEmpty() ? null : collector.tracks.get(0);
        }
        catch(RuntimeException e)
        {
            LOG.warn("Loading saved YouTube pick {} failed", videoId, e);
            return null;
        }
    }

    /** Gathers one load's tracks; the load runs on the calling thread. */
    private static final class Collector implements AudioLoadResultHandler
    {
        private List<AudioTrack> tracks = List.of();
        private Throwable failure;

        @Override
        public void trackLoaded(AudioTrack track)
        {
            tracks = List.of(track);
        }

        @Override
        public void playlistLoaded(AudioPlaylist playlist)
        {
            List<AudioTrack> all = playlist.getTracks() == null ? List.of() : playlist.getTracks();
            AudioTrack selected = playlist.getSelectedTrack();
            if(selected != null && !playlist.isSearchResult())
            {
                tracks = List.of(selected);
            }
            else
            {
                tracks = List.copyOf(all);
            }
        }

        @Override
        public void noMatches()
        {
            tracks = List.of();
        }

        @Override
        public void loadFailed(FriendlyException exception)
        {
            failure = exception;
        }
    }

    // ---- deciding ----

    /** One search result, scored against the song. */
    private record Scored(AudioTrack track, int order, double score, double rawScore, @Nullable String versionTag,
                          String titleText, Set<String> versions, long lengthDiffMs,
                          boolean topic, boolean artistChannel, boolean officialAudio, boolean musicVideo)
    {
        /** Whether this and {@code other} read as the same song: same title words, versions and score. */
        boolean sameSongAs(Scored other)
        {
            return titleText.equals(other.titleText) && versions.equals(other.versions)
                    && Math.abs(score - other.score) <= SAME_SCORE_EPSILON;
        }
    }

    /** Better uploads first: Topic, then the artist's channel, then "Official Audio", then not a music video. */
    private static final Comparator<Scored> UPLOAD_ORDER = Comparator
            .comparing((Scored s) -> !s.topic())
            .thenComparing(s -> !s.artistChannel())
            .thenComparing(s -> !s.officialAudio())
            .thenComparing(Scored::musicVideo);

    /**
     * Decides which of {@code results} is {@code song}. Pure: no I/O, no state.
     */
    public static Resolution decide(SpotifySong song, List<AudioTrack> results)
    {
        if(song.title() == null || song.title().isBlank() || results == null || results.isEmpty()
                || song.lengthMs() <= 0)
        {
            // without the song's length, nothing can be checked, so nothing is picked or offered
            return new NotFound();
        }
        String first = firstArtist(song);
        SongMatcher.Song wanted = SongMatcher.catalogue(song.title(), first, song.lengthMs(), song.isrc());
        Set<String> wantedVersions = new LinkedHashSet<>(SongMatcher.versionsIn(song.title()));
        if(song.artists() != null)
        {
            // an artist named "Live" or "Remix" isn't a version
            song.artists().forEach(artist -> wantedVersions.addAll(SongMatcher.versionsIn(artist)));
        }
        String firstCompact = SongMatcher.normalize(null, first).artistCompact();
        List<Scored> considered = new ArrayList<>();
        for(int i = 0; i < results.size(); i++)
        {
            Scored scored = score(results.get(i), i, wanted, wantedVersions, first, firstCompact);
            if(scored != null)
            {
                considered.add(scored);
            }
        }
        if(considered.isEmpty())
        {
            return new NotFound();
        }

        Scored pick = confidentPick(wanted, considered);
        if(pick != null)
        {
            return new Confident(pick.track());
        }

        List<Candidate> candidates = considered.stream()
                .filter(s -> s.rawScore() > UNSURE_MIN_RAW_SCORE)
                .sorted(Comparator.comparing(Scored::rawScore, Comparator.reverseOrder())
                        .thenComparing(s -> s.versionTag() != null)
                        .thenComparing(UPLOAD_ORDER))
                .limit(MAX_CANDIDATES)
                .map(s -> new Candidate(s.track(), s.rawScore(), s.versionTag()))
                .toList();
        return candidates.isEmpty() ? new NotFound() : new Unsure(candidates);
    }

    /**
     * The result to play without asking, or {@code null}. Among the passing results within
     * {@link #CONFIDENT_LEAD} of the best, those of the best upload kind must be one result, or all
     * read as the same song (then the closest in length, then the first found, is picked). A pick
     * that is neither a Topic upload nor the artist's channel must also be within
     * {@link #FAN_UPLOAD_LENGTH_MS} of the song's length.
     */
    @Nullable
    private static Scored confidentPick(SongMatcher.Song wanted, List<Scored> considered)
    {
        List<Scored> passing = considered.stream()
                .filter(s -> s.versionTag() == null && s.score() > 0.0)
                .filter(s -> s.score() + EPSILON >= requiredScore(wanted, s))
                .toList();
        if(passing.isEmpty())
        {
            return null;
        }
        double best = passing.stream().mapToDouble(Scored::score).max().orElse(0.0);
        List<Scored> contenders = passing.stream()
                .filter(s -> s.score() + EPSILON >= best - CONFIDENT_LEAD)
                .sorted(UPLOAD_ORDER)
                .toList();
        Scored top = contenders.get(0);
        List<Scored> bestKind = contenders.stream().filter(s -> UPLOAD_ORDER.compare(s, top) == 0).toList();
        if(!bestKind.stream().allMatch(s -> s.sameSongAs(top)))
        {
            return null;
        }
        Scored pick = bestKind.stream()
                .min(Comparator.comparingLong(Scored::lengthDiffMs).thenComparingInt(Scored::order))
                .orElseThrow();
        boolean official = pick.topic() || pick.artistChannel();
        return official || pick.lengthDiffMs() <= FAN_UPLOAD_LENGTH_MS ? pick : null;
    }

    private static double requiredScore(SongMatcher.Song wanted, Scored scored)
    {
        SongMatcher.Song found = SongMatcher.of(scored.track().getInfo());
        return SongMatcher.requiredScore(wanted, found, CONFIDENT_MIN_SCORE);
    }

    /**
     * Scores one result, or returns {@code null} when its length is unknown or too far from the
     * song's.
     *
     * @param order the result's position in the search results
     */
    @Nullable
    private static Scored score(AudioTrack track, int order, SongMatcher.Song wanted, Set<String> wantedVersions,
                                String first, String firstCompact)
    {
        AudioTrackInfo info = track.getInfo();
        if(info == null)
        {
            return null;
        }
        SongMatcher.Song found = SongMatcher.of(info);
        if(found.lengthMs() <= 0)
        {
            return null;
        }
        long lengthDiff = Math.abs(wanted.lengthMs() - found.lengthMs());
        if(lengthDiff > SongMatcher.toleranceMs(DURATION_FLOOR_MS, wanted.lengthMs(), found.lengthMs()))
        {
            return null;
        }
        List<SongMatcher.Song> readings = new ArrayList<>(List.of(found));
        if(!first.isEmpty() && SongMatcher.normalize(info.title, null).hasArtist())
        {
            // "Title - Artist" uploads from fan channels: let the song's artist say which half is which
            readings.add(SongMatcher.song(info.title, first, found.lengthMs(), info.isrc));
        }
        double score = -1.0;
        double raw = 0.0;
        SongMatcher.Song best = found;
        for(SongMatcher.Song reading : readings)
        {
            double readingScore = SongMatcher.score(wanted, reading, DURATION_FLOOR_MS);
            if(readingScore > score)
            {
                score = readingScore;
                best = reading;
            }
            raw = Math.max(raw, SongMatcher.rawScore(wanted, reading));
        }

        Set<String> extra = new LinkedHashSet<>(SongMatcher.versionsIn(info.title));
        extra.removeAll(wantedVersions);
        String versionTag = extra.isEmpty() ? null
                : String.join(", ", extra.stream().sorted().map(v -> VERSION_LABELS.getOrDefault(v, v)).toList());

        String author = info.author == null ? "" : info.author.strip().toLowerCase(Locale.ROOT);
        String title = info.title == null ? "" : info.title.toLowerCase(Locale.ROOT);
        boolean topic = author.endsWith("- topic");
        boolean artistChannel = !firstCompact.isEmpty()
                && firstCompact.equals(SongMatcher.normalize(null, info.author).artistCompact());
        boolean officialAudio = title.contains("official audio");
        boolean musicVideo = title.contains("music video") || title.contains("official video");
        return new Scored(track, order, score, raw, versionTag, best.titleText(), best.versions(), lengthDiff,
                topic, artistChannel, officialAudio, musicVideo);
    }

    private static String firstArtist(SpotifySong song)
    {
        if(song.artists() == null || song.artists().isEmpty() || song.artists().get(0) == null)
        {
            return "";
        }
        return song.artists().get(0).strip();
    }
}
