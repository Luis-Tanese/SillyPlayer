#!/usr/bin/env bash
set -euo pipefail

usage() {
  echo 'Usage: build.cmd [all|windows|linux|android] [--setup]'
  echo 'Add --setup on the first run to install build dependencies inside Ubuntu 24.04.'
}
setup=false
target=
for arg in "$@"; do
  case "${arg,,}" in
    --setup) setup=true ;;
    -h|--help) usage; exit 0 ;;
    all|windows|linux|android)
      if [[ -n $target ]]; then usage >&2; exit 2; fi
      target=${arg,,} ;;
    *) usage >&2; exit 2 ;;
  esac
done
target=${target:-all}
if [[ $(uname -m) != x86_64 ]]; then
  echo 'The desktop and Android toolchains need an x86-64 WSL distribution.' >&2
  exit 1
fi

if $setup; then
  packages=(build-essential ca-certificates ccache cmake curl git mold ninja-build patch perl pkg-config
            python3 rsync unzip xz-utils zstd)
  if [[ $target != android ]]; then
    packages+=(meson nasm qt6-base-dev qt6-declarative-dev)
  fi
  if [[ $target == windows || $target == all ]]; then
    packages+=(g++-mingw-w64-x86-64-posix nsis p7zip-full)
  fi
  if [[ $target == linux || $target == all ]]; then
    packages+=(libarchive-dev libasound2-dev libass-dev libmp3lame-dev libpipewire-0.3-dev
               libpulse-dev libqt6sql6-sqlite libssl-dev libtag1-dev libx11-dev libxml2-dev
               patchelf qt6-svg-dev qt6-image-formats-plugins qt6-wayland zlib1g-dev
               qml6-module-qtqml qml6-module-qtqml-models qml6-module-qtqml-workerscript
               qml6-module-qtquick qml6-module-qtquick-controls qml6-module-qtquick-dialogs
               qml6-module-qtquick-layouts qml6-module-qtquick-templates qml6-module-qtquick-window)
  fi
  if [[ $target == android || $target == all ]]; then
    packages+=(openjdk-21-jdk-headless)
  fi
  sudo apt-get update
  sudo apt-get install -y --no-install-recommends "${packages[@]}"
fi

if ! command -v rsync >/dev/null; then
  echo 'Run build.cmd --setup to install the Ubuntu build tools first.' >&2
  exit 1
fi

# keep native symlinks, executable bits and paths with no spaces on the linux filesystem
cd -- "$(dirname -- "$0")/.."
checkout=$PWD
key=$(printf '%s' "$checkout" | sha256sum | cut -c1-20)
work="$HOME/.cache/sillyplayer-build/$key"
mkdir -p "$work"
exec 9>"$work/.lock"
flock -n 9 || { echo 'Another build is running for this checkout.' >&2; exit 1; }
echo "WSL build directory: $work"
rsync -rt --delete --exclude=build --exclude=.gradle --exclude=.kotlin --exclude=.cxx \
  --exclude=local.properties --exclude=__pycache__ --exclude='.env*' --exclude='*.keystore' --exclude='*.jks' \
  CMakeLists.txt assets.qrc resources.qrc assets cmake i18n mobile packaging qml scripts src tests "$work/"
cd "$work"
chmod +x scripts/*.sh
mkdir -p build
version=$(sed -nE 's/^project\(SillyPlayer VERSION ([0-9.]+) .*/\1/p' CMakeLists.txt)
[[ $version =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]] || { echo 'Missing project version' >&2; exit 1; }
out="dist/v$version"
if [[ -z "${BUILD_JOBS:-}" ]]; then
  cores=$(nproc 2>/dev/null || echo 4)
  ram_jobs=$(( $(awk '/MemAvailable/ {print int($2/1024)}' /proc/meminfo 2>/dev/null || echo 4096) / 500 ))
  (( ram_jobs < 2 )) && ram_jobs=2
  export BUILD_JOBS=$(( cores < ram_jobs ? cores : ram_jobs ))
fi

win_pkg_pid=
if [[ $target == windows || $target == all ]]; then
  echo 'Building the Windows installer'
  if [[ ! -f .deps/windows/native/.mpv-profile-v2 || ! -f .deps/windows/qt/.ready ||
        ! -f .deps/windows/native/lib/libmpv.dll.a ]]; then
    python3 scripts/windows-bootstrap.py --source-mpv
    ./scripts/windows-native.sh
  fi
  ./scripts/windows-build.sh
  if [[ $target == all ]]; then
    # makensis is single-threaded so overlap it with Linux and Android builds
    python3 scripts/windows-package.py &
    win_pkg_pid=$!
  else
    python3 scripts/windows-package.py
  fi
fi

if [[ $target == linux || $target == all ]]; then
  echo 'Building the Linux packages'
  if [[ ! -f .deps/media/.mpv-profile-v2 || ! -f .deps/media/.codec-profile-v2 ]]; then
    SILLY_SYSTEM_SDK=1 ./scripts/build-media.sh
  fi
  ./scripts/build.sh
  python3 scripts/package.py
fi

if [[ $target == android || $target == all ]]; then
  echo 'Building both Android APKs'
  ./scripts/android-build.sh :app:assembleRelease
  python3 scripts/android-package.py
fi

if [[ -n "$win_pkg_pid" ]]; then
  wait "$win_pkg_pid"
fi

if [[ $target == all ]]; then
  python3 scripts/bundle-checksums.py "$version"
  platforms=(windows linux android)
else
  platforms=("$target")
fi
mkdir -p "$checkout/$out/SHAs"
for platform in "${platforms[@]}"; do
  mkdir -p "$checkout/$out/$platform"
  cp "$out/$platform"/SillyPlayer-"$version"-"$platform"-* "$checkout/$out/$platform/"
  cp "$out/SHAs"/SillyPlayer-"$version"-"$platform"-*.sha256 "$checkout/$out/SHAs/"
done
if [[ $target == all ]]; then
  cp "$out/SHAs/SillyPlayer-$version-sha256.zip" "$checkout/$out/SHAs/"
fi
echo "Build complete. Packages are in $out in the Windows checkout."
