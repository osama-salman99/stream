# Stream

stream.example.test: the videos kept on the VPS, played on any screen: a phone, a computer, or the TV.

## How it works

- **The folder is the truth.** Videos live in `/opt/stream/data/videos`. A file copied in there by hand shows up on
  the page within half a minute (once it has stopped growing), and one removed by hand disappears. The database only
  adds what a folder cannot hold: a title, the length and picture read from the file, and where it was left.
- **Playing** sends the file as it is, in the parts the player asks for (`Range`), so jumping to the middle of a film
  does not send the first half. Nothing is converted: a browser plays what it can (MP4, WebM), and says so in place
  when it cannot (MKV, HEVC, surround sound). The TV app plays those with the TV's own player.
- **Where a film was left** is saved while it plays, when it pauses and when the player closes. The first 15 seconds
  are not worth coming back to; inside the last 5% (two minutes at most) it counts as watched and starts from the
  beginning next time (`Library.left`).
- **Adding** from the page sends a film in 16 MB slices (`UploadController`): Cloudflare, which every request passes,
  refuses anything over 100 MB. A slice that breaks off carries on where it stopped. A film larger than the room left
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

The TV signs in as its own account, `tv`, whose role (`tv` in osmosis-auth) holds only the first two: it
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

`GET /tv.apk` hands out the Android TV app's installer from `/opt/stream/data/app/stream-tv.apk`, with its version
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
`stream.example.test/tv.apk`. The TV asks once to allow installs from Downloader. Open Stream; the account name
`tv` is filled in, type its password. The TV asks for it again every 90 days. Later versions arrive by
themselves: the library shows "Update the app" and the TV asks to confirm (the first time it also asks to allow
installs from Stream).

**Building, checking, publishing.**

```
cd /home/coder/stream/tv && ANDROID_HOME=/home/coder/android-sdk JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64 ./gradlew clean assembleDebug assembleRelease --parallel
gh workflow run tv-check.yml        # tries it on an Android TV 12 emulator, remote keys only
tv/publish.sh                       # after raising versionCode and versionName in tv/app/build.gradle
```

The check (`tv/check/`) runs on GitHub's own machine, because the emulator needs a processor feature the VPS lacks.
It opens the real sign-in page signed out, then works against a test copy of Stream it starts beside the emulator
with made-up videos and a sign-in key of its own: the real site is never signed in to and no secret is involved.
Its screenshots and its PASS and FAIL lines are kept with the run as `tv-check`.

`publish.sh` builds the app here, signs it on the VPS and puts it under `/opt/stream/data/app`. The signing key
exists on the VPS only (made on the first publish) and is not backed up. A TV only
takes an update signed with the key of the app it has, so if the key is lost: `tv/publish.sh --new-key`, then remove
the app from the TV once and install it afresh. Nothing else is lost with it.

## Where things live

| What | Where |
|---|---|
| Videos | `/opt/stream/data/videos` |
| Their pictures | `/opt/stream/data/posters` |
| Films still going up | `/opt/stream/data/parts` (swept after a day) |
| The TV app's installer | `/opt/stream/data/app` |
| Titles, lengths, places | PostgreSQL database `stream` |
| The two copies | ports 8330/8331 (a) and 8335/8336 (b), `stream@a` / `stream@b` |

The videos themselves are not backed up: they are copies of files kept elsewhere and far larger than the backup's
room. The database is in the nightly PostgreSQL backup.

## Running it

```
cd /home/coder/stream && ./gradlew clean build --parallel
```

Pushing to `master` builds a release on the VPS and the Deploy app installs it with no downtime.
