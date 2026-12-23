"""Run offline; only scratch fixtures and the project-owned drawings are used."""
from pathlib import Path
import tempfile
import unittest
import zipfile

import build_atlas_packs as atlas
import verify_release_atlas as guard


class ReleaseGuardTest(unittest.TestCase):
    @staticmethod
    def source(project):
        (project / "settings.gradle.kts").parent.mkdir(parents=True)
        (project / "settings.gradle.kts").write_text('rootProject.name = "lunaris-compose"')
        files = project / guard.STATIC / "files"
        (files / "realistic").mkdir(parents=True)
        (files / atlas.MANIFEST.name).write_bytes(atlas.MANIFEST.read_bytes())
        for c in atlas.BUILTINS:
            (files / "realistic" / f"{c}.webp").write_bytes(atlas.image_path(c, "realistic").read_bytes())

    def test_expired_copy_task_outputs_are_quarantined_only_when_necessary(self):
        with tempfile.TemporaryDirectory() as work:
            stage = Path(work).resolve()
            project = stage / "app/compose"
            self.source(project)
            base = project / guard.ANDROID_GENERATED[0] / "composeResources/dev.sever.client.resources/files/"
            merged = project / guard.ANDROID_GENERATED[3] / "composeResources/dev.sever.client.resources/files/"
            for path in (base / "landmarks/fr.png", merged / "realistic/lv.jpg"):
                path.parent.mkdir(parents=True)
                path.write_bytes(b"previous")
            # Deliberately ensure that cache invalidation cannot touch the prior finished
            # APK, external downloads, source tree, native output, or user data.
            preserved = [
                stage / "dist/previous.apk", stage / "Downloads/lunaris-atlas-pixel-v1.zip",
                project / "androidApp/build/rust-jni/arm64-v8a/preserved",
                project / "androidApp/build/outputs/apk/release/previous.apk",
                stage / "private-app-cache/packed-atlas",
            ]
            for path in preserved:
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_bytes(b"keep")
            guard.prepare(project, "apk")
            backups = stage / ".retired-atlas-generated"
            self.assertEqual(len(list(backups.glob("*"))), 1)
            self.assertEqual(len(list(backups.rglob("fr.png"))), 1)
            self.assertEqual(len(list(backups.rglob("lv.jpg"))), 1)
            guard.prepare(project, "apk")
            self.assertEqual(len(list(backups.glob("*"))), 1)
            # Even with a correct fingerprint, reintroducing a stale PNG is detected.
            again = base / "landmarks/us.png"
            again.parent.mkdir(parents=True)
            again.write_bytes(b"old")
            guard.prepare(project, "apk")
            self.assertEqual(len(list(backups.glob("*"))), 2)
            self.assertTrue(all(path.read_bytes() == b"keep" for path in preserved))
            self.assertEqual(len(list((project / guard.STATIC / "files/realistic").glob("*.webp"))), 12)

    def test_refuses_real_project_and_non_staging_paths(self):
        for bad in (atlas.ROOT / "app/compose", atlas.ROOT.parent, atlas.ROOT / "dist/app/compose"):
            with self.assertRaises(ValueError):
                guard.prepare(bad, "all")

    def test_rejects_shipping_docs_gallery_source_packs_and_disguised_remote_painting(self):
        bad = [
            ("docs/landmark-gallery.html", b"<html>"),
            ("assets/preview/scenery.webp", b"fixture"),
            ("assets/panorama-packs/src/pixel/fr.webp", b"fixture"),
            ("dist/atlas-packs/lunaris-atlas-pixel-v1.zip", b"fixture"),
            ("assets/old-doubled-asset.webp", atlas.image_path("fr", "pixel").read_bytes()),
        ]
        prefix = "assets/composeResources/dev.sever.client.resources/files/"
        with tempfile.TemporaryDirectory() as work:
            sample = Path(work, "shipping.apk")
            for optional in [None, *bad]:
                with zipfile.ZipFile(sample, "w") as archive:
                    archive.writestr(prefix + atlas.MANIFEST.name, atlas.MANIFEST.read_bytes())
                    for c in atlas.BUILTINS:
                        archive.writestr(prefix + f"realistic/{c}.webp", atlas.image_path(c, "realistic").read_bytes())
                    # These separately licensed images are used by the Hall UI, not country panoramas.
                    archive.writestr(prefix + "flag_backdrops/fr.png", b"ordinary icon")
                    archive.writestr(prefix + "landmark-motion.json", b"{}")
                    if optional:
                        archive.writestr(*optional)
                if optional:
                    with self.assertRaises(ValueError):
                        guard.bundle(sample)
                else:
                    guard.bundle(sample)

    def test_wrapper_is_compared_to_the_complete_checked_payload(self):
        with tempfile.TemporaryDirectory() as work:
            msi, exe = Path(work, "payload.msi"), Path(work, "setup.exe")
            payload = bytes.fromhex("d0cf11e0a1b11ae1") + bytes(40000) + b"END"
            msi.write_bytes(payload)
            exe.write_bytes(b"MZfixture" + payload + b"outer trailer")
            guard.wrapped(msi, exe)
            exe.write_bytes(b"MZfixture" + payload[:-1] + b"X" + b"outer trailer")
            with self.assertRaises(ValueError):
                guard.wrapped(msi, exe)
            exe.write_bytes(b"MZno MSI here")
            with self.assertRaises(ValueError):
                guard.wrapped(msi, exe)


if __name__ == "__main__":
    unittest.main()

