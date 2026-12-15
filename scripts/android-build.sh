#!/usr/bin/env bash
set -euo pipefail
cd -- "$(dirname -- "$0")/.."
if [[ ! -x .deps/android-sdk/platform-tools/adb || ! -x .deps/gradle-8.13/bin/gradle || ! -f mobile/android/local.properties ]]; then python3 scripts/android-bootstrap.py; fi
python3 scripts/android-native.py
key_dir="$HOME/.local/share/SillyPlayer/signing"
mkdir -p "$key_dir"; chmod 700 "$key_dir"
if [[ ! -f "$key_dir/android-debug.keystore" ]]; then
  keytool -genkeypair -keystore "$key_dir/android-debug.keystore" -storepass android -keypass android -alias androiddebugkey -dname "CN=SillyPlayer Development" -keyalg RSA -keysize 3072 -validity 10000 >/dev/null 2>&1
  chmod 600 "$key_dir/android-debug.keystore"
fi
[ "$#" -eq 0 ] && set -- :app:assembleDebug
# debug-only dev builds default to arm64-v8a; release tasks and ALL_ABIS=1 build both ABIs
extra_args=()
if [[ "${ALL_ABIS:-0}" != "1" && ! " $* " =~ (Release|release|[[:space:]:]assemble[[:space:]]|[[:space:]:]build[[:space:]]|[[:space:]:]bundle) ]]; then
  extra_args+=(-PdevAbi=arm64-v8a)
fi
workers=$(( $(awk '/MemAvailable/ {print int($2/1024)}' /proc/meminfo 2>/dev/null || echo 4096) / 1200 ))
(( workers < 2 )) && workers=2; (( workers > 4 )) && workers=4
nice_cmd=(nice -n 10); command -v ionice >/dev/null 2>&1 && nice_cmd=(ionice -c 2 -n 7 "${nice_cmd[@]}")
cd mobile/android
exec "${nice_cmd[@]}" ../../.deps/gradle-8.13/bin/gradle --console=plain --max-workers="$workers" "${extra_args[@]}" "$@"
