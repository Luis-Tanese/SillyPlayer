#!/usr/bin/env bash
set -euo pipefail
install_root="${SILLYPLAYER_INSTALL_ROOT:-$HOME/.local}"
target="$install_root/opt/sillyplayer"
data="${XDG_DATA_HOME:-$HOME/.local/share}/SillyPlayer/SillyPlayer"
uid="$(id -u)"
for instance_lock in "$data/instance.lock" "$target/bin/data/instance.lock"; do
  if [[ -f "$instance_lock" ]]; then
    read -r pid < "$instance_lock" || true
    if [[ "${pid:-}" =~ ^[0-9]+$ ]] && kill -0 "$pid" 2>/dev/null; then
      kill -TERM "$pid" 2>/dev/null || true
      for _ in $(seq 1 25); do
        kill -0 "$pid" 2>/dev/null || break
        sleep 0.1
      done
      if kill -0 "$pid" 2>/dev/null; then
        kill -KILL "$pid" 2>/dev/null || true
        sleep 0.2
      fi
    fi
  fi
done
if command -v pkill >/dev/null 2>&1 && pgrep -u "$uid" -x sillyplayer >/dev/null 2>&1; then
  pkill -TERM -u "$uid" -x sillyplayer >/dev/null 2>&1 || true
  for _ in $(seq 1 25); do
    pgrep -u "$uid" -x sillyplayer >/dev/null 2>&1 || break
    sleep 0.1
  done
  pkill -KILL -u "$uid" -x sillyplayer >/dev/null 2>&1 || true
  sleep 0.2
fi
if [[ -f "$data/instance.lock" ]]; then
  read -r pid < "$data/instance.lock" || true
  if [[ "${pid:-}" =~ ^[0-9]+$ ]] && kill -0 "$pid" 2>/dev/null; then
    printf 'Could not close running SillyPlayer (PID %s); exit it before uninstalling.\n' "$pid" >&2; exit 1
  fi
fi
rm -f -- "$install_root/bin/sillyplayer" "$install_root/share/applications/sillyplayer.desktop" "$install_root/share/icons/hicolor/512x512/apps/sillyplayer.png"
rm -f -- "$install_root/share/icons/hicolor/256x256/apps/sillyplayer.png"
rm -rf -- "$target"
printf 'Application removed. Your library data and media files have been kept.\n'
