"""Verify every scene used by the shared Android/Windows UI; uses only the standard library."""
from collections import Counter
import hashlib
from pathlib import Path
import re
import struct
import zlib

ROOT = Path(__file__).resolve().parents[1]
UI = ROOT / "app/compose/ui/src/commonMain"
catalog = UI / "kotlin/dev/sever/client/EuropeanLandmarks.kt"
codes = re.findall(r'AtlasLandmark\("([a-z]{2})",', catalog.read_text(encoding="utf-8"))
files = sorted((UI / "composeResources/files/landmarks").glob("*.png"))
assert len(set(codes)) == len(codes) == 54, "Missing or duplicate catalogue entry"
assert {f.stem for f in files} == set(codes), "Asset filenames and supported flags differ"
digests = Counter()
for file in files:
    data = file.read_bytes()
    assert data.startswith(b"\x89PNG\r\n\x1a\n"), f"Not PNG: {file}"
    assert data[12:16] == b"IHDR", file
    width, height, _, color, _, _, _ = struct.unpack(">IIBBBBB", data[16:29])
    assert (width, height) == (640, 360) and color in (2, 3), f"Invalid scene {file.name}"
    chunks = []
    offset = 8
    while offset < len(data):
        n = struct.unpack_from(">I", data, offset)[0]
        chunk = data[offset + 4:offset + 8]
        assert zlib.crc32(data[offset + 4:offset + 8 + n]) == struct.unpack_from(">I", data, offset + 8 + n)[0], file
        chunks.append(chunk)
        offset += n + 12
    assert offset == len(data), file
    assert b"acTL" not in chunks, f"Use a static panorama: {file}"
    assert b"IDAT" in chunks and chunks[-1] == b"IEND" and b"tRNS" not in chunks, file
    digests[hashlib.sha256(data).hexdigest()] += 1
assert all(n == 1 for n in digests.values()), "Duplicate scene files"
print(f"{len(files)} distinct 640×360 opaque pixel landscapes verified")

photos = sorted((UI / "composeResources/files/realistic").glob("*.jpg"))
assert {f.stem for f in photos} == set(codes), "Realistic panorama catalogue mismatch"
drawables = UI / "composeResources/drawable"
scenes = ("aurora", "sunset", "waterfalls", "meadow", "hall_phone", "hall_desktop",
          "hall_phone_day", "hall_desktop_day")
photos.extend(drawables / f"realistic_{scene}.jpg" for scene in scenes)
for file in photos:
    data = file.read_bytes()
    assert data.startswith(b"\xff\xd8") and data.endswith(b"\xff\xd9"), file
    digests[hashlib.sha256(data).hexdigest()] += 1
assert all(n == 1 for n in digests.values()), "Duplicate scene files"
print(f"{len(photos)} distinct realistic backgrounds verified")
