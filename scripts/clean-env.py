#!/usr/bin/env python3
# prune stale staging dirs, unpacked tarballs, unused toolchain bloat, and older dist releases
import argparse, glob, re, shutil, subprocess
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]

def rm_path(path: Path, dry: bool) -> int:
    if not path.exists() and not path.is_symlink():
        return 0
    if path.is_symlink() or path.is_file():
        sz = 0 if path.is_symlink() else path.stat().st_size
        if not dry: path.unlink(missing_ok=True)
        return sz
    sz = sum(p.stat().st_size for p in path.rglob("*") if not p.is_symlink() and p.is_file())
    if not dry: shutil.rmtree(path, ignore_errors=True)
    return sz

def prune_dist(keep_count: int, dry: bool) -> int:
    dist = ROOT / "dist"
    if not dist.is_dir(): return 0
    rels = []
    for c in dist.iterdir():
        m = c.is_dir() and re.match(r"^v(\d+)\.(\d+)\.(\d+)(?:[-._](.+))?$", c.name)
        if m: rels.append(((int(m[1]), int(m[2]), int(m[3]), 0 if m[4] else 1, m[4] or ""), c))
    rels.sort(key=lambda x: x[0], reverse=True)
    # never drop below keeping the newest + 1 previous release
    return sum(rm_path(folder, dry) for _, folder in rels[max(2, keep_count):])

def main():
    ap = argparse.ArgumentParser(description="Clean stale SillyPlayer build/staging bloat safely")
    ap.add_argument("--dry-run", action="store_true")
    ap.add_argument("--keep-releases", type=int, default=2)
    ap.add_argument("--prune-ndk", action="store_true")
    ap.add_argument("--prune-emulator", action="store_true")
    args = ap.parse_args()
    gradle = ROOT / ".deps/gradle-8.13/bin/gradle"
    if not args.dry_run and gradle.is_file():
        subprocess.run([str(gradle), "--stop"], cwd=ROOT / "mobile/android", stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)

    rels = [
        "build/release", "build/previous-artifacts", "build/windows-prior-runtime", "cmake-build-debug",
        ".deps/android-downloads", ".deps/android-native/sources", ".deps/android-native/build",
        ".deps/windows/src", ".deps/windows/downloads", ".deps/windows/build", ".deps/windows/mpv", ".deps/windows/debs",
        ".deps/ffmpeg-6.1.5", ".deps/build-ffmpeg-linux", ".deps/mpv-0.36.0", ".deps/build-mpv-linux",
        ".deps/ffmpeg-6.1.5.tar.xz", ".deps/mpv-0.36.0.tar.gz", ".deps/debs", ".deps/tools/deno",
        ".deps/tools/deno-x86_64-unknown-linux-gnu.zip", ".deps/tools/deno-x86_64-pc-windows-msvc.zip",
        "mobile/android/app/build/outputs/mapping",
    ] + [f".deps/windows/qt/6.4.2/mingw_64/lib/{n}" for n in ("libQt6QmlDom.a", "libQt6QmlDebug.a", "libQt6QuickTestUtils.a", "libQt6QuickControlsTestUtils.a")]
    freed = sum(rm_path(ROOT / r, args.dry_run) for r in rels)

    if args.prune_emulator:
        freed += sum(rm_path(ROOT / ".deps/android-sdk" / s, args.dry_run) for s in ("system-images", "emulator"))
    if args.prune_ndk:
        ndk = ROOT / ".deps/android-sdk/ndk/28.1.13356709"
        llvm = ndk / "toolchains/llvm/prebuilt/linux-x86_64"
        if llvm.is_dir():
            freed += sum(rm_path(ndk / r, args.dry_run) for r in ("simpleperf", "shader-tools"))
            ndk_junk = (
                "musl", "lib/LLVMPolly.so", "lib/x86_64-w64-windows-gnu", "lib/i686-w64-windows-gnu",
                "lib/x86_64-unknown-linux-gnu", "lib/i386-unknown-linux-gnu", "lib/aarch64-unknown-linux-musl",
                "lib/x86_64-unknown-linux-musl", "lib/arm-unknown-linux-musleabihf", "lib/i686-unknown-linux-musl",
                "sysroot/usr/lib/riscv64-linux-android", "sysroot/usr/lib/x86_64-linux-android", "sysroot/usr/lib/i686-linux-android",
            ) + tuple(f"bin/{b}" for b in ("clang-check", "clang-scan-deps", "clang-tidy", "llvm-bolt", "clangd",
                "dsymutil", "llvm-dwp", "llvm-cfi-verify", "sancov", "llvm-ml", "llvm-lipo", "llvm-dwarfdump", "lldb", "lldb-argdumper", "lldb-server"))
            freed += sum(rm_path(llvm / r, args.dry_run) for r in ndk_junk)
            for pat in ("lib/libclang-cpp.so*", "lib/libclang.so*", "lib/liblldb*.so*"):
                freed += sum(rm_path(Path(m), args.dry_run) for m in glob.glob(str(llvm / pat)))
            for cl in (Path(p) for p in glob.glob(str(llvm / "lib/clang/*/lib/linux"))):
                freed += sum(rm_path(cl / s, args.dry_run) for s in ("i386", "x86_64", "riscv64"))
                bad = ("asan", "tsan", "ubsan", "hwasan", "fuzzer", "scudo", "profile", "orc", "xray", "stats", "msan", "dfsan", "cfi", "-i686-", "-x86_64-", "-riscv64-")
                freed += sum(rm_path(p, args.dry_run) for p in list(cl.iterdir()) if any(k in p.name for k in bad))

    freed += prune_dist(args.keep_releases, args.dry_run)
    print(f"{'Would free' if args.dry_run else 'Freed'}: {freed / (1024**3):.2f} GiB ({freed / (1024**2):.0f} MiB)")

if __name__ == "__main__":
    main()
