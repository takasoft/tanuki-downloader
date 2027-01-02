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

- The full gate must pass on the exact commit that becomes a normal release. A pre-release can come out while
  it still runs (see [Releases](#releases)). A run with `--tests`, `--debug`, or uncommitted changes doesn't
  count.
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

The small emulator image has no folder picker, so the gate there skips the tests for folders that the user chose. After a change
to saving, finding, or changing files, run them on a second emulator with a larger image and an SD card, and stop it afterwards:

```sh
sdkmanager "system-images;android-35;google_apis;x86_64"
avdmanager create avd --name TanukiFolders --device pixel_7 --package "system-images;android-35;google_apis;x86_64" --sdcard 512M
python scripts/release_gate.py --avd TanukiFolders --serial emulator-5566 --tests ChosenFolderJourneyTest,KilledFolderSaveTest
```

The SD card test fills the card, takes it out, and puts it back. The app also supports Android 10 and 11, where pickers and folder
access differ. The `default` images of `android-29` and `android-30` have a picker too.

The tests for downloads that wait for Wi-Fi switch the device's Wi-Fi off and on, so don't run them on a phone that is
connected through wireless debugging. On the emulator, which has no access point for mobile data, they add one and
remove it again. One of them restarts the emulator.

Emulators on one computer share its clipboard, so tests shouldn't rely on what is copied.

For the tests of the app's own updates, the gate makes a newer APK from the finished build and puts it on the device,
together with one that has another signature. The releases in those tests are made up and come from the test's own
server. No automated test may ask the real GitHub.

The device tests look for English texts. Their runner, `EnglishTestRunner`, sets the app to English for as long as they run,
so the device can be in any language. Before Android 13 an app can't have its own language, so an older device has to be in
English itself. `LanguageJourneyTest` goes through the screens in Japanese and Spanish. With `-e screenshots true` it also
saves pictures of every screen in all languages, with normal and large text, in the app's external files folder under
`languages`.

## Translations

The app's texts are in `app/src/main/res/values` (English), `values-ja` (Japanese), and `values-es` (Spanish). Corrections
from native speakers are very welcome.

- Every new text needs all three languages. Lint fails without them, and `TranslationsTest` looks for texts that were
  written into the code.
- Keep states and names of problems in the code and in saved data, never sentences. `Words.kt` and `EntryDetails.kt` make the
  sentence when it is shown, so everything follows a change of the language. See `Problem.kt`.
- Write whole sentences with placeholders, and plurals where a count changes the words. Don't join pieces.
- English stays English in logs, in the details of an error and the report that **Copy error details** makes, in yt-dlp's own
  words, and in release notes. The app also asks yt-dlp for English, because it recognizes YouTube's messages by their words.
- Names of files, folders, and tags never depend on the language. Neither do **Tanuki Downloader**, yt-dlp, GitHub, YouTube,
  M4A, and MP4.
- Japanese: short and polite (です and ます), with names of buttons in 「」. Spanish: neutral, for Latin America and Spain,
  with an informal *tú* and no regional words, for example *video*, *teléfono*, and *ajustes*.
- Look at new texts in Spanish and with 200% text, in portrait and landscape.

| English | Japanese | Spanish |
| --- | --- | --- |
| Queue | キュー | cola |
| Waiting (needs Start or Wi-Fi) | 待機中 | en espera |
| Queued (starts by itself) | 順番待ち | en cola |
| Playlist | 再生リスト | lista, lista de reproducción |
| Mix | ミックス | mix |
| Preview | プレビュー | vista previa |
| Convert | 変換 | convertir |
| Overwrite | 上書き | sobrescribir |
| Download | ダウンロード | descargar, descarga |
| Start | 開始 | empezar |
| Retry | 再試行 | reintentar |
| Remove (from the list) | 一覧から削除 | quitar |
| Tags | タグ | etiquetas |
| Link | リンク | enlace |
| Folder | フォルダ | carpeta |
| Default folder | 初期設定のフォルダ | carpeta predeterminada |
| SD card | SDカード | tarjeta SD |
| USB drive | USBドライブ | unidad USB |
| Settings | 設定 | ajustes |
| Update | 更新 | actualizar, actualización |
| Phone | スマートフォン | teléfono |

To add a language, add its folder and its code to `languages` in `app/build.gradle.kts`, and to `FileWords.all` in the unit tests.
Android's list of languages is made from the folders.

## Releases

The app reads its updates from this repository's releases, so their names and texts matter:

1. Build the release from the commit, and start the full gate on the same commit. The pre-release doesn't wait for it.
2. The tag is `v<version>`, for example `v2026.12.30-1914`. The version is the one in the APKs, and the app refuses
   a file with another one.
3. Attach the two files with the version in their names. The app only offers a release whose file is there, up to 200 MB,
   and has the checksum that GitHub adds by itself. The third file comes later.

   | File | What it is |
   | --- | --- |
   | `tanuki-downloader-<version>.apk` | arm64-v8a, for phones |
   | `tanuki-downloader-<version>-x86_64.apk` | x86_64, for emulators |
   | `tanuki-downloader.apk` | A copy of the arm64-v8a file, so links to this name keep working. Not in a pre-release, see step 6 |

4. Give every release a `## What's new` heading. Only the part below it, up to the next heading of the same level, is
   shown in the app. Bold lines or smaller headings in it become the main changes in the banner. Without any, the first
   points do. The app shows headings, bold, lists, code, and https links. Everything else appears as plain text. The
   summary, install steps, and checksums go outside that part.
5. Do a short smoke test with the exact APK that will be published. It installs over the last published version, opens
   without a crash, keeps the settings and the download list, and shows what changed. Then publish it as a **pre-release**,
   without `tanuki-downloader.apk`. Only people who turned on **Test versions** are offered it.
6. It becomes the normal release only after the full gate has passed and the maintainer has tried the update on a phone. Do
   it in this order, so links to the fixed name never stop working:
   1. Upload `tanuki-downloader.apk` to the same release.
   2. Compare its checksum on GitHub with the one of `tanuki-downloader-<version>.apk`. They must be the same.
   3. Turn off **Set as a pre-release**. The tag and the other files stay as they are.

   Everyone gets it then, and phones that have it already aren't offered it again. If the gate or the try on a phone finds a
   problem, delete the release instead. The app stops offering it with its next check. Phones that installed it get the next version as usual.

Notes can be corrected later. The app replaces its saved copy with each check. Apart from the copy in step 6, don't add or
change files of a published release. Don't rename or move the repository either, because the installed apps look for updates
at this address only.

Release APKs are also kept on the maintainer's computer in `releases/`, which Git ignores.

## Bundled FFmpeg

youtubedl-android's FFmpeg package has files that the app doesn't use. During every build,
`trimFfmpeg` keeps only the libraries that FFmpeg, FFprobe, and Python need, directly or through
another library. `checkDebugFfmpeg` and `checkReleaseFfmpeg` then look into the finished APKs. The
build fails if a needed library is missing, or if an unused file or any part of v4l-utils is in an
APK. There is no list to update for a new youtubedl-android version, but check what changed and
update [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md). The code is in `buildSrc`.

## Pull requests

- Each pull request needs unit tests, lint, a release build, and the device tests related to the
  change. Changes to documentation only need no device tests. The full gate runs for each release.
- Keep each pull request to one change, and describe what it does and how you tested it.
- Add or update tests for behavior you change.
- By contributing, you agree that your work is licensed under the
  [GNU General Public License version 3](LICENSE).
