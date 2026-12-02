# Spotify Support Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Let the bot play Spotify track, album, playlist and Liked Songs links by reading the song list from Spotify (in Java, no extra runtime) and playing each song from YouTube, picked just before it plays.

**Architecture:** A new lavaplayer source (`audio/spotify`) turns Spotify links into placeholder `SpotifyAudioTrack`s using Spotify's public web-player endpoints (optional `sp_dc` login for private playlists and Liked Songs). `AudioHandler.playPrepared` swaps each placeholder for a real YouTube track picked by `SongMatcher` (one song ahead, with a "pick a match" menu when unsure), so the yt-dlp library and everything downstream see an ordinary YouTube track. The values Spotify rotates live in one JSON file, checked daily by a GitHub Action and optionally auto-fetched by bots.

**Tech Stack:** Java 25, Maven, lavaplayer 2.2.7 (`HttpInterface`), JDA + jda-chewtils (`SlashCommand`), Jackson (`JsonNode`), JUnit 5, Mockito, okhttp MockWebServer; Python 3 + pytest for the CI-only check script; GitHub Actions; MkDocs site.

**Spec:** `docs/superpowers/specs/2026-12-02-spotify-support-design.md` (rev 2). Read it before any task; section numbers below (§) refer to it.

## Global Constraints

- Work in worktree `C:\Users\Smeef\code-projects\MusicBot-worktrees\spotify`, branch `feature/spotify`. Build/test: `mvn -q test` (surefire runs `**/unit/**/*Test.java` and `**/audio/*Test.java`).
- Code style: 4-space indent, braces on their own line (match `audio/bilibili`), Apache 2.0 header, class Javadoc with `@author Arif Banai (arif-banai)`.
- No new runtime dependencies and no Python at runtime. HTTP to Spotify goes through lavaplayer's `HttpInterface` (so proxy settings apply); JSON via Jackson `JsonNode`.
- Config keys exactly: `playback.spotify.enabled = false`, `playback.spotify.login = false`, `playback.spotify.maxTracks = 1000`, `playback.spotify.askWhenUnsure = true`, `playback.spotify.autoUpdate = false`. No `audioSources.spotify` key.
- Files next to the bot (via `OtherUtil.getPath`): `spotifycookie.txt` (only the `sp_dc` value), `spotify-matches.json`, optional override `spotify-values.json`.
- Bundled values file: `src/main/resources/spotify/web-values.json`; auto-update URL: `https://raw.githubusercontent.com/arif-banai/MusicBot/master/src/main/resources/spotify/web-values.json`.
- Never log, print, echo or put in `/debug` the cookie or any Spotify token.
- With `enabled = false`: the real source is not registered, no Spotify/GitHub network calls, no DMs; a stub only recognises links (§5).
- Pasting a playlist must cause zero YouTube searches; at most one Spotify pick menu open per guild; the queue never waits silently on a menu (§3.3–3.4).
- Commits: conventional (`feat:`, `test:`, `docs:`, `ci:`), no `Co-authored-by` trailers, no Claude/"Generated with" lines.
- Credit: `SpotifyLink`, `SpotifyLinkTest` and `SpotifyMatchResolverTest` carry an extra `@author Fabrício (347fabricio)` line, and the class Javadoc says it is based on his PR #77 work.
- User-facing copy: no terms-of-service disclaimers; keep text brief about how YouTube is reached.
- Message wording from spec §3–§5b is the intent; exact strings below are the ones tests pin.

## Review Focus

1. **Queue changes while a pick or menu is pending** (skip, remove, move, shuffle, stop, leave): a late pick must never start playback, and the menu closes. Pinned in Task 9 (`latePickAfterSkipDoesNotPlay`) and Task 10 (`menuClosedWhenSongNoLongerNext`).
2. **Real-world titles** like "Song - Remastered 2011", "Song (feat. X)", accented artists, multiple artists: still a confident match to the Topic upload. Pinned in Task 8 (`remasterAndFeatTitlesStillConfident`).
3. **Playlists over `maxTracks` or with local/unavailable entries**: truncated at the limit, junk entries skipped, not a failure. Pinned in Task 4 (`skipsLocalAndUnavailable`) and Task 5 (`stopsAtMaxTracks`).
4. **Repeat one/all with Spotify songs**: replays reuse the pick (no search), and the display stays Spotify's. Pinned in Task 9 (`repeatReusesPickAndKeepsSpotifyDisplay`).
5. **Two guilds saving picks at once / a corrupt `spotify-matches.json`**: no lost or corrupted file; a corrupt file is ignored with a warning. Pinned in Task 8 (`concurrentSavesKeepBoth`, `corruptFileIgnored`).

---

### Task 1: Config options

**Files:**
- Modify: `src/main/java/com/jagrosh/jmusicbot/config/model/ConfigOption.java` (next to `BILIBILI_BROWSER_COOKIE`, line ~60)
- Modify: `src/main/resources/reference.conf` (new `spotify { }` block inside `playback`, after `bilibili { }`)
- Modify: `src/main/java/com/jagrosh/jmusicbot/BotConfig.java` (fields ~line 70, load ~line 329, getters ~line 587)
- Test: `src/test/java/com/jagrosh/jmusicbot/unit/spotify/SpotifyConfigDefaultsTest.java`

**Interfaces:**
- Produces: `ConfigOption.SPOTIFY_ENABLED` (`playback.spotify.enabled`, BOOLEAN), `SPOTIFY_LOGIN`, `SPOTIFY_MAX_TRACKS` (INT), `SPOTIFY_ASK_WHEN_UNSURE`, `SPOTIFY_AUTO_UPDATE`; `BotConfig.isSpotifyEnabled()`, `isSpotifyLoginEnabled()`, `getSpotifyMaxTracks()`, `isSpotifyAskWhenUnsure()`, `isSpotifyAutoUpdate()`.

- [ ] **Step 1: Write the failing test** (style of `BilibiliConfigDefaultsTest`)

```java
private final Config reference = ConfigFactory.parseResources("reference.conf");
@Test void offByDefault()       { assertFalse(ConfigOption.SPOTIFY_ENABLED.getBoolean(reference)); }
@Test void loginOffByDefault()  { assertFalse(ConfigOption.SPOTIFY_LOGIN.getBoolean(reference)); }
@Test void maxTracksDefault()   { assertEquals(1000, ConfigOption.SPOTIFY_MAX_TRACKS.getInt(reference)); }
@Test void askWhenUnsureOn()    { assertTrue(ConfigOption.SPOTIFY_ASK_WHEN_UNSURE.getBoolean(reference)); }
@Test void autoUpdateOff()      { assertFalse(ConfigOption.SPOTIFY_AUTO_UPDATE.getBoolean(reference)); }
@Test void noAudioSourcesKey()  { assertFalse(reference.hasPath("playback.audioSources.spotify")); }
```
Add one `BotConfig` test (follow `BotConfigUnitTest`'s loading helper): a user config without a `spotify` block loads with `isSpotifyEnabled() == false`.

- [ ] **Step 2: Run** `mvn -q test -Dtest=SpotifyConfigDefaultsTest` — Expected: compile failure (`SPOTIFY_ENABLED` missing).
- [ ] **Step 3: Implement** the five options, the `reference.conf` block with the comments from spec §1 verbatim, and the getters. If `ConfigOption.getInt` doesn't exist, use whatever accessor `MAX_YT_PLAYLIST_PAGES` uses.
- [ ] **Step 4: Run** `mvn -q test` — Expected: PASS, including existing config tests (fix any test that enumerates all options/keys).
- [ ] **Step 5: Commit** `feat(spotify): add playback.spotify config options`

---

### Task 2: Spotify link parsing

**Files:**
- Create: `src/main/java/com/jagrosh/jmusicbot/audio/spotify/SpotifyLink.java`
- Test: `src/test/java/com/jagrosh/jmusicbot/unit/spotify/SpotifyLinkTest.java` (port the cases from PR #77's `SpotifyParserTest`: `git show pr-77-spotify:src/test/java/com/jagrosh/jmusicbot/unit/spotify/SpotifyParserTest.java` in the main checkout `C:\Users\Smeef\code-projects\MusicBot`)

**Interfaces:**
- Produces: `public record SpotifyLink(Type type, String id)`; `enum Type { TRACK, ALBUM, PLAYLIST, LIKED, UNSUPPORTED }`; `static Optional<SpotifyLink> parse(String input)` (empty = not a Spotify link at all); `String canonicalUrl()` (`https://open.spotify.com/<type>/<id>`; `spotify:liked` for LIKED).

- [ ] **Step 1: Write the failing tests:** every PR #77 case (track/album/playlist URLs, `?si=` stripped, `/intl-xx/` paths, `spotify:` URIs, 22-char base-62 ids only, host spoofing like `https://evil.com/open.spotify.com/track/<id>` and `https://youtube.com/watch?v=x&r=open.spotify.com/track/<id>` → empty), plus:

```java
assertEquals(new SpotifyLink(Type.LIKED, ""), SpotifyLink.parse("spotify:liked").orElseThrow());
assertEquals(Type.UNSUPPORTED, SpotifyLink.parse("https://open.spotify.com/episode/4rOoJ6Egrf8K2IrywzwOMk").orElseThrow().type());
assertEquals(Type.UNSUPPORTED, SpotifyLink.parse("https://open.spotify.com/artist/0OdUWJ0sBjDrqHygGUXeCF").orElseThrow().type());
assertEquals(Type.UNSUPPORTED, SpotifyLink.parse("spotify:show:4rOoJ6Egrf8K2IrywzwOMk").orElseThrow().type());
assertTrue(SpotifyLink.parse("never gonna give you up").isEmpty());
```
- [ ] **Step 2: Run** `mvn -q test -Dtest=SpotifyLinkTest` — Expected: compile failure.
- [ ] **Step 3: Implement** with `java.net.URI` (host must equal `open.spotify.com`, path segments after an optional `intl-xx`) and a `spotify:` URI branch; Javadoc credits Fabrício per Global Constraints.
- [ ] **Step 4: Run** — Expected: PASS.
- [ ] **Step 5: Commit** `feat(spotify): parse Spotify links`

---

### Task 3: Capture Spotify's current values and response fixtures (research)

No product code. Produces the data later tasks are built and tested against.

**Files:**
- Create: `src/main/resources/spotify/web-values.json`
- Create: `src/test/resources/spotify/` fixtures: `embed-track.html`, `track.json`, `album.json`, `playlist-page1.json`, `playlist-page2.json`, `playlist-with-local-and-unavailable.json`, `liked-page.json` (may be hand-built from the playlist shape if no login is available; mark it so in `README.md` in that folder), `error-persisted-query-not-found.json`, `error-not-found.json`, `token-response.json`, `server-time.json`, `webplayer-bundle-sample.js` (just the lines the CI script extracts from).
- Create: `src/test/resources/spotify/README.md` (where each fixture came from, date, how to refresh).

- [ ] **Step 1:** Read `spotifyscraper` 3.9.2 as reference (installed at `C:\Users\Smeef\AppData\Local\Temp\claude\a77367d69efc632c\676445e1-8589-4b7d-92db-eec4b8abe862\scratchpad\pyenv\venv\Lib\site-packages\spotify_scraper`; if gone, `pip download spotifyscraper==3.9.2` into a new empty folder): `auth/anonymous.py`, `auth/session.py`, `api/pathfinder.py`, `api/parse_embed.py`, `api/parse_entities.py`, `auth/totp.py`, `auth/cookies.py`. Write down: embed URL and how the anonymous token is extracted; pathfinder request shape (method, headers, `operationName`, `variables`, `extensions.persistedQuery.sha256Hash`); operation names + hashes for track, album (+ album tracks paging), playlist (+ paging), Liked Songs; page sizes; where ISRC appears if anywhere; TOTP construction and the token-exchange request.
- [ ] **Step 2:** Fetch real responses for: track `4cOdK2wGLETKBW3PvgPWqT`, album `4aawyAB9vmqN3uQ7FjRGTy`, playlist `4YpAPlXAVfWMMAPwGoSSHf` (303 songs: two pages), and a playlist containing a local/unavailable entry if one can be found. Save trimmed copies as fixtures (keep structure, trim long arrays to a few items except where paging is tested).
- [ ] **Step 3:** Write `web-values.json`: `{"version": 1, "operations": {"getTrack": "<sha>", "getAlbum": "<sha>", "queryAlbumTracks": "<sha>", "fetchPlaylist": "<sha>", "fetchLibraryTracks": "<sha>"}, "totp": [{"v": <n>, "secret": "<s>"}]}`. Use the real operation names you found as keys (the names above are placeholders for whatever Spotify calls them); later tasks read keys by these constants in `SpotifyApiClient`.
- [ ] **Step 4: Commit** `test(spotify): add Spotify web values and response fixtures`

---

### Task 4: Response parsing

**Files:**
- Create: `src/main/java/com/jagrosh/jmusicbot/audio/spotify/SpotifySong.java`, `SpotifyCollection.java`, `SpotifyPage.java`, `SpotifyResponseParser.java`, `SpotifyException.java`
- Test: `src/test/java/com/jagrosh/jmusicbot/unit/spotify/SpotifyResponseParserTest.java`

**Interfaces:**
- Produces:
  - `record SpotifySong(String id, String title, List<String> artists, long lengthMs, @Nullable String isrc, @Nullable String artworkUrl)` with `String url()` → `https://open.spotify.com/track/<id>` and `String artistsJoined()` → `", "`-joined.
  - `record SpotifyPage(String name, @Nullable String owner, List<SpotifySong> songs, int total)`; `record SpotifyCollection(String name, @Nullable String owner, List<SpotifySong> songs)`.
  - `class SpotifyException extends IOException` with `enum Kind { NOT_FOUND_OR_PRIVATE, RATE_LIMITED, CHANGED, LOGIN_REQUIRED, LOGIN_REJECTED, NETWORK }` and `Kind kind()`.
  - `SpotifyResponseParser`: `static String anonymousToken(String embedHtml) throws SpotifyException`, `static SpotifySong track(JsonNode)`, `static SpotifyPage album(JsonNode)`, `static SpotifyPage albumTracksPage(JsonNode)` (only if albums page separately), `static SpotifyPage playlistPage(JsonNode)`, `static SpotifyPage likedPage(JsonNode)`, `static void throwIfError(JsonNode) throws SpotifyException` (`PersistedQueryNotFound` → `CHANGED`; not-found/forbidden → `NOT_FOUND_OR_PRIVATE`).

- [ ] **Step 1: Write the failing tests** against Task 3 fixtures: track title/artists/length exactly as in `track.json`; album name + song count; `playlistPage` total vs songs size; `skipsLocalAndUnavailable` (local/unavailable entries absent, others kept in order); `throwIfError` maps the two error fixtures to `CHANGED` and `NOT_FOUND_OR_PRIVATE`; `anonymousToken(embed-track.html)` returns a non-blank token; a missing field → `SpotifyException(CHANGED)`, never NPE.
- [ ] **Step 2: Run** `mvn -q test -Dtest=SpotifyResponseParserTest` — Expected: compile failure.
- [ ] **Step 3: Implement** as pure static functions over `JsonNode` (path() not get(), so absent fields don't NPE).
- [ ] **Step 4: Run** — Expected: PASS.
- [ ] **Step 5: Commit** `feat(spotify): parse Spotify web-player responses`

---

### Task 5: Web values provider and API client

**Files:**
- Create: `audio/spotify/SpotifyWebValues.java`, `audio/spotify/SpotifyWebValuesProvider.java`, `audio/spotify/SpotifyApiClient.java`, `audio/spotify/SpotifyRequestThrottle.java` (only if Step 6 shows it's needed; otherwise skip)
- Test: `unit/spotify/SpotifyWebValuesTest.java`, `unit/spotify/SpotifyApiClientTest.java` (MockWebServer, like `BilibiliApiClientRiskControlTest`)

**Interfaces:**
- Consumes: Task 4 parser/records/exception; Task 3 `web-values.json` keys.
- Produces:
  - `record SpotifyWebValues(int version, Map<String,String> operations, List<TotpSecret> totp)`; `record TotpSecret(int version, String secret)`; `static Optional<SpotifyWebValues> parse(String json)` (strict: version ≥ 1, every required operation present as 64-hex, ≥1 totp entry; else empty); `static SpotifyWebValues bundled()`; `String operation(String name)`; `TotpSecret latestTotp()`.
  - `SpotifyWebValuesProvider`: `static SpotifyWebValuesProvider load(Path overrideFile)` (override wins over bundled if valid; invalid override logged once and ignored); `SpotifyWebValues current()`; `boolean offer(SpotifyWebValues candidate)` (accept only if `version` > current; returns accepted); `void setRefreshHook(Runnable earlyRefresh)` (Task 12 uses it).
  - `SpotifyApiClient(SpotifyWebValuesProvider values, @Nullable SpotifyLogin login, String openBase, String apiBase, int maxTracks)` with production constructor defaults `https://open.spotify.com` and `https://api-partner.spotify.com`; methods `SpotifySong track(HttpInterface http, String id)`, `SpotifyCollection album(HttpInterface, String id)`, `SpotifyCollection playlist(HttpInterface, String id)`, `SpotifyCollection likedSongs(HttpInterface)`, all `throws SpotifyException`. `SpotifyLogin` comes from Task 6; until then pass `null` (anonymous only).

- [ ] **Step 1: Write the failing tests:**
  - `SpotifyWebValuesTest`: bundled parses; override with higher or lower version still wins (it's local); invalid override ignored; `offer` takes newer, rejects older/equal; `parse` rejects a missing operation and a non-hex hash.
  - `SpotifyApiClientTest` (server answers embed page + pathfinder from fixtures): track returns the fixture song; playlist with 2 pages returns all songs in order (`playlistPagesInOrder`); `stopsAtMaxTracks` (maxTracks 120 → exactly 120 songs, second page request limited accordingly or result truncated); a 401 once → token refetched and request retried once (`retriesOnceOn401`), two 401s → `SpotifyException(CHANGED or NETWORK)` (pick one, assert it); HTTP 429 → `RATE_LIMITED`; `PersistedQueryNotFound` body → `CHANGED` and the provider's refresh hook was called once; anonymous token is cached across calls (embed fetched once for two track calls).
- [ ] **Step 2: Run** `mvn -q test -Dtest='SpotifyWebValuesTest,SpotifyApiClientTest'` — Expected: compile failure.
- [ ] **Step 3: Implement.** Requests with Apache `HttpGet`/`HttpPost` through the given `HttpInterface` like `BilibiliApiClient.getJson`; token cached until its expiry from the embed data (or 30 min if absent). Liked Songs uses `login.accessToken(http)` and throws `LOGIN_REQUIRED` if there is none. Playlist: try anonymous first; on `NOT_FOUND_OR_PRIVATE` and a working login, retry once with the login token.
- [ ] **Step 4: Run** — Expected: PASS.
- [ ] **Step 5: Live smoke (manual, not CI):** add `src/test/java/com/jagrosh/jmusicbot/integration/SpotifyLiveIntegrationTest.java` gated by `@EnabledIfEnvironmentVariable(named = "SPOTIFY_LIVE_TEST", matches = "1")` loading the three Task 3 ids; run `SPOTIFY_LIVE_TEST=1 mvn -q test -Dtest=SpotifyLiveIntegrationTest -Dsurefire.failIfNoSpecifiedTests=false` (adjust includes if surefire skips `integration/`). Expected: 1 song, 18 songs, 303 songs. If Spotify throttles, add `SpotifyRequestThrottle` modelled on `BilibiliRequestThrottle`.
- [ ] **Step 6: Commit** `feat(spotify): read tracks, albums, playlists from Spotify`

---

### Task 6: Spotify login core

**Files:**
- Create: `audio/spotify/SpotifyLogin.java`
- Modify: `audio/spotify/SpotifyApiClient.java` (wire the login for Liked Songs/private retry, if Task 5 left `null` paths)
- Test: `unit/spotify/SpotifyLoginTest.java`

**Interfaces:**
- Consumes: `SpotifyWebValuesProvider` (TOTP secret), Task 3 `token-response.json`, `server-time.json`.
- Produces: `SpotifyLogin(Path cookieFile, SpotifyWebValuesProvider values, String openBase, LongSupplier clockMs)`; `enum State { OFF, NO_COOKIE, OK, COOKIE_REJECTED, SECRET_OUTDATED }`; `State state()`; `Optional<String> accessToken(HttpInterface http)` (cached until 60 s before expiry, refreshes itself; on rejection moves to `COOKIE_REJECTED` or `SECRET_OUTDATED` and returns empty); `State tryCookie(HttpInterface http, String spDc)` (exchanges first; writes the file only on `OK`, with owner-only permissions where `PosixFilePermissions` is supported); `void setStateListener(Consumer<State> onChange)`; `static String totp(String secret, long serverTimeSeconds)` (port of `auth/totp.py`; pin it with the reference library's output for one fixed secret/time pair computed in Task 3 and stored in the test).
- A `SpotifyLogin` built with login disabled reports `OFF` and never touches the file or network.

- [ ] **Step 1: Write the failing tests:** `totpMatchesReference`; missing file → `NO_COOKIE`; good exchange → token returned, second call within expiry makes no request (`tokenCached`), call after `expiry - 60 s` refreshes (`refreshesBeforeExpiry`, fake clock); 401/`invalid sp_dc` body → `COOKIE_REJECTED` + listener called once; `totpVerExpired`-style body → `SECRET_OUTDATED`; `tryCookie` with a rejected cookie leaves no file; with a good cookie writes exactly the value; `neverLogsCookie` (attach a logback `ListAppender` to `SpotifyLogin`'s logger, run every path with cookie `"SECRETCOOKIE123"`, assert no event message or argument contains it).
- [ ] **Step 2: Run** `mvn -q test -Dtest=SpotifyLoginTest` — Expected: compile failure.
- [ ] **Step 3: Implement.**
- [ ] **Step 4: Run** `mvn -q test` — Expected: PASS.
- [ ] **Step 5: Commit** `feat(spotify): Spotify login token exchange`

---

### Task 7: Source manager, placeholder track, registration

**Files:**
- Create: `audio/spotify/SpotifyAudioSourceManager.java`, `audio/spotify/SpotifyAudioTrack.java`, `audio/spotify/SpotifyDisabledSourceManager.java`, `audio/spotify/SpotifyService.java`
- Modify: `src/main/java/com/jagrosh/jmusicbot/audio/PlayerManager.java` (register before the `AudioSource` loop, i.e. before HTTP's catch-all, ~line 75)
- Modify: `src/main/java/com/jagrosh/jmusicbot/Bot.java` (create `SpotifyService` when enabled; `getSpotify()`; shut down on exit)
- Test: `unit/spotify/SpotifyAudioSourceManagerTest.java`, `unit/spotify/SpotifyAudioTrackTest.java`

**Spec deviation (intentional):** §1 says "Spotify is still added to `AudioSource`". `BotConfig.allAudioSourcesInOrder()` enables every enum value when `audioSources` is absent, which would turn Spotify on by default. So Spotify is **not** an `AudioSource` enum value; `PlayerManager.init` registers `SpotifyAudioSourceManager` when `config.isSpotifyEnabled()`, else `SpotifyDisabledSourceManager`, both before the `AudioSource` loop. Mention this in the PR description.

**Interfaces:**
- Consumes: `SpotifyLink`, `SpotifyApiClient`, `SpotifySong`, `SpotifyException`.
- Produces:
  - `SpotifyService` (one per bot, null when disabled): holds `SpotifyWebValuesProvider values()`, `SpotifyLogin login()`, `SpotifyApiClient client()`, plus later `SpotifyMatchStore matches()`, `SpotifyMatchResolver resolver()`, `SpotifyMatchPrompt prompts()` (Tasks 8, 10 add them); `static SpotifyService create(Bot bot)`; `void shutdown()`.
  - `SpotifyAudioSourceManager(SpotifyApiClient client, int maxTrackSeconds)`: `getSourceName()` = `"spotify"`; `loadItem` → `SpotifyAudioTrack` for TRACK, `BasicAudioPlaylist(name, tracks, null, false)` for ALBUM/PLAYLIST/LIKED, `null` for non-Spotify input; UNSUPPORTED → `FriendlyException("Spotify podcasts and artist pages aren't supported yet. Paste a track, album or playlist.", COMMON, null)`; maps `SpotifyException` kinds to the §5 messages (exact strings in the test); songs longer than `maxTrackSeconds` (when > 0) are dropped at load; `encodeTrack`/`decodeTrack` round-trip a `SpotifySong` (id, title, artists, length, isrc, artwork).
  - `SpotifyAudioTrack(SpotifySong song, SpotifyAudioSourceManager source)` extends `DelegatedAudioTrack`; info = `AudioTrackInfo(song.title(), song.artistsJoined(), song.lengthMs(), song.id(), false, song.url(), song.artworkUrl(), song.isrc())`; `SpotifySong song()`; `void attachPick(CompletableFuture<AudioTrack> pick)`; `process(executor)`: waits on the attached pick (`get()`, interruptible); on a track → `processDelegate(track, executor)`; on interrupt → restore flag and return; on failure/cancel → throw `FriendlyException(<the future's message>, COMMON, cause)`; with no pick attached → throw `FriendlyException("Spotify song wasn't matched to YouTube.", COMMON, null)`. `makeClone()` keeps the song (not the pick future).
  - `SpotifyDisabledSourceManager`: `loadItem` returns `null` for non-Spotify input and throws `FriendlyException("Spotify links are turned off on this bot.", COMMON, null)` for any Spotify link; no network.

- [ ] **Step 1: Write the failing tests:** manager with a stub client (Mockito mock of `SpotifyApiClient`) returns the right item types; non-Spotify input → `null`; each §5 error string (private/missing with login off: `"That Spotify playlist is private or doesn't exist. Make it public, or the bot owner can turn on Spotify login."`; private with login on and working: `"The bot's Spotify account can't see that playlist. Share it with that account or make it public."`; rate limit: `"Spotify is rate-limiting the bot, try again in a minute."`; changed: `"Couldn't read that Spotify link right now."`; liked without login: `"Liked Songs needs Spotify login, which isn't set up on this bot."`); encode/decode round-trip; disabled manager message; overlong song dropped. Track tests: completes → delegates; interrupt → returns with flag set; failed future → `FriendlyException` thrown (not a normal return); no pick → throws.
- [ ] **Step 2: Run** `mvn -q test -Dtest='SpotifyAudio*Test'` — Expected: compile failure.
- [ ] **Step 3: Implement**, plus registration in `PlayerManager` and `Bot` wiring. Add a `PlayerManagerTest` case: Spotify disabled → a Spotify URL load fails with the "turned off" message and the HTTP source never sees it.
- [ ] **Step 4: Run** `mvn -q test` — Expected: PASS.
- [ ] **Step 5: Commit** `feat(spotify): Spotify audio source with placeholder tracks`

---

### Task 8: Matching and saved picks

**Files:**
- Create: `audio/spotify/SpotifyMatchResolver.java`, `audio/spotify/SpotifyMatchStore.java`
- Modify: `audio/spotify/SpotifyService.java` (own both)
- Test: `unit/spotify/SpotifyMatchResolverTest.java` (port PR #77 `SpotifyTrackMatcherTest` scenarios: `git show pr-77-spotify:src/test/java/com/jagrosh/jmusicbot/unit/spotify/SpotifyTrackMatcherTest.java`), `unit/spotify/SpotifyMatchStoreTest.java`

**Interfaces:**
- Consumes: `SongMatcher.song(title, author, lengthMs, isrc)`, `SongMatcher.score(a, b, toleranceMs)`, `SongMatcher.toleranceMs(floorMs, lenA, lenB)`, `SongMatcher.whyNot(...)` for version tags; `AudioPlayerManager.loadItem("ytsearch:...")`.
- Produces:
  - `sealed interface Resolution permits Confident, Unsure, NotFound` (nested in `SpotifyMatchResolver`): `record Confident(AudioTrack track)`, `record Unsure(List<Candidate> candidates)` (1–5, best first), `record NotFound()`; `record Candidate(AudioTrack track, double score, @Nullable String versionTag)` (`"live"`, `"sped up"`, … or null).
  - `static Resolution decide(SpotifySong song, List<AudioTrack> results)`: pure. Confident = passes length + version checks and score ≥ `CONFIDENT_MIN_SCORE`, and beats the runner-up by ≥ `CONFIDENT_LEAD` (start at 0.85 and 0.10; tune with the tests); tie-break order: "- Topic" channel, then channel name equals first artist, then title contains "official audio", then non-"music video". Unsure = no confident pick but ≥1 result within length tolerance (version mismatch allowed, tagged). NotFound otherwise.
  - `CompletableFuture<Resolution> resolve(SpotifySong song)`: saved pick → `Confident(loaded video)`; else search `"<first artist> - <title>"`, `decide`; if NotFound, search `"<title> <all artists>"` once more and `decide` again. Runs on a small dedicated executor (2 threads, daemon), never a JDA/lavaplayer event thread.
  - `SpotifyMatchStore`: `static SpotifyMatchStore load(Path file)` (corrupt → empty + one WARN); `Optional<String> videoIdFor(String spotifyId)`; `void save(String spotifyId, String videoId)` (synchronized; write temp file then atomic move).

- [ ] **Step 1: Write the failing tests** with fake `AudioTrack`s (title, author, length): Topic upload beats music video; live/sped up/nightcore/cover/karaoke rejected for a studio song but appear tagged in Unsure; wrong artist same title → not confident; length 3× → NotFound; `remasterAndFeatTitlesStillConfident` ("Hungry Like the Wolf - 2009 Remaster" / "Duran Duran" vs Topic "Hungry Like the Wolf (2009 Remaster)"; "Song (feat. X)" vs "Song" by artist; accented "Beyoncé" vs "Beyonce"); two near-equal results → Unsure; empty results → NotFound; saved pick wins without searching (mock player manager verifies no `ytsearch:` call). Store: round-trip; `concurrentSavesKeepBoth` (two threads save different ids 100× → file has both); `corruptFileIgnored`.
- [ ] **Step 2: Run** `mvn -q test -Dtest='SpotifyMatch*Test'` — Expected: compile failure.
- [ ] **Step 3: Implement.**
- [ ] **Step 4: Run** — Expected: PASS.
- [ ] **Step 5: Commit** `feat(spotify): match Spotify songs to YouTube with SongMatcher`

---

### Task 9: Playback integration in AudioHandler

**Files:**
- Create: `audio/spotify/SpotifyPlayback.java`, `audio/spotify/SpotifyOrigin.java`, `audio/spotify/SpotifyNotifier.java`
- Modify: `audio/AudioHandler.java` (`playPrepared` ~line 421; new `replaceSpotifyPlaceholder`; `onTrackStart` next to `prefetchNext` ~line 1090; `stopAndClear`/`stopAndClearQueuePreserveHistory` ~lines 249–290)
- Modify: `audio/RequestMetadata.java` (optional `spotify` field), `utils/FormatUtil.java` (`getTrackTitle` + new `getTrackUrl`/`getTrackAuthor`), display call sites that show the playing/history track: `audio/NowPlayingHandler.java`, `utils/MessageFormatter.java`, `gui/panels/StatusPanel.java`, `listener/PlaybackControlsListener.java`, `audio/QueuedTrack.java` (use the new helpers where they read `getInfo().uri/author/title` for display)
- Test: `unit/spotify/SpotifyPlaybackTest.java`, plus cases in `src/test/java/com/jagrosh/jmusicbot/audio/AudioHandlerTest.java`

**Interfaces:**
- Consumes: `SpotifyAudioTrack.attachPick`, `SpotifyMatchResolver.resolve`, `Resolution`, `SpotifyMatchPrompt` (Task 10; until then `askWhenUnsure` behaves as false), `YtDlpService.prepareForPlayback` via the existing `prepareForPlayback`.
- Produces:
  - `record SpotifyOrigin(String title, String artists, String url, @Nullable String artworkUrl)`; `static SpotifyOrigin of(SpotifySong)`.
  - `RequestMetadata`: `@Nullable public final SpotifyOrigin spotify` (Jackson property `"spotify"`, absent → null) and `RequestMetadata withSpotify(SpotifyOrigin origin)`.
  - `FormatUtil.getTrackTitle(track)` returns the origin title when `RequestMetadata.spotify != null`; `static String getTrackUrl(AudioTrack)`; `static String getTrackAuthor(AudioTrack)`; `static @Nullable String getPlayingFromLine(AudioTrack)` → `"playing from YouTube: <youtube title>"` when the origin is set, else null (now-playing shows it under the title).
  - `interface SpotifyNotifier { void post(long channelId, String text); }` (prod impl posts via `bot.getJDA().getTextChannelById`).
  - `SpotifyPlayback(long guildId, SpotifyMatchResolver resolver, @Nullable SpotifyMatchPrompt prompts, SpotifyNotifier notifier, boolean askWhenUnsure)`:
    - `Optional<AudioTrack> readyPick(SpotifyAudioTrack t)` — a finished, successful pick for this exact track instance or its song id in this run.
    - `CompletableFuture<AudioTrack> pickNow(SpotifyAudioTrack t, boolean previousSongWasPlaying)` — Confident → the track; Unsure + menu already open from prefetch and `previousSongWasPlaying` → fail with `"No one picked a match for <title>, skipped."` and close the menu; Unsure with no prior menu → open the menu with a 60 s deadline; NotFound → fail with `"Couldn't find <title> by <artists> on YouTube, skipping."`.
    - `void prefetch(@Nullable AudioTrack next)` — if `next` is a `SpotifyAudioTrack` with no pick, start `resolve`; Unsure → open the menu (no deadline until its turn); drop any pending pick/menu for a track that isn't `next` any more.
    - `void cancelAll()` — cancel pending picks and close menus with "stopped".
    - Every returned track is a fresh `makeClone()` of the YouTube track with user data `requestMetadata.withSpotify(SpotifyOrigin.of(song))`.
  - `AudioHandler`:
    - `playPrepared(track)`: if `track instanceof SpotifyAudioTrack s` and Spotify is on → `readyPick(s)` present → `audioPlayer.playTrack(prepareForPlayback(picked))`; absent → `s.attachPick(pickNow(s, wasPlaying))`, play `s` itself (silent placeholder), and on success call `replaceSpotifyPlaceholder(s, picked)` from the resolver's thread; on failure post the message to `RequestMetadata.channelId` (the placeholder's `process` throws, so the queue moves on through the normal end path).
    - `boolean replaceSpotifyPlaceholder(SpotifyAudioTrack expected, AudioTrack picked)`: if `audioPlayer.getPlayingTrack() == expected`, `audioPlayer.playTrack(prepareForPlayback(picked))` (REPLACED end reason, so `continueAfterEnd` does nothing); else return false and do nothing.
    - `onTrackStart`: call `spotifyPlayback.prefetch(queue.isEmpty() ? null : queue.get(0).getTrack())`.
    - stop/clear paths call `spotifyPlayback.cancelAll()`.

- [ ] **Step 1: Write the failing tests** (`SpotifyPlaybackTest` with a fake resolver/notifier; `AudioHandlerTest` with mocked player as existing tests do):
  - ready pick → player gets the YouTube clone, whose metadata carries the origin;
  - not ready → placeholder plays first, then replaced when the future completes;
  - `latePickAfterSkipDoesNotPlay`: skip while pending, then complete the future → `replaceSpotifyPlaceholder` returns false and the player's track is unchanged;
  - NotFound → notifier gets `"Couldn't find Song by Artist on YouTube, skipping."` and the placeholder's pick fails;
  - prefetch resolves the queue head only, and a pick for a track no longer at the head is dropped;
  - `repeatReusesPickAndKeepsSpotifyDisplay`: repeat-one the YouTube clone → no second `resolve`, `FormatUtil.getTrackTitle` still the Spotify title;
  - the yt-dlp path sees a YouTube track: mock `YtDlpService.prepareForPlayback` receives a track whose source is YouTube, not Spotify;
  - `RequestMetadata` JSON round-trip with and without `spotify`.
- [ ] **Step 2: Run** `mvn -q test -Dtest='SpotifyPlaybackTest,AudioHandlerTest'` — Expected: new tests fail.
- [ ] **Step 3: Implement**; update display call sites to the `FormatUtil` helpers; add the "playing from YouTube" line in now-playing.
- [ ] **Step 4: Run** `mvn -q test` — Expected: PASS (all existing `AudioHandlerTest`/`NowPlayingHandlerTest` cases too).
- [ ] **Step 5: Commit** `feat(spotify): pick YouTube video one song ahead and play it like a YouTube link`

---

### Task 10: "Pick a match" menu

**Files:**
- Create: `audio/spotify/SpotifyMatchPrompt.java`, `listener/SpotifyPromptListener.java`
- Modify: `listener/interaction/ComponentIdParsers.java` (prefix `spotify_pick_`), `DiscordService.java` (register the listener next to `YtDlpPromptListener`, line ~71), `audio/spotify/SpotifyService.java`
- Test: `unit/spotify/SpotifyMatchPromptTest.java`, cases in `unit/listener/` for id parsing

**Interfaces:**
- Consumes: `Candidate`, `YtDlpPrompt.canPress(Bot, Guild, Member, long requesterId)` for the requester-or-DJ rule.
- Produces:
  - `ComponentIdParsers.spotifyPickMenuId(long guildId, long promptId)` → `"spotify_pick_<guildId>_<promptId>"`; `Optional<SpotifyPickMenuId> parseSpotifyPickMenuId(String)`; option values `"c0".."c4"` and `"skip"`.
  - `SpotifyMatchPrompt`: `CompletableFuture<Optional<AudioTrack>> open(long guildId, long channelId, long requesterId, SpotifySong song, List<Candidate> candidates, @Nullable Duration deadline)` (empty Optional = "Skip this song"; at most one open per guild — opening a second closes the first as "replaced"); `void close(long guildId, String reason)`; `boolean isOpen(long guildId)`; `void handleSelect(StringSelectInteractionEvent e, SpotifyPickMenuId id)`.
  - Menu text: `"Not sure which YouTube video is **<title>** by <artists>. Pick one:"`; options: `<title> — <channel> (<m:ss>)` plus ` [<versionTag>]` when tagged; last option `Skip this song`. On pick → saved via `SpotifyMatchStore.save(song.id(), videoId)` and message edited to `"Playing <chosen title> for <Spotify title>."`; non-requester non-DJ → ephemeral `"Only the person who queued this song, or a DJ, can pick."`.
  - `SpotifyPlayback` (Task 9) now calls `open` when `askWhenUnsure` is true; picking "Skip this song" removes the song from the queue if it's still queued, or skips it if it's the placeholder playing.

- [ ] **Step 1: Write the failing tests:** id build/parse round-trip and garbage ids → empty; only requester or DJ can pick; pick saves to store and completes the future; skip option completes empty; deadline expiry completes exceptionally with the "No one picked" message and edits the menu; `menuClosedWhenSongNoLongerNext` (via `SpotifyPlayback.prefetch` with a different head → `close` called); one open per guild.
- [ ] **Step 2: Run** `mvn -q test -Dtest='SpotifyMatchPromptTest'` — Expected: compile failure.
- [ ] **Step 3: Implement.**
- [ ] **Step 4: Run** `mvn -q test` — Expected: PASS.
- [ ] **Step 5: Commit** `feat(spotify): let people pick a YouTube match when the bot is unsure`

---

### Task 11: Login UX (DM, button, popup form, `/spotify login`, `/debug`)

**Files:**
- Create: `commands/v2/owner/SpotifyLoginSlashCmd.java` (new `owner` package under `commands/v2`), `listener/SpotifyLoginListener.java`
- Modify: `listener/StartupLifecycleListener.java` (DM after the YouTube OAuth block, ~line 92), `commands/v1/CommandFactory.java` (register the slash command only when `config.isSpotifyEnabled() && config.isSpotifyLoginEnabled()`, like `hasYtDlpCommands` ~line 154), `DiscordService.java` (listener), `commands/v1/owner/DebugCmd.java` (Spotify line next to the YouTube token line ~300), `listener/interaction/ComponentIdParsers.java` (`spotify_login` button, `spotify_login_modal` modal, `spotify_cookie` text input)
- Test: `unit/spotify/SpotifyLoginFlowTest.java`, `unit/listener/StartupLifecycleListenerTest.java` (new case)

**Interfaces:**
- Consumes: `SpotifyLogin.state()`, `tryCookie`, `setStateListener`; `OwnerSlashCommand`.
- Produces:
  - DM text (sent once at startup when state is `NO_COOKIE` or `COOKIE_REJECTED`, and once per transition to `COOKIE_REJECTED` while running): `"Spotify login is on but the bot isn't logged in. Use a spare Spotify account, not your main one.\n1) Log into open.spotify.com in a browser.\n2) Copy the sp_dc cookie: https://arif-banai.github.io/MusicBot/features/spotify/#logging-in\n3) Press Log in to Spotify below."` with button `spotify_login` labelled `Log in to Spotify`.
  - `SpotifyLoginSlashCmd extends OwnerSlashCommand`: name `spotify`, one subcommand `login`, `defaultPermissions = DefaultMemberPermissions.DISABLED` so only admins see it, owner check from the base class; opens the modal.
  - Modal `spotify_login_modal` with one short text input `spotify_cookie` (`"sp_dc cookie"`, required). On submit (owner check again): `tryCookie` → `OK` → ephemeral `"Logged in. Private Spotify playlists and Liked Songs now work."`; else ephemeral `"Spotify didn't accept that cookie (<reason>). Nothing was saved."`. The value is never echoed.
  - `/debug` line: `Spotify: disabled` | `enabled (login off)` | `enabled (login: <state>, cookie file present|absent)`.
  - `SECRET_OUTDATED` logs `"Spotify login needs updated Spotify values (turn on playback.spotify.autoUpdate or update the bot); the cookie is fine."` and does not DM.

- [ ] **Step 1: Write the failing tests:** startup DM sent when login on and `NO_COOKIE`, not when `OK` or login off; button by non-owner → ephemeral refusal, no modal; modal submit with good cookie → file written + success reply; bad cookie → no file + failure reply; reply text never contains the submitted value; debug line formats for each state; `COOKIE_REJECTED` transition DMs once (not on every request).
- [ ] **Step 2: Run** `mvn -q test -Dtest='SpotifyLoginFlowTest,StartupLifecycleListenerTest'` — Expected: failures.
- [ ] **Step 3: Implement.**
- [ ] **Step 4: Run** `mvn -q test` — Expected: PASS.
- [ ] **Step 5: Commit** `feat(spotify): owner login via DM button, popup form and /spotify login`

---

### Task 12: Opt-in auto-update of Spotify values

**Files:**
- Create: `audio/spotify/SpotifyWebValuesUpdater.java`
- Modify: `audio/spotify/SpotifyService.java` (start only when `isSpotifyAutoUpdate()`), `SpotifyWebValuesProvider` refresh hook wiring
- Test: `unit/spotify/SpotifyWebValuesUpdaterTest.java` (MockWebServer)

**Interfaces:**
- Consumes: `SpotifyWebValues.parse`, `SpotifyWebValuesProvider.offer/setRefreshHook`, the proxy used by `OtherUtil.getLatestVersion(url, proxy)` when `proxy.github` is on.
- Produces: `SpotifyWebValuesUpdater(SpotifyWebValuesProvider provider, URI source, @Nullable java.net.Proxy proxy, LongSupplier clockMs)`; `void start(ScheduledExecutorService scheduler)` (fetch now, then every 24 h); `void refreshSoon()` (early fetch, at most once per 10 min — the provider's refresh hook); `boolean fetchOnce()`.

- [ ] **Step 1: Write the failing tests:** newer remote accepted; older/equal ignored; invalid JSON ignored with one WARN; unreachable → previous values kept; `refreshSoon` twice within 10 min → one request; `noFetchWhenDisabled` (`SpotifyService` built with `autoUpdate=false` makes zero requests to the mock server).
- [ ] **Step 2: Run** `mvn -q test -Dtest=SpotifyWebValuesUpdaterTest` — Expected: compile failure.
- [ ] **Step 3: Implement** with `java.net.http.HttpClient` (or okhttp, whichever `OtherUtil.getLatestVersion` already uses) and the proxy when `config.proxyGithub()`.
- [ ] **Step 4: Run** `mvn -q test` — Expected: PASS.
- [ ] **Step 5: Commit** `feat(spotify): optional daily update of Spotify values`

---

### Task 13: Daily CI check for the values file

**Files:**
- Create: `scripts/spotify_values_check.py`, `scripts/tests/test_spotify_values_check.py`, `scripts/tests/fixtures/` (copy `webplayer-bundle-sample.js` from Task 3)
- Create: `.github/workflows/spotify-values-check.yml`

**Interfaces:**
- Produces: `python scripts/spotify_values_check.py --values src/main/resources/spotify/web-values.json [--write] [--bundle-file PATH]`. Fetches `https://open.spotify.com`, finds the web-player script(s), extracts the operation hashes for the operation names in the values file and the TOTP secret list. Exit codes: `0` = up to date; `10` = differs (with `--write`, rewrites the file with `version + 1`, keeping key order); `20` = couldn't find one or more values (prints which). Standard library only (`urllib`, `re`, `json`). Never logs in.
- Workflow: `on: schedule: - cron: "17 6 * * *"` and `workflow_dispatch`; steps: checkout, `python -m pytest scripts/tests -q`, run the script with `--write`; on exit 10 open/update a PR from branch `chore/spotify-values` titled `chore: update Spotify web values` (body includes the script output), skipping if one is already open; on exit 20 open an issue titled `Spotify values check: values not found` labelled `spotify-values`, skipping if an open issue with that label exists. Use `gh` with `GITHUB_TOKEN` and `permissions: contents: write, pull-requests: write, issues: write`.

- [ ] **Step 1: Write the failing pytest tests:** against the fixture bundle: same values → exit 0; one hash changed in the values file → exit 10 and, with `--write`, file updated with version+1; a bundle missing an operation → exit 20 naming it.
- [ ] **Step 2: Run** `python -m pytest scripts/tests -q` — Expected: fail (script missing).
- [ ] **Step 3: Implement** script and workflow.
- [ ] **Step 4: Run** `python -m pytest scripts/tests -q` — Expected: PASS. Then live: `python scripts/spotify_values_check.py --values src/main/resources/spotify/web-values.json` — Expected: exit 0 (values captured in Task 3 are current). Validate the workflow YAML with `actionlint` if available.
- [ ] **Step 5: Commit** `ci: daily check that Spotify web values are current`

---

### Task 14: Docs

**Files:**
- Create: `website/docs/features/spotify.md` (anchors `#turning-it-on`, `#how-songs-are-matched`, `#picking-a-match`, `#logging-in`, `#what-login-unlocks`, `#keeping-spotify-working`)
- Modify: `website/mkdocs.yml` (nav entry `Spotify links: features/spotify.md` after the yt-dlp entry, line ~87), `website/docs/help/faq.md` ("Can I play Spotify links?" → yes, link the page), `website/docs/features/sources.md`, `website/llms.txt` if it lists features, `README.md`, `docs/ARCHITECTURE.md` (new `audio/spotify` package and the `playPrepared` swap)
- Test: `website/tests/` (run the existing suite; add a case to `test_content.py` only if it enumerates feature pages)

- [ ] **Step 1:** Write the page from spec §1, §3, §4, §5, §5b, §6: config block, what's supported, matching and the pick menu, login steps (spare account; how to copy `sp_dc` in Chrome/Firefox dev tools; the popup form; creating `spotifycookie.txt` by hand on Docker/Unraid; `CONFIG_FORCE_playback_spotify_enabled=true` for containers), what login unlocks (leave a `TODO(live-check)` marker on the "someone else's private playlist" sentence for Task 15 to settle), `autoUpdate` and patch releases. No ToS disclaimers.
- [ ] **Step 2: Run** the site tests the way `docs.yml` does (`pip install -r website/requirements.txt` then `python -m pytest website/tests -q` and `mkdocs build --strict -f website/mkdocs.yml`) — Expected: PASS.
- [ ] **Step 3: Commit** `docs: Spotify links`

---

### Task 15: Live check and PR

**Files:**
- Modify: `website/docs/features/spotify.md` (resolve the `TODO(live-check)`)

- [ ] **Step 1:** Run the bot from the worktree with `playback.spotify.enabled = true`, `login = true`, on a test server. Check each item in spec §9 "Manual live check" and record pass/fail in the PR description: public track; album; Spotify-owned playlist; user-made playlist >100 songs (`4YpAPlXAVfWMMAPwGoSSHf`); private playlist without login (message) and with login; someone else's private playlist with login (write the result into the docs); `spotify:liked`; an unsure match picked via the menu; one left unanswered (skipped at its turn); `/playnext` with a Spotify link; a saved playlist file with Spotify links; Spotify off → "turned off" reply; `/debug` line; yt-dlp library Always mode downloads the picked video.
- [ ] **Step 2: Run** `mvn -q verify` — Expected: BUILD SUCCESS.
- [ ] **Step 3: Commit** `docs(spotify): record live-check results`
- [ ] **Step 4:** Push `feature/spotify` and open the PR (template: check `.github/` for `pull_request_template.md`). Description: what it does, the `AudioSource` deviation (Task 7), live-check results, and the thanks line: "Spotify link parsing and its tests are based on Fabrício's (@347fabricio) work in #77." No `Co-authored-by`.
- [ ] **Step 5:** Draft the #77 comment (thanks, why it was rebuilt as a Java audio source, link to the new PR, invite review) and **show it to the owner before posting**; after approval post it and close #77.
- [ ] **Step 6:** Note the follow-up (spec §7): Unraid template Spotify toggle + Unraid/Docker docs line, after merge.
