<p align="center">
  <img src="assets/brand/silly-cat.svg" alt="SillyPlayer logo" width="128" height="128" />
</p>

<h1 align="center">SillyPlayer</h1>

<p align="center">
  A fast, local-first music player for <strong>Linux</strong>, <strong>Windows</strong>, and <strong>Android</strong>.
</p>

<p align="center">
  <a href="https://github.com/Luis-Tanese/SillyPlayer/releases/latest">
    <img src="https://img.shields.io/github/v/release/Luis-Tanese/SillyPlayer?style=flat-square&label=Latest%20Release" alt="Latest Release" />
  </a>
  <a href="https://github.com/Luis-Tanese/SillyPlayer/releases">
    <img src="https://img.shields.io/badge/Platforms-Linux%20%7C%20Windows%20%7C%20Android-blue?style=flat-square" alt="Platforms" />
  </a>
  <a href="LICENSE">
    <img src="https://img.shields.io/badge/License-GPL%20v3%2B-green?style=flat-square" alt="License: GPL v3+" />
  </a>
</p>

---

## Installation

Download the latest release for your platform from the [GitHub Releases](https://github.com/Luis-Tanese/SillyPlayer/releases/latest) page.

### Linux (x86_64)

- **Debian / Ubuntu / Linux Mint / Pop!_OS:** download `SillyPlayer-<version>-linux-amd64.deb` and install it with:

```bash
sudo apt install ./SillyPlayer-<version>-linux-amd64.deb
```

- **Arch Linux / EndeavourOS / CachyOS / Manjaro:** download `SillyPlayer-<version>-linux-x86_64.pkg.tar.zst` and install it with:

```bash
sudo pacman -U SillyPlayer-<version>-linux-x86_64.pkg.tar.zst
```

- **Other Linux distros / portable install:** download `SillyPlayer-<version>-linux-x86_64.tar.xz`, extract it, and run `./install.sh` (or `./sillyplayer` directly):

```bash
tar -xf SillyPlayer-<version>-linux-x86_64.tar.xz
cd SillyPlayer-<version>-linux-x86_64
./install.sh
```

> **Migrating from `./install.sh`:** Installing the `.deb` or `.pkg.tar.zst` package automatically cleans up older `~/.local/opt/sillyplayer` installs while preserving your library, playlists, and settings.  
> **Updating `.tar.xz`:** Exit SillyPlayer first, then run `./install.sh` from the new release folder.  
> **Uninstalling `.tar.xz`:** Run `~/.local/opt/sillyplayer/uninstall.sh`.

### Windows (x86_64)

1. Download `SillyPlayer-<version>-windows-x86_64-setup.exe`.
2. Run the installer and follow the prompts.

> **Updating:** Close SillyPlayer and run the newer `setup.exe`, your library and settings are saved.

### Android

1. Download the APK for your device:
   - **`SillyPlayer-<version>-android-arm64-v8a.apk`** (recommended for almost all modern Android phones and tablets, 64-bit ARM)
   - **`SillyPlayer-<version>-android-armeabi-v7a.apk`** (for older 32-bit ARM devices)
2. Open the APK on your phone and allow installation from your browser or file manager if prompted.

### Verifying Downloads

Every release includes `SillyPlayer-<version>-sha256.zip` with SHA-256 checksums for all release files.

---

## Silly Features

- **Local Library & Playlists:** Organize songs by folder, artist, generated or custom albums, liked songs, and recently played. Reorder playlists with drag and drop, pin favorites to the top, import/export `.m3u` / `.m3u8` playlists, and batch edit tags, clean up song titles, or remove duplicates.
- **Audio Controls:** 10-band equalizer with custom presets, per-song playback speed (with Nightcore / Daycore pitch shift), per-song volume boost up to 300%, smart shuffle, pause fades, crossfade between songs, and a sleep timer.
- **Browse & Downloads:** Search and play from YouTube, SoundCloud, or direct audio links, and download single songs or full YouTube playlists/mixes in original audio or MP3.
- **Local Wi-Fi Phone Sync** — Pair your phone with a QR code or link, then sync your library or selected music. Wi-Fi discovery is off by default. Enable it in Phone Sync to let paired phones find this computer after its address changes. Both devices need the updated app for discovery. Direct sync still works at the saved address.
- **Themes & Customization:** 28 color palettes with dark and light modes, square artwork cropping, and instant language switching (community translations live in `i18n/`).
- **Desktop & Mobile Extras:** Global hotkeys (X11 & Windows) and MPRIS media keys on Linux, Discord Rich Presence with cover art, Android Auto & lockscreen controls, home screen widget, listening stats & insights, and portable ZIP library backups.
- **Library Tools:** Find and reconnect missing or moved files, detect and clean up exact duplicates, and auto-save a portable database copy in your download folder.

---

## Translations (i18n)

SillyPlayer uses a single shared JSON catalog in [`i18n/`](i18n/) for both Desktop (Linux & Windows) and Android, and you can switch languages right inside **Settings → Appearance → Language**.

If you want to translate SillyPlayer into your language:

1. Copy [`i18n/en.json`](i18n/en.json) to `i18n/<code>.json` using a standard language code (like `pt-BR.json`, `es.json`, `de.json`, or `ja.json`).
2. Update the `_meta` block at the top (`language`, `name`, and `nativeName`).
3. Translate the string values while keeping `{placeholders}` (like `{count}` or `{version}`) intact, and leave brand/theme names (`SillyPlayer`, `YouTube`, `SoundCloud`, `Catppuccin`, `Tokyo Night`, etc.) as-is.
4. Add your language entry to [`i18n/languages.json`](i18n/languages.json).
5. Run `python3 scripts/check-i18n.py` to make sure there are no JSON syntax issues or broken placeholders, then open a pull request.

> **Testing on Desktop without rebuilding:** Drop your `<code>.json` file into `~/.local/share/SillyPlayer/locales/` on Linux or `%LOCALAPPDATA%\SillyPlayer\locales\` on Windows, restart SillyPlayer, and pick it in **Settings → Appearance → Language**.

Both Desktop (CMake) and Android (Gradle) automatically pick up and bundle every `i18n/*.json` file on build. Any missing keys automatically fall back to the base language (e.g. `pt-BR` → `pt`) and then to English. See [`i18n/README.md`](i18n/README.md) for the full guide.

---

## Building from Source

If you want to hack on SillyPlayer or build it yourself instead of grabbing a release, all the build scripts live in [`scripts/`](scripts/).

### Linux (Desktop)

You'll need CMake, Ninja, a C++20 compiler, Qt 6 (Base, Declarative/Quick, SVG), `libmpv`, `taglib`, `libarchive`, OpenSSL, and `libX11`. On Ubuntu 24.04 / Linux Mint 22 you can pull the local dev SDK without `sudo` by running `./scripts/bootstrap-dev.sh` first.

```bash
./scripts/build.sh
./scripts/run.sh
```

To run the desktop test suite:

```bash
./scripts/test.sh
```

### Windows (Cross-compile from Linux)

Windows builds are cross-compiled from Linux with MinGW:

```bash
python3 scripts/windows-bootstrap.py
./scripts/windows-native.sh
./scripts/windows-build.sh
```

### Android

You can build the Android app straight with the helper script (it automatically sets up the local Android SDK/Gradle and native audio libs if they aren't there yet):

```bash
./scripts/android-build.sh
```

Or pass a specific Gradle task, like `./scripts/android-build.sh :app:testDebugUnitTest :app:assembleRelease`.

---

## License

SillyPlayer is free and open-source software licensed under the **GNU General Public License v3.0 or later (GPL-3.0-or-later)**. See [`LICENSE`](LICENSE) for the full text.

Icons in `assets/icons/` are from [Lucide](https://lucide.dev/) (ISC License, see [`assets/icons/LICENSE`](assets/icons/LICENSE)).
