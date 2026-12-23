#!/usr/bin/env bash
set -euo pipefail
cd -- "$(dirname -- "$0")/.."
project_dir="$PWD"
[[ -x scripts/ensure-fast-tools.sh ]] && bash scripts/ensure-fast-tools.sh || true
qt_host="$project_dir/.deps/root/usr"
if [[ -d "$qt_host/bin" ]]; then
  export PATH="$qt_host/bin:$PATH"
fi
if [[ -d "$qt_host/lib/x86_64-linux-gnu/cmake/Qt6CoreTools" ]]; then
  export LD_LIBRARY_PATH="$qt_host/lib/x86_64-linux-gnu${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}"
else
  qt_host=/usr
fi
mpv_inc="$project_dir/.deps/windows/native/include"; mpv_lib="$project_dir/.deps/windows/native/lib/libmpv.dll.a"
[[ -f "$mpv_lib" ]] || { mpv_inc="$project_dir/.deps/windows/mpv/include"; mpv_lib="$project_dir/.deps/windows/mpv/lib/libmpv.dll.a"; }
if [[ -z "${BUILD_JOBS:-}" ]]; then
  cores=$(nproc 2>/dev/null || echo 4)
  ram_jobs=$(( $(awk '/MemAvailable/ {print int($2/1024)}' /proc/meminfo 2>/dev/null || echo 4096) / 550 ))
  (( ram_jobs < 2 )) && ram_jobs=2
  BUILD_JOBS=$(( cores < ram_jobs ? cores : ram_jobs ))
fi
extra=(); [[ "${UNITY_BUILD:-0}" == "1" ]] && extra+=(-DCMAKE_UNITY_BUILD=ON -DCMAKE_UNITY_BUILD_BATCH_SIZE=6)
if [[ ! -f build/windows/build.ninja || "${RECONFIGURE:-0}" == "1" || "${UNITY_BUILD:-0}" == "1" ]]; then
  cmake -S . -B build/windows -G Ninja -DCMAKE_TOOLCHAIN_FILE="$project_dir/cmake/windows-mingw.cmake" \
    -DCMAKE_BUILD_TYPE=Release -DBUILD_TESTING=OFF \
    -DCMAKE_PREFIX_PATH="$project_dir/.deps/windows/qt/6.4.2/mingw_64;$project_dir/.deps/windows/native" \
    -DQT_HOST_PATH="$qt_host" -DQT_HOST_PATH_CMAKE_DIR="$qt_host/lib/x86_64-linux-gnu/cmake" \
    -DMPV_INCLUDE_DIR="$mpv_inc" -DMPV_LIBRARY="$mpv_lib" \
    -DOPENSSL_INCLUDE_DIR="$project_dir/.deps/windows/msys/mingw64/include" \
    -DOPENSSL_CRYPTO_LIBRARY="$project_dir/.deps/windows/msys/mingw64/lib/libcrypto.dll.a" "${extra[@]}"
fi
nice_cmd=(nice -n 10); command -v ionice >/dev/null 2>&1 && nice_cmd=(ionice -c 2 -n 7 "${nice_cmd[@]}")
exec "${nice_cmd[@]}" cmake --build build/windows --target sillyplayer --parallel "$BUILD_JOBS"
