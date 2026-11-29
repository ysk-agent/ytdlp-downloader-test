# YT-DL Test

A standalone test app that isolates the download engine of the future
single downloader+player app ("YT Offline"), ahead of that app's own
build. Its only job is to answer, on a real device (moto g05):

1. Does yt-dlp running on Chaquopy complete the whole path -- format
   listing and an actual download -- on device? What happens around
   player-client choice and PO Token requirements in the stock
   configuration (no PO Token provider is configured on purpose)?
2. What does the 360p format landscape look like in practice: which
   videos offer a single-file format at or below 360p, and which only
   offer split formats (which cannot be merged here -- no ffmpeg)?
3. What download speeds result, and what do failures look like on the
   surface (yt-dlp exceptions are shown verbatim, with tracebacks and
   the full format table)?

## Shape

- One feed screen plus one detail screen. No player, no library, no
  ContentProvider queue.
- The feed is yt-client's fast feed, reused as-is: the `yt_channel`
  Python package and the bridge `feeds()` call (Atom feeds fetched in
  parallel over HTTP/2, Shorts excluded, newest first). The feed
  shows one channel group at a time from `app/src/main/assets/groups.json`
  (the 12-group set shared with yt-client-android, 313 channels in
  total); a chip on the main screen switches groups, and the choice
  persists across launches.
- Tapping a row in normal mode opens the detail screen. A
  continuous-selection mode makes a tap start the download immediately,
  in place, so videos can be tapped one after another. Downloads run in
  parallel; the only knob is the maximum parallelism (default 4,
  adjustable live, 1-16). Waiting items start as slots free up.
- A manual videoId / URL field covers videos the feed does not carry.
- Downloads go to app-private storage. The chosen format, file size,
  elapsed time, average speed, save path, format table and yt-dlp log
  are shown on the detail screen.

## Stack

- Chaquopy 16.0.0, Python 3.11 (the configuration proven in yt-client)
- yt-dlp 2026.11.23, pinned in `app/build.gradle`, bundled at build time
- `httpx[http2]` for the feed client
- No ffmpeg

## Build

Gradle never runs on the development VM. GitHub Actions builds the
signed APK (dedicated keystore, held in repo secrets), renames it to
the fixed name `ytdl-test.apk`, and runs the emulator launch test
(`ci/emulator-launch-test.sh`). Before pushing, the VM-side Kotlin
compile check (`ci/kotlin-check.sh`) gates the push. Releases are
published as GitHub Releases with `ytdl-test.apk` and `update.json`;
the repository carries the `android` topic so Apps Updater discovers
it automatically.

- Package: `dev.moriya.ytdltest`
- Fixed APK name: `ytdl-test.apk`
