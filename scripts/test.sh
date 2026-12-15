#!/usr/bin/env bash
set -euo pipefail
cd -- "$(dirname -- "$0")/.."
python3 scripts/sync-icons.py --check
./scripts/build.sh desktop_tests
if [[ -d .deps/root/usr ]]; then
  export LD_LIBRARY_PATH="$PWD/.deps/root/usr/lib/x86_64-linux-gnu${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}"
  export QML2_IMPORT_PATH="$PWD/.deps/root/usr/lib/x86_64-linux-gnu/qt6/qml"
  export QT_PLUGIN_PATH="$PWD/.deps/root/usr/lib/x86_64-linux-gnu/qt6/plugins:/usr/lib/x86_64-linux-gnu/qt6/plugins"
fi
export QT_QUICK_BACKEND=software
ctest --test-dir build --output-on-failure "$@"
