# Third-party notices

Tanuki Downloader is licensed under the GNU General Public License version 3 (see [LICENSE](LICENSE)).
The app includes the following third-party software. Each entry names the license that its
project publishes. The license texts are linked at the source.

## Bundled programs

These come inside the youtubedl-android libraries as native files and are unpacked by the app
on first start.

| Component | License | Source |
| --- | --- | --- |
| youtubedl-android 0.18.1 | GPL-3.0 | [JunkFood02/youtubedl-android](https://github.com/JunkFood02/youtubedl-android), a fork of [yausername/youtubedl-android](https://github.com/yausername/youtubedl-android) |
| yt-dlp | The Unlicense | [yt-dlp/yt-dlp](https://github.com/yt-dlp/yt-dlp) |
| yt-dlp-ejs, inside yt-dlp | The Unlicense, with Meriyah (ISC) and Astring (MIT) | [yt-dlp/ejs](https://github.com/yt-dlp/ejs) |
| Python 3.12 | Python Software Foundation License version 2 | [python/cpython](https://github.com/python/cpython/blob/main/LICENSE) |
| FFmpeg 7.1.1 | GPL-3.0-or-later (see below) | [ffmpeg.org/legal.html](https://ffmpeg.org/legal.html) |
| QuickJS | MIT | [bellard/quickjs](https://github.com/bellard/quickjs/blob/master/LICENSE) |

FFmpeg is LGPL 2.1 or later, but its optional GPL parts make the whole build GPL when they are
used. This build reports that it was made with `--enable-gpl` and `--enable-version3`, so
GPL version 3 or later applies. youtubedl-android explains how its Python and FFmpeg packages are
built in
[BUILD_PYTHON.md](https://github.com/JunkFood02/youtubedl-android/blob/master/BUILD_PYTHON.md)
and [BUILD_FFMPEG.md](https://github.com/JunkFood02/youtubedl-android/blob/master/BUILD_FFMPEG.md).

## Libraries inside the bundled programs

The Python and FFmpeg packages contain more libraries, but not their license files. The licenses
below were read from each project's own source or release archive in December 2026. A version is
named only when the bundled file shows it. For the others, the license is the one the project
published when it was checked, and it was not possible to confirm the exact bundled version.

### In the Python package

| Library | License | Project |
| --- | --- | --- |
| bzip2 1.0.8 | bzip2 license (BSD style) | [sourceware.org/bzip2](https://sourceware.org/bzip2/) |
| Expat 2.7.3 | MIT | [libexpat](https://github.com/libexpat/libexpat) |
| GDBM | GPL-3.0-or-later | [gnu.org/software/gdbm](https://www.gnu.org/software/gdbm/) |
| GNU Readline 8.3 (readline, history) | GPL-3.0-or-later | [gnu.org/software/readline](https://tiswww.case.edu/php/chet/readline/rltop.html) |
| libandroid-posix-semaphore | MIT | [Termux](https://github.com/termux/termux-packages/tree/master/packages/libandroid-posix-semaphore) |
| libandroid-support | Apache-2.0 and MIT | [Termux](https://github.com/termux/libandroid-support) |
| libc++ | Apache-2.0 with LLVM exceptions | [llvm.org](https://github.com/llvm/llvm-project/tree/main/libcxx) |
| libcrypt | BSD-2-Clause, as stated by Termux | [Termux](https://github.com/termux/termux-packages/tree/master/packages/libcrypt) |
| libffi | MIT | [libffi](https://github.com/libffi/libffi) |
| Mozilla CA certificates (cert.pem) | MPL-2.0 | [curl.se](https://curl.se/docs/caextract.html) |
| Mutagen | GPL-2.0-or-later | [mutagen](https://github.com/quodlibet/mutagen) |
| ncurses 6.5 (ncurses, form, menu, panel) | MIT (X11 style) | [invisible-island.net](https://invisible-island.net/ncurses/) |
| OpenSSL 3 (ssl, crypto) | Apache-2.0 | [openssl](https://github.com/openssl/openssl) |
| PyCryptodomex | BSD-2-Clause and public domain | [pycryptodome](https://github.com/Legrandin/pycryptodome) |
| SQLite 3.50.4 | Public domain | [sqlite.org](https://www.sqlite.org/copyright.html) |
| XZ Utils 5.8.1 (liblzma) | 0BSD | [xz](https://github.com/tukaani-project/xz) |
| zlib 1.3.1 | zlib | [zlib](https://github.com/madler/zlib) |

libcrypt is a small Termux library. Its license file is a template without a name or year, so only
the license type that Termux states could be confirmed.

### In the FFmpeg package

This package is a modified copy of the one that youtubedl-android publishes. The build leaves out
every file that the app doesn't use, such as webcam support (v4l-utils), GObject, extra variants of
FFTW and PCRE2, headers, and links with no use at run time. The remaining files are unchanged. The
build steps are in [buildSrc](buildSrc/src/main/java/io/takasoft/packaging).

| Library | License | Project |
| --- | --- | --- |
| Android system libraries (android, mediandk) | Apache-2.0 | [android.googlesource.com](https://android.googlesource.com/platform/frameworks/base/) |
| Brotli | MIT | [brotli](https://github.com/google/brotli) |
| bzip2 1.0.8 | bzip2 license (BSD style) | [sourceware.org/bzip2](https://sourceware.org/bzip2/) |
| dav1d | BSD-2-Clause | [videolan.org](https://code.videolan.org/videolan/dav1d) |
| FFTW 3 | GPL-2.0-or-later | [fftw3](https://github.com/FFTW/fftw3) |
| Fontconfig | MIT style | [freedesktop.org](https://gitlab.freedesktop.org/fontconfig/fontconfig) |
| FreeType | FreeType License or GPL-2.0 | [freetype.org](https://freetype.org/license.html) |
| FriBidi | LGPL-2.1-or-later | [fribidi](https://github.com/fribidi/fribidi) |
| Game Music Emu | LGPL-2.1-or-later, or GPL-2.0-or-later when built with its MAME YM2612 emulator | [game-music-emu](https://github.com/libgme/game-music-emu) |
| GLib 2.86.0 | LGPL-2.1-or-later | [glib](https://gitlab.gnome.org/GNOME/glib) |
| GMP | LGPL-3.0-or-later or GPL-2.0-or-later | [gmplib.org](https://gmplib.org/) |
| GnuTLS 3.8.10 | LGPL-2.1-or-later | [gnutls](https://gitlab.com/gnutls/gnutls) |
| Graphite2 | LGPL-2.1-or-later | [graphite](https://github.com/silnrsi/graphite) |
| HarfBuzz | MIT style (Old MIT) | [harfbuzz](https://github.com/harfbuzz/harfbuzz) |
| LAME (mp3lame) | LGPL-2.0-or-later | [lame.sourceforge.io](https://lame.sourceforge.io/) |
| libandroid-glob | BSD-3-Clause | [Termux](https://github.com/termux/termux-packages/tree/master/packages/libandroid-glob) |
| libaom | BSD-2-Clause | [aomedia.googlesource.com](https://aomedia.googlesource.com/aom/) |
| libass | ISC | [libass](https://github.com/libass/libass) |
| libbluray 1.3.4 | LGPL-2.1-or-later | [videolan.org](https://code.videolan.org/videolan/libbluray) |
| libiconv | LGPL-2.1-or-later | [gnu.org/software/libiconv](https://www.gnu.org/software/libiconv/) |
| Libidn2 | LGPL-3.0-or-later or GPL-2.0-or-later | [libidn2](https://gitlab.com/libidn/libidn2) |
| libpng | libpng license version 2 | [libpng](https://github.com/pnggroup/libpng) |
| libsamplerate | BSD-2-Clause | [libsamplerate](https://github.com/libsndfile/libsamplerate) |
| libsodium | ISC | [libsodium](https://github.com/jedisct1/libsodium) |
| libsoxr 0.1.3 | LGPL-2.1-or-later | [soxr](https://sourceforge.net/projects/soxr/) |
| libssh 0.11.3 | LGPL-2.1-or-later | [libssh.org](https://www.libssh.org/) |
| libudfread | LGPL-2.1-or-later | [videolan.org](https://code.videolan.org/videolan/libudfread) |
| libunistring | LGPL-3.0-or-later or GPL-2.0-or-later | [gnu.org/software/libunistring](https://www.gnu.org/software/libunistring/) |
| libvpx 1.15.2 | BSD-3-Clause | [libvpx](https://github.com/webmproject/libvpx) |
| libwebp (webp, sharpyuv) | BSD-3-Clause | [libwebp](https://github.com/webmproject/libwebp) |
| libxml2 | MIT | [libxml2](https://gitlab.gnome.org/GNOME/libxml2) |
| Little CMS 2 | MIT | [Little-CMS](https://github.com/mm2/Little-CMS) |
| mpg123 | LGPL-2.1 | [mpg123.de](https://www.mpg123.de/) |
| Nettle (nettle, hogweed) | LGPL-3.0-or-later or GPL-2.0-or-later | [nettle](https://git.lysator.liu.se/nettle/nettle) |
| ocl-icd (OpenCL) | BSD-2-Clause | [ocl-icd](https://github.com/OCL-dev/ocl-icd) |
| Ogg | BSD-3-Clause | [ogg](https://github.com/xiph/ogg) |
| OpenCORE AMR (amrnb, amrwb) | Apache-2.0 | [opencore-amr](https://sourceforge.net/projects/opencore-amr/) |
| OpenMPT 0.8.3 | BSD-3-Clause | [openmpt](https://github.com/OpenMPT/openmpt) |
| Opus | BSD-3-Clause | [opus](https://github.com/xiph/opus) |
| PCRE2 | BSD-3-Clause with the PCRE2 exception | [pcre2](https://github.com/PCRE2Project/pcre2) |
| rav1e 0.8.1 | BSD-2-Clause | [rav1e](https://github.com/xiph/rav1e) |
| Rubber Band | GPL-2.0-or-later | [rubberband](https://github.com/breakfastquay/rubberband) |
| SRT 1.5.4 | MPL-2.0 | [srt](https://github.com/Haivision/srt) |
| SVT-AV1 | BSD-3-Clause-Clear | [SVT-AV1](https://gitlab.com/AOMediaCodec/SVT-AV1) |
| Theora | BSD-3-Clause | [theora](https://github.com/xiph/theora) |
| vid.stab | GPL-2.0-or-later (relicensed to LGPL in August 2026, after this package was built) | [vid.stab](https://github.com/georgmartius/vid.stab) |
| VMAF | BSD-2-Clause-Patent | [vmaf](https://github.com/Netflix/vmaf) |
| vo-amrwbenc | Apache-2.0 | [opencore-amr](https://sourceforge.net/projects/opencore-amr/files/vo-amrwbenc/) |
| Vorbis | BSD-3-Clause | [vorbis](https://github.com/xiph/vorbis) |
| x264 | GPL-2.0-or-later | [videolan.org](https://code.videolan.org/videolan/x264) |
| x265 | GPL-2.0-or-later | [x265_git](https://bitbucket.org/multicoreware/x265_git) |
| Xvid | GPL-2.0-or-later | [xvid.com](https://www.xvid.com/) |
| XZ Utils 5.8.1 (liblzma) | 0BSD | [xz](https://github.com/tukaani-project/xz) |
| ZeroMQ | MPL-2.0 | [libzmq](https://github.com/zeromq/libzmq) |
| zimg | WTFPL | [zimg](https://github.com/sekrit-twc/zimg) |
| zlib 1.3.1 | zlib | [zlib](https://github.com/madler/zlib) |

## Libraries

| Component | License |
| --- | --- |
| AndroidX (core, activity, browser, lifecycle, work, Compose, Material 3) | Apache-2.0 |
| Kotlin standard library and kotlinx.coroutines | Apache-2.0 |
| Jackson (core, annotations, databind) 2.11, used by youtubedl-android | Apache-2.0 |
| Apache Commons IO 2.5 and Commons Compress 1.12, used by youtubedl-android | Apache-2.0 |
| Guava listenablefuture 1.0 | Apache-2.0 |
| JetBrains annotations | Apache-2.0 |

Libraries used only by the tests (JUnit 4, which is EPL-1.0, the JSON reference library, and
AndroidX Test) are not part of the app.
