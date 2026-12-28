"""Fail-closed, offline checks for the *shipping* atlas. Never executes an installer."""
from __future__ import annotations

import argparse
from datetime import datetime, timezone
import hashlib
import json
import lzma
import mmap
import os
from pathlib import Path
import re
import sys
import uuid
import zipfile

import build_atlas_packs as atlas
from optional_core_packaging import assert_not_payload


def require(ok, message):
    if not ok:
        raise ValueError(message)


STATIC = Path("ui/src/commonMain/composeResources")
ART = {".png", ".jpg", ".jpeg", ".webp", ".svg", ".gif", ".mp4", ".html", ".zip"}
OLD_COUNTRY = re.compile(r"(?:^|/)(?:landmarks|realistic|pixel)/([a-z]{2})\.(?:webp|png|jpg|jpeg)(?:\.jar)?$")
SHARED_GENERATED = (
    "ui/build/generated/compose/resourceGenerator/preparedResources/commonMain",
)
ANDROID_GENERATED = (
    "ui/build/generated/assets/copyReleaseComposeResourcesToAndroidAssets",
    "ui/build/intermediates/assets/release/mergeReleaseAssets",
    "ui/build/intermediates/incremental/mergeReleaseAssets",
    "androidApp/build/intermediates/assets/release/mergeReleaseAssets",
    "androidApp/build/intermediates/compressed_assets/release/compressReleaseAssets",
    "androidApp/build/intermediates/incremental/mergeReleaseAssets",
    "androidApp/build/intermediates/incremental/packageRelease",
)
DESKTOP_GENERATED = (
    "ui/build/generated/compose/resourceGenerator/assembledResources/desktopMain",
    "ui/build/processedResources/desktop/main/composeResources",
)


def forbidden(name):
    name = name.replace("\\", "/").lower()
    parts, leaf = name.split("/"), name.rsplit("/", 1)[-1]
    if set(parts) & {"panorama-packs", "atlas-packs", "landmark-source", ".ui-preview"}:
        return True
    if re.fullmatch(r"lunaris-atlas-.+\.zip", leaf):
        return True
    if Path(leaf).suffix not in ART:
        return False
    return (any(p in {"previews", "preview", "gallery", "docs"} for p in parts)
            or re.search(r"preview|gallery", leaf) is not None
            or leaf.startswith(("landmark-fullframe-", "landmark-motion-demo", "panorama-connected-",
                                "panorama-sites-", "power-panorama-", "power-lock-"))
            or re.fullmatch(r"ui-(?:desktop|mobile|servers).*", leaf) is not None)


def source(at=None):
    base = (at / STATIC if at else atlas.FILES.parent).resolve()
    files = base / "files"
    atlas.check_folder(files / "realistic", atlas.BUILTINS)
    atlas.check_folder(files / "landmarks", set())
    require((files / atlas.MANIFEST.name).is_file()
            and (files / atlas.MANIFEST.name).read_bytes() == atlas.MANIFEST.read_bytes(),
            "Missing or stale packaged atlas manifest")
    lock = json.loads(atlas.MANIFEST.read_bytes())
    require(lock["schema"] == 1 and set(lock["builtins"]) == atlas.BUILTINS
            and len(lock["builtins"]) == 12, "Invalid manifest builtin inventory")
    for p in base.rglob("*"):
        if p.is_file():
            require(not forbidden(p.relative_to(base).as_posix()), f"Non-shipping preview/source in resources: {p}")
    for c in atlas.BUILTINS:
        require((files / "realistic" / f"{c}.webp").read_bytes() == atlas.image_path(c, "realistic").read_bytes(),
                f"Wrong staged bytes for {c}")
    return hashlib.sha256(atlas.MANIFEST.read_bytes() + b"".join(
        hashlib.sha256(atlas.image_path(c, "realistic").read_bytes()).digest() for c in sorted(atlas.BUILTINS)
    )).hexdigest()


def bundle(path):
    path = Path(path)
    wire = atlas.MANIFEST.read_bytes()
    atlas.check_bundle(path, wire, quiet=True)
    lock = json.loads(wire)
    guarded = {f["sha256"] for pack in lock["packs"].values() for f in pack["files"].values()}
    guarded.update(atlas.digest(atlas.image_path(c, "realistic").read_bytes()) for c in atlas.BUILTINS)
    with zipfile.ZipFile(path) as archive:
        for i in archive.infolist():
            if i.is_dir():
                continue
            n = i.filename.replace("\\", "/")
            assert_not_payload(n)
            require(not forbidden(n), f"Non-shipping preview/source in {path.name}: {n}")
            if n.lower().endswith(".webp") and not re.search(r"(?:^|/)files/realistic/[a-z]{2}\.webp$", n):
                require(atlas.digest(archive.read(i)) not in guarded, f"Extra atlas image under a different path: {n}")
    print(f"{path.name}: verified 12 built-in country images and manifest; no remote pack or gallery")


def generated_dirs(target):
    return SHARED_GENERATED + (ANDROID_GENERATED if target != "windows" else ()) + (
        DESKTOP_GENERATED if target != "apk" else ())


def has_stray_generated(directory):
    if not directory.is_dir():
        return False
    for p in directory.rglob("*"):
        if not p.is_file():
            continue
        n = p.relative_to(directory).as_posix().lower()
        match = OLD_COUNTRY.search(n)
        if match:
            stem = f"files/realistic/{match[1]}.webp"
            if match[1] not in atlas.BUILTINS or not n.endswith((stem, stem + ".jar")):
                return True
        if forbidden(n):
            return True
    return False


def prepare(project, target):
    # This applies exclusively to the EXTERNAL, ASCII copy created by stage_compose.py.
    candidate = Path(project).absolute()
    project = candidate.resolve()
    require(candidate == project and project.name == "compose" and project.parent.name == "app",
            f"Not an unlinked release staging project: {project}")
    stage = project.parent.parent
    require(stage != atlas.ROOT and stage not in atlas.ROOT.parents and atlas.ROOT not in stage.parents,
            "Refusing to alter a checkout or its ancestor")
    require((project / "settings.gradle.kts").is_file() and
            'rootProject.name = "lunaris-compose"' in (project / "settings.gradle.kts").read_text("utf-8"),
            f"Unknown staged project: {project}")
    original = source()
    require(source(project) == original, "Staged atlas differs from checkout")
    suffixes = generated_dirs(target)
    state_dir = stage / ".lunaris-atlas-state-v2"
    assert_safe = lambda p: require(p.absolute() == p.resolve() and p.is_relative_to(stage),
                                    f"Refusing a linked/out-of-stage generated path: {p}")
    assert_safe(state_dir)
    state_dir.mkdir(exist_ok=True)
    platforms = ("apk", "windows") if target == "all" else (target,)
    markers = [state_dir / f"{platform}.sha256" for platform in platforms]
    for marker in markers:
        assert_safe(marker)
    known = all(p.is_file() and p.read_text("ascii").strip() == original for p in markers)
    directories = [project / name for name in suffixes]
    for d in directories:
        assert_safe(d)
        require(not d.exists() or d.is_dir(), f"Not a generated directory: {d}")
    if known and not any(has_stray_generated(d) for d in directories):
        print("Release atlas caches match the current 12-country layout.")
        return
    # Copy-style Compose/AGP tasks leave removed files in generated/assets, merged assets,
    # and compressed_assets. Invalidate these exact graph outputs AND their incremental
    # bookkeeping together. Keep the old contents outside Gradle inputs, without deleting
    # source art, APKs, app data, native outputs, or any previous dist files.
    stamp = datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%SZ") + "-" + uuid.uuid4().hex[:8]
    backup = stage / ".retired-atlas-generated" / stamp
    assert_safe(backup)
    count = 0
    for d in directories:
        if d.is_dir():
            destination = backup / d.relative_to(project)
            assert_safe(destination)
            destination.parent.mkdir(parents=True, exist_ok=True)
            d.rename(destination)
            count += 1
    for marker in markers:
        marker.write_text(original + "\n", "ascii")
    print(f"Invalidated {count} generated resource directories. Originals and prior installers untouched.")
    if count:
        print(f"Previous generated copies: {backup}")


_CFB = bytes.fromhex("d0cf11e0a1b11ae1")
_PREFIX_LEN = 32 * 1024
_CHUNK = 1024 * 1024
# Inno's chunk marker and LZMA2 dictionary property for 64 MiB (lunaris.iss).
_INNO = b"zlb\x1a\x1c"
_MAX_MSI = 2 ** 31 - 1


def _identity(f):
    st = os.fstat(f.fileno())
    return st.st_dev, st.st_ino, st.st_size, st.st_mtime_ns


def _chunks(mm, start, end):
    for pos in range(start, end, _CHUNK):
        yield mm[pos:min(end, pos + _CHUNK)]


def _msi_chunks(mm, offset, size, compressed):
    if not compressed:
        require(offset + size <= len(mm) and mm[offset:offset+len(_CFB)] == _CFB, "Invalid MSI bounds or header")
        yield from _chunks(mm, offset, offset + size)
        return
    require(mm.find(_INNO) == offset and mm.find(_INNO, offset + 1) == -1, "Missing or duplicate Inno stream")
    decoder = lzma.LZMADecompressor(format=lzma.FORMAT_RAW,
                                    filters=[{"id": lzma.FILTER_LZMA2, "dict_size": 64 << 20}])
    remaining = size
    pos = offset + len(_INNO)
    while not decoder.eof:
        data = b""
        if decoder.needs_input:
            data = mm[pos:pos + _CHUNK]
            require(data, "Truncated compressed MSI")
            pos += len(data)
        try:
            block = decoder.decompress(data, max_length=min(_CHUNK, remaining + 1))
        except lzma.LZMAError as exc:
            raise ValueError("Invalid compressed MSI") from exc
        if block:
            require(remaining != size or block.startswith(_CFB), "Invalid compressed MSI header")
            remaining -= len(block)
            require(remaining >= 0, "MSI exceeds declared size")
            yield block
    require(remaining == 0, "Compressed MSI size mismatch")


def _write_new(path, writer):
    """Publish a verified file atomically, never replacing an existing file or link."""
    import tempfile
    path = Path(path)
    if os.path.lexists(path):
        raise FileExistsError(f"Destination already exists: {path}")
    fd, temp = tempfile.mkstemp(prefix=".lunaris-atlas-check-", dir=path.parent)
    try:
        with os.fdopen(fd, "wb") as out:
            writer(out)
            out.flush()
            os.fsync(out.fileno())
        if os.name == "nt":
            os.rename(temp, path)  # Windows rename will not replace an existing destination.
        else:
            os.link(temp, path)    # Atomic no-clobber publication in the same directory.
    finally:
        Path(temp).unlink(missing_ok=True)


def wrapped(msi, exe, receipt=None):
    """Match the entire already-validated MSI. Optionally record its precise location."""
    msi, exe = Path(msi), Path(exe)
    require(msi.is_file() and exe.is_file(), "Expected an existing MSI and EXE")
    with msi.open("rb") as payload, exe.open("rb") as outer:
        inner_before, outer_before = _identity(payload), _identity(outer)
        size, outer_size = inner_before[2], outer_before[2]
        require(_PREFIX_LEN <= size <= _MAX_MSI, "Invalid MSI length")
        with mmap.mmap(outer.fileno(), 0, access=mmap.ACCESS_READ) as mm:
            require(mm[:2] == b"MZ", "Not an EXE wrapper")
            prefix = payload.read(_PREFIX_LEN)
            require(len(prefix) == _PREFIX_LEN and prefix.startswith(_CFB), "Not a compound-file MSI")
            idx = mm.find(prefix)
            compressed = idx == -1
            if compressed:
                idx = mm.find(_INNO)
                require(idx >= 2, "The verified MSI is not embedded in this EXE")
            else:
                require(mm.find(prefix, idx + 1) < 0, "Duplicate installer MSI payload")
            inner_hash, outer_hash = hashlib.sha256(), hashlib.sha256()
            payload.seek(0)
            for chunk in _msi_chunks(mm, idx, size, compressed):
                require(payload.read(len(chunk)) == chunk, "EXE contains different MSI payload bytes")
                if receipt is not None:
                    inner_hash.update(chunk)
            require(not payload.read(1), "MSI changed during comparison")
            if receipt is not None:
                for chunk in _chunks(mm, 0, len(mm)):
                    outer_hash.update(chunk)
            require(_identity(payload) == inner_before and _identity(outer) == outer_before,
                    "Payload or wrapper changed during comparison")
    if receipt is not None:
        record = {"schema": 2 if compressed else 1, "exe": {"bytes": outer_size, "sha256": outer_hash.hexdigest()},
                  "msi": {"offset": idx, "bytes": size, "sha256": inner_hash.hexdigest()}}
        encoded = (json.dumps(record, sort_keys=True, separators=(",", ":")) + "\n").encode("ascii")
        _write_new(receipt, lambda out: out.write(encoded))
    print(f"{exe.name}: the complete verified {size}-byte MSI is embedded unchanged")


def _read_receipt(path):
    def unique(pairs):
        values = {}
        for k, v in pairs:
            require(k not in values, "Duplicate key in wrapper receipt")
            values[k] = v
        return values

    require(Path(path).is_file(), "Expected a wrapper receipt")
    with Path(path).open("rb") as f:
        data = f.read(4097)
    require(0 < len(data) <= 4096, "Invalid wrapper receipt size")
    try:
        record = json.loads(data.decode("utf-8"), object_pairs_hook=unique)
    except RecursionError as exc:
        raise ValueError("Wrapper receipt is nested too deeply") from exc
    require(type(record) is dict and set(record) == {"schema", "exe", "msi"}
            and type(record["schema"]) is int and record["schema"] in (1, 2), "Invalid wrapper receipt schema")
    for section, keys in (("exe", {"bytes", "sha256"}), ("msi", {"offset", "bytes", "sha256"})):
        block = record[section]
        require(type(block) is dict and set(block) == keys, f"Invalid {section} receipt fields")
        require(type(block["sha256"]) is str and re.fullmatch(r"[a-f0-9]{64}", block["sha256"]),
                f"Invalid {section} SHA-256")
        require(type(block["bytes"]) is int and 0 < block["bytes"] < 2**63, f"Invalid {section} byte count")
    m, e = record["msi"], record["exe"]
    require(type(m["offset"]) is int and 2 <= m["offset"] < e["bytes"]
            and _PREFIX_LEN <= m["bytes"] <= (_MAX_MSI if record["schema"] == 2 else e["bytes"] - m["offset"]),
            "Invalid MSI receipt bounds")
    return record


def extract_receipt(exe, receipt, output):
    """Read an existing installer. Never execute it; verify both hashes before exposing any output."""
    exe = Path(exe)
    record = _read_receipt(receipt)
    e, m = record["exe"], record["msi"]
    require(exe.is_file(), "Expected an existing EXE")
    with exe.open("rb") as outer:
        before = _identity(outer)
        require(before[2] == e["bytes"], "EXE size does not match receipt")
        with mmap.mmap(outer.fileno(), 0, access=mmap.ACCESS_READ) as mm:
            require(mm[:2] == b"MZ", "Invalid wrapper header")

            def verified(out):
                whole, inner = hashlib.sha256(), hashlib.sha256()
                for chunk in _chunks(mm, 0, len(mm)):
                    whole.update(chunk)
                require(whole.hexdigest() == e["sha256"], "EXE hash does not match receipt")
                for chunk in _msi_chunks(mm, m["offset"], m["bytes"], record["schema"] == 2):
                    out.write(chunk)
                    inner.update(chunk)
                require(inner.hexdigest() == m["sha256"], "MSI hash does not match receipt")
                require(_identity(outer) == before, "EXE changed while reading")

            _write_new(output, verified)
    print(f"{exe.name}: verified full EXE and extracted the exact {m['bytes']}-byte MSI to {output}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="op", required=True)
    sub.add_parser("source")
    p = sub.add_parser("prepare")
    p.add_argument("project", type=Path)
    p.add_argument("target", choices=("all", "apk", "windows"))
    p = sub.add_parser("bundle")
    p.add_argument("files", nargs="+", type=Path)
    p = sub.add_parser("wrapped")
    p.add_argument("msi", type=Path)
    p.add_argument("exe", type=Path)
    p.add_argument("--receipt", type=Path, help="Record a verified payload in a new small JSON file")
    p = sub.add_parser("extract-receipt")
    p.add_argument("exe", type=Path)
    p.add_argument("receipt", type=Path)
    p.add_argument("output", type=Path, help="New file; never overwritten")
    args = parser.parse_args()
    if args.op == "source":
        source()
        print("Release source: 12 realistic country panoramas, zero pixel country panoramas.")
    elif args.op == "prepare":
        prepare(args.project, args.target)
    elif args.op == "bundle":
        for path in args.files:
            bundle(path)
    elif args.op == "wrapped":
        wrapped(args.msi, args.exe, args.receipt)
    else:
        extract_receipt(args.exe, args.receipt, args.output)


if __name__ == "__main__":
    try:
        main()
    except (OSError, ValueError, KeyError, zipfile.BadZipFile) as exc:
        sys.exit(f"Release atlas validation FAILED: {exc}")

