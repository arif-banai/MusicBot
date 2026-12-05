# Spotify support: design

Status: draft for owner approval (revision 2, after design review)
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

- A bot owner turns Spotify on with one config switch, and Spotify links then work with no
  further setup, on every install type (jar, Docker, Unraid, Pterodactyl).
- Supported in this version: tracks, albums, public playlists, and, with the optional Spotify
  login, private playlists and Liked Songs.
- Pasting a playlist link queues the whole playlist at once, showing Spotify's song names.
- The song that plays is the actual recording, not the music video, a live version, a cover,
  or a sped-up/nightcore upload, whenever YouTube has it. When the bot isn't sure, people pick.
- Public Spotify content needs no Spotify account.
- Spotify links work everywhere a song link works: `/play`, `/playnext`, the text commands,
  saved playlist files and the autoplaylist.
- When Spotify changes its web player, a fix reaches bots without code changes.

## Non-goals (for this version)

- Podcast episodes and shows, and artist pages. Pasting one gets "not supported yet".
- Spotify search (`spsearch:`) and recommendations.
- Playing audio from Spotify itself.
- A general "pick which YouTube result" menu for ordinary searches (PR #77's
  `use_search_selection` is unrelated to Spotify and is dropped).

## Anti-goals (would make it a failure even if it "works")

- Firing one YouTube search per playlist song when the playlist is pasted. YouTube already
  blocks this bot aggressively; a 500-song playlist must not cause 500 searches up front.
- Requiring Python or any other extra runtime or service.
- Putting a Spotify cookie or token in `config.txt`, the logs, `/debug` output or Discord chat.
- Spotify breaking (Spotify changes its web player regularly) affecting anything other than
  Spotify links.
- Playing a guessed, possibly wrong song. Unsure matches are asked about or skipped, never guessed.
- The queue sitting silent waiting for someone to answer a menu.
- Running the bot, or logging into Spotify, inside CI.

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
- **Spotify's public web pages work without login.** Using the `spotifyscraper` Python library
  3.9.2 (as a test tool only): tracks, an 18-track album (0.4 s), Spotify-owned playlists of 50
  and 150 tracks, and user-made public playlists of 118, 229 and 303 songs (1.3–1.8 s, paging past
  100) all loaded with no account. PR #77's album failure was its script passing an unsupported
  argument, not a Spotify limit.
- **How that works** (from reading `spotifyscraper`'s source, used as a reference only; nothing
  from it ships): the public embed page (`open.spotify.com/embed/{type}/{id}`) yields an anonymous
  access token; full metadata and paging come from the web player's GraphQL endpoint
  (`api-partner.spotify.com/pathfinder/v1/query`) using "persisted queries" identified by an
  operation name plus a sha256 hash. Spotify changes those hashes from time to time.
- **Logged-in access** exchanges the `sp_dc` browser cookie for a short-lived (about 1 hour)
  token at `open.spotify.com/api/token`, which requires a TOTP code built from a secret embedded
  in Spotify's web-player code. Spotify rotates that secret from time to time. The cookie itself
  lasts months.
- The project already has an in-house scraping source (`audio/bilibili`, including `WbiSigner`
  for Bilibili's rotating keys), a lazy delegating track (`ytdlp/LibraryAudioTrack`), a song
  matcher (`ytdlp/SongMatcher`), match suggestions (`ytdlp/MatchSuggestions`), a select-menu search
  (`SearchSlashCmd`), a token-file precedent (`youtubetoken.txt`), owner DMs at startup
  (`StartupLifecycleListener`), and environment-variable config overrides
  (`CONFIG_FORCE_<path>`, `EnvironmentOverrides`).
- The repository squash-merges PRs, so `Co-authored-by` trailers on any commit end up on the whole
  squashed commit.

## Approaches considered

| | How | Trade-off | Verdict |
|---|---|---|---|
| **A. Python helper** | Keep PR #77's script and the `spotifyscraper` library, run through the existing `ProcessRunner`. | The library's maintainer tracks Spotify changes, but every install needs Python + pip (about +50 MB Docker image; manual setup for jar/Unraid/egg users) and ~1 s Python startup per lookup. | Not chosen |
| **B. Java in the bot** | Our own small Spotify reader inside the bot, like the Bilibili source. | Zero setup everywhere, fast, no new runtime. We own breakage when Spotify changes query hashes or the login secret, handled by a values file, a CI check and optional auto-update (section 6). | **Chosen by the owner** |
| C. LavaSrc | Library source manager with Spotify mirroring. | Needs a Premium developer app and a token service; failed without them. | Rejected |

## Decisions made by the owner

1. Spotify is off by default, behind a config switch.
2. Public tracks, albums and playlists work without any Spotify account.
3. Optional Spotify login, behind its own config switch, ships in the same PR. Features that need
   login (private playlists, Liked Songs) are in this version.
4. The login cookie is **never** in the config: it lives in its own file, `spotifycookie.txt`,
   like `youtubetoken.txt` today.
5. The cookie gets into that file through a **popup form in Discord**, opened from a button in
   the owner's DM or a hidden, owner-only `/spotify login`; the owner can also create the file by hand.
6. Backend: **Java inside the bot** (approach B).
7. Once the bot picks a YouTube video for a Spotify song, the yt-dlp library treats it exactly
   like a pasted YouTube link (no auto-play of merely similar library songs).
8. When there's no single confident YouTube match, the bot offers a choice of up to 5 candidates
   in a menu (details in section 3), rather than guessing.
9. Everything ships as **one PR**, including the values file, the CI check and the auto-update setting.
10. A daily GitHub Action only checks whether the values file is out of date (it never runs the
    bot or logs in) and opens a fix PR, or an issue if it can't find the values.
11. Auto-update of the values file in running bots is opt-in, off by default.
12. Podcasts and artist pages wait for a later version.
13. Credit Fabrício on the files built from his code, not on the whole PR (section 8).

## Design

### 1. Configuration

```hocon
playback {
  spotify {
    # Play Spotify track, album and playlist links. The bot reads the song list from
    # Spotify and plays each song from YouTube.
    enabled = false

    # Log into a Spotify account so private playlists and Liked Songs (spotify:liked) work.
    # The bot DMs the owner how to log in; the login is kept in spotifycookie.txt next to the
    # bot (delete it to log out). Use a spare Spotify account, not your main one.
    login = false

    # Most songs to load from one Spotify playlist, album or Liked Songs.
    maxTracks = 1000

    # When the bot isn't sure which YouTube video is the right song, show a menu so the
    # person who queued it (or a DJ) can pick. If false, unsure songs are skipped.
    askWhenUnsure = true

    # Download updated Spotify settings from the MusicBot GitHub repo once a day, so Spotify
    # keeps working between releases.
    autoUpdate = false
  }
}
```

- `enabled = false` means the Spotify source is not registered at all: no network calls, no
  startup checks, no DMs, no values fetch.
- There is no `audioSources.spotify` key; `playback.spotify.enabled` is the only switch. Spotify
  is still added to `AudioSource` (config name `spotify`) so it registers through the normal path.
  Builder: make an existing config without the block stay off, and make config migration add the
  commented block.
- Container users can already set any of these with `CONFIG_FORCE_playback_spotify_enabled=true`
  etc. (no new code needed).

### 2. Components

New package `com.jagrosh.jmusicbot.audio.spotify`, modelled on `audio/bilibili`:

| Class | Job |
|---|---|
| `SpotifyLink` | Parses a user's input into `(type, id)`. Accepts `open.spotify.com/{track,album,playlist}/{id}`, locale paths (`/intl-xx/`), `?si=` and other query strings, `spotify:{type}:{id}` URIs, and `spotify:liked`. Checks the host properly (not a substring match) and that the id is 22 base-62 characters. Episode, show and artist links parse as "unsupported" so the user gets a clear message. Ported from Fabrício's `SpotifyParser` and its tests. |
| `SpotifyWebValues` | The values Spotify changes: persisted-query operation names and hashes, and the login TOTP secret(s) with their version numbers. Loaded from the bundled resource, then the optional local override, then the optional auto-update (section 6). |
| `SpotifyApiClient` | HTTP only, via lavaplayer's `HttpInterfaceManager` like `BilibiliApiClient` (so the existing proxy settings apply). Gets and caches the anonymous token from the embed page; runs the persisted queries for track, album, playlist and Liked Songs, paging until done or `maxTracks`; uses the logged-in token when login is on and working (always for Liked Songs; for playlists when the anonymous read says private/missing). Retries once with a fresh token on 401. Returns plain records, no lavaplayer types. |
| `SpotifyResponseParser` | Turns the JSON into records `SpotifySong(id, title, artists, lengthMs, isrc?, artworkUrl?)` and `SpotifyCollection(name, owner, songs)`. Pure functions, tested against saved response fixtures. Skips unavailable/local/empty entries rather than failing the whole list. |
| `SpotifyLogin` | Owns `spotifycookie.txt` (via `OtherUtil.getPath`): reads it, exchanges the cookie for a token using the TOTP secret, caches the token until shortly before it expires, and reports state (`OFF`, `NO_COOKIE`, `OK`, `COOKIE_REJECTED`, `SECRET_OUTDATED`). Never logs or prints the cookie or token. |
| `SpotifyAudioSourceManager` | lavaplayer `AudioSourceManager`. `loadItem` recognises Spotify links via `SpotifyLink` and returns a `SpotifyAudioTrack` for a track, or a `BasicAudioPlaylist` of `SpotifyAudioTrack`s for an album, playlist or Liked Songs. Ignores everything else (returns null) so other sources are unaffected. Implements `encodeTrack`/`decodeTrack`. |
| `SpotifyAudioTrack` | A `DelegatedAudioTrack` whose info is the Spotify song (title, artists joined, length, Spotify URL, artwork). Normally replaced by its picked YouTube track before playback (section 3); its own `process()` is a fallback that picks and delegates. |
| `SpotifyMatchResolver` | Given a `SpotifySong`, searches YouTube and returns either a confident match, a list of candidates for the menu, or nothing (section 3). Consults the saved picks first. |
| `SpotifyMatchStore` | The saved picks: Spotify song id → YouTube video id, in `spotify-matches.json` next to the bot. Read at startup, written when someone picks. Deleting the file forgets the picks. |
| `SpotifyMatchPrompt` | The "pick a match" menu: posting, permission check, timeout/cleanup, and handing the choice back. Follows the component-id conventions in `listener/interaction`. |

The old PR's classes (`SpotifyBridge`, `PythonScriptManager`, `scraper.py`, `SpotifyBulkLoader`,
`SpotifyPlaylistPromptHandler`, `SpotifyTrackMatcher`, `SpotifyCache`, `PlaylistExecutionTimer`)
and its changes to `MusicService.play()` and `AudioLoadResultHandlers` are not carried over.
Because Spotify links become a normal source, `/play`, `/playnext`, text commands, saved
playlists and the autoplaylist work without touching those classes (saved playlists and the
autoplaylist just call `loadItemOrdered` on each line).

### 3. Playing a Spotify song

#### 3.1 Picked just before it plays, then treated like a YouTube link

The YouTube video is picked **before** `prepareForPlayback` runs, so that the picked video goes
through `YtDlpService.prepareForPlayback` like any YouTube track: it plays from disk if that exact
video is in the yt-dlp library, Always-download and prompt modes apply, and "Switch" suggestions
behave as today. Similar-looking library songs are not auto-played.

When `AudioHandler` is about to play a queued `SpotifyAudioTrack`:

1. **Picked already?** Use the video picked ahead of time (3.3), a saved pick (`SpotifyMatchStore`),
   or one picked earlier in this run.
2. **Otherwise pick it now** (3.2), without blocking a JDA thread or the lavaplayer event thread
   for the duration of a search (builder's choice of mechanism, e.g. resolve asynchronously and
   start playback when done). A short "finding *Song* on YouTube…" status is fine.
3. Hand the picked YouTube track to `prepareForPlayback` and play it as usual.

**What people see:** the queue, history and now-playing show the Spotify song's name and artists
and link to the Spotify song. Now-playing adds one small line naming the YouTube video actually
playing ("playing from YouTube: *title*"). Builder: carry the Spotify song alongside the picked
YouTube track (user data or a thin wrapper, the way `LibraryAudioTrack` keeps the original
track's info).

#### 3.2 Picking the YouTube video

1. **Saved or cached pick** → use it.
2. **Search** YouTube (`ytsearch:` through the normal player manager, so the YouTube source's
   existing client/OAuth setup applies) for `"<first artist> - <title>"`. Score the results with
   `SongMatcher.song(...)` / `SongMatcher.score(...)`:
   - lengths must agree within `SongMatcher.toleranceMs`;
   - version words must agree (a studio song never matches "live", "sped up", "nightcore",
     "cover", "karaoke", "instrumental" and so on, unless the Spotify title has the same word);
   - an exact ISRC match wins if both sides have one (YouTube results usually don't);
   - among passing results, prefer the highest score; ties go to "- Topic" channels, then
     official artist channels, then "Official Audio" uploads over music videos.
   If nothing passes, search once more with `"<title> <all artists>"`.
3. **Outcome:**
   - **One confident match** (passes, and clearly ahead of the rest; threshold is the builder's
     to tune and test) → that's the pick. It is not saved to the file (only human picks are).
   - **Not confident, but candidates exist** (results within the length tolerance, whether or not
     their version words agree) → ask (3.4) if `askWhenUnsure = true`; otherwise skip.
   - **Nothing even close in length** → skip with "Couldn't find *Song* by *Artist* on YouTube,
     skipping." No menu.

#### 3.3 One song ahead

When any song starts playing and the next queued song is a Spotify song, pick its video in the
background (3.2) while the current song plays. If that needs a person (3.4), the menu is posted
then. Only one song ahead per guild, so at most one menu is open per server at a time, even for a
300-song playlist. Pasting a playlist causes no YouTube searches. If the queue changes (skip,
remove, move, shuffle, stop), the pending pick for a song that is no longer next is dropped and its
menu closed.

#### 3.4 The "pick a match" menu

- Posted in the channel the song was requested from: "Not sure which YouTube video is *Song* by
  *Artist*. Pick one:" with a select menu of up to 5 candidates, best first. Each shows title,
  channel and length, tagged when the version differs ("live", "sped up", …). The last option is
  **Skip this song**.
- **Who can pick:** the person who queued the song, or anyone with the DJ role (same rule as the
  existing queue-control buttons). Others get an ephemeral "only the requester or a DJ can pick".
- **Asked one song ahead** (3.3); if nothing is playing yet (e.g. a single pasted track), it's
  asked immediately, like `/search`.
- **Not answered by the song's turn** → the song is skipped ("No one picked a match for *Song*,
  skipped."), the menu is closed, and the queue moves on. The queue never waits silently.
- **A pick** is saved to `spotify-matches.json`, so the same Spotify song never asks again, on any
  server, even after a restart.
- **Skip this song** removes it from the queue and closes the menu.
- Stop/leave/clear closes any open menu.

#### 3.5 Other playback details

- **Can't play it:** post the skip message in the request channel, record it like other track
  errors, and move on. In the `process()` fallback, throw a `FriendlyException` (severity COMMON)
  rather than return (see the comment in `LibraryAudioTrack.process`).
- **Stopping:** `/stop`, `/skip` or leaving while a pick is in progress cancels it and plays
  nothing; a pick that finishes late must not start playback. In the `process()` fallback, an
  interrupt returns quietly with the flag restored, like `LibraryAudioTrack`.
- **Repeat/clone:** repeating a Spotify song reuses its picked video; it never searches again in
  the same run.

### 4. Loading a playlist, album or Liked Songs

- The source manager loads the whole list (up to `maxTracks`) from Spotify in one go: about one
  request per 100 songs (exact page size is the builder's to confirm). No YouTube calls happen.
- The existing playlist flow then queues it and replies as it does for YouTube playlists.
- `maxTrackSeconds` applies using Spotify's length, so overlong songs are dropped at load like
  YouTube ones.
- Order is preserved; shuffle and the other queue commands work as usual because these are normal
  tracks.
- **Liked Songs:** `spotify:liked` loads the logged-in account's Liked Songs (newest first, like
  Spotify). With login off or not working, it replies that Liked Songs needs Spotify login.

### 5. Errors the user can see

| Situation | Reply |
|---|---|
| Spotify off, Spotify link pasted | "Spotify links are turned off on this bot." (The link is recognised without registering the source or making network calls.) |
| Episode, show or artist link | "Spotify podcasts and artist pages aren't supported yet. Paste a track, album or playlist." |
| Private or missing playlist, login off | "That Spotify playlist is private or doesn't exist. Make it public, or the bot owner can turn on Spotify login." |
| Private playlist, login on and working, still not readable | "The bot's Spotify account can't see that playlist. Share it with that account or make it public." |
| Login on but not working | Same as login off, plus the owner gets the login DM (5b). |
| `spotify:liked` without working login | "Liked Songs needs Spotify login, which isn't set up on this bot." |
| Spotify changed something (persisted query rejected, parsing failed) | "Couldn't read that Spotify link right now." Logged once at WARN with the operation name and a hint (update, or turn on `autoUpdate`); not repeated per request. |
| Spotify rate limit | "Spotify is rate-limiting the bot, try again in a minute." |
| A queued song can't be found / nobody picked | Skipped with the messages in section 3. |

### 5b. Spotify login

Only when `playback.spotify.login = true`.

- **What it unlocks:** private playlists that the logged-in account can see (its own, or ones
  shared with it as a collaborator), and that account's Liked Songs via `spotify:liked`. Not the
  Liked Songs or private playlists of whoever runs the command. Before writing the docs, test
  whether someone else's private playlist loads with login, and state the tested result.
- **Storage:** `spotifycookie.txt` next to the bot (same folder logic as `youtubetoken.txt`).
  Contains only the `sp_dc` value. Created with owner-only file permissions where the OS allows.
  Delete it to log out. `/debug` shows only whether it exists and the login state, never the value.
- **Startup:** if there's no cookie, or the cookie is rejected, the bot DMs the owner once:
  "Spotify login is on but the bot isn't logged in. Use a spare Spotify account, not your main
  one. 1) Log into open.spotify.com in a browser. 2) Copy the `sp_dc` cookie (link to a how-to on
  the docs site). 3) Press **Log in to Spotify** below." The DM has a **Log in to Spotify** button.
- **Popup form:** the button, and an owner-only `/spotify login` slash command (hidden from regular
  members through Discord's default command permissions, and checked against the owner id), open a
  Discord modal with one text box for the cookie. This is the bot's first owner slash command.
  On submit, the bot tries the token exchange first; only if it works does it save the file and
  reply (visible only to the owner) "Logged in. Private Spotify playlists and Liked Songs now
  work." On failure it replies with the reason and saves nothing. The value is never echoed back.
  Builder: follow how modals are handled today (`SettingsInteractionListener`,
  `LibraryInteractionListener`) and the component-id conventions in `listener/interaction`.
- **While running:** tokens refresh automatically. If the cookie is rejected, the bot logs it,
  DMs the owner once (same DM as startup), and carries on without login (public links still work).
  If the TOTP secret is outdated (`SECRET_OUTDATED`), the log says the Spotify values need an
  update (section 6), not a new cookie.
- **Without Discord:** an owner on Docker/Unraid can create `spotifycookie.txt` by hand; the bot
  reads it at startup and when `/spotify login` is used.

### 6. Values Spotify changes

Spotify occasionally changes (a) the persisted-query hashes and (b) the login TOTP secret. The
bot's copy of those values lives in one data file.

- **Bundled:** `src/main/resources/spotify/web-values.json`
  (`{ "version": n, "operations": { "<name>": "<sha256>", ... }, "totp": [{ "v": 61, "secret": "..." }] }`).
  The same file is kept in the repository at a fixed path; that repo copy is the source of truth.
- **Local override:** an owner can drop `spotify-values.json` next to the bot; it wins over the
  bundled copy. For emergencies.
- **Auto-update (opt-in, `autoUpdate = false` by default):** when on, the bot fetches the repo copy
  once at startup and at most once a day (honouring `proxy.github`), and uses it if its `version`
  is newer than what it has. It's data only and strictly validated; a bad or unreachable file is
  ignored and the previous values are kept. With auto-update on, a rejected persisted query or TOTP
  version triggers one early re-fetch before reporting the error. With it off, the bot never
  contacts GitHub for this.
- **Daily check (GitHub Action), ships in the same PR:**
  - A scheduled workflow runs a small script in `scripts/` (CI-only, not part of the bot). It
    reads Spotify's public web-player code, extracts the current operation hashes and TOTP
    secret(s), and compares them with the repo's values file. It does **not** load songs, run
    the bot, or log in, so no Spotify cookie is stored in GitHub.
  - If they differ: open a PR updating the file (and bumping `version`), for the owner to review
    and merge. Never auto-merge. Don't open a duplicate if one is already open.
  - If the values can't be found (Spotify reorganised its code): open an issue saying what wasn't
    found. Don't open a duplicate issue.
  - Builder: confirm how the hashes and TOTP secret appear in the web-player code (the
    `spotifyscraper` repo's TOTP refresh script and pathfinder module are useful references).
- **Getting fixes to default installs:** after merging one of those fix PRs, the owner starts a
  patch release through `make-release.yml` (manual, not automatic). Bots with `autoUpdate` on pick
  the fix up within a day without a release.

### 7. Docs and housekeeping

- Website: new `features/spotify.md` (turning it on, what's supported, how matching and the pick
  menu work, login steps with a screenshot of finding `sp_dc`, what login unlocks as tested,
  `autoUpdate`); update `help/faq.md` ("Can I play Spotify links?"), `features/sources.md`,
  `README.md` and `docs/ARCHITECTURE.md` (new package).
- `reference.conf` comments as above. No terms-of-service disclaimers in docs or config comments.
- Keep public text brief about how YouTube is reached.
- Follow-up after merge (separate, in the unraid-templates repo): an optional "Spotify links"
  toggle in the Unraid template, and a line in the Unraid/Docker docs about
  `CONFIG_FORCE_playback_spotify_enabled`.

### 8. Credit

The repository squash-merges, so `Co-authored-by` trailers would credit Fabrício with the whole PR.
Instead, no `Co-authored-by` anywhere, and:

- an `@author` tag for Fabrício on the files built from his code (`SpotifyLink` and its test,
  ported from his `SpotifyParser` / `SpotifyParserTest`; and the matcher test class that reuses
  his `SpotifyTrackMatcherTest` scenarios), alongside the existing `@author` style;
- a "Thanks" line in the PR description and the release notes ("Spotify link parsing and its tests
  are based on Fabrício's work in #77");
- a comment on #77, wording approved by the owner first, thanking him, explaining the rebuild,
  linking the new PR and inviting his review; then #77 is closed.

### 9. Testing

- `SpotifyLink`: Fabrício's `SpotifyParserTest` cases, ported, plus `spotify:liked` and the
  unsupported types.
- `SpotifyResponseParser`: saved JSON fixtures for a track, an album, a playlist page, a playlist
  with unavailable/local entries, Liked Songs, and an error response. No live Spotify calls in CI.
- `SpotifyMatchResolver`: fake YouTube results covering Topic vs music video, live, sped-up, cover,
  wrong artist with the same title, length far off, confident vs unsure vs nothing; saved picks
  win. Fabrício's `SpotifyTrackMatcherTest` scenarios become cases here.
- `SpotifyMatchPrompt`: who can pick, timeout at the song's turn, skip option, cleanup on
  stop/skip/queue change, at most one open per guild.
- `SpotifyMatchStore`: load, save, corrupt file ignored with a warning.
- `AudioHandler` integration: a Spotify track is replaced by its picked YouTube track before
  `prepareForPlayback`; the yt-dlp library sees the YouTube track; late picks don't start playback.
- `SpotifyAudioTrack` fallback: throws (not returns) when nothing matches; returns quietly on
  interrupt; clone keeps the pick.
- `SpotifyLogin`: token caching and refresh with a fake clock; rejected cookie; missing file;
  never logs the value.
- `SpotifyWebValues`: bundled load, local override wins, auto-update newer wins, older/invalid
  ignored, no fetch when `autoUpdate = false`.
- The CI check script: extraction against a saved copy of web-player code; "same", "differs"
  and "not found" outcomes.
- Config: off by default; existing configs migrate with Spotify off.
- Manual live check before merge: a public track, an album, a Spotify-owned playlist, a user-made
  public playlist over 100 songs, a private playlist with and without login (including one made by
  a different account), `spotify:liked`, an unsure match answered via the menu and one left
  unanswered, and `/playnext` plus a saved playlist file containing Spotify links.

## Left to the builder

- Exact persisted-query operation names, hashes and response shapes; page size; ISRC availability.
- How `AudioHandler` picks the YouTube video before `prepareForPlayback` without blocking JDA or
  lavaplayer threads, and how the Spotify song travels with the picked track for display.
- The confidence threshold that separates "confident" from "ask", tuned with tests.
- The modal/button/select-menu wiring and component ids.
- HTTP headers/user agent, and throttling of Spotify requests (start with a simple per-bot limit
  like `BilibiliRequestThrottle` if testing shows it's needed).
- Track encoding format for `encodeTrack`/`decodeTrack`.
- The CI script's language and how it extracts values from the web-player code.
- Wording of messages, within the intent above.
