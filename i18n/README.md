# SillyPlayer Localization (`i18n/`)

SillyPlayer shares a single JSON translation catalog across **Desktop** (Linux & Windows) and **Android**.

## File layout

- `i18n/languages.json` — List of built-in languages shown in **Settings → Appearance → Language**.
- `i18n/en.json` — English source catalog (fallback for any missing keys).
- `i18n/<code >.json` — Community translations (e.g. `pt-BR.json`, `es.json`, `ja.json`).

## Adding or testing a translation

1. Copy `i18n/en.json` to `<code >.json` (using a BCP-47 tag like `pt-BR`, `es`, `de`, `fr`, `ja`).
2. Update `_meta.language`, `_meta.name`, and `_meta.nativeName`.
3. Translate the string values while keeping `{placeholder}` names intact (e.g. `{count}`, `{version}`).
4. **Do not translate** brand names (`SillyPlayer`, `YouTube`, `SoundCloud`, `MusicBrainz`, `Discord`, `GitHub`) or theme palette names (`Catppuccin`, `Tokyo Night`, `Gruvbox`, `Nord`, etc.).

### Live preview on Desktop (no rebuild needed)

Drop your `<code >.json` file into `<AppData>/locales/` (for example `~/.local/share/SillyPlayer/locales/pt-BR.json` on Linux or `%LOCALAPPDATA%\SillyPlayer\locales\pt-BR.json` on Windows), restart SillyPlayer, and select it under **Settings → Appearance → Language**.

### Submitting a translation

Once added to `i18n/<code>.json`, register the locale in `i18n/languages.json`, run `python3 scripts/check-i18n.py` to verify JSON syntax and `{placeholder}` parity, and open a pull request. Both Desktop (CMake) and Android (Gradle) automatically bundle all `i18n/*.json` catalogs on build — no changes to `resources.qrc` are needed. Missing keys automatically fall back to the base language (e.g. `pt-BR` → `pt`) and then to `en.json`.
