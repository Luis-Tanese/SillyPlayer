#!/usr/bin/env python3
"""Stage only runtime dependencies and build an NSIS installer; no Windows ZIP."""
import hashlib
import json
import os
import re
import shutil
import subprocess
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from extractor_bundle import install_extractor

root = Path(__file__).resolve().parents[1]
sdk = root / ".deps/windows"
qt = sdk / "qt/6.4.2/mingw_64"
version = re.search(r"project\(SillyPlayer VERSION ([\d.]+)", (root / "CMakeLists.txt").read_text()).group(1)
stage = root / "build/release/windows/app"
release = root / "dist" / f"v{version}" / "windows"
sha_dir = root / "dist" / f"v{version}" / "SHAs"
if stage.exists():
    shutil.rmtree(stage)
stage.mkdir(parents=True)
release.mkdir(parents=True, exist_ok=True)
sha_dir.mkdir(parents=True, exist_ok=True)

cpu_count = max(2, os.cpu_count() or 4)
win_cache_dir = root / ".deps/pkg-cache/windows"
strip_cache_dir = win_cache_dir / "stripped"
strip_cache_dir.mkdir(parents=True, exist_ok=True)
deps_cache_path = win_cache_dir / "pe-deps.json"
try:
    pe_deps_cache = json.loads(deps_cache_path.read_text()) if deps_cache_path.is_file() else {}
except (OSError, ValueError):
    pe_deps_cache = {}
pe_deps_dirty = False


def link_or_copy(src: Path, dst: Path):
    dst.parent.mkdir(parents=True, exist_ok=True)
    if dst.exists() or dst.is_symlink():
        dst.unlink()
    try:
        os.link(src, dst)
    except OSError:
        shutil.copy2(src, dst)


search = [
    sdk / "native/bin",
    qt / "bin",
    sdk / "msys/mingw64/bin",
    sdk / "mpv",
    Path("/usr/lib/gcc/x86_64-w64-mingw32/13-posix"),
    Path("/usr/x86_64-w64-mingw32/lib"),
]
available = {p.name.lower(): p for directory in reversed(search) for p in directory.glob("*.dll")}
system = set(
    "ADVAPI32 AUTHZ AVICAP32 AVRT BCRYPT BCRYPTPRIMITIVES CFGMGR32 COMCTL32 COMDLG32 CRYPT32 CRYPTBASE CREDUI D2D1 D3D9 D3D11 DBGHELP DNSAPI DWRITE DWMAPI DXGI GDI32 GLU32 IMM32 IPHLPAPI KERNEL32 MPR MSIMG32 MSVCRT MSVCP_WIN MSWSOCK NCRYPT NETAPI32 NORMALIZ NTDLL OLE32 OLEACC OLEAUT32 OPENGL32 PATHCCH POWRPROF PROPSYS PSAPI SECUR32 SETUPAPI SHCORE SHELL32 SHLWAPI UCRTBASE URLMON USER32 USERENV UXTHEME VERSION WIN32U WINHTTP WININET WINMM WINSPOOL WINTRUST XMLLITE WLDAP32 CRYPTUI D3DCOMPILER_47 MF MFPLAT MFREADWRITE RTWORKQ WS2_32 WTSAPI32".lower().split()
)


def read_pe_imports(path: Path) -> list[str]:
    global pe_deps_dirty
    resolved = path.resolve()
    st = resolved.stat()
    key = str(resolved)
    cached = pe_deps_cache.get(key)
    if cached and cached.get("size") == st.st_size and cached.get("mtime_ns") == st.st_mtime_ns:
        return cached["imports"]
    text = subprocess.run(["x86_64-w64-mingw32-objdump", "-p", str(resolved)], capture_output=True, text=True, check=True).stdout
    imports = re.findall(r"DLL Name: (\S+)", text)
    pe_deps_cache[key] = {"size": st.st_size, "mtime_ns": st.st_mtime_ns, "imports": imports}
    pe_deps_dirty = True
    return imports


def stage_stripped_pe(source: Path, dest: Path):
    resolved = source.resolve()
    st = resolved.stat()
    key = hashlib.sha256(f"{resolved}|{st.st_size}|{st.st_mtime_ns}".encode("utf-8")).hexdigest()[:24]
    cached = strip_cache_dir / f"{key}-{dest.name}"
    if not cached.is_file():
        tmp = strip_cache_dir / f".{key}-{os.getpid()}-{dest.name}"
        shutil.copy2(resolved, tmp)
        subprocess.run(["x86_64-w64-mingw32-strip", "--strip-unneeded", str(tmp)], check=True)
        tmp.replace(cached)
    link_or_copy(cached, dest)


pe_jobs: list[tuple[Path, Path]] = []
copied = {}
visited = set()


def queue_file(source: Path, dest: Path):
    source = Path(source)
    dest = Path(dest)
    if source.suffix.lower() in (".dll", ".exe"):
        pe_jobs.append((source, dest))
    else:
        dest.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(source, dest)


queue_file(root / "build/windows/sillyplayer.exe", stage / "SillyPlayer.exe")
for font_file in sorted((root / "assets/fonts").glob("*.ttf")):
    queue_file(font_file, stage / "assets/fonts" / font_file.name)
for name in ("ffmpeg.exe", "ffprobe.exe"):
    queue_file(sdk / "native/bin" / name, stage / name)
modules = ["QtQml", "QtQml/Models", "QtQml/WorkerScript", "QtQuick", "QtQuick/Window", "QtQuick/Layouts", "QtQuick/Templates", "QtQuick/Controls", "QtQuick/Controls/Basic", "QtQuick/Controls/Basic/impl", "QtQuick/Controls/impl"]
for module in modules:
    for file in (qt / "qml" / module).glob("*"):
        if file.is_file() and file.suffix in (".qml", ".js", ".dll", "") and file.name not in ("plugins.qmltypes",):
            queue_file(file, stage / "qml" / module / file.name)
for group, names in {
    "platforms": ["qwindows.dll"],
    "imageformats": ["qjpeg.dll", "qsvg.dll", "qwebp.dll", "qgif.dll", "qico.dll"],
    "sqldrivers": ["qsqlite.dll"],
    "tls": ["qschannelbackend.dll", "qcertonlybackend.dll"],
    "styles": ["qwindowsvistastyle.dll"],
}.items():
    for name in names:
        source = qt / "plugins" / group / name
        if not source.exists():
            raise SystemExit("Missing Qt plugin " + str(source))
        queue_file(source, stage / "plugins" / group / name)

# resolve transitive DLL graph in breadth-first waves using parallel cached objdump
frontier = [src for src, _ in pe_jobs]
with ThreadPoolExecutor(max_workers=cpu_count) as pool:
    while frontier:
        batch = []
        for p in frontier:
            rp = p.resolve()
            if rp not in visited:
                visited.add(rp)
                batch.append(rp)
        if not batch:
            break
        import_lists = list(pool.map(read_pe_imports, batch))
        next_frontier = []
        for path, imports in zip(batch, import_lists):
            for name in imports:
                low = name.lower()
                if low.startswith(("api-ms-", "ext-ms-")) or low.removesuffix(".dll") in system:
                    continue
                if low in copied:
                    continue
                source = available.get(low)
                if source is None:
                    raise SystemExit(f"Missing Windows dependency {name} for {path.name}")
                copied[low] = str(source)
                pe_jobs.append((source, stage / source.name))
                next_frontier.append(source)
        frontier = next_frontier
    list(pool.map(lambda item: stage_stripped_pe(*item), pe_jobs))

if pe_deps_dirty:
    deps_cache_path.write_text(json.dumps(pe_deps_cache))

(stage / "qt.conf").write_text("[Paths]\nPrefix=.\nPlugins=plugins\nQml2Imports=qml\n")
(stage / "README.txt").write_text(
    "SillyPlayer "
    + version
    + "\n\nWindows 10/11 x64. Use the Start menu or desktop shortcut.\nUpdates automatically close any running SillyPlayer instance and preserve your library and settings; music stays in its chosen folders.\nThe uninstaller does not remove your library or music.\nThis build is not code-signed. Third-party notices: NOTICE.txt.\n"
)
notice = [
    "SillyPlayer uses Qt 6.4.2, libmpv 0.36.0 (audio-only minimal build), FFmpeg 6.1.5, TagLib, libarchive, OpenSSL, zlib, QuickJS-NG, yt-dlp and Lucide.\nLibraries remain dynamically replaceable.\nQt source: https://download.qt.io/archive/qt/6.4/6.4.2/submodules/\nlibmpv source: https://github.com/mpv-player/mpv/archive/refs/tags/v0.36.0.tar.gz\nFFmpeg 6.1.5: https://ffmpeg.org/releases/ffmpeg-6.1.5.tar.xz\nTagLib 1.13.1: https://taglib.org/releases/taglib-1.13.1.tar.gz\nlibarchive 3.8.2: https://www.libarchive.org/downloads/libarchive-3.8.2.tar.xz\nOpenSSL: https://openssl-library.org/source/\nQuickJS-NG: https://github.com/quickjs-ng/quickjs\n"
]


def pick_license(*candidates):
    for c in candidates:
        p = Path(c)
        if p.exists():
            return p
    return Path(candidates[0])


for name, path in [
    ("LGPLv3", "/usr/share/common-licenses/LGPL-3"),
    ("GPLv3", "/usr/share/common-licenses/GPL-3"),
    ("LGPLv2.1", "/usr/share/common-licenses/LGPL-2.1"),
    ("GPLv2", "/usr/share/common-licenses/GPL-2"),
    ("Lucide", root / "assets/icons/LICENSE"),
    ("Noto Sans (OFL-1.1)", root / "packaging/licenses/NotoSans-OFL.txt"),
    ("TagLib", pick_license(root / "packaging/licenses/TagLib-LGPL.txt", sdk / "src/taglib-1.13.1/COPYING.LGPL")),
    ("libarchive", pick_license(root / "packaging/licenses/libarchive.txt", sdk / "src/libarchive-3.8.2/COPYING")),
    ("OpenSSL", sdk / "msys/mingw64/share/licenses/openssl/LICENSE.txt"),
    ("zlib", pick_license(root / "packaging/licenses/zlib.txt", sdk / "src/zlib-1.3.1/README")),
    ("LAME", pick_license(root / "packaging/licenses/LAME.txt", sdk / "src/lame-3.100/COPYING")),
    ("WebP", pick_license(root / "packaging/licenses/libwebp.txt", sdk / "src/libwebp-1.6.0/COPYING")),
    ("QuickJS-NG", root / "packaging/licenses/QuickJS.txt"),
    ("yt-dlp", root / "packaging/licenses/yt-dlp.txt"),
]:
    p = Path(path)
    if p.exists():
        notice.append("\n===== " + name + " =====\n" + p.read_text(errors="replace"))
qr = (root / "src/third_party/qrcodegen.hpp").read_text()
notice.append(qr[: qr.index("*/") + 2])
(stage / "NOTICE.txt").write_text("\n".join(notice))

install_extractor("win", stage)
files = sorted(p for p in stage.rglob("*") if p.is_file())
remove = root / "build/windows/uninstall-files.nsh"
lines = ['Delete "$INSTDIR\\app\\' + str(p.relative_to(stage)).replace("/", "\\") + '"' for p in files]
for directory in sorted((p for p in stage.rglob("*") if p.is_dir()), key=lambda p: len(p.parts), reverse=True):
    lines.append('RMDir "$INSTDIR\\app\\' + str(directory.relative_to(stage)).replace("/", "\\") + '"')
lines.append('RMDir "$INSTDIR\\app"')
remove.write_text("\n".join(lines) + "\n")

installer = release / f"SillyPlayer-{version}-windows-x86_64-setup.exe"
size = sum(p.stat().st_size for p in files)
env = os.environ.copy()
makensis = sdk / "host/usr/bin/makensis"
if makensis.is_file():
    env["NSISDIR"] = str(sdk / "host/usr/share/nsis")
else:
    makensis = "makensis"

nsis_args = [
    str(makensis),
    "-V2",
    "-DVERSION=" + version,
    "-DPROJECT=" + str(root),
    "-DPAYLOAD=" + str(stage),
    "-DOUTPUT=" + str(installer),
    "-DREMOVE_FILES=" + str(remove),
    "-DSIZE_KIB=" + str((size + 1023) // 1024),
]
if os.environ.get("FAST_PACKAGE") == "1":
    nsis_args.append("-DFAST_PACKAGE")
elif os.environ.get("NSIS_DICT"):
    nsis_args.append("-DNSIS_DICT=" + os.environ["NSIS_DICT"])
nsis_args.append(str(root / "packaging/windows/installer.nsi"))
subprocess.run(nsis_args, env=env, check=True)

digest = hashlib.sha256(installer.read_bytes()).hexdigest()
(sha_dir / (installer.name + ".sha256")).write_text(digest + "  " + installer.name + "\n")
manifest = {
    "version": version,
    "platform": "Windows 10/11 x64",
    "installer": installer.name,
    "sha256": digest,
    "installedBytes": size,
    "installerBytes": installer.stat().st_size,
    "files": len(files),
    "dlls": sorted(copied),
    "codeSigned": False,
}
(root / "build/windows/package-manifest.json").write_text(json.dumps(manifest, indent=2) + "\n")
if os.environ.get("KEEP_STAGE") != "1":
    shutil.rmtree(stage.parent, ignore_errors=True)
print(json.dumps(manifest, indent=2))
