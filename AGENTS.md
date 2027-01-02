# Agent notes

Tanuki Downloader is a single-module Android app (Kotlin, Jetpack Compose) in `app/`. Package
and app ID: `io.takasoft.tanukidownloader`. Read [README.md](README.md) for behavior and
[CONTRIBUTING.md](CONTRIBUTING.md) for scope rules.

## Commands

Use `gradlew.bat` on Windows. JDK 17 and an Android SDK with platform 35 are required.

- Build: `./gradlew assembleDebug`
- Unit tests and lint: `./gradlew lintDebug testDebugUnitTest`
- Release gate (all offline device tests, on the project's own emulator):
  `python scripts/release_gate.py`. For quick work, add `--tests <ClassName> --keep-emulator`, and
  run it with `--stop-emulator` when you are done. Setup and options are in
  [CONTRIBUTING.md](CONTRIBUTING.md#release-gate).
- Release build: `./gradlew "-Ptanuki.release=true" assembleRelease`

## Where things are

- `Downloads.kt`: the queue and each download from start to save. There is one for the whole app, shared by the
  screen and the background work. `DownloadViewModel.kt`: the link box, previews, playlists, and settings.
- `LinkParser.kt`: which links the app takes, and `itemId`, by which the queue and saved files know a video. Links to other
  sites than YouTube go to yt-dlp as they are, with the extra options in `YtDlpOptions.kt`. `LinkPreview.kt` reads their details.
- `WifiStart.kt`: starts waiting downloads on Wi-Fi. Its comments say which Android job does what and which limits
  apply. `DownloadNotification.kt` shows their progress.
- `SettingsPage.kt` draws every setting. Each one applies at once.
- `PlaylistPage.kt` draws a playlist's page. `Playlist.kt` reads yt-dlp's list, decides which songs are
  checked, and packs the page for Android to keep while the app is in the background.
- `Logo.kt` draws the app's icon beside its name, from the launcher's own layers. There is no other image of it to update.
- `AppUpdate.kt`: the app's own updates, from the daily check to the installation, and when What's new shows.
  `Releases.kt` reads GitHub's answer, picks the version and file, and reads the notes' Markdown. `UpdateFiles.kt`
  has the requests, the checks of a downloaded APK, and the notes saved on the phone. `UpdatePage.kt` draws the banner
  and the pages.
- `Problem.kt`: every message about something that went wrong, by name. `Words.kt` turns names, numbers, and sizes into texts
  in the app's language. `OldHistory.kt` reads the English sentences that versions up to 2026.12.31-1333 saved.
- `YtDlpOptions.kt` and `YtDlpRuntime.kt`: yt-dlp options and setup. `YtDlpUpdateWorker.kt`
  runs the daily automatic yt-dlp update.
- `Tagging.kt` builds FFmpeg tag commands and the playlist grouping text. `TagWriter.kt` runs
  them, including adding a playlist line to a file that is already saved. `SavedFileRewriter.kt`
  writes that file so a kill or power loss can be undone on the next start.
- `AudioConverter.kt` makes a song from a saved video. `BundledFfmpeg.kt` runs FFmpeg and FFprobe for
  it and for the tag steps, and stops them.
- `SavedFiles.kt`: saves and finds files, wherever they are. Use it instead of the next two. `MediaStoreSaver.kt` has the shared
  Music, Movies, and Download folders. `ChosenFolders.kt` has the folders from Android's picker, and the list of files there that
  are the app's own. `SaveFolders.kt`: which folders are set, and what settings of older versions mean.
- `DownloadHistory.kt`: the saved download list. After the app stops, running items come back as Interrupted
  and waiting ones keep waiting.
- `DownloadEntry.kt` draws one download in the queue, `EntryDetails.kt` picks what it says, including its status, and
  `EntryThumbnails.kt` loads its picture, from the saved file first.
- `TestHooks.kt`: switches the device tests use to point the app at the fixture server.
- `buildSrc`: leaves unused files out of the bundled FFmpeg package and checks the finished APKs.
- `app/src/androidTest`: `FixtureServer.kt` serves generated pages and media, `UiDriver.kt`
  drives the UI. `OtherSitesJourneyTest.kt` has the other sites. `Journey.kt` is the base for the user journeys, and `StandInPlayer.java` is the
  other app that Play and Share are tested with. `FolderAccess.kt` opens folders with
  Android's real picker, which the gate's small emulator image doesn't have. `FakeReleases.kt` has made-up releases for the update tests.

## Rules

- The grouping tag format in the README's Playlist tags section is read by other apps. Don't
  change it. Never write the playlist name into album or the position into track.
- Playlist titles and other page text are untrusted. Pass them to FFmpeg as separate
  arguments, never inside yt-dlp templates or regular expressions.
- There is no list of supported sites. yt-dlp decides. Only http and https links are taken, and other sites give one finished
  video per link. Two sites can have the same ID, so compare `LinkParser.itemId` and never a site's own ID. `LinkParser.shownSite` is only for the screen.
- Links to other sites can be private. Keep them out of saved files, error details, reports, and logs (`ErrorMessages.redact`,
  `Throwable.forLog`). Messages must not name YouTube when another site can cause them.
- No automated test may contact a real site. Use the fixture server. `redirectVideos` sends every other address there, such as `videos.example`.
- A link only goes to its own site. `LinkPreviews.oembedUrl` has the sites that are asked for a quick title and picture. yt-dlp
  always runs too, and a failed quick look is never an error.
- A failed cover art fetch or tag rewrite must never fail the download or lose the original.
- A chosen folder can disappear at any time. A finished download then goes to the default folder, and the entry says so. Never move
  saved files, never ask for a storage permission, and never change the tags of a file in a chosen folder that the app didn't save.
- No player, library, or audio analysis code. No accounts, cookies, analytics, or proprietary
  dependencies. Dependencies only from Google Maven and Maven Central.
- Every text the user sees or hears needs English, Japanese, and Spanish in `strings.xml`, and follows the glossary in
  [CONTRIBUTING.md](CONTRIBUTING.md#translations). Never save or compare a sentence. Keep a state or a `Problem` instead, and
  don't rename those, because saved download lists have their names. Error details and reports stay in English.
- No binaries in the repo except the Gradle wrapper jar, and no real media in tests or
  screenshots.
- The app installs an update only after the user's tap on Update for that version, never while something downloads or
  converts, and only after every check in `UpdatePackage.fits`. Release notes and everything else from GitHub are
  untrusted. No automated test may ask the real GitHub.
- Release files, the `What's new` heading, and the pre-release step follow [CONTRIBUTING.md](CONTRIBUTING.md#releases),
  because installed apps depend on them.
- A plain checkout must build without any signing key.
- The version is the UTC build time, set in `app/build.gradle.kts`. Never set one by hand. Only the
  release gate may repeat the time of its last test build, and Gradle refuses that in any other build.
- A pre-release needs the smoke test in [CONTRIBUTING.md](CONTRIBUTING.md#releases). The full gate must pass on the exact
  commit before it becomes the normal release. Investigate a failure instead of
  running it again for a pass. New user-facing features need a journey test.
