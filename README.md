# Stream

Your videos, kept on your server, played on any screen: a phone, a computer, or the TV. It runs at
`stream.<your domain>`, behind the sign-in of [auth-core](https://github.com/<owner>/auth-core).

## What it does

- Shows your videos as posters, with half-watched films first, and plays any of them at once from where it was left.
- Adds films from the page (large ones too, in slices that resume if the connection drops), renames and deletes them.
- Picks up videos copied into its folder by hand, and reads each one's length and a picture from the file.
- Comes with an Android TV app: the same library on the TV, steered with the remote, played with the TV's own player.

## How it works

A Spring Boot app with a PostgreSQL database, behind the shared sign-in. The videos are plain files in a folder
on the server; `ffprobe` and `ffmpeg` read their length and pictures.

- **The folder is the truth.** Videos live in `<data dir>/videos`. A file copied in there by hand shows up on
  the page within half a minute (once it has stopped growing), and one removed by hand disappears. The database only
  adds what a folder cannot hold: a title, the length and picture read from the file, and where it was left.
- **Playing** sends the file as it is, in the parts the player asks for (`Range`), so jumping to the middle of a film
  does not send the first half. Nothing is converted: a browser plays what it can (MP4, WebM), and says so in place
  when it cannot (MKV, HEVC, surround sound). The TV app plays those with the TV's own player.
- **Where a film was left** is saved while it plays, when it pauses and when the player closes. The first 15 seconds
  are not worth coming back to; inside the last 5% (two minutes at most) it counts as watched and starts from the
  beginning next time (`Library.left`).
- **Adding** from the page sends a film in 16 MB slices (`UploadController`): a proxy in front, such as Cloudflare,
  may refuse anything over 100 MB. A slice that breaks off carries on where it stopped. A film larger than the room left
  on the disk (`stream.keep-free` is always kept free, 2 GB) is refused before its first byte is kept.
- **Length and picture** are read with `ffprobe` and `ffmpeg` (one still, a tenth of the way in), one file at a time
  in the background, at low priority. Without them a video still plays; its tile just has no picture or length.
- **Deleting** takes the video off the page at once; the file goes 20 seconds later, unless Undo brought it back.

## Who may do what

| Privilege | Allows | Held by |
|---|---|---|
| `stream:view` | see the library, play | the owner, the TV's account |
| `stream:watch` | have the place a film was left remembered | the owner, the TV's account |
| `stream:edit` | add, rename, delete | the owner |

The TV signs in as its own account (`STREAM_TV_ACCOUNT`, default `tv`), whose role in the sign-in service holds only the first two: it
watches, and can change nothing here or anywhere else. Every route declares its privilege, and
`EndpointPrivilegesTest` holds the whole list.

## The page

One page for every screen (`static/index.html`, `app.css`, `app.js`): half-watched films first ("Continue"), then
the library as posters. A tap plays at once, from where it was left. The three dots rename or delete. Add is in the
top bar; a film going up shows its progress under it. The player is a full-screen layer with the browser's own
controls.

Inside the TV app the same page draws itself for a screen across the room (`html.tv`): four posters a row, one lit
tile moved with the remote's arrows, no editing. It is drawn for a 960-wide screen and scaled to the TV's own size.
`?tv=1` shows that layout in a browser.

## The TV app

`GET /tv.apk` hands out the Android TV app's installer from `<data dir>/app/stream-tv.apk`, with its version
beside it in `app.json`. It is public on purpose: a TV fetches it before anyone is signed in on it, and it holds
nothing private (it is a window onto this site, which still asks for the sign-in). The page talks to the app through
`window.StreamTV` (play with the TV's own player, install an update) and the app calls `window.streamTv` back (where
the film stands, the Back button, an update's progress).

The app itself is in `tv/` (Android TV 8 and newer; made for a TV on Android TV 12). It is one screen: this site in
the TV's built-in browser, and over it the TV's own player (ExoPlayer) for the films. It opens nothing but this site
and the sign-in page, and it only plays files and fetches updates from this site.

**The remote.** Arrows move the lit poster, OK plays. In a film: OK pauses and plays, Right jumps 30 seconds on,
Left 10 back (hold to keep jumping), Up or Down brings the player's buttons, Back closes the film and remembers the
place. Back on the library leaves the app.

**Putting it on the TV, once.** On the TV install "Downloader" (by AFTVnews) from the Play Store, open it and type
`stream.<your domain>/tv.apk`. The TV asks once to allow installs from Downloader. Open Stream; the account name
is filled in, type its password. The TV asks for it again every 90 days. Later versions arrive by
themselves: the library shows "Update the app" and the TV asks to confirm (the first time it also asks to allow
installs from Stream).

**Building, checking, publishing.**

```
cd tv && ./gradlew clean assembleDebug assembleRelease --parallel -PstreamSite=example.org -PtvAccount=tv
gh workflow run tv-check.yml        # tries it on an Android TV 12 emulator, remote keys only
tv/publish.sh                       # after raising versionCode and versionName in tv/app/build.gradle
```

The check (`tv/check/`) runs on GitHub's own machine, because the emulator needs a processor feature (KVM). It builds
the app for the made-up site example.test and checks that, signed out, it heads for that site's sign-in page. Then it
works against a test copy of Stream it starts beside the emulator, with made-up videos and a stand-in sign-in service of its own: no
real site is touched and no secret is involved. Run `tv/check/run.sh` by hand with `STREAM_SITE` set to check a real
site's sign-in page too.
Its screenshots and its PASS and FAIL lines are kept with the run as `tv-check`.

`publish.sh` builds the app here, signs it on the server and puts it under `<data dir>/app`; the top of the script
says which settings it reads. The signing key exists on the server only (made on the first publish). A TV only
takes an update signed with the key of the app it has, so if the key is lost: `tv/publish.sh --new-key`, then remove
the app from the TV once and install it afresh. Nothing else is lost with it.

## Where things live

| What | Where |
|---|---|
| Videos | `<data dir>/videos` |
| Their pictures | `<data dir>/posters` |
| Films still going up | `<data dir>/parts` (swept after a day) |
| The TV app's installer | `<data dir>/app` |
| Titles, lengths, places | PostgreSQL database `stream` |

## Running it

Java 25 and Spring Boot 4, with auth-core and version-core as submodules (`git clone --recurse-submodules`), and
`ffprobe` and `ffmpeg` on the server. Build with `./gradlew clean build --parallel`; pushes to `master` build a release.
Start it with a PostgreSQL database `stream` ready:

```bash
BASE_DOMAIN=example.org STREAM_DB_PASSWORD=... java -jar build/libs/stream-1.0.0.jar
```

Settings, as environment variables:

| Setting | What it is |
|---|---|
| `BASE_DOMAIN` | Your domain; the sign-in page is `auth.<domain>` |
| `OSMOSIS_AUTH_LOOKUP_URL` | Where the sign-in service says who a cookie belongs to (default `http://127.0.0.1:8209/api/me`); the app asks it about every cookie and holds no key |
| `STREAM_DB_URL` | PostgreSQL address (default `jdbc:postgresql://localhost:5432/stream`) |
| `STREAM_DB_USER`, `STREAM_DB_PASSWORD` | Its login (user default `stream`) |
| `STREAM_DATA_DIR` | Where videos, pictures and the TV installer live (default `./data`) |
| `STREAM_TV_ACCOUNT` | The TV's account name (default `tv`) |
| `STREAM_KEEP_FREE` | Disk space an upload may never use up (default `2GB`) |
| `STREAM_FFPROBE`, `STREAM_FFMPEG` | The programs that read length and pictures (default `ffprobe`, `ffmpeg` on the path) |
| `OSMOSIS_AUTH_URL` | The sign-in page signed-out visitors are sent to (default `https://auth.<domain>/`) |

The app listens on 127.0.0.1:8330 with its health check on 8331; put a web server with TLS in front.

## Licence

MIT, see LICENSE.
