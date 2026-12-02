# Spotify support: design

Status: draft for owner approval
Date: 2026-12-02
Replaces: PR #77 by Fabrício (@347fabricio), which this work takes over and credits

## Why

Users keep asking to paste Spotify links into the bot, mostly playlists (issue #59: "Easier
playlists", "Doesn't play the music video MP3"). The docs FAQ currently answers "Can I play
Spotify links?" with "Not today". PR #77 proved the idea works but was built as a special case
inside `/play` around a Python helper; this design rebuilds it as a normal audio source.

Spotify audio can't be streamed to the bot, so the bot reads **what** is in a Spotify link
(song title, artists, length) from Spotify and plays **the same song** from YouTube.

## Goals

- A bot owner turns Spotify on with one config switch, and Spotify track, album and playlist
  links then work with no further setup, on every install type (jar, Docker, Unraid, Pterodactyl).
- Pasting a playlist link queues the whole playlist at once, showing Spotify's song names.
- The song that plays is the actual recording, not the music video, a live version, a cover,
  or a sped-up/nightcore upload, whenever YouTube has it.
- Public Spotify content needs no Spotify account.
- Optionally, the owner can log the bot into a Spotify account so private playlists work.
- Spotify links work everywhere a song link works: `/play`, `/playnext`, the text commands,
  saved playlist files and the autoplaylist.

## Non-goals (for this version)

- Podcast episodes and shows, artist pages, Spotify search (`spsearch:`) and recommendations.
- "Liked Songs" (it has no shareable link; possible follow-up once login exists).
- Playing audio from Spotify itself.
- An interactive "pick which YouTube result" menu (PR #77's `use_search_selection` is unrelated
  to Spotify and is dropped from this work).

## Anti-goals (would make it a failure even if it "works")

- Firing one YouTube search per playlist song when the playlist is pasted. YouTube already
  blocks this bot aggressively; a 500-song playlist must not cause 500 searches up front.
- Requiring Python or any other extra runtime or service.
- Putting a Spotify cookie or token in `config.txt`, the logs, `/debug` output or Discord chat.
- Spotify breaking (Spotify changes its web player regularly) affecting anything other than
  Spotify links.
- Playing a clearly wrong song rather than skipping with a message.

## Constraints and evidence

Checked 2026-12-01/02:

- **Official Spotify Web API is not usable for this.** Since the February/March 2026 changes,
  Development Mode apps require the app owner to have Spotify Premium, and playlist contents are
  only returned for playlists the user owns or collaborates on (inference: a client-credentials
  app can't read other people's public playlists). Extended quota is not available to individuals.
- **LavaSrc 4.8.3 does not work without credentials.** Tested with lavaplayer 2.2.7 and no
  client id/secret: tracks and albums failed with "Failed to retrieve secret from Spotify";
  Spotify-owned playlists were refused ("no longer accessible via anonymous tokens"). It needs a
  Premium developer app plus a separate token service. Rejected.
- **Spotify's public web pages work without login.** PR #77's script (via the `spotifyscraper`
  Python library 3.9.2) fetched tracks and Spotify-owned playlists of 50 and 150 tracks (paging
  past 100) in about 1–2 s, with no account. Albums failed through PR #77's script only because
  it passed an argument the library doesn't accept; called correctly, an 18-track album loaded in
  0.4 s with no account. User-made public playlists also load fully with no account: 118, 229 and
  303 songs in 1.3–1.8 s (2026-12-02). So everything in the goals works without login today.
- **How that works** (from reading `spotifyscraper`'s source): the public embed page
  (`open.spotify.com/embed/{type}/{id}`) yields an anonymous access token; full metadata and
  paging come from the web player's GraphQL endpoint (`api-partner.spotify.com/pathfinder/v1/query`)
  using "persisted queries" identified by an operation name plus a sha256 hash. Spotify changes
  those hashes from time to time.
- **Logged-in access** exchanges the `sp_dc` browser cookie for a short-lived (about 1 hour)
  token at `open.spotify.com/api/token`, which requires a TOTP code built from a secret embedded
  in Spotify's web-player bundle. Spotify rotates that secret from time to time. The cookie itself
  lasts months.
- The project already has an in-house scraping source (`audio/bilibili`, including `WbiSigner`
  for Bilibili's rotating keys), a lazy delegating track (`ytdlp/LibraryAudioTrack`), a song
  matcher (`ytdlp/SongMatcher`), a token file precedent (`youtubetoken.txt`) and owner DMs at
  startup (`StartupLifecycleListener`).

## Approaches considered

| | How | Trade-off | Verdict |
|---|---|---|---|
| **A. Python helper** | Keep PR #77's script and the `spotifyscraper` library, run through the existing `ProcessRunner`. | The library's maintainer tracks Spotify changes, but every install needs Python + pip (about +50 MB Docker image; manual setup for jar/Unraid/egg users), ~1 s Python startup per lookup, and the library still breaks (albums today). | Not chosen |
| **B. Java in the bot** | Our own small Spotify reader inside the bot, like the Bilibili source. | Zero setup everywhere, fast, no new runtime. We own breakage when Spotify changes query hashes or the login secret, softened by a refreshable values file (below). | **Chosen by the owner** |
| C. LavaSrc | Library source manager with Spotify mirroring. | Needs a Premium developer app and a token service; failed without them. | Rejected |

## Decisions made by the owner

1. Spotify is off by default, behind a config switch.
2. Public tracks, albums and playlists work without any Spotify account.
3. Optional Spotify login, turned on with a separate config switch.
4. The login cookie is **never** in the config: it lives in its own file next to the bot,
   `spotifycookie.txt`, like `youtubetoken.txt` today.
5. The cookie gets into that file through a **popup form in Discord** that the owner opens; the
   owner can also create the file by hand (useful on Docker/Unraid).
6. Backend: **Java inside the bot** (approach B).
7. Take over PR #77 and credit Fabrício.
8. Once the bot picks a YouTube video for a Spotify song, the yt-dlp library treats it exactly
   like a pasted YouTube link (no auto-play of merely similar library songs).

## Design

### 1. Configuration

Proposed (designer's call; names follow existing `reference.conf` style):

```hocon
playback {
  spotify {
    # Play Spotify track, album and playlist links. The bot reads the song list from
    # Spotify and plays each song from YouTube.
    enabled = false

    # Log into a Spotify account so private playlists work. The bot DMs the owner how to
    # log in; the login is kept in spotifycookie.txt next to the bot (delete it to log out).
    # Use a spare Spotify account, not your main one.
    login = false

    # Most songs to load from one Spotify playlist or album.
    maxTracks = 1000
  }
}
```

- `enabled = false` means the Spotify source is not registered at all: no network calls, no
  startup checks, no DMs.
- Spotify is added to `AudioSource` (config name `spotify`) so it registers through the normal
  path, but its on/off switch is `playback.spotify.enabled` (default false) rather than
  `audioSources.spotify` defaulting to true like the others. Builder: wire this so an existing
  config without the key stays off, and make config migration add the commented block.
- No `audioSources.spotify` key is added, to avoid two switches for one thing.

### 2. Components

New package `com.jagrosh.jmusicbot.audio.spotify`, modelled on `audio/bilibili`:

| Class | Job |
|---|---|
| `SpotifyLink` | Parses a user's input into `(type, id)`. Accepts `open.spotify.com/{track,album,playlist}/{id}`, locale paths (`/intl-xx/`), `?si=` and other query strings, and `spotify:{type}:{id}` URIs. Checks the host properly (not a substring match) and that the id is 22 base-62 characters. Ported from Fabrício's `SpotifyParser` and its tests; episode/artist links return "not supported" rather than null so the user gets a clear message. |
| `SpotifyWebValues` | The values Spotify changes: persisted-query operation names and hashes, and the login TOTP secret(s) with their version numbers. Loaded from a bundled JSON resource; see section 6 for refresh/override. |
| `SpotifyApiClient` | HTTP only, via lavaplayer's `HttpInterfaceManager` like `BilibiliApiClient` (so the existing proxy settings apply). Gets and caches the anonymous token from the embed page; runs the persisted queries for track, album and playlist, paging until done or `maxTracks`; uses the logged-in token instead when login is on and working. Retries once with a fresh token on 401. Returns plain records, no lavaplayer types. |
| `SpotifyResponseParser` | Turns the JSON into records `SpotifySong(id, title, artists, lengthMs, isrc?, artworkUrl?)` and `SpotifyCollection(name, owner, songs)`. Pure functions, tested against saved response fixtures. Skips unavailable/local/empty entries rather than failing the whole list. |
| `SpotifyLogin` | Owns `spotifycookie.txt` (via `OtherUtil.getPath`): reads it, exchanges the cookie for a token using the TOTP secret, caches the token until shortly before it expires, and reports state (`OFF`, `NO_COOKIE`, `OK`, `COOKIE_REJECTED`, `SECRET_OUTDATED`). Never logs or prints the cookie or token. |
| `SpotifyAudioSourceManager` | lavaplayer `AudioSourceManager`. `loadItem` recognises Spotify links via `SpotifyLink` and returns: a `SpotifyAudioTrack` for a track, or a `BasicAudioPlaylist` of `SpotifyAudioTrack`s for an album or playlist. Ignores everything else (returns null) so other sources are unaffected. Implements `encodeTrack`/`decodeTrack`. |
| `SpotifyAudioTrack` | A `DelegatedAudioTrack` whose info is the Spotify song (title, artists joined, length, Spotify URL, artwork). It finds and plays the YouTube recording only when it starts playing (section 3). |
| `SpotifyMatchResolver` | Given a `SpotifySong`, searches YouTube and picks the best result with `SongMatcher` (section 3). Has a small in-memory cache: Spotify song id → chosen YouTube video id. |

The old PR's classes (`SpotifyBridge`, `PythonScriptManager`, `scraper.py`, `SpotifyBulkLoader`,
`SpotifyPlaylistPromptHandler`, `SpotifyTrackMatcher`, `SpotifyCache`, `PlaylistExecutionTimer`)
and its changes to `MusicService.play()` and `AudioLoadResultHandlers` are not carried over.
Because Spotify links become a normal source, `/play`, `/playnext`, text commands, saved
playlists and the autoplaylist work without touching those classes.

### 3. Playing a Spotify song (lazy, at play time)

**Owner decision: once a YouTube video is picked, it is treated exactly like a pasted YouTube
link.** It goes through `YtDlpService.prepareForPlayback` like any YouTube track: it plays from
disk if that exact video is in the yt-dlp library, Always-download and prompt modes apply, and
"Switch" suggestions behave as today. Similar-looking library songs are **not** auto-played.

That means the YouTube video must be picked **before** `prepareForPlayback` runs, not inside
`SpotifyAudioTrack.process()`. So, when `AudioHandler` is about to play a queued
`SpotifyAudioTrack`:

1. **Picked already?** Use the YouTube video picked by prefetch (below) or earlier in this run.
2. **Otherwise pick it now** (steps 3–4 below), without blocking a JDA thread or the lavaplayer
   event thread for the duration of a search: builder's choice of mechanism (for example, resolve
   asynchronously and start playback when done). A short "finding *Song* on YouTube…" status is fine.
3. Hand the picked YouTube track to `prepareForPlayback` and play it as usual. The queue,
   now-playing and history still show the Spotify song's name and artists and link to the
   Spotify song (builder: carry the Spotify song alongside the YouTube track, e.g. in user data or
   a thin wrapper, the same way `LibraryAudioTrack` keeps the original track's info).

`SpotifyAudioTrack.process()` keeps a fallback (pick and delegate) for any path that plays a
track without going through `AudioHandler`.

Picking the YouTube video:

1. **Cached match.** If this Spotify song was matched before in this run, use that YouTube video.
2. **Search.** Otherwise search YouTube (`ytsearch:` through the normal player manager, so the
   YouTube source's existing client/OAuth setup applies) for `"<first artist> - <title>"`. Score
   the results with `SongMatcher.song(...)` / `SongMatcher.score(...)`:
   - lengths must agree within `SongMatcher.toleranceMs`;
   - version words must agree (a studio song never matches "live", "sped up", "nightcore",
     "cover", "karaoke", "instrumental" and so on, unless the Spotify title has the same word);
   - an exact ISRC match wins if both sides have one (YouTube results usually don't);
   - among passing results, prefer the highest score; ties go to "- Topic" channels, then
     official artist channels, then "Official Audio" uploads over music videos.
   If nothing passes, try once more with `"<title> <all artists>"`. If still nothing passes,
   fail the track (below).

**Prefetch:** when any song starts playing and the next queued song is a Spotify song, pick its
YouTube video in the background (no audio), so the gap between songs stays as short as for
YouTube. Only one song ahead, per guild. Pasting a playlist still causes no YouTube searches.

**Can't find it:** post "Couldn't find *Song* by *Artist* on YouTube, skipping." in the
channel the track was requested from, record it like other track errors, and move on to the next
song. In the `process()` fallback, throw a `FriendlyException` (severity COMMON) rather than
return: see the comment in `LibraryAudioTrack.process`.

**Stopping:** a `/stop`, `/skip` or leave while a song's YouTube video is being picked cancels
that pick and plays nothing; a stale pick that finishes late must not start playback. In the
`process()` fallback, an interrupt returns quietly with the flag restored, like
`LibraryAudioTrack`.

**Repeat/clone:** repeating a Spotify song reuses its picked YouTube video; it never searches
again in the same run.

### 4. Loading a playlist or album

- The source manager loads the whole list (up to `maxTracks`) from Spotify in one go: about one
  request per 100 songs (exact page size is the builder's to confirm). No YouTube calls happen.
- The existing playlist flow then queues it and replies as it does for YouTube playlists
  ("Found playlist **Name** with `N` entries; added to the queue!"). Queue, now-playing and
  history show Spotify's title and artists and link to the Spotify song.
- `maxTrackSeconds` applies using Spotify's length, so overlong songs are dropped at load like
  YouTube ones.
- Order is preserved; shuffle and the other queue commands work as usual because these are normal
  tracks.

### 5. Errors the user can see

| Situation | Reply |
|---|---|
| Spotify off, Spotify link pasted | Builder's call, but not a confusing "no matches": "Spotify links are turned off on this bot." (The bot can recognise the link without the source registered.) |
| Episode, show or artist link | "Spotify podcasts and artist pages aren't supported yet. Paste a track, album or playlist." |
| Private or missing playlist, login off | "That Spotify playlist is private or doesn't exist. Make it public, or the bot owner can turn on Spotify login." |
| Private playlist, login on but not working | Same, plus the owner gets the login DM (section 5b). |
| Spotify changed something (persisted query rejected, parsing failed) | "Couldn't read that Spotify link right now." Logged once at WARN with the operation name and a hint to update; not repeated per request. |
| Spotify rate limit | "Spotify is rate-limiting the bot, try again in a minute." |
| A queued song can't be found on YouTube | Skipped with the message in section 3. |

### 5b. Spotify login

Only when `playback.spotify.login = true`.

- **Storage:** `spotifycookie.txt` next to the bot (same folder logic as `youtubetoken.txt`).
  Contains only the `sp_dc` value. Created with owner-only file permissions where the OS allows.
  Delete it to log out. `/debug` shows only whether it exists and the login state, never the value.
- **Startup:** if there's no cookie, or the cookie is rejected, the bot DMs the owner once:
  "Spotify login is on but the bot isn't logged in. Use a spare Spotify account, not your main
  one. 1) Log into open.spotify.com in a browser. 2) Copy the `sp_dc` cookie (link to a how-to on
  the docs site). 3) Press **Log in to Spotify** below." The DM has a **Log in to Spotify** button.
- **Popup form:** the button (and an owner-only `/spotify login` command, for when the DM is
  gone) opens a Discord modal with one text box for the cookie. On submit, the bot tries the
  token exchange first; only if it works does it save the file and reply (visible only to the
  owner) "Logged in. Private Spotify playlists now work." On failure it replies with the reason
  and saves nothing. The value is never echoed back. Builder: check how modals are handled today
  (`SettingsInteractionListener`, `LibraryInteractionListener`) and follow the component-id
  conventions in `listener/interaction`.
- **While running:** tokens refresh automatically. If the cookie is rejected, the bot logs it,
  DMs the owner once (same DM as startup), and carries on without login (public links still work).
  If the TOTP secret is outdated (`SECRET_OUTDATED`), the log says the bot needs a Spotify values
  update (section 6), not a new cookie.
- **Without Discord:** an owner on Docker/Unraid can create `spotifycookie.txt` by hand; the bot
  reads it at startup and when `/spotify login` is used.

### 6. Values Spotify changes

Spotify changes (a) the persisted-query hashes and (b) the login TOTP secret occasionally. To
fix that without a new release:

- The values live in a bundled `src/main/resources/spotify/web-values.json`
  (`{ "version": n, "operations": { "getTrack": "<sha256>", ... }, "totp": [{ "v": 61, "secret": "..." }] }`).
- The same file is kept in the repository at a fixed path. When Spotify is enabled, the bot
  fetches it from GitHub once at startup and then at most once a day (honouring `proxy.github`),
  and uses it if its `version` is newer than what it has. It's data only and strictly validated;
  a bad or unreachable file is ignored and the previous values are kept.
- An owner can drop a `spotify-values.json` next to the bot to override both, for emergencies.
- When Spotify rejects a persisted query (`PersistedQueryNotFound`) or the TOTP version, the bot
  triggers one early re-fetch before reporting the error.

Builder: confirm the exact operation names/hashes and the TOTP construction from the current web
player (the `spotifyscraper` source is a useful reference for both).

### 7. Docs and housekeeping

- Website: new `features/spotify.md` (turning it on, how matching works, login steps with a
  screenshot of finding `sp_dc`); update `help/faq.md` ("Can I play Spotify links?"),
  `features/sources.md`, `README.md` and `docs/ARCHITECTURE.md` (new package).
- `reference.conf` comments as above. No terms-of-service disclaimers in docs or config comments.
- Keep public text brief about how YouTube is reached.

### 8. Testing

- `SpotifyLink`: Fabrício's `SpotifyParserTest` cases, ported, plus unsupported types.
- `SpotifyResponseParser`: saved JSON fixtures for a track, an album, a playlist page, a playlist
  with unavailable/local entries, and an error response. No live Spotify calls in CI.
- `SpotifyMatchResolver`: lists of fake YouTube results covering Topic vs music video, live,
  sped-up, cover, wrong artist with the same title, length far off, nothing passing. Fabrício's
  `SpotifyTrackMatcherTest` scenarios become cases here.
- `SpotifyAudioTrack`: resolves at play time; throws (not returns) when nothing matches; returns
  quietly on interrupt; clone keeps the match.
- `SpotifyLogin`: token caching and refresh with a fake clock; rejected cookie; missing file;
  never logs the value.
- `SpotifyWebValues`: bundled load, newer remote wins, older/invalid remote ignored, local override.
- Config: off by default; existing configs migrate with Spotify off.
- Manual live check before merge: a public track, an album, a Spotify-owned playlist, a user-made
  public playlist over 100 songs, a private playlist with and without login, and `/playnext` plus
  a saved playlist file containing Spotify links.

### 9. Credit

- Commits that port Fabrício's code (`SpotifyLink` and its tests, matcher test scenarios) carry a
  `Co-authored-by: Fabrício <118623999+347fabricio@users.noreply.github.com>` trailer.
- The PR description thanks him and links PR #77. After the owner approves, PR #77 gets a comment
  explaining the rebuild and is closed in favour of the new PR.

## Left to the builder

- Exact persisted-query operation names, hashes and response shapes; page size; ISRC availability.
- How `AudioHandler` picks the YouTube video before `prepareForPlayback` without blocking JDA or lavaplayer threads, and how the Spotify song travels with the picked track for display.
- The modal/button wiring and component ids.
- HTTP headers/user agent, and throttling of Spotify requests (start with a simple per-bot limit
  like `BilibiliRequestThrottle` if testing shows it's needed).
- Track encoding format for `encodeTrack`/`decodeTrack`.
- Wording of messages, within the intent above.
