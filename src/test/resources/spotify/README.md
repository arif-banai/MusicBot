# Spotify fixtures

Captured 2026-12-03 around 01:50 UTC (evening of 2026-12-02 US Eastern) from a US IP, without logging in and without any cookie.
Anonymous token from the embed page. Requests used `Accept-Language: en` and a desktop Chrome
User-Agent. Pathfinder requests were `GET https://api-partner.spotify.com/pathfinder/v1/query`.
The hashes came from the live web-player bundle `web-player.fd85c204.js`, the same values as
`src/main/resources/spotify/web-values.json`.

Sanitising: access tokens are replaced with `TEST_ACCESS_TOKEN`. The embed page's
`correlationId` equals the `sp_t` cookie Spotify set, so it is zeroed. In token bodies,
`_notes` and the 400 body's `trace` are replaced with `"(trimmed)"`.

Personal data: every Spotify user has `name`/`username` set to `test-user`, `uri` set to
`spotify:user:test-user`, and `avatar`/`socialHandle` set to null. This covers the owner and
every `addedBy` of the 303-song playlist (`playlist-page1.json`, `playlist-page2.json`), the
collaborator in `playlist-page1.json` `members` and every `addedBy` in the local/unavailable
fixture. The small creator's podcast episode in that fixture also has its titles,
description, show, publisher, uris and cover URLs replaced with `test-…` placeholders. No
other values were edited unless the table says so.

Token bodies: the four `token-response*.json` files with a token all share
`accessTokenExpirationTimestampMs` 1796265983564. They came from one burst of requests
seconds apart, and Spotify returned the same anonymous token to each (`token-response.json`
is derived from the v61 one).

Playlist pages are large, minified files on purpose. The plan wants 303 songs in two pages,
so a page must hold at least 152 items. A real item is about 4.6 KB; slimming items 3+ to
about 1.1 KB and minifying keeps the pair at about 370 KB. Pretty-printing would roughly
double that.

## Fixtures

| File | Request (variables) | Edits |
|---|---|---|
| `embed-track.html` | `GET https://open.spotify.com/embed/track/4cOdK2wGLETKBW3PvgPWqT` | token, correlationId |
| `track.json` | `getTrack` `{"uri":"spotify:track:4cOdK2wGLETKBW3PvgPWqT"}` | lists longer than 2 trimmed to 2 (artist discography, album track list), except image `sources` |
| `album.json` | `getAlbum` `{"uri":"spotify:album:4aawyAB9vmqN3uQ7FjRGTy","locale":"","offset":0,"limit":50}` | all 18 tracks kept; other lists trimmed to 2 |
| `album-tracks-page.json` | `queryAlbumTracks` `{"uri":"spotify:album:4C4LvbYS0pxXLW5sGD9EK5","offset":30,"limit":10}` (36-track album) | none (last page, 6 items) |
| `playlist-page1.json` | `fetchPlaylist` `{"uri":"spotify:playlist:4YpAPlXAVfWMMAPwGoSSHf","offset":0,"limit":200,"enableWatchFeedEntrypoint":false}` | 200 items. Items 0-2 are verbatim; items 3+ drop `itemV3`, `addedBy`, `itemV2.data.associationsV3` and `itemV2.data.playlistAudioAttributes`. Collaborator in `members.items[1]` scrubbed to `test-user`. Minified. |
| `playlist-page2.json` | `fetchPlaylistContents` `{"uri":"spotify:playlist:4YpAPlXAVfWMMAPwGoSSHf","offset":200,"limit":200}` | 103 items, slimmed the same way. 200 + 103 = `totalCount` 303 |
| `playlist-with-local-and-unavailable.json` | `fetchPlaylistContents` `{"uri":"spotify:playlist:0EoRevHK2iiDPuOG6o20vc","offset":69,"limit":5}` | **Spliced.** The 5 real items (Track, Track `COUNTRY_RESTRICTED`, LocalTrack, Track, Track) plus three real items from `fetchPlaylist` of `spotify:playlist:1fbaZ3sbMaVDsEGaSJKNsx` inserted (RestrictedContent, Episode, NotFound). Order: T, unavailable, local, restricted, T, episode, notfound, T. `pagingInfo`/`totalCount` are the window's real values. User names scrubbed; the episode's titles, show, publisher, uris and cover URLs replaced with placeholders. |
| `liked-page.json` | (would be `fetchLibraryTracks` `{"offset":0,"limit":50}`) | **HAND-BUILT; not a capture.** No login was available. The shape comes from the bundle's `fetchLibraryTracks` mapper (see below). It uses data from the first 3 tracks of `playlist-page1.json`, plus one non-Track item (`NotFound`). |
| `error-persisted-query-not-found.json` | `getTrack` with sha256 `000…0` | none |
| `error-not-found.json` | `fetchPlaylist` uri `spotify:playlist:0000000000000000000000` | none |
| `error-not-found-track.json` / `error-not-found-album.json` | `getTrack` / `getAlbum` with id `0000000000000000000000` | none |
| `error-generic.json` | `fetchPlaylist` uri `spotify:playlist:abc` | none |
| `error-unauthorized.json` | `getTrack` with `Authorization: Bearer NOT_A_REAL_TOKEN` (HTTP 401) | none |
| `error-library-anonymous.json` | `fetchLibraryTracks` `{"offset":0,"limit":50}` with the anonymous token | none |
| `server-time.json` | `GET https://open.spotify.com/api/server-time` (no cookie) | none |
| `token-response-anonymous.json` | `GET /api/token?...&totpVer=61` without a cookie | token, `_notes` |
| `token-response.json` | | **HAND-ADJUSTED:** `token-response-anonymous.json` with `isAnonymous: false`. This is the shape a good `sp_dc` exchange returns (not captured, no cookie). |
| `token-response-totp-warning.json` | `totpVer=60`, valid code, no cookie | token, `_notes` |
| `token-response-totp-expired.json` | `totpVer=59`, valid code, no cookie | token, `_notes` |
| `token-response-bad-totp.json` | `totpVer=61`, `totp=000000&totpServer=000000` (HTTP 400) | `_notes`, `trace` |
| `webplayer-bundle-sample.js` | `https://open.spotifycdn.com/cdn/build/web-player/web-player.fd85c204.js` | Byte-exact slices of the bundle, one per line, with two comment lines. Covers the op definitions and the TOTP secret array and config. |
| `webplayer-index-sample.html` | `GET https://open.spotify.com/` | byte-exact web-player `<script>` tags only |

**Refreshing:** fetch the embed page and read the token. Find the hashes in the current bundle
(regexes below). Re-run each request in the table with the same variables. Apply the same
edits, then check that no token or cookie value made it into this folder.

## Wire protocol

### Anonymous token (embed page)

- `GET https://open.spotify.com/embed/track/<any public track id>`. Plain HTML; no cookie needed.
  The `sp_t`/`sp_landing` cookies it sets are not needed later.
- Extract `<script id="__NEXT_DATA__" type="application/json">(.*?)</script>` (DOTALL) and
  parse it as JSON.
- `props.pageProps.state.settings.session.accessToken`: the bearer token (144 characters today).
- `props.pageProps.state.settings.session.accessTokenExpirationTimestampMs`: Unix ms
  (observed: about 1 hour ahead).
- `props.pageProps.state.settings.session.isAnonymous`: `true`.
- Refresh about 60 s before expiry, and on any 401.

### Pathfinder request

- `GET https://api-partner.spotify.com/pathfinder/v1/query?operationName=<op>&variables=<url-encoded compact JSON>&extensions=<url-encoded compact JSON>`
- `extensions` = `{"persistedQuery":{"version":1,"sha256Hash":"<hash from web-values.json>"}}`
- Headers: only `Authorization: Bearer <token>` is required. A `getTrack` probe with only
  that header, or with a `Java-http-client` User-Agent, got the same 200 response. All
  captures also sent `app-platform: WebPlayer`, `Accept: application/json`,
  `Accept-Language: en` (display names are localised) and a browser `User-Agent`. Sending
  them is harmless and closer to the web player. No `client-token` was needed. The embed
  page also loads without a User-Agent.
- `POST https://api-partner.spotify.com/pathfinder/v2/query` also works, with JSON body
  `{"variables":…,"operationName":…,"extensions":…}`. It returned a response of the same size for
  `getTrack`. GET v1 is the simpler choice.
- Successful responses are HTTP 200 with `{"data":{…}}`.

### Operations

| Key in web-values.json | Variables | Union | Paging |
|---|---|---|---|
| `getTrack` | `{"uri":"spotify:track:<id>"}` | `data.trackUnion` | n/a |
| `getAlbum` | `{"uri":"spotify:album:<id>","locale":"","offset":0,"limit":N}` | `data.albumUnion` (+ `data.meV2`) | first page; full album metadata |
| `queryAlbumTracks` | `{"uri":"spotify:album:<id>","offset":O,"limit":N}` | `data.albumUnion` with only `__typename`, `playability`, `tracksV2` | later pages |
| `fetchPlaylist` | `{"uri":"spotify:playlist:<id>","offset":0,"limit":N,"enableWatchFeedEntrypoint":false}` | `data.playlistV2` | first page with metadata (name, owner) |
| `fetchPlaylistContents` | `{"uri":"spotify:playlist:<id>","offset":O,"limit":N}` | `data.playlistV2` with only `__typename`, `content` | later pages |
| `fetchLibraryTracks` | `{"offset":O,"limit":N}` | `data.me.library.tracks` (`__typename` `UserLibraryTrackPage`) | needs login; order not verified (the spec expects newest first, like Spotify) |

- `getAlbum` and `queryAlbumTracks` share one hash, and so do `fetchPlaylist`,
  `fetchPlaylistContents` and `fetchPlaylistMetadata`. One persisted document holds several
  operations, and `operationName` picks one.
- Sending a hash with an operation name that isn't in its document gives HTTP 400
  `GRAPHQL_UNKNOWN_OPERATION_NAME`.
- `fetchPlaylist`/`getAlbum` also accept `offset > 0`, so one operation per type would work.
  The `*Contents`/`queryAlbumTracks` operations return less data. The web player calls the playlist operations
  with `includeEpisodeContentRatingsV2` too; leaving it out works.
- Page size:
  - Web player defaults: 50 (playlist, library, album).
  - Spotify accepted `limit` 200, 300 and 1000 on the 303-song playlist and 200 on a 36-track
    album. That shows there is no cap at or below 303; any cap above that is untested.
  - Recommended: **200** for playlists and albums (303 songs = 2 requests, which the fixtures
    match).
  - For Liked Songs, use **50** (the web player's value); larger values are untested.
- Paging scheme:
  - Request `offset` 0, then advance `offset` by the number of raw items the page returned,
    counting skipped local or unavailable items too.
  - Stop when a page has 0 items, `offset >= totalCount`, or enough songs are collected.
  - Playlist and library pages have `content.pagingInfo {offset, limit}` and `totalCount`.
  - Album `tracksV2` has only `items` and `totalCount` (no `pagingInfo`).

### Where each SpotifySong field lives

ISRC appears nowhere: not in `getTrack`, `getAlbum`, the playlist operations or the embed page.
`isrc` is always absent.

**Track** (`data.trackUnion`, `__typename` `"Track"`):
- id: `id` (also `uri` = `spotify:track:<id>`).
- title: `name`.
- artists: `firstArtist.items[].profile.name`, then `otherArtists.items[].profile.name`.
- lengthMs: `duration.totalMilliseconds`.
- artwork: `albumOfTrack.coverArt.sources[]` `{url,width,height}`. Three sizes (300/64/640);
  take the largest width.
- playable: `playability.playable`.

**Embed page:** `…data.entity` has `id`, `name`, `artists[].name`, `duration` (ms),
`visualIdentity.image[]` `{url,maxWidth,maxHeight}`.

**Album:**
- `albumUnion.name`.
- Album artists: `albumUnion.artists.items[].profile.name`.
- Artwork: `albumUnion.coverArt.sources[]`. Album tracks have no own artwork, and
  `queryAlbumTracks` returns no cover, so keep the one from `getAlbum`.
- Total: `tracksV2.totalCount`.
- Each `tracksV2.items[].track`:
  - id = last segment of `uri` (there is **no** `id` field).
  - title: `name`.
  - artists: `artists.items[].profile.name`.
  - lengthMs: `duration.totalMilliseconds`.
  - playable: `playability.playable`.
  - `relinkingInformation.linkedTrack.uri` may name the original track; use `track.uri`.

**Playlist** (`data.playlistV2`, `__typename` `"Playlist"`):
- Name: `name`.
- Owner: `ownerV2.data.name`.
- `content.totalCount`, `content.pagingInfo`.
- Each `content.items[]`:
  - `itemV2.__typename` is `"TrackResponseWrapper"` and `itemV2.data.__typename` is `"Track"`.
  - id = last segment of `itemV2.data.uri` (no `id` field).
  - title: `itemV2.data.name`.
  - artists: `itemV2.data.artists.items[].profile.name`.
  - lengthMs: `itemV2.data.trackDuration.totalMilliseconds`. Note **`trackDuration`**, not `duration`.
  - artwork: `itemV2.data.albumOfTrack.coverArt.sources[]`.
  - playable: `itemV2.data.playability.playable`.
  - Ignore `itemV3` (a newer duplicate of the same data).

**Liked Songs** (`data.me.library.tracks`). Inferred from the bundle mapper, not captured:
- Each `items[]`:
  - `addedAt`.
  - `track._uri`.
  - `track.data.__typename` is `"Track"`.
  - title: `track.data.name`.
  - artists: `track.data.artists.items[].profile.name`.
  - lengthMs: `track.data.duration.totalMilliseconds`.
  - artwork: `track.data.albumOfTrack.coverArt.sources[]`.
  - playable: `track.data.playability.playable`.
- Paging: `pagingInfo.offset`, `pagingInfo.limit`, `totalCount`.
- Non-Track `data` gives a placeholder in the web player; skip it.

### Local files and unavailable entries (skip these; keep the rest in order)

- **Local file:** `itemV2.__typename` is `"LocalTrackResponseWrapper"` and `data.__typename` is
  `"LocalTrack"`. Fields: `uri` (`spotify:local:Artist:Album:Title:secs`), `name`,
  `artistName`, `albumName`, `localTrackDuration.totalMilliseconds`.
- **Unavailable song:** `"TrackResponseWrapper"`/`"Track"` with `playability.playable: false`
  and `reason`, e.g. `"COUNTRY_RESTRICTED"`. This depends on the requester's country.
- **Podcast items:** `"EpisodeOrChapterResponseWrapper"` with `data.__typename` `"Episode"`,
  `"RestrictedContent"` (no other fields) or `"NotFound"` (no other fields).
- **Also handle:** `itemV2: null`, and wrappers named `"UnknownType"` or
  `"PodcastOrAudiobookResponseWrapper"`. The bundle's playlist reducer handles both.

### Errors

- **Hash rotated:** HTTP 200, `{"errors":[{"message":"PersistedQueryNotFound"}]}` with no
  `data`. Map to CHANGED.
- **Operation name not in the document:** HTTP 400,
  `{"errors":[{"message":"Unknown operation named \"getTrack\"","extensions":{"code":"GRAPHQL_UNKNOWN_OPERATION_NAME"}}]}`.
  Map to CHANGED.
- **Not found:** HTTP 200. The union's `__typename` is `"NotFound"`: `trackUnion` and
  `playlistV2` include a `message`, while `albumUnion` has none and still includes `meV2`.
  Map to NOT_FOUND_OR_PRIVATE.
- **Generic error:** HTTP 200, `playlistV2.__typename` is `"GenericError"`, with a `message`
  (seen for a malformed id). The web player treats `GenericError` and `NotFound` alike.
- **Private playlist (anonymous):** not captured (no known private id). Expect `NotFound` or
  `GenericError`; treat both as NOT_FOUND_OR_PRIVATE.
- **Wrong uri type:** `{"data":null,"errors":[{…"extensions":{"classification":"ValidationError"}}]}`.
- **Bad or expired token:** HTTP 401, body
  `{"error":{"status":401,"message":"Missing/invalid/expired access token"}}`, header
  `www-authenticate: Bearer realm="spotify", error="invalid_token"`. Refetch the token once,
  then retry.
- **Liked Songs without login:** HTTP 200, `{"data":{"me":null},"errors":[{"message":"Exception while fetching data (/me) : User is not authorized",…}]}`.
- **HTTP 429:** not provoked or captured.

### Login: server time, TOTP, token exchange

- **Server time:** `GET https://open.spotify.com/api/server-time` returns
  `{"serverTime":<unix seconds>}`. It works without a cookie. The web player sends the
  `sp_dc` cookie with it, and so does the reference library.
- **TOTP:** RFC 6238, as the bundle configures it (`period:30,algorithm:"SHA1",digits:6`):
  - Key: for each character `c` at index `i` of the secret, take
    `charCode(c) XOR (i % 33 + 9)` as a decimal number. Concatenate those numbers as text.
    The key is the UTF-8 bytes of that digit string (the bundle hex-encodes those bytes and
    decodes them back).
  - Counter: `floor(unixSeconds / 30)` as 8-byte big-endian.
  - HMAC-SHA1, then the RFC 4226 dynamic truncation, `% 10^6`, zero-padded to 6 digits.
- **Exchange:** `GET https://open.spotify.com/api/token?reason=init&productType=web-player&totp=<code(local now)>&totpServer=<code(serverTime)>&totpVer=<v>`
  with header `Cookie: sp_dc=<value>`. If the server time is unknown, the web player sends
  `totpServer=unavailable`. Use the returned `accessToken` as the pathfinder bearer.
- **Responses observed (all without a cookie):**
  - `totpVer=61`, valid code: 200 `{clientId, accessToken, accessTokenExpirationTimestampMs, isAnonymous:true, _notes}`.
  - `totpVer=60`: the same plus `"totpVerExpired":"warning","totpValidUntil":"2025-10-18T09:00:00.000Z"`.
    A token is still issued.
  - `totpVer=59`, or an unknown version such as 5: the same with `"totpVerExpired":"error"`.
  - Wrong code (`000000`), or no totp parameters: HTTP 400
    `{"error":{"code":400,"message":"Unauthorized request",…}}`. With an expired version the
    400 body also carries `totpVerExpired`.
  - `totpVerExpired` is a **string** (`"warning"`/`"error"`), not a boolean.
- Classify in this order:
  1. HTTP 400 → bad code.
  2. `totpVerExpired == "error"` → SECRET_OUTDATED (try the next listed version first). Check
     this before `isAnonymous`, because every captured `"error"` body also has
     `isAnonymous:true` and an anonymous token.
  3. `isAnonymous` (see below).

  Ignore `"warning"`.
- **A good cookie** should give `isAnonymous:false`. That was not captured; see
  `token-response.json`.
- **A rejected or expired `sp_dc`:** not captured, because no cookie was used. The reference
  library assumes Spotify answers with an anonymous token (`isAnonymous:true`). Treat
  `isAnonymous:true` after sending a cookie as COOKIE_REJECTED. This is unverified.
- **Observed quirks:**
  - A code made with v60's secret was accepted with `totpVer=61`, so the server seems to
    accept any live secret's code.
  - v60's secret contains one backslash. The reference library's copy has two, which gives
    HTTP 400.

### Web-player bundle (what the CI checker matches)

1. **Bundle URL:** `GET https://open.spotify.com/`, then match
   `<script[^>]+src="(https://open\.spotifycdn\.com/cdn/build/web-player/web-player\.[0-9a-f]+\.js)"`.
   See `webplayer-index-sample.html`. The hashes and secrets are in that one file (4.9 MB),
   not in `vendor~`/`encore~`.
2. **Operation hashes:** `new <ident>.l("<name>","query","<64 hex>",null)`.
   - Match `"<name>","query","([0-9a-f]{64})"` for each key in `web-values.json`.
   - Don't anchor on the minified identifiers (`i.l`, `aX.l`).
   - Each name appears once today.
   - Some operations (e.g. `searchDesktop`) are not in the
     main file (probably in other chunks); all of ours are.
3. **TOTP secrets:** `[{secret:'…',version:61},{secret:'…',version:60},{secret:"…",version:59}].map(…)[0]`.
   - Match each `\{secret:('(?:[^'\\]|\\.)*'|"(?:[^"\\]|\\.)*"),version:(\d+)\}` inside
     `\[(\{secret:.*?)\]\.map\(`.
   - Quoting varies per entry (single or double quotes).
   - **JS-unescape** the literal: v60's literal is `'OmE{ZA.J^":0FG\\Uz?[@WW'`, and the real
     secret has one backslash.
   - Don't anchor on the variable name: it is `eB` today, and the reference library's docs
     call it `eU`.
   - The web player uses only element `[0]` (the newest). The array lists the grace versions
     too. `web-values.json` keeps all of them, newest first.
4. **TOTP parameters:** `({period:30,algorithm:"SHA1",digits:6,secret:eB.secret})`. A checker
   may assert these are unchanged.

Verified: the regexes above, run on `webplayer-index-sample.html` and
`webplayer-bundle-sample.js`, reproduce `web-values.json` exactly (all six hashes, plus the
three secrets after JS-unescaping).

## TOTP reference vector

Computed with spotifyscraper 3.9.2's `auth/totp.generate`, using the secrets in
`web-values.json`:

| Version | Unix time (s) | Code |
|---|---|---|
| 61 | 1700000000 | `371599` |
| 61 | 1700000030 | `947302` |
| 60 | 1700000000 | `834657` |

The v60 row exercises the single-backslash secret. The v61 key is the ASCII bytes of
`376136387538459893883312310911992847112448894410210511297108` (60 bytes).
