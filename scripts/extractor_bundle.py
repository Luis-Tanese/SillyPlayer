"""Stage pinned desktop helpers without runtime archive extraction."""
import hashlib
import json
import os
from pathlib import Path
import shutil
import urllib.request
import zipfile

YT_DLP = "2026.12.12"
QUICKJS = "0.18.0"
ARCHIVES = {
    "linux": (
        "37490532c844b62736f0625b355ef7af7f9006ffc7a7fcb51a4a0edd07294367",
        "qjs-linux-x86_64",
        "85ded23b9fabe8c1644fc40a8d2bbdd71157affcbd807359c618cc717ee24d7d",
    ),
    "win": (
        "838224680e56894d2873fad6441c29a6f52641d96f7ecfd03dd3c799be53a9d7",
        "qjs-windows-x86_64.exe",
        "ff03398d74ea6e6bd3a8e58058f7003225abcac229d7d57775b7aaae812a49c7",
    ),
}


def _link_or_copy(src: Path, dst: Path):
    dst.parent.mkdir(parents=True, exist_ok=True)
    if dst.exists() or dst.is_symlink():
        dst.unlink()
    try:
        os.link(src, dst)
    except OSError:
        shutil.copy2(src, dst)


def _verified(target: Path, digest: str) -> bool:
    if not target.is_file():
        return False
    # avoid re-hashing 40 MiB archives on every package run when size and mtime match
    stamp = target.with_name(target.name + ".verified.json")
    st = target.stat()
    if stamp.is_file():
        try:
            meta = json.loads(stamp.read_text())
            if (
                meta.get("digest") == digest
                and meta.get("size") == st.st_size
                and meta.get("mtime_ns") == st.st_mtime_ns
            ):
                return True
        except (OSError, ValueError):
            pass
    if hashlib.sha256(target.read_bytes()).hexdigest() != digest:
        return False
    stamp.write_text(json.dumps({"digest": digest, "size": st.st_size, "mtime_ns": st.st_mtime_ns}))
    return True


def fetch(url, digest):
    cache = Path(__file__).resolve().parents[1] / ".deps/tools"
    cache.mkdir(parents=True, exist_ok=True)
    target = cache / url.rsplit("/", 1)[1]
    if not _verified(target, digest):
        temporary = target.with_suffix(target.suffix + ".part")
        urllib.request.urlretrieve(url, temporary)
        if hashlib.sha256(temporary.read_bytes()).hexdigest() != digest:
            raise ValueError(f"Checksum mismatch for {target.name}")
        temporary.replace(target)
        st = target.stat()
        target.with_name(target.name + ".verified.json").write_text(
            json.dumps({"digest": digest, "size": st.st_size, "mtime_ns": st.st_mtime_ns})
        )
    return target


def install_extractor(platform, destination):
    destination = Path(destination)
    yt_digest, qjs_name, qjs_digest = ARCHIVES[platform]
    yt_archive = fetch(
        f"https://github.com/yt-dlp/yt-dlp/releases/download/{YT_DLP}/yt-dlp_{platform}.zip",
        yt_digest,
    )
    # cache unpacked yt-dlp bundle and hardlink it into staging instead of unzipping 40 MiB every build
    root = Path(__file__).resolve().parents[1]
    unpacked = root / ".deps/pkg-cache/extractor" / f"{platform}-{yt_digest[:16]}"
    marker = unpacked / ".ready"
    if not marker.is_file():
        tmp = unpacked.with_name(unpacked.name + f".tmp.{os.getpid()}")
        if tmp.exists():
            shutil.rmtree(tmp, ignore_errors=True)
        tmp.mkdir(parents=True, exist_ok=True)
        with zipfile.ZipFile(yt_archive) as bundle:
            bundle.extractall(tmp)
        if platform == "linux" and (tmp / "yt-dlp_linux").exists():
            exe = tmp / "yt-dlp"
            (tmp / "yt-dlp_linux").replace(exe)
            exe.chmod(0o755)
        (tmp / ".ready").touch()
        if unpacked.exists():
            shutil.rmtree(unpacked, ignore_errors=True)
        tmp.replace(unpacked)
    for item in unpacked.rglob("*"):
        if item.name == ".ready":
            continue
        rel = item.relative_to(unpacked)
        dst = destination / rel
        if item.is_dir():
            dst.mkdir(parents=True, exist_ok=True)
        elif item.is_symlink():
            if dst.exists() or dst.is_symlink():
                dst.unlink()
            os.symlink(os.readlink(item), dst)
        else:
            _link_or_copy(item, dst)
    qjs_source = fetch(
        f"https://github.com/quickjs-ng/quickjs/releases/download/v{QUICKJS}/{qjs_name}",
        qjs_digest,
    )
    qjs_dest = destination / ("qjs.exe" if platform == "win" else "qjs")
    if platform == "linux":
        qjs_source.chmod(0o755)
    _link_or_copy(qjs_source, qjs_dest)
