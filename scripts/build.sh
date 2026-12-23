#!/usr/bin/env bash
set -euo pipefail
cd -- "$(dirname -- "$0")/.."
[[ -x scripts/ensure-fast-tools.sh ]] && bash scripts/ensure-fast-tools.sh || true
args=()
if [[ -d .deps/root/usr ]]; then
  prefix="$PWD/.deps/root/usr"
  export PATH="$prefix/bin:$PATH"
  args+=(-DCMAKE_PREFIX_PATH="$prefix" -DCMAKE_INCLUDE_PATH="$prefix/include" -DCMAKE_LIBRARY_PATH="$prefix/lib/x86_64-linux-gnu")
  export LD_LIBRARY_PATH="$prefix/lib/x86_64-linux-gnu${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}"
fi
if [[ -d .deps/media ]]; then
  media="$PWD/.deps/media"
  args+=(-DMPV_INCLUDE_DIR="$media/include" -DMPV_LIBRARY="$media/lib/libmpv.so.2")
  export LD_LIBRARY_PATH="$media/lib${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}"
fi
[[ "${UNITY_BUILD:-0}" == "1" ]] && args+=(-DCMAKE_UNITY_BUILD=ON -DCMAKE_UNITY_BUILD_BATCH_SIZE=6)
if [[ -z "${BUILD_JOBS:-}" ]]; then
  cores=$(nproc 2>/dev/null || echo 4)
  ram_jobs=$(( $(awk '/MemAvailable/ {print int($2/1024)}' /proc/meminfo 2>/dev/null || echo 4096) / 500 ))
  (( ram_jobs < 2 )) && ram_jobs=2
  BUILD_JOBS=$(( cores < ram_jobs ? cores : ram_jobs ))
fi
# skip redundant configure on incremental builds since Ninja reconfigures when CMakeLists or globs change
if [[ ! -f build/build.ninja || "${RECONFIGURE:-0}" == "1" || "${UNITY_BUILD:-0}" == "1" ]]; then
  cmake -S . -B build -G Ninja -DCMAKE_BUILD_TYPE=Release "${args[@]}"
fi
target_args=(--target sillyplayer)
if [[ "${1:-}" == "--all" ]]; then target_args=(); shift
elif [[ "$#" -gt 0 ]]; then target_args=(--target "$@"); fi
nice_cmd=(nice -n 10); command -v ionice >/dev/null 2>&1 && nice_cmd=(ionice -c 2 -n 7 "${nice_cmd[@]}")
exec "${nice_cmd[@]}" cmake --build build "${target_args[@]}" --parallel "$BUILD_JOBS"
