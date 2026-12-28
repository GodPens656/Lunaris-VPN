"""Offline regressions for optional Concord payload isolation; fixtures never run an installer."""
from pathlib import Path
import os
import shutil
import subprocess
import tempfile
import unittest
import zipfile

import build_atlas_packs as atlas
from optional_core_packaging import assert_not_payload, check_inputs
from verify_release_atlas import bundle


class OptionalPackagingTest(unittest.TestCase):
    def test_exact_assets_only(self):
        for name in ('assets/core/Concord.exe', 'some\\libCore_JNI.so', 'libconcord.so',
                     'concord-v0.1.1.3-x86_64-pc-windows-msvc.exe', 'libconcord_tsnet.so',
                     'concord-v0.1.1.3-x86_64-pc-windows-msvc.zip', 'FlClash-0.9.7-android-arm64.apk.part'):
            with self.subTest(name=name), self.assertRaisesRegex(ValueError, 'Optional Concord'):
                assert_not_payload(name)
        for name in ('liblunaris_mihomo.so', 'FlClashCore.exe', 'Concord-LICENSE.txt',
                     'dev/sever/ConcordScreen.class', 'concord-pins.json', 'liblunaris_concord_loader.so'):
            assert_not_payload(name)

    def test_contaminated_source_or_staged_native_inputs_fail_without_removal(self):
        for target, staged, relative in (
                ('apk', False, 'app/plugins/lunaris-native/android/src/main/jniLibs/arm64-v8a/libconcord.so'),
                ('apk', True, 'app/compose/androidApp/build/rust-jni/x86_64/libcore_jni.so'),
                ('windows', False, 'assets/core/concord.exe'),
                ('windows', True, 'app/compose/ui/build/installer-resources/common/assets/core/CONCORD.EXE')):
            with self.subTest(relative=relative), tempfile.TemporaryDirectory() as scratch:
                root = Path(scratch)
                cached = root / 'not-a-shipping-resource/user-cache/concord.exe'
                cached.parent.mkdir(parents=True); cached.write_bytes(b'keep')
                check_inputs(root, target, staged=staged)
                extra = root / relative
                extra.parent.mkdir(parents=True); extra.write_bytes(b'bad')
                with self.assertRaisesRegex(ValueError, 'Optional Concord'):
                    check_inputs(root, target, staged=staged)
                self.assertEqual(extra.read_bytes(), b'bad')
                self.assertEqual(cached.read_bytes(), b'keep')

    def test_actual_bundle_entrypoint_rejects_apk_and_desktop_jar(self):
        for ext, hidden in [('apk', 'lib/arm64-v8a/libconcord.so'), ('jar', 'files/concord.exe')]:
            with self.subTest(ext=ext), tempfile.TemporaryDirectory() as scratch:
                f = Path(scratch, f'app.{ext}')
                with zipfile.ZipFile(f, 'w') as z:
                    z.writestr('files/' + atlas.MANIFEST.name, atlas.MANIFEST.read_bytes())
                    for c in atlas.BUILTINS:
                        z.writestr(f'files/realistic/{c}.webp', atlas.image_path(c, 'realistic').read_bytes())
                    z.writestr('assets/concord-pins.json', '{}')
                bundle(f)
                with zipfile.ZipFile(f, 'a') as z:
                    z.writestr(hidden, b'not executable')
                with self.assertRaisesRegex(ValueError, 'Optional Concord must not be bundled'):
                    bundle(f)

    @unittest.skipUnless(os.name == 'nt' and shutil.which('powershell'), 'Windows MSI database fixture')
    def test_actual_msi_file_table_entrypoint_rejects_optional_image(self):
        # Minimal synthetic MSI containing *only* three metadata tables, no code, CA, or cabinet.
        fixture = r'''
$ErrorActionPreference='Stop'; $i = New-Object -ComObject WindowsInstaller.Installer
$db=$i.OpenDatabase($env:FIXTURE,3)
foreach($s in @(
'CREATE TABLE `Directory` (`Directory` CHAR(72) NOT NULL, `Directory_Parent` CHAR(72), `DefaultDir` CHAR(255) NOT NULL PRIMARY KEY `Directory`)',
'CREATE TABLE `Component` (`Component` CHAR(72) NOT NULL, `Directory_` CHAR(72) NOT NULL PRIMARY KEY `Component`)',
'CREATE TABLE `File` (`File` CHAR(72) NOT NULL, `FileName` CHAR(255) NOT NULL, `FileSize` LONG NOT NULL, `Component_` CHAR(72) NOT NULL, `Sequence` SHORT NOT NULL PRIMARY KEY `File`)',
"INSERT INTO ``Directory`` (``Directory``,``DefaultDir``) VALUES ('Root','SourceDir')",
"INSERT INTO ``Component`` (``Component``,``Directory_``) VALUES ('Main','Root')",
"INSERT INTO ``File`` (``File``,``FileName``,``FileSize``,``Component_``,``Sequence``) VALUES ('x','DOWNLO~1.EXE|concord-v0.1.1.3-x86_64-pc-windows-msvc.exe',1,'Main',1)"
)){$v=$db.OpenView($s); $v.Execute(); $v.Close()}; $db.Commit()
'''
        with tempfile.TemporaryDirectory() as scratch:
            f = Path(scratch, 'optional.msi')
            ps = [shutil.which('powershell'), '-NoProfile', '-NonInteractive']
            subprocess.run([*ps, '-Command',fixture], env={**os.environ, 'FIXTURE':str(f)}, check=True,
                           capture_output=True, timeout=30)
            before = f.read_bytes()
            result = subprocess.run([*ps, '-ExecutionPolicy','Bypass','-File',str(Path(__file__).with_name('verify_windows_atlas_msi.ps1')),'-Msi',str(f)],
                                    capture_output=True, timeout=30)
            self.assertNotEqual(result.returncode, 0)
            self.assertIn(b'Optional Concord must not be bundled', result.stdout + result.stderr)
            self.assertEqual(f.read_bytes(), before)


if __name__ == '__main__':
    unittest.main()
