<p align="center">
  <img src="assets/brand/silly-cat.svg" alt="SillyPlayer logo" width="128" height="128" />
</p>

<h1 align="center">SillyPlayer</h1>

<p align="center">
  A fast, local-first music player for <strong>linux</strong>, <strong>windows</strong>, and <strong>android</strong>.
</p>

<p align="center">
  <a href="https://github.com/Luis-Tanese/SillyPlayer/releases/latest">
    <img src="https://img.shields.io/github/v/release/Luis-Tanese/SillyPlayer?style=flat-square&label=Latest%20Release" alt="Latest Release" />
  </a>
  <a href="https://github.com/Luis-Tanese/SillyPlayer/releases">
    <img src="https://img.shields.io/badge/Platforms-Linux%20%7C%20Windows%20%7C%20Android-blue?style=flat-square" alt="Platforms" />
  </a>
  <a href="https://discord.gg/Nh6yb6fvrU">
    <img src="https://img.shields.io/badge/Discord-Join%20Server-5865F2?style=flat-square&logo=discord&logoColor=white" alt="Discord" />
  </a>
  <a href="LICENSE">
    <img src="https://img.shields.io/badge/License-GPL%20v3%2B-green?style=flat-square" alt="License: GPL v3+" />
  </a>
</p>

---

## Stuff it can do

- Keep your local library organized by folder, artist, albums, liked songs, and recently played. You can drag and drop to reorder playlists, pin favorites to the top, import/export `.m3u` / `.m3u8` playlists, batch edit tags, clean up song titles, reconnect moved files, remove duplicates, and back up your library to a portable zip.
- View live synced or plain lyrics right in the expanded player (finally a use for it). Click or tap any line to jump to that part of the song, tweak the timing offset (with a "Line is singing now" calibration button), search LRCLIB, paste/edit your own `.lrc` lyrics, auto-fetch them (on by default), save `.lrc` files in `.sillyplayer/lyrics/` on desktop, embed lyrics in audio tags, and sync them between desktop and phone.
- Tweak audio with a 10-band EQ, bass/treble shelves, stereo balance, mono audio, headphone crossfeed (BS2B), per-device EQ presets, built-in AutoEQ headphone search, replay gain (track or album), per-song playback speed (with nightcore / daycore pitch shift), per-song volume boost up to 300%, smart shuffle (with song and artist exclusions), pause fades, crossfade, and a sleep timer.
- Search and play from youtube, soundcloud, or direct audio links, and download single songs or full youtube playlists/mixes in original audio or MP3. You can also paste a spotify playlist, album, or track link to pull in the songs automatically, match them from youtube or soundcloud, select only songs missing from your library, swap individual audio URLs, and retry failed downloads.
- Sync your music between desktop and android over local Wi-Fi or a USB cable (via ADB or USB tethering). Pair with a QR code or link, and pick whether to sync everything or just selected songs/playlists. Wi-Fi discovery is off by default; turn it on in Phone Sync if you want paired phones to find your computer when its IP changes.
- Scrobble to listenbrainz (including self-hosted servers) and last.fm with an offline queue, or turn on private mode to pause listening history, discord status, and scrobbling.
- Customize how it looks with 28 color palettes (dark and light modes), square artwork cropping, custom `.ttf` / `.otf` / `.ttc` fonts (Noto Sans is bundled), a borderless desktop window with native snapping and rounded corners in windowed mode, and live language switching (English and Deutsch built in, plus custom `.json` imports).
- All the extra bits you'd expect: global hotkeys (X11 and windows), MPRIS media keys on linux, discord rich presence with cover art, android auto and lockscreen controls, a home screen widget, listening stats, and a local 7-day error log you can save from Settings if something breaks (it only leaves your device if you send it).

---

## Translations (i18n)

Want to translate SillyPlayer into your language or test a translation? Read [`i18n/README.md`](i18n/README.md) for everything you need to know about translations.

---

## Building from source

If you want to mess around with the code or build SillyPlayer yourself, all the helper scripts are in [`scripts/`](scripts/).

### Build all platforms from Windows

On x64 Windows 10 or 11, use [WSL 2](https://learn.microsoft.com/en-us/windows/wsl/install) with Ubuntu 24.04. If you don't have it yet, run this once in PowerShell as administrator.

```powershell
wsl --install -d Ubuntu-24.04
```

Restart if prompted, then open Ubuntu once to create your Linux user. In a regular PowerShell or Command Prompt window, go to the SillyPlayer folder on your Windows drive and run

```powershell
.\build.cmd --setup
```

This installs build tools inside Ubuntu using `sudo`, then builds all three platforms. The first build downloads the SDKs and compiles the audio libraries. Later builds reuse the files under `~/.cache/sillyplayer-build/` inside WSL. If your Ubuntu 24.04 installation has a different name in `wsl -l -v`, set `$env:SILLYPLAYER_WSL_DISTRO` to that name in PowerShell.

| Command | Output in `dist/v<version>/` in your Windows checkout |
| --- | --- |
| `.\build.cmd` | All six packages and a checksum ZIP in `SHAs/` |
| `.\build.cmd windows` | x64 installer in `windows/` |
| `.\build.cmd linux` | x86-64 portable archive, Debian and Arch packages in `linux/` |
| `.\build.cmd android` | Release APKs for arm64-v8a and armeabi-v7a in `android/` |

You can also run `.\build.cmd windows --setup` to set up and build just one platform. Use `--setup` again when adding another platform.

The Android bootstrap automatically accepts the Android SDK licenses. Gradle signs the APKs with your local development key in `~/.local/share/SillyPlayer/signing/` inside WSL. Keep that key for future updates to your builds.

### Linux (desktop)

You'll need CMake, Ninja, a C++20 compiler, Qt 6 (Base, Declarative/Quick, SVG), `libmpv`, `taglib`, `libarchive`, OpenSSL, and `libX11`. On Ubuntu 24.04 / Linux Mint 22 you can grab the local dev SDK without `sudo` by running `./scripts/bootstrap-dev.sh` first.

```bash
./scripts/build.sh
./scripts/run.sh
```

To run the desktop tests:

```bash
./scripts/test.sh
```

### Windows (cross-compile from linux)

Windows builds are cross-compiled from linux with MinGW:

```bash
python3 scripts/windows-bootstrap.py
./scripts/windows-native.sh
./scripts/windows-build.sh
```

### Android

You can build the android app with the helper script (it sets up the local android SDK, Gradle, and native audio libs automatically if they aren't there yet):

```bash
./scripts/android-build.sh
```

Or pass a specific Gradle task, like `./scripts/android-build.sh :app:testDebugUnitTest :app:assembleRelease`.

---

## Installation

Grab the latest release for your platform from the [GitHub Releases](https://github.com/Luis-Tanese/SillyPlayer/releases/latest) page.

### Linux (x86_64)

- Debian / Ubuntu / Linux Mint / Pop!_OS: download `SillyPlayer-<version>-linux-amd64.deb` and install it (or just double-click it):

```bash
sudo apt install ./SillyPlayer-<version>-linux-amd64.deb
```

- Arch Linux / EndeavourOS / CachyOS / Manjaro: download `SillyPlayer-<version>-linux-x86_64.pkg.tar.zst` and install it with:

```bash
sudo pacman -U SillyPlayer-<version>-linux-x86_64.pkg.tar.zst
```

- Other distros / portable install: download `SillyPlayer-<version>-linux-x86_64.tar.xz`, extract it, and run `./install.sh` (or run `./sillyplayer` directly):

```bash
tar -xf SillyPlayer-<version>-linux-x86_64.tar.xz
cd SillyPlayer-<version>-linux-x86_64
./install.sh
```

> Migrating from `./install.sh`: installing the `.deb` or `.pkg.tar.zst` package cleans up older `~/.local/opt/sillyplayer` installs automatically while keeping your library, playlists, and settings.  
> Updating `.tar.xz`: just run `./install.sh` from the new release folder, it closes any running copy automatically.  
> Uninstalling `.tar.xz`: run `~/.local/opt/sillyplayer/uninstall.sh`.

### Windows (x86_64)

Download `SillyPlayer-<version>-windows-x86_64-setup.exe` and run the installer. It automatically closes any running SillyPlayer instance when updating, and your library and settings stay untouched.

### Android

Download the APK for your device:
- `SillyPlayer-<version>-android-arm64-v8a.apk` (recommended for almost all modern 64-bit android phones and tablets)
- `SillyPlayer-<version>-android-armeabi-v7a.apk` (for older 32-bit android devices)

Open the APK on your phone and allow installs from your browser or file manager if asked. If android blocks direct APK installs on your device (see [Keep Android Open](https://keepandroidopen.org/)), you can still install it over USB with ADB:

```bash
adb install SillyPlayer-<version>-android-arm64-v8a.apk
```

### Verifying Downloads

Every release includes `SillyPlayer-<version>-sha256.zip` with SHA-256 checksums for all release files.

---

## License

SillyPlayer is free and open-source software licensed under the **GNU General Public License v3.0 or later (GPL-3.0-or-later)**. See [`LICENSE`](LICENSE) for the full text.

Icons in `assets/icons/` are from [Lucide](https://lucide.dev/) (ISC License, see [`assets/icons/LICENSE`](assets/icons/LICENSE)).
