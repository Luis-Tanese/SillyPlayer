#!/usr/bin/env python3
"""Validate i18n catalogs and verify all referenced translation keys exist in i18n/en.json."""

import glob
import json
import os
import re
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
I18N_DIR = os.path.join(ROOT, "i18n")
EN_PATH = os.path.join(I18N_DIR, "en.json")
LANGS_PATH = os.path.join(I18N_DIR, "languages.json")

PLACEHOLDER_RE = re.compile(r"\{([a-zA-Z0-9_]+)\}")
QML_KEY_RE = re.compile(r"""(?:Theme|i18n)\.t\(\s*"([a-zA-Z0-9_.-]+)"\s*(?:,|\))""")
KT_KEY_RE = re.compile(r"""\b(?:tr|strings\.t)\(\s*"([a-zA-Z0-9_.-]+)"\s*(?:,|\))""")


def load_json(path):
    with open(path, "r", encoding="utf-8") as f:
        return json.load(f)


def main():
    errors = []
    warnings = []

    try:
        en_raw = load_json(EN_PATH)
    except Exception as exc:
        print(f"ERROR: failed to parse {EN_PATH}: {exc}", file=sys.stderr)
        return 1

    if not isinstance(en_raw, dict):
        print("ERROR: i18n/en.json must be a JSON object", file=sys.stderr)
        return 1

    en_keys = {k: v for k, v in en_raw.items() if k != "_meta"}
    for k, v in en_keys.items():
        if not isinstance(v, str) or not v.strip():
            errors.append(f"i18n/en.json: key '{k}' must be a non-empty string")

    try:
        langs = load_json(LANGS_PATH)
    except Exception as exc:
        print(f"ERROR: failed to parse {LANGS_PATH}: {exc}", file=sys.stderr)
        return 1

    registered_codes = set()
    for entry in langs:
        code = entry.get("code", "").strip()
        if not code:
            errors.append("i18n/languages.json: entry missing 'code'")
            continue
        registered_codes.add(code)
        if code != "system":
            path = os.path.join(I18N_DIR, f"{code}.json")
            if not os.path.isfile(path):
                errors.append(f"i18n/languages.json: missing catalog file i18n/{code}.json")

    for path in sorted(glob.glob(os.path.join(I18N_DIR, "*.json"))):
        name = os.path.basename(path)
        if name in ("languages.json", "en.json"):
            continue
        code = os.path.splitext(name)[0]
        if code not in registered_codes:
            warnings.append(f"i18n/{name} is not registered in i18n/languages.json")
        try:
            data = load_json(path)
        except Exception as exc:
            errors.append(f"i18n/{name}: invalid JSON: {exc}")
            continue
        meta = data.get("_meta")
        if not isinstance(meta, dict) or not meta.get("language") or not meta.get("name"):
            errors.append(f"i18n/{name}: _meta must define 'language' and 'name'")
        translated = 0
        for k, v in data.items():
            if k == "_meta":
                continue
            if k not in en_keys:
                errors.append(f"i18n/{name}: unknown key '{k}' (not in en.json)")
                continue
            if not isinstance(v, str):
                errors.append(f"i18n/{name}: value for '{k}' must be a string")
                continue
            translated += 1
            en_ph = set(PLACEHOLDER_RE.findall(en_keys[k]))
            tr_ph = set(PLACEHOLDER_RE.findall(v))
            if en_ph != tr_ph:
                errors.append(
                    f"i18n/{name}: placeholder mismatch in '{k}' (expected {sorted(en_ph)}, got {sorted(tr_ph)})"
                )
        pct = (translated * 100.0 / len(en_keys)) if en_keys else 100.0
        print(f"Locale {code}: {translated}/{len(en_keys)} keys ({pct:.1f}%)")

    referenced = set()
    for path in sorted(glob.glob(os.path.join(ROOT, "qml", "*.qml"))):
        with open(path, "r", encoding="utf-8") as f:
            text = f.read()
        for m in QML_KEY_RE.finditer(text):
            key = m.group(1)
            referenced.add(key)
            if key not in en_keys:
                errors.append(f"{os.path.relpath(path, ROOT)}: missing key '{key}' in i18n/en.json")

    kt_glob = os.path.join(ROOT, "mobile", "android", "app", "src", "main", "java", "dev", "sillyplayer", "**", "*.kt")
    for path in sorted(glob.glob(kt_glob, recursive=True)):
        with open(path, "r", encoding="utf-8") as f:
            text = f.read()
        for m in KT_KEY_RE.finditer(text):
            key = m.group(1)
            referenced.add(key)
            if key not in en_keys:
                errors.append(f"{os.path.relpath(path, ROOT)}: missing key '{key}' in i18n/en.json")

    print(f"English catalog: {len(en_keys)} keys ({len(referenced)} statically referenced in QML/Kotlin)")

    for w in warnings:
        print(f"WARNING: {w}")
    for e in errors:
        print(f"ERROR: {e}", file=sys.stderr)

    return 1 if errors else 0


if __name__ == "__main__":
    sys.exit(main())
