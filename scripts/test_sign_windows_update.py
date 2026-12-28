import contextlib
import hashlib
import io
from pathlib import Path
import tempfile
import unittest
from unittest import mock
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey
import sign_windows_update as signer

class DetachedSignatureTests(unittest.TestCase):
    def test_exact_name_size_digest_and_signature(self):
        with tempfile.TemporaryDirectory() as work:
            folder = Path(work)
            key = Ed25519PrivateKey.generate()  # isolated test key, never the owner's key
            pin = folder / "test-pin.hex"
            pin.write_text(signer.public_bytes(key).hex(), encoding="ascii")
            standard = folder / "LunarisClient-1.2.1-windows-x64.exe"
            lite = folder / "LunarisClient-1.2.1-lite-windows-x64.exe"
            standard.write_bytes(b"fixture")
            self.assertEqual(signer.message(standard),
                b"LunarisUpdater/1\0" + standard.name.encode("ascii") + b"\0" +
                (7).to_bytes(8, "little") + hashlib.sha256(b"fixture").digest())
            with mock.patch.object(signer, "PIN", pin), mock.patch.object(signer, "private_key", return_value=key), contextlib.redirect_stdout(io.StringIO()):
                signer.sign(standard, verify_only=False)
                signature = standard.with_name(standard.name + ".sig").read_bytes()
                self.assertEqual(len(signature), 64)
                signer.sign(standard, verify_only=True)
                standard.write_bytes(b"tamper!")
                with self.assertRaises(Exception):
                    signer.sign(standard, verify_only=True)
                lite.write_bytes(b"fixture")
                sidecar = lite.with_name(lite.name + ".sig")
                sidecar.write_bytes(signature)
                with self.assertRaises(Exception):
                    signer.sign(lite, verify_only=True)
                sidecar.unlink()
                with self.assertRaises(Exception):
                    signer.sign(lite, verify_only=True)
                signer.sign(lite, verify_only=False)
                signer.sign(lite, verify_only=True)
                self.assertNotEqual(signature, sidecar.read_bytes())
                wrong = folder / "setup.exe"
                wrong.write_bytes(b"fixture")
                with self.assertRaises(RuntimeError):
                    signer.sign(wrong, verify_only=False)

if __name__ == "__main__":
    unittest.main()
