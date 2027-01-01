# Tanuki Downloader

<img src="docs/screenshots/launcher-icon.png" alt="The Tanuki Downloader icon, shown plain and with a themed icon" width="307">

A free, open source Android app that saves videos and music from links you have permission to
download. Paste a link, share one from another app, or search, then save the video as MP4 or
the audio as M4A with clean tags. It works best with YouTube, and with many other sites too (see
[Other sites](#other-sites)).

Tanuki Downloader is a downloader only. Finished files open or share in the music or video app
you already use.

## Screenshots

These were made from generated test media, not real songs or videos.

<p>
<img src="docs/screenshots/main.png" alt="The main screen with a link box and download options" width="200">
<img src="docs/screenshots/preview.png" alt="A link preview before downloading" width="200">
<img src="docs/screenshots/playlist.png" alt="A playlist's page with its songs, their pictures and lengths, and which ones are already saved" width="200">
</p>
<p>
<img src="docs/screenshots/edit-tags.png" alt="Editing the title, artist, and album of a playlist item" width="200">
<img src="docs/screenshots/queue.png" alt="The download queue with thumbnails, lengths, sizes, and the site each one is from" width="200">
<img src="docs/screenshots/waiting.png" alt="A download that waits in the queue, with a Start button" width="200">
<img src="docs/screenshots/settings.png" alt="The settings page with the settings for new links and the download queue" width="200">
<img src="docs/screenshots/save-folders.png" alt="The settings for the save folders, with a Choose folder button for music and one for videos" width="200">
</p>

## Features

- **Links in many ways.** Paste a link, share it from a browser or another app, or type words
  to search YouTube in your browser and bring a link back. Links work without the `https://` at
  the front too (see [Other sites](#other-sites)).
- **Link previews.** See the title, thumbnail, and site before you download. They come almost at once from
  YouTube, Vimeo, SoundCloud, Dailymotion, Streamable, and TED, and after a few seconds from other sites. Three switches choose
  when previews appear: for shared links, for pasted or typed links, and for links picked in
  search. Links without a preview start downloading right away. With **Add to queue** chosen under
  **New links** in the settings, they wait instead, like the ones you add with the button below.
- **Other sites.** Single videos and songs from any site that yt-dlp can read, with a preview, the download
  queue, and Convert to audio (see [Other sites](#other-sites)).
- **Playlists and Mixes.** A YouTube playlist opens on its own page with its channel, number of songs, and total
  length, and each song's picture, channel, and length. Search it, pick the songs you want, choose the
  format, and edit each song's title, artist, and album before downloading. Songs you already have in
  that format are marked and aren't downloaded again. They only get the playlist's name (see
  [Playlist tags](#playlist-tags)). A search only hides songs, so the ones you picked stay
  picked. Private and deleted videos are listed but can't be picked. File sizes aren't shown, because
  YouTube would have to be asked about every song separately.
- **Video or audio.** Video is saved as MP4 at Auto, 480p, 720p, or 1080p. Audio is saved as
  M4A, with the thumbnail embedded as cover art. If the cover art can't be fetched, the
  download still finishes without it.
- **Convert to audio.** A finished video can also be saved as an M4A song in your music folder. The
  video stays as it is, and nothing is downloaded again, so this works offline too. AAC sound is
  copied without any loss, and other sound is converted to AAC. The song gets the video's title,
  artist, album, and playlists, and its thumbnail as cover art, or a picture from the video without
  a connection. A song that is already saved is kept, unless **Overwrite existing files** is on. A
  playlist entry converts all its videos.
- **Tags.** Title, artist, and album are filled in from the source when possible, and you can
  change them before downloading. Items from a playlist also record the playlist name (see
  [Playlist tags](#playlist-tags)).
- **Download queue.** Up to four downloads run at the same time (three by default), and new
  ones start in the order you add them. Each entry shows the thumbnail, title, artist or channel,
  length, file size, format, the site it is from, such as `youtube.com`, and whether it was made from a
  video. Tap an entry for the file name, folder, link, and how you added it: shared, pasted, or from search.
- **Add to queue.** Next to Download, on a link's preview, a playlist's page, and for several links at
  once. The download then starts by itself whenever your phone is on Wi-Fi, even while the app is closed (see
  [Waiting for Wi-Fi](#waiting-for-wi-fi)). Tap Start on one, or Start all, to use any network. Turn off **Start on
  Wi-Fi** in the settings to only collect downloads for later.
- **History.** Finished items stay in the list with Play and Share buttons. Play opens the file
  in another app. With several players installed, Android asks which one to use and can remember
  your choice. Downloads that you started and that stopped because Android closed the app show as
  Interrupted and can be retried. Waiting ones keep waiting.
- **Any save folder.** Videos go to `Movies/TanukiDownloader` and music to `Music/TanukiDownloader`. In the
  settings you can choose another folder for each, also on an SD card or a USB drive (see [Save folders](#save-folders)).
- **Clear errors.** Failures say what went wrong in plain words. Copy error details puts the
  full details on the clipboard for a bug report.
- **Japanese and other input methods.** Text being composed by the keyboard is never cut off
  or sent early.
- **English, Japanese, and Spanish.** The app follows your phone's language (see [Languages](#languages)).
- **Updates in the app.** A banner tells you about a new version and its main changes. After a tap on
  Update, the app downloads it, checks it, and installs it (see [App updates](#app-updates)). What's new
  in the settings has the notes of recent versions, also offline.
- **One settings page.** The gear button opens it. Switches and choices there apply right away.
- **Settings that stay.** Settings and the download list survive app updates and are included
  in Android's backup. The downloaded files themselves are not part of the app backup.

The app needs Android 10 or newer on a 64-bit ARM or x86 device.

## Languages

The app is in English, Japanese (日本語), and Spanish (español). It uses the first of your phone's languages that it has, or
English. On Android 13 and newer you can also pick a language just for this app, with **Language** in its settings. Downloads that
are already in the list follow the change. The names of files, tags, and folders don't depend on the language.

The release notes, the details of an error, and the report that **Copy error details** makes are always in English.

Is a translation wrong, unnatural, or cut off? Please [open an issue](https://github.com/takasoft/tanuki-downloader/issues/new)
with the text as the app shows it, the language, and how you would say it. A screenshot helps if something doesn't fit. You
can also send a fix. The texts are in `strings.xml` files, and [CONTRIBUTING.md](CONTRIBUTING.md#translations) has a short
glossary.

## Other sites

The app has no list of sites. It gives every link to [yt-dlp](https://github.com/yt-dlp/yt-dlp), which knows
[many sites](https://github.com/yt-dlp/yt-dlp/blob/master/supportedsites.md) and also looks for a video on pages that it
doesn't know. A link straight to a video or music file works too.

**Not every site works, and one that works today can stop tomorrow,** because sites change. The daily yt-dlp update often
fixes that. These are the limits:

- **One video or song per link.** Playlists, albums, channels, and pages with several videos only work from YouTube. For
  others the app says that there are several, and downloads none of them.
- **Finished recordings only.** The app refuses live streams. A few sites don't say that a stream is live. Then you may
  get only a short piece of it. A stream that goes on without a known size stops after 2 GB or 3 hours.
- **No sign-in, no cookies of yours, no DRM.** Videos that need an account or a password, or that are protected, fail with a message.
- **Some sites only let web browsers in.** yt-dlp can pretend to be one with an extra library, which the app doesn't have.
- **Titles and tags depend on the site.** The title is often the one of the page. It isn't split into artist and title, like it
  is for YouTube. Many sites don't tell the length, the channel, or the video's height. Without the height, the chosen quality can't be kept to.
- **The file can be another type than MP4,** such as WebM, if the site has nothing else.
- **Links with other than plain letters,** such as Japanese ones, have to be in the form that browsers copy, with `%` signs.
- **A link without `https://`** works when it is alone in the text or on its line, like `videos.example.com/evening`. The app then uses
  `https://`. Within other words, or with a rare ending after the last dot, it counts as words to search. Add the `https://`, or `http://` for a site that needs it.

File names end with the site's name and a short code made from the link, for example `Evening walk [videos.example 1f3a9c2b10].mp4`.
That is how the app knows that you already have a video. The same video through a different link, or from another site, counts as a new one.

## Save folders

**Choose folder** in the settings opens Android's own folder picker, once for music and once for videos. The app needs no
storage permission for that. Android gives it access to the folder you pick, and to nothing else. A new folder is only for
new files. The ones that you already have stay where they are, and the app still finds, plays, shares, and converts them.

Older versions, which had no **Choose folder** button, saved videos in `Download/TanukiDownloader`. Now new ones go to Movies,
unless you had chosen another folder.

- **Android doesn't allow every folder.** From Android 11 on, you can't pick the top of the phone's storage or of an SD
  card, the Download folder itself, or the Android folder. Pick or make a folder inside instead.
- **If the folder can't be used,** because the SD card is out, it is full, or the access is gone, nothing is lost. The file goes to
  the default folder, and its entry and the settings say so. After a reinstall, choose the folder again.
- **Files that are already there** count as saved if their name ends like the app's own, with the video's ID in
  brackets. Files that the app didn't save itself are only replaced if you turn on **Overwrite existing files**, and never get a
  playlist's name.
- **Other apps** show the files in folders on the phone and on SD cards like any others. They usually don't show files on a USB drive, or in
  a folder with a file named `.nomedia`. Play and Share in this app work there too. Saving to a USB drive hasn't been tried with a real one yet.
- **While a file is being saved** into a folder outside Music, Movies, and Download, it has a hidden name that starts with `.tanuki-`. File managers
  that show hidden files can see it. If the app is closed in the middle, it deletes that file the next time it starts.
- **Convert to audio** first copies a video from such a folder into the app, because Android doesn't let FFmpeg open it there. The phone
  needs that much free space for a moment.

The access to folders that you used earlier stays, so that their files can still be played. Uninstalling the app, or clearing its
data, removes it.

## Waiting for Wi-Fi

Downloads added with **Add to queue** start whenever your phone is on Wi-Fi. If it is on Wi-Fi already, they start
right away. Otherwise they wait until Wi-Fi comes. They survive closing the app, app updates, and restarts of the
phone. The same goes for links that the **New links** setting adds by itself. Download itself starts right away on any
network.

- **Off means only by hand.** With **Start on Wi-Fi** turned off, downloads wait until you tap Start or Start all.
  Turning it on again starts them if your phone is on Wi-Fi.
- **Unmetered Wi-Fi only.** Wi-Fi that Android treats as metered, such as another phone's hotspot, doesn't
  count, because it uses up mobile data. You can change this for each network in Android's Wi-Fi settings.
  A VPN makes no difference: the Wi-Fi below it counts. Mobile data and cables never start a download.
- **The entry says why it waits,** also when the Wi-Fi is metered or has no working internet yet.
- **Cancelled stays cancelled.** A download that you cancel, or that fails, doesn't start again until you tap Retry.
- **When Wi-Fi is lost,** downloads that Wi-Fi started stop, wait again, and later go on with the part
  they already have. Downloads that you started yourself keep going on any network.
- **A notification** shows the progress and has a Cancel button. A tap opens the queue. The app asks for
  the notification permission when the first download waits for Wi-Fi or starts on it, and works the same without it.

How long Android lets the app download while it is closed depends on the version:

| Android | While the app is closed |
| --- | --- |
| 14 and newer | Hours at a time. About 10 minutes at a time after a restart of the phone, or if your phone was on metered Wi-Fi shortly before |
| 12 and 13 | No limit. If the phone's version of Android doesn't allow that, about 10 minutes at a time |
| 10 and 11 | No limit |

A download that is cut off by such a limit waits and goes on soon after, from where it stopped. Android decides when to
start the app, so it can take a while in battery saver or if you rarely use the app. If a phone has no
mobile data and goes from metered Wi-Fi to other Wi-Fi, it can take up to about an hour until the app notices.
After **Force stop** in Android's settings nothing starts until you open the app again.

## App updates

When you open the app, it asks GitHub for a newer version, at most once a day. It never does that in the
background. You can turn that off with **Check every day** in the settings, under **About**, and look by hand with
**Check for updates**.

- **You decide.** Nothing is downloaded before you tap **Update**, which shows the size. **Skip this version**
  hides the banner until there is a newer one. Keep the app open while the update downloads. If Android stops
  it, nothing is broken, and **Update** starts over.
- **Your downloads come first.** The app closes to install an update, so it waits until downloads and
  conversions are finished. Downloads that only wait in the queue stay there. If you leave the update's page
  meanwhile, the app doesn't close by itself. The banner then has an **Install** button. Android needs a few seconds
  after the app has closed. Then you can open the new version.
- **What's new** shows once after an update, with the changes of every version you skipped, and at any time in
  the settings. The notes are in English.
- **Test versions** is a switch for trying new versions before everyone gets them. It is off by default. They can
  have more problems.

Android asks you once to allow this app to install updates. After that:

| Android | Installing an update |
| --- | --- |
| 12 and newer | Usually without another question. Android can still ask |
| 10 and 11 | Android asks each time |

Before it installs a file, the app checks its size and its SHA-256 checksum, which GitHub lists for every release
file. It also checks that the file is this app, is newer, is the version you were offered, and is signed with the same
key as the installed one. A file that fails is deleted, and the app says so. Downloads only come from GitHub's own
servers, over HTTPS.

This works for the APKs from this project's [releases](https://github.com/takasoft/tanuki-downloader/releases).
They are signed with the certificate that has this SHA-256 fingerprint:

```text
f0a38de508cfc554870adebb3cbb4372ca75bc7c0b1a0744802ce71bedce6cd1
```

If you build the app yourself, your copy has another signature, so Android can't update it with those files. It
then doesn't look for updates, and only shows the release notes when you ask for them.

## Permitted use

Only download content that you own or have permission to download, and follow the terms of
the site you download from and the laws where you live.

Tanuki Downloader does not sign in to any account, does not use your browser's cookies, and does not get
around paywalls, DRM, or any other access control. Content that needs those simply fails with
an error.

Tanuki Downloader is not affiliated with, endorsed by, or sponsored by YouTube, Google, or any other site.
YouTube is a trademark of Google LLC.

## Permissions

| Permission | Why |
| --- | --- |
| Internet | Downloads, previews, and updates of the app and yt-dlp |
| View network connections | To notice Wi-Fi |
| Run at startup | Waiting downloads and the daily yt-dlp check go on after a restart |
| Run user-initiated data transfer jobs | Long downloads on Wi-Fi while the app is closed, on Android 14 and newer |
| Run foreground service | The same on Android 13 and older |
| Prevent phone from sleeping | Used by Android's WorkManager library for the daily yt-dlp check |
| Notifications | Progress of downloads that Wi-Fi started. Optional, on Android 13 and newer |
| Install unknown apps | To install the app's own updates after you tap Update. Android asks you in its settings the first time. Everything else works without it |
| Update apps without asking | Lets the app update itself without another question, on Android 12 and newer. It doesn't work for other apps |

The app needs no storage permission, because Android lets it save into the shared folders and open its own files. For
any other folder, you give it access yourself by choosing it (see [Save folders](#save-folders)).

## Privacy

There is no account, no analytics, no ads, and no tracking. The app keeps its settings and
download list on your device.

The app contacts these servers, and only for these reasons. With links to YouTube only, the last row never applies:

| Server | Why |
| --- | --- |
| `www.youtube.com` | Link previews (through YouTube's public oEmbed page), and the video, playlist, and Mix pages that yt-dlp reads to download |
| `i.ytimg.com` | Thumbnails for previews, cover art, entries in the download queue, and a playlist's page. The page asks for its cover and for the songs that are on screen, not for the whole list. Finished entries and saved songs use the picture in their own file, and only ask this server when the file has none or is gone |
| YouTube's media servers | The video and audio files you download |
| `api.github.com` | The daily look for a new version of the app, and automatic yt-dlp updates, described below |
| `github.com` and `*.githubusercontent.com` | The files of those updates. The app's own are only downloaded after you tap Update |
| The site of any other link that you open in the app, and the servers that its page points to | The page, its video or music, and its picture for the preview, the queue, and cover art. The picture is only loaded over HTTPS. Vimeo, SoundCloud, Dailymotion, Streamable, and TED are also asked for the title and picture through their public oEmbed pages, and get no other site's links |

Search opens `https://www.youtube.com/results?search_query=...` in your browser or in the
YouTube app, so that request comes from those apps, not from Tanuki Downloader. Preview
requests identify the app as `TanukiDownloader/<version>`, where the version is the UTC time the
app was built. So do requests for pictures and oEmbed pages, and the requests to GitHub for the app's own updates. yt-dlp's requests look like a browser's. As with any website, GitHub also sees your IP
address and the time. The app sends nothing else, and no account is involved.

A link to another site can be private, for example one that was made only for you. The app keeps the links in your download
list, and so in Android's backup, because Retry needs them. They are not written into the saved files. In the details of an
error, in the report that **Copy error details** makes, and in the device's log, only the name of the site is left of them.

### Automatic yt-dlp updates

The downloading is done by [yt-dlp](https://github.com/yt-dlp/yt-dlp). YouTube and other sites change often,
and older versions of yt-dlp stop working, so the app keeps yt-dlp up to date by itself:

- Once a day, when the device is online, the app asks
  `https://api.github.com/repos/yt-dlp/yt-dlp/releases/latest` for the newest stable release.
- If that release is newer than the copy in the app, the app downloads the yt-dlp file from
  that GitHub release and uses it from then on. If the new copy can't be set up, the app goes
  back to the version it shipped with.
- The download uses HTTPS, which checks that the file comes from GitHub. The app does not
  check a separate checksum or signature.
- You can also check right away with **Update yt-dlp now** in the settings, under **About**.

Without updates, downloads may stop working until the app itself is updated.

## Playlist tags

When an item is downloaded as part of a playlist, the app writes the playlist into the file's
standard **grouping** tag (`©grp` in M4A and MP4 files). Any music player or tag editor that
shows the grouping tag can read it.

The format is:

- One line per playlist, separated by a line break (`\n`).
- Each line is `<playlist name> #<position>`, where the position is the item's place in the
  original playlist, starting at 1. For example: `Road Trip #12`.
- To read the name, remove only the last ` #<digits>` from the line. A playlist named `Mix #3`
  at position 5 is written as `Mix #3 #5`.
- The name is trimmed, and line breaks or other control characters in it become spaces.
- Files that were not downloaded from a playlist have no grouping tag.

The playlist name never goes into the album tag, and the position never goes into the track
number. Those stay free for the real album.

When you download a playlist, the songs in it that you already have in that format get its line too, and
aren't downloaded again. If you have all of them, the button says **Add playlist name**. With **Add to
queue**, that happens when the download starts. To download a saved song again, turn on **Overwrite existing
files** before you open the playlist, and check the song there.

To add a line to a saved file, the app builds an updated copy
with the new tag, keeping every other tag and the cover art, and checks that copy before writing
it over the file. A backup of the original is kept until the new content has been written and
read back. If writing fails, the original is put back right away. If the app is killed or the
phone loses power in the middle, the file can stay cut off until the app next runs, and then the
original is put back. Uninstalling the app or clearing its data before that removes the backup.
Playlists are matched by name, so the same playlist is never listed twice, and a new position
replaces the old one. The app only
changes files it saved itself, so after reinstalling the app, older files are left
as they are. In a [chosen folder](#save-folders), files that the download list still knows after a restore count as its own.

## Building

You need JDK 17 and the Android SDK with platform 35. Point `ANDROID_HOME` at the SDK, or set
`sdk.dir` in `local.properties`.

On macOS or Linux:

```sh
./gradlew assembleDebug
```

On Windows:

```bat
gradlew.bat assembleDebug
```

The APKs are written to `app/build/outputs/apk/debug/`, one for `arm64-v8a` and one for
`x86_64`.

`./gradlew assembleRelease` builds a shrunk release APK. It is unsigned unless signing settings
are given, either as the environment variables `TANUKI_STORE_FILE`, `TANUKI_STORE_PASSWORD`,
`TANUKI_KEY_ALIAS`, and `TANUKI_KEY_PASSWORD`, or as a properties file with the keys
`storeFile`, `storePassword`, `keyAlias`, and `keyPassword`. The properties file is
`tanuki-downloader.properties` in the project folder unless `TANUKI_SIGNING_PROPERTIES` names
another file. Git ignores that file name, so keys never end up in the repository.

### Versions

The version is the UTC time of the build, so nobody has to pick a number:

- Release builds, made with `-Ptanuki.release=true`, are named like `2026.12.28-0640`. The matching
  release tag is `v2026.12.28-0640`. In PowerShell, put quotes around the whole option.
- All other builds are named like `20261228T064012Z`, so they can't be mistaken for a release.

Android's internal version code is the number of seconds from the start of 2020 (UTC) to the same
moment. It always goes up, so a newer build installs over an older one signed with the same key.
The APK file names carry the version too. In a release they are `tanuki-downloader-<version>.apk` for phones and
`tanuki-downloader-<version>-x86_64.apk` for emulators. `tanuki-downloader.apk` is a copy of the first one, so
links to that name keep working.

See [CONTRIBUTING.md](CONTRIBUTING.md) for tests.

## License

Tanuki Downloader is free software under the [GNU General Public License version 3](LICENSE).
It includes yt-dlp, Python, FFmpeg, QuickJS, youtubedl-android, AndroidX, and other libraries
under their own licenses. See [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).
