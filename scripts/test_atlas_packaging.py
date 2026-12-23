"""Offline release-layout and incremental-staging regressions; no VPN, keys or network."""
import hashlib
import json
from pathlib import Path
import tempfile
import unittest
import zipfile

import build_atlas_packs as atlas
from stage_atlas_resources import retire_stale_panorama_inputs


class ReleaseLayout(unittest.TestCase):
    def test_exact_source_inventory(self):
        codes = atlas.check_layout()
        self.assertEqual(len(codes), 54)
        self.assertEqual(len(atlas.BUILTINS), 12)
        self.assertEqual(len(codes - atlas.BUILTINS), 42)
        self.assertEqual(len({atlas.image_path(c, s).resolve() for c in codes for s in ("pixel", "realistic")}), 108)

    def test_lock_survives_repacking_and_every_byte_is_verified(self):
        wire, expected, descriptors = atlas.build()
        self.assertEqual(atlas.MANIFEST.read_bytes(), wire)
        self.assertEqual(wire, atlas.build()[0])
        for style, descriptor in descriptors.items():
            name = descriptor["url"].rsplit("/", 1)[-1]
            data = expected[name]
            self.assertEqual(len(data), descriptor["bytes"])
            self.assertEqual(hashlib.sha256(data).hexdigest(), descriptor["sha256"])
            self.assertEqual(set(descriptor["files"]), atlas.codes() if style == "pixel" else atlas.codes() - atlas.BUILTINS)
        self.assertEqual(len(expected), 2)

    def test_actual_bundle_checker_catches_old_or_misplaced_payloads(self):
        prefix = "assets/composeResources/dev.sever.client.resources/files/"
        with tempfile.TemporaryDirectory() as work:
            for rogue in (None, prefix + "landmarks/ee.webp", "pixel/ee.webp",
                          "realistic/hk.webp", "assets/lunaris-atlas-pixel-v1.zip"):
                sample = Path(work) / "fixture.aar"
                with zipfile.ZipFile(sample, "w") as archive:
                    archive.writestr(prefix + atlas.MANIFEST.name, atlas.MANIFEST.read_bytes())
                    for c in atlas.BUILTINS:
                        archive.writestr(prefix + f"realistic/{c}.webp", atlas.image_path(c, "realistic").read_bytes())
                    if rogue:
                        archive.writestr(rogue, b"unexpected")
                if rogue:
                    with self.assertRaises(ValueError):
                        atlas.check_bundle(sample, atlas.MANIFEST.read_bytes())
                else:
                    atlas.check_bundle(sample, atlas.MANIFEST.read_bytes())


class ReleaseStaging(unittest.TestCase):
    def test_old_graphics_are_parked_without_ever_deleting_an_original(self):
        with tempfile.TemporaryDirectory() as work:
            source, staging = Path(work, "source"), Path(work, "stage")
            rel = Path("app/compose/ui/src/commonMain/composeResources/files")
            src, dst = source / rel, staging / rel
            for folder in (src / "realistic", dst / "landmarks", dst / "realistic"):
                folder.mkdir(parents=True)
            (src / "landmark-motion.json").write_text(json.dumps({"gb": {}, "fi": {}}))
            (src / "realistic/gb.webp").write_bytes(b"builtin")
            (dst / "realistic/gb.webp").write_bytes(b"builtin")
            (dst / "realistic/gb.jpg").write_bytes(b"old photo")
            (dst / "landmarks/fi.webp").write_bytes(b"old pixels")
            retire_stale_panorama_inputs(source, staging)
            retire_stale_panorama_inputs(source, staging)  # safe to rerun
            backup = staging / ".retired-atlas-resources"
            for path, data in [("realistic/gb.jpg", b"old photo"), ("landmarks/fi.webp", b"old pixels")]:
                self.assertEqual((backup / path).read_bytes(), data)
                self.assertFalse((dst / path).exists())
            self.assertEqual((src / "realistic/gb.webp").read_bytes(), b"builtin")
            self.assertEqual((dst / "realistic/gb.webp").read_bytes(), b"builtin")
            (dst / "landmarks/user-note.txt").write_bytes(b"keep")
            with self.assertRaises(ValueError):
                retire_stale_panorama_inputs(source, staging)
            self.assertEqual((dst / "landmarks/user-note.txt").read_bytes(), b"keep")

    def test_staging_rejects_source_or_ancestor(self):
        root = Path(__file__).resolve().parents[1]
        for output in (root, root.parent, root / "dist"):
            with self.assertRaises(ValueError):
                retire_stale_panorama_inputs(root, output)


if __name__ == "__main__":
    unittest.main()

