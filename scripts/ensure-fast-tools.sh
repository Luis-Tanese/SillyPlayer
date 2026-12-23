#!/usr/bin/env bash
# fetch ccache and mold locally into .deps/root without sudo when not installed system-wide
set -euo pipefail
root="$(cd -- "$(dirname -- "$0")/.." && pwd)"
sdk_bin="$root/.deps/root/usr/bin"
stamp="$root/.deps/root/.fast-tools-v1"

has_ccache=0
if command -v ccache >/dev/null 2>&1 || command -v sccache >/dev/null 2>&1 || [[ -x "$sdk_bin/ccache" ]]; then
  has_ccache=1
fi
has_mold=0
if command -v mold >/dev/null 2>&1 || [[ -x "$sdk_bin/mold" ]]; then
  has_mold=1
fi
if (( has_ccache && has_mold )); then
  exit 0
fi
# avoid retrying apt downloads on every build if offline or on a non-apt distro
if [[ -f "$stamp" && "${FORCE_FAST_TOOLS:-0}" != "1" ]]; then
  exit 0
fi
if [[ "$(uname -m)" != "x86_64" ]] || ! command -v apt-get >/dev/null 2>&1 || ! command -v dpkg-deb >/dev/null 2>&1; then
  exit 0
fi

mkdir -p "$root/.deps/root"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT

pkgs=()
(( has_ccache == 0 )) && pkgs+=(ccache libhiredis1.1.0)
(( has_mold == 0 )) && pkgs+=(mold)

if (cd "$tmp" && apt-get download "${pkgs[@]}" >/dev/null 2>&1); then
  for deb in "$tmp"/*.deb; do
    [[ -f "$deb" ]] && dpkg-deb -x "$deb" "$root/.deps/root"
  done
  patchelf_bin="$(command -v patchelf || echo "$sdk_bin/patchelf")"
  if [[ -x "$sdk_bin/ccache" && -x "$patchelf_bin" ]]; then
    # make local ccache find its bundled libhiredis without needing LD_LIBRARY_PATH
    "$patchelf_bin" --set-rpath '$ORIGIN/../lib/x86_64-linux-gnu' "$sdk_bin/ccache" >/dev/null 2>&1 || true
  fi
  if [[ -x "$sdk_bin/mold" && ! -e "$sdk_bin/ld.mold" ]]; then
    ln -sf mold "$sdk_bin/ld.mold"
  fi
fi
touch "$stamp"
