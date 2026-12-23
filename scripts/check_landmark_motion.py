"""Validate authored source-pixel geometry without Gradle or third-party packages."""
import json
from pathlib import Path

root = Path(__file__).resolve().parents[1]
folder = root / "app/compose/ui/src/commonMain/composeResources/files"
def distinct(pairs):
    out = {}
    for key, value in pairs:
        assert key not in out, f"Repeated JSON key {key}"
        out[key] = value
    return out

scenes = json.loads((folder / "landmark-motion.json").read_text(encoding="utf-8"), object_pairs_hook=distinct)
assert set(scenes) == {p.stem for p in (root / "assets/panorama-packs/src/pixel").glob("*.webp")}
assert len(scenes) == 54

def point(p, w=640, h=360):
    return (len(p) == 2 and all(type(v) is int for v in p) and 0 <= p[0] <= w and 0 <= p[1] <= h)

def ring_ok(ring):
    if len(set(map(tuple, ring))) < 3 or not all(point(p) for p in ring):
        return False
    # Positive or negative winding is accepted. A zero-area boundary has no interior.
    return sum(a[0]*b[1] - b[0]*a[1] for a, b in zip(ring, ring[1:] + ring[:1])) != 0

wet = falling = 0
for country, s in scenes.items():
    assert set(s) == {'water'}, f"Unexpected overlay metadata in {country}"
    regions = s['water']
    wet += bool(regions)
    falling += any(w['kind'] == 'fall' for w in regions)
    for w in regions:
        assert w['kind'] in ('water','fall') and w['polygons'], country
        assert all(ring_ok(r) for r in w['polygons'] + w.get('holes', [])), country
assert not scenes['lv']['water']
print(f'{len(scenes)} landscapes, no flag overlays; {wet} wet, {len(scenes)-wet} dry, {falling} with falling water.')
