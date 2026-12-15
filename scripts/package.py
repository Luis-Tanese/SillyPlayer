#!/usr/bin/env python3
"""Bundle the build and its ELF/QML dependencies, then create a max-compressed .tar.xz."""
import gzip
import hashlib
import json
import os
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
import re
import shutil
import subprocess
import sys
import time
from extractor_bundle import QUICKJS, YT_DLP, install_extractor

root = Path(__file__).resolve().parent.parent
patchelf = shutil.which("patchelf") or str(root / ".deps/root/usr/bin/patchelf")
if not Path(patchelf).is_file():
    raise SystemExit("Release building requires patchelf; run scripts/bootstrap-dev.sh or install patchelf")
version = re.search(r"project\(SillyPlayer VERSION ([\d.]+)", (root / "CMakeLists.txt").read_text()).group(1)
release_dir = root / "dist" / f"v{version}" / "linux"
sha_dir = root / "dist" / f"v{version}" / "SHAs"
release_dir.mkdir(parents=True, exist_ok=True)
sha_dir.mkdir(parents=True, exist_ok=True)
stage_root_dir = root / "build/release/linux"
if stage_root_dir.exists():
    # wipe stale staging folders from earlier versions so build/release/linux never balloons
    shutil.rmtree(stage_root_dir)
output = stage_root_dir / f"SillyPlayer-{version}-linux-x86_64"
for directory in ("bin", "lib", "plugins", "qml", "assets", "licenses"):
    (output / directory).mkdir(parents=True, exist_ok=True)
pack_threads = max(2, min(4, os.cpu_count() or 4))
sdk = root / ".deps/root/usr"
prefix = sdk if sdk.exists() else Path("/usr")
qtlib = prefix / "lib/x86_64-linux-gnu"
media = root / ".deps/media"
env = dict(os.environ, LD_LIBRARY_PATH=str(media / "lib")+":"+str(qtlib))
copied = set()
origins = {}
# keep all desktop, audio, tls, and c++ runtime libs self-contained so rolling and older distros never hit symbol mismatches
# only the os c library/loader and host graphics drivers come from the host
system = re.compile(r"^(ld-linux|lib(c|m|pthread|dl|rt|resolv|util|nss_.*|anl)\.so|lib(GL|EGL|GLX|GLdispatch|OpenGL|drm).*)")

def elf(path):
    try:
        with open(path, "rb") as f:
            return f.read(4) == b"\x7fELF"
    except OSError:
        return False

def dependencies(path):
    result = subprocess.run(["ldd", str(path)], env=env, text=True, capture_output=True)
    if "not found" in result.stdout:
        raise SystemExit(f"Missing dependency for {path}:\n{result.stdout}")
    for line in result.stdout.splitlines():
        match = re.search(r"\s*(\S+) => (/\S+)", line)
        if not match:
            continue
        name, source = match.groups()
        if name in copied or system.match(name):
            continue
        copied.add(name)
        target = output / "lib" / name
        shutil.copy2(Path(source).resolve(), target)
        origins[name] = str(Path(source).resolve())
        dependencies(target)

def copy_binary(source, target):
    source = Path(source)
    if not source.exists():
        raise SystemExit(f"Missing {source}; build or run scripts/fetch-tools.py first")
    shutil.copy2(source, target)
    target.chmod(0o755)
    dependencies(source)

copy_binary(root / "build/sillyplayer", output / "bin/sillyplayer")
for name in ("ffmpeg", "ffprobe"):
    source = str(media / "bin" / name) if (media / "bin" / name).exists() else shutil.which(name)
    if not source:
        raise SystemExit(f"Install the release-builder tool {name}")
    copy_binary(source, output / "bin" / name)

qmlroot = qtlib / "qt6/qml"
# Root files are copied separately, so unrelated QtQuick submodules/styles are excluded.
modules = ["QtQml", "QtQml/Models", "QtQml/WorkerScript", "QtQuick", "QtQuick/Window", "QtQuick/Layouts", "QtQuick/Templates", "QtQuick/Controls", "QtQuick/Controls/Basic", "QtQuick/Controls/Basic/impl", "QtQuick/Controls/impl"]
for module in modules:
    source = qmlroot / module
    dest = output / "qml" / module
    dest.mkdir(parents=True, exist_ok=True)
    for f in source.glob("*"):
        if f.is_file() and f.suffix not in (".qmltypes", ".a", ".prl"):
            shutil.copy2(f, dest / f.name)
            if elf(f):
                dependencies(f)
for group in ("platforms", "imageformats", "sqldrivers", "xcbglintegrations", "tls", "wayland-decoration-client", "wayland-graphics-integration-client", "wayland-shell-integration"):
    candidates = [qtlib / "qt6/plugins" / group, Path("/usr/lib/x86_64-linux-gnu/qt6/plugins") / group]
    dest = output / "plugins" / group
    dest.mkdir(parents=True, exist_ok=True)
    for folder in candidates:
        for f in folder.glob("*.so"):
            if (dest / f.name).exists():
                continue
            if group == "platforms" and f.name not in ("libqxcb.so", "libqoffscreen.so", "libqwayland-egl.so", "libqwayland-generic.so"):
                continue
            if group == "sqldrivers" and f.name != "libqsqlite.so":
                continue
            if group == "imageformats" and f.name not in ("libqgif.so", "libqico.so", "libqjpeg.so", "libqsvg.so", "libqwebp.so"):
                continue
            shutil.copy2(f, dest / f.name)
            dependencies(f)
if not (output / "plugins/platforms/libqwayland-generic.so").exists() or not (output / "plugins/wayland-shell-integration/libxdg-shell.so").exists():
    raise SystemExit("Native Wayland plugins are required; install Qt Wayland on the builder")
if not (output / "plugins/imageformats/libqwebp.so").exists():
    raise SystemExit("Qt WebP support is required for YouTube thumbnails; run scripts/bootstrap-dev.sh")
elf_files = [f for f in output.rglob("*") if f.is_file() and elf(f)]
def relocate_elf(f: Path):
    subprocess.run(["strip", "--strip-unneeded", str(f)], check=True)
    # relocate every ELF including plugins and helpers to our flat lib dir
    relative_lib = os.path.relpath(output / "lib", f.parent)
    rpath = "$ORIGIN" if relative_lib == "." else "$ORIGIN/" + relative_lib
    subprocess.run([patchelf, "--force-rpath", "--set-rpath", rpath, str(f)], check=True)
with ThreadPoolExecutor(max_workers=pack_threads) as pool:
    list(pool.map(relocate_elf, elf_files))
install_extractor("linux", output / "bin")
# Run the packaged helper against its relocated libraries, never host FFmpeg.
packaged_env = dict(os.environ, LD_LIBRARY_PATH=str(output / "lib"))
capabilities = subprocess.run([str(output / "bin/ffmpeg"), "-hide_banner", "-bsfs"], env=packaged_env, text=True, capture_output=True, check=True).stdout.split()
for required in ("setts", "mjpeg2jpeg", "aac_adtstoasc", "opus_metadata"):
    if required not in capabilities:
        raise SystemExit(f"Bundled FFmpeg is missing required bitstream filter: {required}")
muxers = subprocess.run([str(output / "bin/ffmpeg"), "-hide_banner", "-muxers"], env=packaged_env, text=True, capture_output=True, check=True).stdout.split()
for required in ("ipod", "mp3", "ogg"):
    if required not in muxers: raise SystemExit(f"Bundled FFmpeg is missing required audio muxer: {required}")
demuxers = subprocess.run([str(output / "bin/ffmpeg"), "-hide_banner", "-demuxers"], env=packaged_env, text=True, capture_output=True, check=True).stdout.split()
if "ffmetadata" not in demuxers:
    raise SystemExit("Bundled FFmpeg is missing chapter metadata demuxing (ffmetadata)")
# verify no unbundled host library gets hijacked by a bundled sub-dependency in lib/
bundled_names = {p.name for p in (output / "lib").iterdir() if p.is_file()}
host_paths = set()
for target_bin in [output / "bin/sillyplayer", *(output / "plugins").rglob("*.so")]:
    ldd_out = subprocess.run(["ldd", str(target_bin)], env=packaged_env, text=True, capture_output=True, check=True).stdout
    if "not found" in ldd_out:
        raise SystemExit(f"Missing packaged dependency for {target_bin}:\n{ldd_out}")
    for line in ldd_out.splitlines():
        m = re.search(r"\s*(\S+) => (/\S+)", line)
        if m and m.group(1) not in bundled_names:
            host_paths.add(m.group(2))
for host_lib in sorted(host_paths):
    needed = re.findall(
        r"\(NEEDED\)\s+Shared library: \[(.+?)\]",
        subprocess.run(["readelf", "-d", host_lib], text=True, capture_output=True, check=True).stdout,
    )
    allowed_bridge = {"libX11.so.6"} if Path(host_lib).name.startswith("libGLX.so") else set()
    hijacked = [n for n in needed if n in bundled_names and n not in allowed_bridge]
    if hijacked:
        raise SystemExit(f"Host library {host_lib} would load bundled sub-dependencies: {', '.join(hijacked)}")
(output / "sillyplayer").write_text('''#!/bin/sh
set -eu
APP_DIR=$(CDPATH= cd -- "$(dirname -- "$(readlink -f -- "$0")")" && pwd)
export LD_LIBRARY_PATH="$APP_DIR/lib${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}"
export QT_PLUGIN_PATH="$APP_DIR/plugins"
export QML2_IMPORT_PATH="$APP_DIR/qml"
export QML_IMPORT_PATH="$APP_DIR/qml"
export QT_QUICK_CONTROLS_STYLE=Basic
export MALLOC_ARENA_MAX="${MALLOC_ARENA_MAX:-2}"
exec "$APP_DIR/bin/sillyplayer" "$@"
''')
(output / "sillyplayer").chmod(0o755)
(output / "bin/qt.conf").write_text("[Paths]\nPrefix=..\nLibraries=lib\nPlugins=plugins\nQml2Imports=qml\n")
for name in ("install.sh", "uninstall.sh"):
    shutil.copy2(root / "scripts" / name, output / name)
    (output / name).chmod(0o755)
shutil.copy2(root / "assets/sillyplayer.png", output / "assets/sillyplayer.png")
(output / "assets/fonts").mkdir(parents=True, exist_ok=True)
for font_file in sorted((root / "assets/fonts").glob("*.ttf")):
    shutil.copy2(font_file, output / "assets/fonts" / font_file.name)
shutil.copy2(root / "assets/icons/LICENSE", output / "licenses/Lucide.txt")
if (root / "packaging/licenses/NotoSans-OFL.txt").exists():
    shutil.copy2(root / "packaging/licenses/NotoSans-OFL.txt", output / "licenses/NotoSans-OFL.txt")
qr_header = (root / "src/third_party/qrcodegen.hpp").read_text()
(output / "licenses/QR-Code-generator.txt").write_text(qr_header[:qr_header.index("*/")+2])

(output / "README.txt").write_text("SillyPlayer " + version + "\n\nLinux x86-64; Ubuntu 24.04 / Linux Mint 22 baseline. Native Wayland and X11.\nRun ./sillyplayer, or ./install.sh to install/update for your user.\nUpdates preserve library/settings; uninstall.sh removes the app, not music.\nLocal music works offline. Network media depends on provider availability.\nUse Settings for watched folders, downloads, appearance, backup and phone sync.\nThird-party notices and source/build references: licenses/.\n")
# Include Debian/Ubuntu copyright files for bundled libraries and tools.
package_paths = {}
for listing in Path("/var/lib/dpkg/info").glob("*.list"):
    package = listing.name.removesuffix(".list").split(":")[0]
    for line in listing.read_text(errors="replace").splitlines():
        package_paths[line] = package
for name, source in origins.items():
    package = package_paths.get(source) or package_paths.get("/usr/lib/x86_64-linux-gnu/" + name)
    if not package:
        continue
    copyright_file = Path("/usr/share/doc") / package / "copyright"
    if copyright_file.exists():
        shutil.copy2(copyright_file, output / "licenses" / (package + ".txt"))
for copyright_file in (sdk / "share/doc").glob("*/copyright"):
    shutil.copy2(copyright_file, output / "licenses" / (copyright_file.parent.name + ".txt"))
for name in ("QuickJS.txt", "yt-dlp.txt"):
    shutil.copy2(root / "packaging/licenses" / name, output / "licenses" / name)

manifest = {"application": version, "baseline": "Linux Mint 22 / Ubuntu 24.04, x86-64, native Wayland and X11", "yt-dlp": YT_DLP, "quickjs": QUICKJS, "libraries": sorted(copied)}
versions=subprocess.run(["dpkg-query","-W","-f=${Package}\t${Version}\n"],text=True,capture_output=True,check=True)
version_map=dict(line.split('\t',1) for line in versions.stdout.splitlines() if '\t' in line)
used_packages=set()
for name,source in origins.items():
    if str(media) in source:continue
    package=package_paths.get(source) or package_paths.get("/usr/lib/x86_64-linux-gnu/"+name)
    if package:used_packages.add(package)
manifest["system_library_packages"]={p:version_map[p] for p in sorted(used_packages) if p in version_map}
debs_dir = root / ".deps/debs"
sdk_pkg_list = root / ".deps/root/sdk-packages.txt"
if debs_dir.is_dir():
    manifest["local_sdk_packages"] = [p.name for p in sorted(debs_dir.glob("*.deb"))]
elif sdk_pkg_list.is_file():
    manifest["local_sdk_packages"] = [line.strip() for line in sdk_pkg_list.read_text().splitlines() if line.strip()]
else:
    manifest["local_sdk_packages"] = []
if (media / "bin/ffmpeg").exists():
    manifest["ffmpeg"] = "6.1.5 (SillyPlayer audio+artwork selected-codec build)"
    shutil.copy2(root / "scripts/build-media.sh", output / "licenses/FFmpeg-build.sh")
    ff_license = root / "packaging/licenses/FFmpeg-LGPLv2.1.txt"
    if not ff_license.exists():
        ff_license = root / ".deps/ffmpeg-6.1.5/COPYING.LGPLv2.1"
    if ff_license.exists():
        shutil.copy2(ff_license, output / "licenses/FFmpeg.txt")
    (output / "licenses/FFmpeg-source.txt").write_text("Source: https://ffmpeg.org/releases/ffmpeg-6.1.5.tar.xz\nSHA256: 05fbe9db1f5452a3605bb1d9bf91da9d4bb08162891692e4f172b58c49109412\nExact configure/build recipe: FFmpeg-build.sh\n")
if (media / "lib/libmpv.so.2").exists():
    manifest["mpv"] = "0.36.0 (SillyPlayer audio-only minimal build)"
    mpv_license = root / "packaging/licenses/mpv-GPL.txt"
    if not mpv_license.exists():
        mpv_license = root / ".deps/mpv-0.36.0/LICENSE.GPL"
    if mpv_license.exists():
        shutil.copy2(mpv_license, output / "licenses/mpv.txt")
(output / "DEPENDENCIES.json").write_text(json.dumps(manifest, indent=2) + "\n")
(output / "licenses/NOTICE.txt").write_text("Qt, libmpv, FFmpeg, TagLib, QuickJS-NG and other runtime libraries retain their upstream licenses. Sources: https://download.qt.io/archive/qt/6.4/6.4.2/submodules/ ; https://github.com/mpv-player/mpv ; https://ffmpeg.org/releases/ ; https://taglib.org/releases/ ; https://libarchive.org/downloads/ ; https://github.com/quickjs-ng/quickjs . Runtime libraries remain dynamically linked.\n")
# One compressed notice file avoids redundant license texts and archive entry overhead.
notices = []
seen_notices = set()
for notice in sorted((output / "licenses").glob("*.txt")):
    content = notice.read_bytes()
    digest = hashlib.sha256(content).hexdigest()
    if digest not in seen_notices:
        notices.append("\n===== " + notice.name + " =====\n" + content.decode("utf-8", errors="replace"))
        seen_notices.add(digest)
    notice.unlink()
(output / "licenses/NOTICE.txt").write_text("".join(notices))
archive = release_dir / (output.name + ".tar.xz")
# multi-threaded x86 BCJ + LZMA2 preset 6 capped at 400 MiB RAM runs ~6x faster than single-threaded -9e
xz_preset = os.environ.get("XZ_PRESET", "6")
with open(archive, "wb") as out_fh:
    tar_proc = subprocess.Popen(
        ["tar", "--sort=name", "-cf", "-", "-C", str(output.parent), output.name],
        stdout=subprocess.PIPE,
    )
    xz_proc = subprocess.Popen(
        ["xz", f"-T{pack_threads}", "--memlimit-compress=400MiB", "--x86", f"--lzma2=preset={xz_preset}"],
        stdin=tar_proc.stdout,
        stdout=out_fh,
    )
    tar_proc.stdout.close()
    xz_rc = xz_proc.wait()
    tar_rc = tar_proc.wait()
    if tar_rc != 0 or xz_rc != 0:
        raise SystemExit(f"Archive creation failed (tar={tar_rc}, xz={xz_rc})")
digest = hashlib.sha256(archive.read_bytes()).hexdigest()
(sha_dir / (archive.name + ".sha256")).write_text(digest + "  " + archive.name + "\n")
print(f"TAR.XZ: {archive.stat().st_size / 1048576:.1f} MiB")

desktop_entry = (
    "[Desktop Entry]\n"
    "Type=Application\n"
    "Name=SillyPlayer\n"
    "Comment=Fast, local-first music player\n"
    "Exec=/usr/bin/sillyplayer %U\n"
    "Icon=sillyplayer\n"
    "Categories=AudioVideo;Audio;Player;\n"
    "Terminal=false\n"
    "StartupWMClass=SillyPlayer\n"
)

# shared helper that stops running instances and cleans up older ./install.sh per-user installs
# works under sudo, doas, pkexec, and GUI installers (Captain, GDebi, Discover, Pamac) without touching user library data
migration_snippet = '''
stop_running_sillyplayer() {
  if command -v pkill >/dev/null 2>&1; then
    pkill -TERM -x sillyplayer >/dev/null 2>&1 || true
    i=0
    while [ "$i" -lt 20 ] && pgrep -x sillyplayer >/dev/null 2>&1; do
      sleep 0.1
      i=$((i + 1))
    done
    pkill -KILL -x sillyplayer >/dev/null 2>&1 || true
  fi
}
cleanup_user_home() {
  user_home="$1"
  [ -n "$user_home" ] && [ -d "$user_home" ] || return 0
  old_root="$user_home/.local"
  old_app="$old_root/opt/sillyplayer"
  [ -d "$old_app" ] || [ -L "$old_root/bin/sillyplayer" ] || [ -f "$old_root/share/applications/sillyplayer.desktop" ] || return 0
  if [ -d "$old_app/bin/data" ]; then
    echo "SillyPlayer: kept portable data in $old_app/bin/data; remove it manually if migrated." >&2
    return 0
  fi
  if [ -L "$old_root/bin/sillyplayer" ]; then
    case "$(readlink "$old_root/bin/sillyplayer" 2>/dev/null || true)" in
      *"/.local/opt/sillyplayer/"*) rm -f "$old_root/bin/sillyplayer" || true ;;
    esac
  fi
  if [ -f "$old_root/share/applications/sillyplayer.desktop" ] && grep -q "/.local/opt/sillyplayer/" "$old_root/share/applications/sillyplayer.desktop" 2>/dev/null; then
    rm -f "$old_root/share/applications/sillyplayer.desktop" || true
  fi
  rm -f "$old_root/share/icons/hicolor/512x512/apps/sillyplayer.png" "$old_root/share/icons/hicolor/256x256/apps/sillyplayer.png" || true
  if [ -d "$old_app" ]; then
    rm -rf "$old_app" || true
    for stale in "$old_root/opt"/.sillyplayer-stage.*; do
      [ -d "$stale" ] && rm -rf "$stale" || true
    done
  fi
}
cleanup_legacy_user_install() {
  stop_running_sillyplayer
  for user_name in "${SUDO_USER:-}" "${DOAS_USER:-}"; do
    [ -n "$user_name" ] && [ "$user_name" != "root" ] || continue
    cleanup_user_home "$(getent passwd "$user_name" 2>/dev/null | cut -d: -f6 || true)"
  done
  if [ -n "${PKEXEC_UID:-}" ] && [ "$PKEXEC_UID" != "0" ]; then
    cleanup_user_home "$(getent passwd "$PKEXEC_UID" 2>/dev/null | cut -d: -f6 || true)"
  fi
  for user_home in /home/*; do
    [ -d "$user_home" ] && cleanup_user_home "$user_home"
  done
}
refresh_desktop_caches() {
  if command -v gtk-update-icon-cache >/dev/null 2>&1; then
    gtk-update-icon-cache -f -t /usr/share/icons/hicolor >/dev/null 2>&1 || true
  fi
  if command -v update-desktop-database >/dev/null 2>&1; then
    update-desktop-database /usr/share/applications >/dev/null 2>&1 || true
  fi
}
'''.strip()

def populate_system_root(stage_root: Path):
    if stage_root.exists():
        shutil.rmtree(stage_root)
    opt_dir = stage_root / "opt/sillyplayer"
    # hardlink staged files instead of duplicating 240 MiB twice across deb and arch stages
    shutil.copytree(output, opt_dir, symlinks=True, copy_function=os.link)
    for unused in ("install.sh", "uninstall.sh"):
        p = opt_dir / unused
        if p.exists():
            p.unlink()
    (stage_root / "usr/bin").mkdir(parents=True, exist_ok=True)
    os.symlink("/opt/sillyplayer/sillyplayer", stage_root / "usr/bin/sillyplayer")
    apps_dir = stage_root / "usr/share/applications"
    apps_dir.mkdir(parents=True, exist_ok=True)
    (apps_dir / "sillyplayer.desktop").write_text(desktop_entry)
    icon_dir = stage_root / "usr/share/icons/hicolor/512x512/apps"
    icon_dir.mkdir(parents=True, exist_ok=True)
    shutil.copy2(root / "assets/sillyplayer.png", icon_dir / "sillyplayer.png")

installed_bytes = sum(f.stat().st_size for f in output.rglob("*") if f.is_file())
installed_kib = max(1, (installed_bytes + 1023) // 1024)

# build native Debian/Ubuntu/Mint .deb package
if shutil.which("dpkg-deb"):
    deb_stage = root / "build/release/linux/deb-stage"
    populate_system_root(deb_stage)
    debian_dir = deb_stage / "DEBIAN"
    debian_dir.mkdir(parents=True, exist_ok=True)
    (debian_dir / "control").write_text(
        f"Package: sillyplayer\n"
        f"Version: {version}\n"
        f"Section: sound\n"
        f"Priority: optional\n"
        f"Architecture: amd64\n"
        f"Installed-Size: {installed_kib}\n"
        f"Maintainer: Luis Tanese <https://github.com/Luis-Tanese/SillyPlayer>\n"
        f"Homepage: https://github.com/Luis-Tanese/SillyPlayer\n"
        f"Depends: libc6 (>= 2.38), libgl1\n"
        f"Description: Fast, local-first music player\n"
        f" SillyPlayer is a fast, local-first music player with playlists,\n"
        f" equalizer, online browsing/downloads, and local Wi-Fi phone sync.\n"
    )
    postinst = debian_dir / "postinst"
    postinst.write_text("#!/bin/sh\nset -e\n" + migration_snippet + "\ncleanup_legacy_user_install\nrefresh_desktop_caches\n")
    postinst.chmod(0o755)
    postrm = debian_dir / "postrm"
    postrm.write_text("#!/bin/sh\nset -e\n" + migration_snippet + "\nrefresh_desktop_caches\n")
    postrm.chmod(0o755)
    deb_path = release_dir / f"SillyPlayer-{version}-linux-amd64.deb"
    subprocess.run(
        ["dpkg-deb", "--root-owner-group", f"--threads-max={pack_threads}", "-Zxz", f"-z{xz_preset}", "--build", str(deb_stage), str(deb_path)],
        check=True,
    )
    shutil.rmtree(deb_stage, ignore_errors=True)
    deb_digest = hashlib.sha256(deb_path.read_bytes()).hexdigest()
    (sha_dir / (deb_path.name + ".sha256")).write_text(deb_digest + "  " + deb_path.name + "\n")
    print(f"DEB: {deb_path.stat().st_size / 1048576:.1f} MiB")
    print(deb_path)

# build native Arch Linux .pkg.tar.zst package
if shutil.which("zstd"):
    arch_stage = root / "build/release/linux/arch-stage"
    populate_system_root(arch_stage)
    builddate = int(time.time())
    stage_bytes = sum(f.stat().st_size for f in arch_stage.rglob("*") if f.is_file() and not f.is_symlink())
    (arch_stage / ".PKGINFO").write_text(
        f"pkgname = sillyplayer\n"
        f"pkgbase = sillyplayer\n"
        f"pkgver = {version}-1\n"
        f"pkgdesc = Fast, local-first music player\n"
        f"url = https://github.com/Luis-Tanese/SillyPlayer\n"
        f"builddate = {builddate}\n"
        f"packager = Luis Tanese <https://github.com/Luis-Tanese/SillyPlayer>\n"
        f"size = {stage_bytes}\n"
        f"arch = x86_64\n"
        f"license = GPL-3.0-or-later\n"
        f"depend = glibc\n"
        f"depend = libglvnd\n"
    )
    (arch_stage / ".INSTALL").write_text(
        migration_snippet + "\n"
        "post_install() {\n  cleanup_legacy_user_install\n  refresh_desktop_caches\n}\n"
        "post_upgrade() {\n  cleanup_legacy_user_install\n  refresh_desktop_caches\n}\n"
        "post_remove() {\n  refresh_desktop_caches\n}\n"
    )
    # generate a valid gzipped pacman .MTREE manifest so pacman -Qkk verifies every file
    def mtree_escape(rel: str) -> str:
        return rel.replace("\\", "\\134").replace(" ", "\\040").replace("\t", "\\011")

    mtree_lines = [
        "#mtree",
        "/set type=file uid=0 gid=0 mode=644",
    ]
    all_entries = sorted(arch_stage.rglob("*"), key=lambda p: p.relative_to(arch_stage).as_posix())
    for entry in all_entries:
        rel = "./" + entry.relative_to(arch_stage).as_posix()
        st = entry.lstat()
        mtime = f"{int(st.st_mtime)}.0"
        if entry.is_symlink():
            target = mtree_escape(os.readlink(entry))
            mtree_lines.append(f"{mtree_escape(rel)} time={mtime} mode=777 type=link link={target}")
        elif entry.is_dir():
            mode = oct(st.st_mode & 0o777)[2:]
            mtree_lines.append(f"{mtree_escape(rel)} time={mtime} mode={mode} type=dir")
        else:
            mode = oct(st.st_mode & 0o777)[2:]
            data = entry.read_bytes()
            sha = hashlib.sha256(data).hexdigest()
            md5 = hashlib.md5(data).hexdigest()
            mtree_lines.append(
                f"{mtree_escape(rel)} time={mtime} mode={mode} size={len(data)} md5digest={md5} sha256digest={sha}"
            )
    (arch_stage / ".MTREE").write_bytes(gzip.compress(("\n".join(mtree_lines) + "\n").encode("utf-8")))
    pkg_path = release_dir / f"SillyPlayer-{version}-linux-x86_64.pkg.tar.zst"
    top_entries = [".PKGINFO", ".MTREE", ".INSTALL", "opt", "usr"]
    tar_proc = subprocess.Popen(
        ["tar", "--format=posix", "--owner=0", "--group=0", "--sort=name", "-cf", "-", "-C", str(arch_stage), *top_entries],
        stdout=subprocess.PIPE,
    )
    zstd_proc = subprocess.Popen(
        ["zstd", "-15", f"-T{pack_threads}", "-q", "-f", "-o", str(pkg_path)],
        stdin=tar_proc.stdout,
    )
    tar_proc.stdout.close()
    zstd_rc = zstd_proc.wait()
    tar_rc = tar_proc.wait()
    if tar_rc != 0 or zstd_rc != 0:
        raise SystemExit(f"Arch package creation failed (tar={tar_rc}, zstd={zstd_rc})")
    shutil.rmtree(arch_stage, ignore_errors=True)
    pkg_digest = hashlib.sha256(pkg_path.read_bytes()).hexdigest()
    (sha_dir / (pkg_path.name + ".sha256")).write_text(pkg_digest + "  " + pkg_path.name + "\n")
    print(f"PKG.TAR.ZST: {pkg_path.stat().st_size / 1048576:.1f} MiB")
    print(pkg_path)

if os.environ.get("KEEP_STAGE") != "1":
    shutil.rmtree(stage_root_dir, ignore_errors=True)
print(f"Installed: {installed_bytes / 1048576:.1f} MiB")
print(archive)
