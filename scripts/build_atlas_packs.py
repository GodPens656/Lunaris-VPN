"""Reproduce the two static atlas release assets. No network or third-party packages."""
from __future__ import annotations

import argparse
import hashlib
import io
import json
from pathlib import Path
import re
import tempfile
import zipfile

ROOT = Path(__file__).resolve().parents[1]
UI = ROOT / "app/compose/ui/src/commonMain"
FILES = UI / "composeResources/files"
SOURCES = ROOT / "assets/panorama-packs/src"
DIST = ROOT / "dist/atlas-packs"
VERSION = "v1"
BUILTINS = frozenset("al de dk ee fi gb lt nl pl ru se us".split())
TAG = f"atlas-{VERSION}"
MANIFEST = FILES / f"atlas-packs-{VERSION}.json"
BASE_URL = f"https://github.com/GodPens656/Lunaris-VPN/releases/download/{TAG}/"
STAMP = (1980, 1, 1, 0, 0, 0)


def require(ok, message):
    if not ok:
        raise ValueError(message)


def digest(data):
    return hashlib.sha256(data).hexdigest()


def codes():
    text = (UI / "kotlin/dev/sever/client/EuropeanLandmarks.kt").read_text("utf-8")
    keys = re.findall(r'AtlasLandmark\("([a-z]{2})",', text)
    require(len(keys) == len(set(keys)) == 54, "Expected 54 unique countries")
    require(BUILTINS < set(keys), "Invalid embedded country codes")
    return set(keys)


def image_path(code, style):
    require(style in ("pixel", "realistic") and re.fullmatch(r"[a-z]{2}", code),
            f"Invalid atlas entry {style}/{code!r}")
    folder = FILES / "realistic" if style == "realistic" and code in BUILTINS else SOURCES / style
    return folder / f"{code}.webp"


def check_folder(folder, expected):
    require(folder.resolve() == folder.absolute(), f"Unexpected linked atlas directory: {folder}")
    entries = list(folder.iterdir()) if folder.is_dir() else []
    require({p.name for p in entries} == {f"{c}.webp" for c in expected},
            f"Missing or unexpected files in {folder}")
    require(all(p.is_file() and p.resolve() == p.absolute() for p in entries),
            f"Non-regular or linked atlas image: {folder}")


def check_layout():
    all_codes = codes()
    check_folder(FILES / "landmarks", set())
    check_folder(FILES / "realistic", BUILTINS)
    check_folder(SOURCES / "pixel", all_codes)
    check_folder(SOURCES / "realistic", all_codes - BUILTINS)
    return all_codes


def entries_for(style, members):
    """Only explicit recognized, flat country image names; never walk or zip a folder."""
    out = io.BytesIO()
    records = {}
    with zipfile.ZipFile(out, "w", compression=zipfile.ZIP_STORED, allowZip64=False) as archive:
        for code in sorted(members):
            file = image_path(code, style)
            data = file.read_bytes()
            require(data[:4] == b"RIFF" and data[8:12] == b"WEBP"
                    and int.from_bytes(data[4:8], "little") == len(data) - 8,
                    f"Not a complete WebP: {file}")
            entry = zipfile.ZipInfo(f"{code}.webp", STAMP)
            entry.create_system = 3  # identical Unix mode/timestamps on every build host
            entry.external_attr = 0o100644 << 16
            entry.compress_type = zipfile.ZIP_STORED
            archive.writestr(entry, data)
            records[code] = {"bytes": len(data), "sha256": digest(data)}
    packed = out.getvalue()
    # Read the actual ZIP central directory and every payload back; ZIP CRC is also checked.
    with zipfile.ZipFile(io.BytesIO(packed)) as archive:
        require(archive.namelist() == [f"{c}.webp" for c in sorted(members)], "Unexpected ZIP entries")
        for entry in archive.infolist():
            require(re.fullmatch(r"[a-z]{2}\.webp", entry.filename) and entry.date_time == STAMP
                    and entry.compress_type == zipfile.ZIP_STORED and not entry.flag_bits & 1
                    and entry.external_attr >> 16 == 0o100644, f"Unsafe ZIP member: {entry.filename}")
            record = records[entry.filename[:2]]
            require(entry.file_size == record["bytes"] and digest(archive.read(entry)) == record["sha256"],
                    f"ZIP verification failed: {entry.filename}")
    filename = f"lunaris-atlas-{style}-{VERSION}.zip"
    descriptor = {"url": BASE_URL + filename, "bytes": len(packed), "sha256": digest(packed), "files": records}
    return filename, packed, descriptor


def build():
    all_codes = check_layout()
    packs, outputs = {}, {}
    for style, members in (("pixel", all_codes), ("realistic", all_codes - BUILTINS)):
        name, data, packs[style] = entries_for(style, members)
        outputs[name] = data
    manifest = {"schema": 1, "version": VERSION, "builtins": sorted(BUILTINS), "packs": packs}
    wire = (json.dumps(manifest, separators=(",", ":"), ensure_ascii=True) + "\n").encode("ascii")
    return wire, outputs, packs


def atomic_write(path, data):
    require(path.resolve() == path.absolute(), f"Output resolves outside its expected location: {path}")
    if path.is_file() and path.read_bytes() == data:
        return
    path.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.NamedTemporaryFile(dir=path.parent, delete=False) as handle:
        temp = Path(handle.name)
        try:
            handle.write(data)
            handle.close()
            temp.replace(path)
        finally:
            handle.close()
            temp.unlink(missing_ok=True)


def check_bundle(path, wire, *, quiet=False):
    """Verify a :ui AAR/JAR or an APK. Do not execute code from the artifact."""
    expected = {f"realistic/{c}.webp": image_path(c, "realistic").read_bytes() for c in BUILTINS}
    expected[MANIFEST.name] = wire
    seen = set()
    with zipfile.ZipFile(path) as archive:
        for entry in archive.infolist():
            if entry.is_dir():
                continue
            name = entry.filename
            require(not re.search(r"(?:^|/)(?:lunaris-atlas-[^/]+\.zip|panorama-packs/)", name),
                    f"Remote atlas source or ZIP in release: {name}")
            key = re.search(r"(?:^|/)files/((?:landmarks|realistic)/.+|atlas-packs-[^/]+\.json)$", name)
            if not key:
                require(not re.search(r"(?:^|/)(?:pixel|realistic|landmarks)/[a-z]{2}\.(?:webp|jpe?g|png)$", name),
                        f"Unexpected test/source painting outside the Compose bundle: {name}")
                continue
            short = key[1]
            require(short in expected and short not in seen and archive.read(entry) == expected[short],
                    f"Unexpected, duplicate or wrong packaged atlas bytes: {name}")
            seen.add(short)
    require(seen == set(expected), f"Missing from {path}: {sorted(set(expected) - seen)}")
    if not quiet:
        print(f"{path.name}: only 12 matching country images + the pinned manifest")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--init-manifest", action="store_true", help="initialize a NEW atlas version only")
    mode.add_argument("--check", action="store_true", help="compare existing dist ZIPs and manifest without writing")
    parser.add_argument("--check-bundle", action="append", type=Path, default=[], metavar="JAR_OR_APK_OR_AAR")
    args = parser.parse_args()
    wire, outputs, packs = build()
    if args.init_manifest and not MANIFEST.exists():
        atomic_write(MANIFEST, wire)
    require(MANIFEST.resolve() == MANIFEST.absolute(), "Linked manifest is not permitted")
    require(MANIFEST.is_file(), f"Missing {MANIFEST.name}; initialize a new atlas version with --init-manifest")
    # Read text, not bytes, so Git checkouts with autocrlf can still verify the JSON lock.
    # .gitattributes pins distributed manifest bytes to LF for the --check-bundle byte check.
    require(MANIFEST.read_text("utf-8").encode("utf-8") == wire,
            f"Contents changed under immutable tag {TAG}; bump VERSION/tag and initialize a new manifest")
    for name, data in outputs.items():
        path = DIST / name
        if args.check:
            require(path.is_file() and path.resolve() == path.absolute() and path.read_bytes() == data,
                    f"Missing or stale asset: {path}")
        else:
            atomic_write(path, data)
    for details in packs.values():
        print(f'{details["url"].rsplit("/", 1)[-1]}: {len(details["files"])} images; '
              f'{details["bytes"]} bytes; SHA-256 {details["sha256"]}')
    for path in args.check_bundle:
        check_bundle(path, wire)


if __name__ == "__main__":
    try:
        main()
    except (OSError, ValueError, zipfile.BadZipFile) as exc:
        raise SystemExit(f"Atlas validation error: {exc}")

