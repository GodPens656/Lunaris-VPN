"""Offline receipt tests. Optional integration fixtures are read-only; outputs live in temp."""
import contextlib
import copy
import hashlib
import io
import json
import lzma
import os
from pathlib import Path
import tempfile
import unittest

import verify_release_atlas as guard


def digest(b):
    return hashlib.sha256(b).hexdigest()


class ReceiptTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory(prefix="lunaris-receipt-test-")
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.msi, self.exe, self.note, self.out = (self.root / p for p in ("input.msi", "input.exe", "r.json", "output.msi"))
        self.content = guard._CFB + bytes(range(251)) * 8400
        self.prefix = b"MZfixture-header"
        self.outer = self.prefix + self.content + b"test-wrapper-trailer"
        self.msi.write_bytes(self.content)
        self.exe.write_bytes(self.outer)

    def wrap(self):
        with contextlib.redirect_stdout(io.StringIO()):
            guard.wrapped(self.msi, self.exe, self.note)
        return json.loads(self.note.read_bytes())

    def assert_no_scratch(self):
        self.assertEqual(list(self.root.glob(".lunaris-atlas-check-*")), [])

    def test_round_trip_across_multiple_chunks_and_schema(self):
        m = self.wrap()
        self.assertEqual(m, {"schema": 1, "exe": {"bytes": len(self.outer), "sha256": digest(self.outer)},
                             "msi": {"offset": len(self.prefix), "bytes": len(self.content), "sha256": digest(self.content)}})
        self.assertLess(self.note.stat().st_size, 400)
        with contextlib.redirect_stdout(io.StringIO()):
            guard.extract_receipt(self.exe, self.note, self.out)
        self.assertEqual(self.out.read_bytes(), self.content)
        self.assert_no_scratch()

    def test_no_receipt_for_changed_body_duplicate_or_truncated_payload(self):
        for bad in (self.prefix + self.content[:-1] + b"X", self.outer + self.content, self.outer[:40000]):
            with self.subTest(length=len(bad)):
                self.exe.write_bytes(bad)
                with self.assertRaises(ValueError):
                    self.wrap()
                self.assertFalse(self.note.exists())
                self.assert_no_scratch()

    def test_inno_lzma2_round_trip_and_bad_streams(self):
        def pack(data):
            return guard._INNO + lzma.compress(data, format=lzma.FORMAT_RAW,
                filters=[{"id": lzma.FILTER_LZMA2, "dict_size": 1 << 20}])

        stream = pack(self.content)
        self.exe.write_bytes(self.prefix + stream + b"trailer")
        record = self.wrap()
        self.assertEqual(record["schema"], 2)
        self.assertLess(record["exe"]["bytes"], record["msi"]["bytes"])
        guard.extract_receipt(self.exe, self.note, self.out)
        self.assertEqual(self.content, self.out.read_bytes())
        self.note.unlink()
        for bad in (stream[:-1], stream + stream, pack(self.content + b"!"),
                    pack(self.content[:-1]), pack(self.content[:-1] + b"!")):
            self.exe.write_bytes(self.prefix + bad)
            with self.assertRaises(ValueError):
                self.wrap()
            self.assertFalse(self.note.exists())

    def test_refuses_existing_receipt_or_output_even_when_empty(self):
        self.note.write_bytes(b"untouched")
        with self.assertRaises(FileExistsError):
            self.wrap()
        self.assertEqual(self.note.read_bytes(), b"untouched")
        self.note.unlink()
        self.wrap()
        self.out.touch()
        with self.assertRaises(FileExistsError):
            guard.extract_receipt(self.exe, self.note, self.out)
        self.assertEqual(self.out.read_bytes(), b"")
        self.assert_no_scratch()

    def test_rejects_bad_schema_types_fields_bounds_or_hash_encoding(self):
        valid = self.wrap()
        def variant(section, field, value):
            data = copy.deepcopy(valid)
            (data if section is None else data[section])[field] = value
            return json.dumps(data)
        invalid = [variant(None,"schema",True), variant(None,"schema",2), variant(None,"unknown",1),
                   variant("exe","bytes","1"), variant("exe","sha256","A"*64), variant("msi","bytes",False),
                   variant("msi","offset",True), variant("msi","offset",-1), variant("msi","offset",len(self.outer)),
                   variant("msi","bytes",2**63), variant("msi","bytes",7), variant("msi","offset",None),
                   variant("msi","path","not-a-destination"), "[]", " "*4097, "["*1800 + "]"*1800,
                   self.note.read_text().replace('"schema":1', '"schema":99,"schema":1')]
        for datum in invalid:
            with self.subTest(data=datum[:60]):
                self.note.write_text(datum, encoding="utf-8")
                with self.assertRaises(ValueError):
                    guard.extract_receipt(self.exe, self.note, self.out)
                self.assertFalse(self.out.exists()); self.assert_no_scratch()

    def test_valid_shaped_but_wrong_exe_msi_or_header_no_file_left(self):
        valid = self.wrap()
        mutations = []
        changed = self.outer[:-1] + b"!"
        mutations.append((changed, valid))  # valid embedded MSI, bad full EXE
        changed = bytearray(self.outer); changed[len(self.prefix)+70000] ^= 1
        rec = copy.deepcopy(valid); rec["exe"]["sha256"] = digest(changed)
        mutations.append((bytes(changed), rec))  # valid EXE hash, bad MSI hash
        changed[len(self.prefix)] ^= 1
        rec = copy.deepcopy(valid); rec["exe"]["sha256"] = digest(changed)
        rec["msi"]["sha256"] = digest(changed[len(self.prefix):len(self.prefix)+len(self.content)])
        mutations.append((bytes(changed),rec))  # both hashes valid, wrong compound-file header
        for data, record in mutations:
            self.note.write_text(json.dumps(record), encoding="utf-8"); self.exe.write_bytes(data)
            with self.assertRaises(ValueError):
                guard.extract_receipt(self.exe, self.note, self.out)
            self.assertFalse(self.out.exists()); self.assert_no_scratch()

    def test_racing_writer_and_interrupted_copy_never_replace_destination(self):
        def race(out):
            out.write(b"our staged content"); self.out.write_bytes(b"other writer")
        with self.assertRaises(FileExistsError):
            guard._write_new(self.out, race)
        self.assertEqual(self.out.read_bytes(), b"other writer"); self.assert_no_scratch()
        self.out.unlink()
        def fail(out):
            out.write(b"partial"); raise OSError("fixture disk error")
        with self.assertRaises(OSError):
            guard._write_new(self.out, fail)
        self.assertFalse(self.out.exists()); self.assert_no_scratch()


@unittest.skipUnless(os.getenv("LUNARIS_TEST_WRAPPED_EXE") and os.getenv("LUNARIS_TEST_WRAPPED_MSI"),
                     "set verified local EXE/MSI fixture paths to opt in")
class RealReceiptTest(unittest.TestCase):
    def test_actual_wrapper_and_checked_payload(self):
        exe=Path(os.environ["LUNARIS_TEST_WRAPPED_EXE"]); msi=Path(os.environ["LUNARIS_TEST_WRAPPED_MSI"])
        with tempfile.TemporaryDirectory(prefix="lunaris-offline-wrapper-") as tmp:
            receipt=Path(tmp, "receipt.json"); out=Path(tmp, "output.msi")
            guard.wrapped(msi, exe, receipt); guard.extract_receipt(exe, receipt, out)
            self.assertEqual(out.stat().st_size, msi.stat().st_size)
            with out.open("rb") as a, msi.open("rb") as b:
                while chunk := a.read(1024*1024): self.assertEqual(chunk, b.read(len(chunk)))
                self.assertFalse(b.read(1))


if __name__ == "__main__":
    unittest.main()
