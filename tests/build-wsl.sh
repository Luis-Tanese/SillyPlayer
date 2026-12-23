#!/usr/bin/env bash
set -euo pipefail

# exercise staging and publishing without installing SDKs or touching the developer's signing key
cd -- "$(dirname -- "$0")/.."
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
export HOME="$tmp/home"
checkout="$tmp/Windows checkout"
mkdir -p "$checkout"/{assets,cmake,i18n,mobile/android,packaging,qml,scripts,src,tests}
cp scripts/{build-wsl.sh,bundle-checksums.py} "$checkout/scripts/"
cd "$checkout"
echo 'project(SillyPlayer VERSION 1.2.3 LANGUAGES C CXX)' > CMakeLists.txt
touch assets.qrc resources.qrc src/old.cpp
echo 'sdk.dir=C:\Android' > mobile/android/local.properties
mkdir -p dist/v1.2.2
touch dist/v1.2.2/previous

cat > scripts/windows-bootstrap.py <<'PY'
from pathlib import Path
import sys
assert sys.argv[1:] == ['--source-mpv']
assert not Path('mobile/android/local.properties').exists()
Path('.deps/windows/qt').mkdir(parents=True)
Path('.deps/windows/qt/.ready').touch()
PY
cat > scripts/windows-native.sh <<'SH'
mkdir -p .deps/windows/native/lib
touch .deps/windows/native/.mpv-profile-v2 .deps/windows/native/lib/libmpv.dll.a
SH
cat > scripts/build-media.sh <<'SH'
test "$SILLY_SYSTEM_SDK" = 1 || exit 1
mkdir -p .deps/media
touch .deps/media/.mpv-profile-v2 .deps/media/.codec-profile-v2
SH
cat > scripts/android-build.sh <<'SH'
test "$1" = :app:assembleRelease || exit 1
echo 'sdk.dir=/linux/sdk' > mobile/android/local.properties
SH
for target in windows linux android; do
  script=$target-package
  if [[ $target == linux ]]; then script=package; fi
  cat > "scripts/$script.py" <<PY
from pathlib import Path
out = Path('dist/v1.2.3')
(out / '$target').mkdir(parents=True, exist_ok=True)
(out / 'SHAs').mkdir(exist_ok=True)
name = 'SillyPlayer-1.2.3-$target-test'
(out / '$target' / name).write_text('ok')
(out / 'SHAs' / (name + '.sha256')).write_text(name + '\n')
PY
done
echo 'test -f src/old.cpp' > scripts/windows-build.sh
echo 'exit 0' > scripts/build.sh
bash scripts/build-wsl.sh
test -f dist/v1.2.3/SHAs/SillyPlayer-1.2.3-sha256.zip
test -f dist/v1.2.2/previous
grep -Fq 'C:\Android' mobile/android/local.properties
for target in android linux windows; do
  test -f "dist/v1.2.3/$target/SillyPlayer-1.2.3-$target-test"
done

rm src/old.cpp
echo 'test ! -f src/old.cpp && grep -q /linux/sdk mobile/android/local.properties' > scripts/windows-build.sh
echo 'exit 47' > scripts/build.sh
bash scripts/build-wsl.sh Windows
bash scripts/build-wsl.sh linux && exit 1 || test "$?" = 47
bash scripts/build-wsl.sh invalid && exit 1 || test "$?" = 2
