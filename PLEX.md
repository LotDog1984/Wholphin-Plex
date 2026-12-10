# Plex support

Wholphin can connect to Plex Media Servers in addition to Jellyfin servers. Both kinds of server
appear side by side in the server list, and you can switch between them like you switch between
Jellyfin servers.

## Adding a Plex server

1. Open **Select Server** and choose **Add Server**.
2. Choose **Sign in with Plex**.
3. On a phone or computer, go to **plex.tv/link** and enter the code shown on the TV.
4. Pick one of your servers (owned or shared). Wholphin tries the server's local addresses first,
   then its remote addresses, then Plex Relay.

If you don't want to use a plex.tv account, choose **Enter Plex server address & token** and enter
the server URL (for example `http://192.168.1.10:32400`) and an `X-Plex-Token`.

## How it works

Nearly all of Wholphin is written against the Jellyfin API, so Plex support is a translation layer
rather than a second copy of the app:

- A Plex server is stored like a Jellyfin server, but its URL is a placeholder on a reserved host
  (`http://plex.wholphin.invalid/x<hex of real address>`) that never resolves on a network.
- `PlexJellyfinShim` is an OkHttp interceptor installed on the app's HTTP client. It answers any
  request to that host by calling the real Plex server and converting the response into Jellyfin
  API models. Requests to every other host pass through unchanged, so Jellyfin servers behave
  exactly as before.
- Images, video and music streams, subtitles and HLS transcodes are proxied to the Plex server with
  the Plex token attached.
- MPV and external players can't go through OkHttp, so for those the placeholder URL is converted
  into the real Plex URL (`PlexJellyfinShim.resolveExternal`).

Code lives in `app/src/main/java/com/github/damontecres/wholphin/plex/`:

| File | Purpose |
| --- | --- |
| `PlexJellyfinShim.kt` | The interceptor: routes Jellyfin endpoints to Plex calls |
| `PlexMapper.kt` | Plex metadata → Jellyfin `BaseItemDto` |
| `PlexPlayback.kt` | Media versions, streams, direct play decision, intro/credit markers |
| `PlexIds.kt` | Reversible Plex ID ↔ UUID mapping |
| `PlexAuthService.kt` | plex.tv PIN sign-in, server discovery, connection testing |
| `PlexLocalStore.kt` | Local favorites, tag names, tokens |
| `PlexUrls.kt` | Placeholder URL encoding |
| `ui/setup/PlexLogin.kt` | Sign-in dialog |

## What works with Plex

- Libraries (movies, TV shows, music, photos) and playlists
- Browsing, sorting and filtering (genre, year, rating, watched/unwatched, in progress)
- Home rows: Continue Watching, Next Up (from Plex On Deck), Recently Added
- Movie, show, season, episode, collection, artist and album details: cast, genres, studios,
  chapters, extras/trailers, theme songs, similar items
- Search
- Direct play with ExoPlayer or MPV, multiple versions, audio and subtitle selection, external
  (sidecar) subtitles
- Transcoding through Plex's HLS transcoder when the device can't direct play the file or a
  bitrate limit is set
- Playback progress, resume position and watched state are reported to Plex
- Skip intro / skip credits, using Plex's markers
- Mark played/unplayed
- Playlists: create, add, remove, reorder, delete
- Android TV home screen channels

## Differences and limitations

- **Favorites**: Plex has no per-item favorites, so favorites for Plex servers are stored on the
  device and don't sync to other devices.
- **Live TV / DVR, trickplay thumbnails, lyrics, remote subtitle search, Quick Connect, server-side
  plugins and remote control (WebSocket)** are Jellyfin features with no Plex equivalent here; they
  are hidden or empty for Plex servers.
- **Plex Home managed users** aren't listed; each Plex account signs in on its own.
- **Deleting media** from the server isn't supported for Plex (playlists can be deleted).
- Transcoding with **MPV** depends on Plex accepting the transcode session without a token on
  segment requests. If it fails, use ExoPlayer for transcoded playback; direct play with MPV is
  unaffected.
- If the Plex server's address changes, sign in again: re-adding updates the stored address
  without losing settings.
