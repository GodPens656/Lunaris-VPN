"""Verify every scene used by the shared Android/Windows UI; uses only the standard library."""
from collections import Counter
import hashlib
from pathlib import Path
import re
import struct

from build_atlas_packs import check_layout, image_path

ROOT = Path(__file__).resolve().parents[1]
UI = ROOT / "app/compose/ui/src/commonMain"
catalog = UI / "kotlin/dev/sever/client/EuropeanLandmarks.kt"
codes = re.findall(r'AtlasLandmark\("([a-z]{2})",', catalog.read_text(encoding="utf-8"))

assert len(set(codes)) == len(codes) == 54, "Missing or duplicate catalogue entry"
digests = Counter()

def webp_dimensions(file, expected):
    """The atlas uses opaque, single-frame, metadata-free VP8 / VP8L WebP."""
    data = file.read_bytes()
    assert len(data) >= 26 and data[:4] == b"RIFF" and data[8:12] == b"WEBP", file
    assert int.from_bytes(data[4:8], "little") == len(data) - 8, file
    assert data[12:16] == expected, f"Unexpected WebP codec for {file}"
    size = int.from_bytes(data[16:20], "little")
    assert len(data) == 20 + size + (size & 1), f"Truncated or extra chunks: {file}"
    frame = data[20:20 + size]
    if expected == b"VP8L":
        assert len(frame) >= 5 and frame[0] == 0x2f, file
        bits = int.from_bytes(frame[1:5], "little")
        assert bits >> 28 == 0, f"Expected opaque lossless WebP v0: {file}"
        width, height = (bits & 0x3fff) + 1, ((bits >> 14) & 0x3fff) + 1
    else:
        assert len(frame) >= 10 and frame[0] & 1 == 0 and frame[3:6] == b"\x9d\x01\x2a", file
        width, height = struct.unpack_from("<HH", frame, 6)
        assert 0 < width < 16384 and 0 < height < 16384, file
    digests[hashlib.sha256(data).hexdigest()] += 1
    return width, height

assert check_layout() == set(codes), "Mismatched source catalogue"
for name, codec in (("pixel", b"VP8L"), ("realistic", b"VP8 ")):
    for code in codes:
        file = image_path(code, name)
        width, height = webp_dimensions(file, codec)
        if name == "pixel":
            assert (width, height) == (640, 360), file
        else:
            assert width >= 1600 and height >= 900 and abs(width * 9 - height * 16) <= 16, file

print(f"{len(codes)} lossless pixel panoramas and {len(codes)} high-resolution photographic panoramas verified")
drawables = UI / "composeResources/drawable"
scenes = ("aurora", "sunset", "waterfalls", "meadow", "hall_phone", "hall_desktop",
          "hall_phone_day", "hall_desktop_day")
for scene in scenes:
    file = drawables / f"realistic_{scene}.jpg"
    data = file.read_bytes()
    assert data.startswith(b"\xff\xd8") and data.endswith(b"\xff\xd9"), file
    digests[hashlib.sha256(data).hexdigest()] += 1
assert all(n == 1 for n in digests.values()), "Duplicate scene files"
print(f"{len(scenes)} additional shared JPEG backgrounds verified")
