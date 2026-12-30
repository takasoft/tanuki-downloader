# Contributing

Thanks for helping. Bug reports, fixes, and small focused improvements are welcome.

## Before you start

- Keep the app a downloader. Playback, a media library, and audio analysis are out of scope.
  Finished files are handed to other apps.
- Keep it free of accounts, analytics, ads, trackers, and proprietary libraries. Dependencies
  come only from Google Maven and Maven Central.
- Don't add features that sign in, use cookies, or get around paywalls, DRM, or other access
  controls.
- Don't change the [playlist grouping tag format](README.md#playlist-tags) without a strong
  reason, because other apps read it.
- Don't commit binaries other than the Gradle wrapper, or real songs, artists, or thumbnails.
  Tests and screenshots use generated media.

## Checks

Run these before opening a pull request (use `gradlew.bat` on Windows):

```sh
./gradlew lintDebug testDebugUnitTest
```

Device tests don't use the internet: a small server inside the test process serves generated pages
and media. They run on one device, normally the project's own emulator. Create it once with the
Android command line tools (the image is a small one that Google makes for automated tests):

```sh
sdkmanager "system-images;android-35;aosp_atd;x86_64"
avdmanager create avd --name TanukiDownloader --device pixel_7 --package "system-images;android-35;aosp_atd;x86_64"
```

### Release gate

```sh
python scripts/release_gate.py
```

This builds the shrunk release app while the emulator starts, runs every offline device test, and
shuts the emulator down again. It needs Python 3 and the `ANDROID_HOME` and `JAVA_HOME` environment
variables. It writes a summary with every result, every skipped test with its reason, and a
screenshot and log for each failure under `app/build/release-gate/`.

Useful options:

- `--tests DownloadJourneyTest --keep-emulator` for quick work on one part. The next run then finds
  the emulator ready, and builds and installs only what changed. After a change to the device tests
  alone, the app keeps its version, so Gradle doesn't build it again. Add `--debug` for the debug
  build, which is quicker to build when the app itself changes.
- `--stop-emulator` shuts that emulator down when you are done.
- `--skip-build` tests the last build again, whatever changed since.
- `--serial <serial>` for another device. On a phone the backup and restore test is skipped,
  because it removes the app first.
- `--live` also tries real YouTube. Those results are listed but never fail the gate, because
  YouTube may ask some networks to sign in.

Rules for the gate:

- The full gate must pass on the exact commit that is released. A run with `--tests`, `--debug`,
  or uncommitted changes doesn't count.
- Investigate every failure. Don't run it again just to get a pass, and don't loosen a test to
  hide one. Only a failure of the emulator itself, which the gate reports separately, starts over.
- A new feature that users can see needs a journey: a test that uses the app's real screen and
  checks the saved file, like the ones in `DownloadJourneyTest`.

The gate turns moving animations off on the emulator. It draws in software, and a moving progress bar
there slows the downloads down a lot. If a test needs animations, for example because it measures how
quickly the screen reacts, mark it with `@WithAnimations`. The gate runs those tests with animations on.

If a failure's screenshot is black, the app had no screen open. The small emulator image has an empty,
black home screen. The text file next to the picture names the app that was on screen. To see why a
test is slow, look for `TanukiWait` in the log. It has the length of every wait.

Some tests only run when asked for, with `adb shell am instrument -e <name> <value>`:

- `-e screenshots true` with `-e class io.takasoft.tanukidownloader.ScreenshotTest` makes the
  README screenshots. They are saved in the app's external files folder under `screenshots`.
- `-e playlistRuns 20` with `PlaylistCompletionTest` downloads a three-item playlist 20 times to
  look for rare stalls. Without it, the test runs once.

The tests for downloads that wait for Wi-Fi switch the device's Wi-Fi off and on, so don't run them on a phone that is
connected through wireless debugging. On the emulator, which has no access point for mobile data, they add one and
remove it again. One of them restarts the emulator.

Emulators on one computer share its clipboard, so tests shouldn't rely on what is copied.

Release APKs are kept on the maintainer's computer in `releases/`, which Git ignores.

## Bundled FFmpeg

youtubedl-android's FFmpeg package has files that the app doesn't use. During every build,
`trimFfmpeg` keeps only the libraries that FFmpeg, FFprobe, and Python need, directly or through
another library. `checkDebugFfmpeg` and `checkReleaseFfmpeg` then look into the finished APKs. The
build fails if a needed library is missing, or if an unused file or any part of v4l-utils is in an
APK. There is no list to update for a new youtubedl-android version, but check what changed and
update [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md). The code is in `buildSrc`.

## Pull requests

- Each pull request needs unit tests, lint, a release build, and the device tests related to the
  change. Changes to documentation only need no device tests. The full gate runs before a release.
- Keep each pull request to one change, and describe what it does and how you tested it.
- Add or update tests for behavior you change.
- By contributing, you agree that your work is licensed under the
  [GNU General Public License version 3](LICENSE).
