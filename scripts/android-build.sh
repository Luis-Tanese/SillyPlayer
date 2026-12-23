#!/usr/bin/env bash
set -euo pipefail
cd -- "$(dirname -- "$0")/.."
[[ -x scripts/ensure-fast-tools.sh ]] && bash scripts/ensure-fast-tools.sh || true
if [[ -d .deps/root/usr/bin ]]; then
  export PATH="$PWD/.deps/root/usr/bin:$PATH"
fi
if [[ ! -x .deps/android-sdk/platform-tools/adb || ! -x .deps/gradle-8.13/bin/gradle || ! -f mobile/android/local.properties ]]; then python3 scripts/android-bootstrap.py; fi
# skip spawning python when all prebuilt native ABI libs are already present
native_ready=1
[[ -f .deps/android-native/include/json.hpp ]] || native_ready=0
for abi in arm64-v8a armeabi-v7a; do
  for req in lib/libmp3lame.a lib/libcrypto.a lib/libtag.a lib/libavformat.a .revision-3; do
    [[ -f ".deps/android-native/$abi/$req" ]] || { native_ready=0; break 2; }
  done
done
(( native_ready )) || python3 scripts/android-native.py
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
cores=$(nproc 2>/dev/null || echo 4)
total_mb=$(awk '/MemTotal/ {print int($2/1024)}' /proc/meminfo 2>/dev/null || echo 8192)
avail_mb=$(awk '/MemAvailable/ {print int($2/1024)}' /proc/meminfo 2>/dev/null || echo 4096)
workers=$(( avail_mb / 700 ))
(( workers < 2 )) && workers=2; (( workers > cores )) && workers=$cores
# fall back to smaller JVM heaps only on low-RAM hosts
if (( total_mb < 8192 )); then
  extra_args+=("-Dorg.gradle.jvmargs=-Xmx2048m -Xms512m -XX:MaxMetaspaceSize=768m -XX:ReservedCodeCacheSize=256m -XX:+UseParallelGC -Dfile.encoding=UTF-8")
  extra_args+=("-Dkotlin.daemon.jvmargs=-Xmx1024m -Xms256m -XX:+UseParallelGC")
fi
nice_cmd=(nice -n 10); command -v ionice >/dev/null 2>&1 && nice_cmd=(ionice -c 2 -n 7 "${nice_cmd[@]}")
cd mobile/android
exec "${nice_cmd[@]}" ../../.deps/gradle-8.13/bin/gradle --console=plain --max-workers="$workers" "${extra_args[@]}" "$@"
