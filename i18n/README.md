# SillyPlayer Translations (`i18n/`)

SillyPlayer uses one shared JSON translation catalog for both desktop (linux and windows) and android.

## File layout

- `i18n/languages.json`: list of built-in languages shown in Settings -> Appearance -> Language.
- `i18n/en.json`: English source catalog (fallback for any missing keys).
- `i18n/<code>.json`: community translations (like `de.json`, `pt-BR.json`, `es.json`, or `ja.json`).

## Adding or testing a translation

1. Copy `i18n/en.json` to `i18n/<code>.json` using a BCP-47 language tag (like `pt-BR`, `es`, `fr`, or `ja`).
2. Update `_meta.language`, `_meta.name`, and `_meta.nativeName` at the top.
3. Translate the string values while keeping `{placeholder}` names intact (like `{count}` or `{version}`).
4. Leave brand names (`SillyPlayer`, `YouTube`, `SoundCloud`, `Spotify`, `LRCLIB`, `ListenBrainz`, `Last.fm`, `Discord`, `GitHub`) and theme palette names (`Catppuccin`, `Tokyo Night`, `Gruvbox`, `Nord`, etc.) as-is.

### Testing without rebuilding

You can import your `<code>.json` file directly in Settings -> Appearance -> Language. On desktop, you can also drop it into `<AppData>/locales/` (`~/.local/share/SillyPlayer/locales/pt-BR.json` on linux or `%LOCALAPPDATA%\SillyPlayer\locales\pt-BR.json` on windows), restart SillyPlayer, and pick it from the language menu.

### Sending a pull request

Once your file is saved at `i18n/<code>.json`, add an entry for it in `i18n/languages.json`, run `python3 scripts/check-i18n.py` to catch any JSON syntax mistakes or broken `{placeholders}`, and open a pull request. Both desktop (CMake) and android (Gradle) bundle every `i18n/*.json` file automatically on build, so you don't need to touch `resources.qrc`. Any missing keys fall back to the base language (e.g. `pt-BR` -> `pt`) and then to `en.json`.
