"""Release-owner signer for Lunaris Windows installers (not Authenticode).

The 64-byte .exe.sig is Ed25519 over:
    b"LunarisUpdater/1\0" + canonical asset filename (ASCII) + b"\0"
    + exact file length as uint64 little-endian + SHA256(file)
Private material is protected with Windows DPAPI for the current Windows user
and stored outside the repository. Never distribute or commit the private key.
"""
import argparse
import ctypes
from ctypes import wintypes
import hashlib
import os
from pathlib import Path
import re
import sys
import tempfile

from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey, Ed25519PublicKey

ROOT = Path(__file__).resolve().parents[1]
PIN = ROOT / "app" / "backend" / "src" / "update_signing_public.hex"
NAME = re.compile(r"LunarisClient-(?:0|[1-9][0-9]*)\.(?:0|[1-9][0-9]*)\.(?:0|[1-9][0-9]*)(?:-lite)?-windows-x64\.exe\Z")
DOMAIN = b"LunarisUpdater/1\0"
MAX_BYTES = 1024**3

class Blob(ctypes.Structure):
    _fields_ = [("cbData", wintypes.DWORD), ("pbData", ctypes.POINTER(ctypes.c_ubyte))]

def protect(data, decrypt=False):
    if os.name != "nt":
        raise RuntimeError("The private signing key can only be used by its Windows owner.")
    buf = (ctypes.c_ubyte * len(data)).from_buffer_copy(data)
    blob = Blob(len(data), ctypes.cast(buf, ctypes.POINTER(ctypes.c_ubyte)))
    result = Blob()
    crypt = ctypes.WinDLL("crypt32", use_last_error=True)
    free = ctypes.WinDLL("kernel32", use_last_error=True).LocalFree
    free.argtypes = [ctypes.c_void_p]
    free.restype = ctypes.c_void_p
    # CRYPTPROTECT_UI_FORBIDDEN: no password prompt or machine-wide protection.
    fn = crypt.CryptUnprotectData if decrypt else crypt.CryptProtectData
    fn.argtypes = [ctypes.POINTER(Blob), ctypes.c_void_p, ctypes.c_void_p,
                   ctypes.c_void_p, ctypes.c_void_p, wintypes.DWORD, ctypes.POINTER(Blob)]
    fn.restype = wintypes.BOOL
    if not fn(ctypes.byref(blob), None, None, None, None, 1, ctypes.byref(result)):
        raise RuntimeError("Windows could not unlock the release-owner signing key.")
    try:
        return ctypes.string_at(result.pbData, result.cbData)
    finally:
        if result.pbData:
            ctypes.memset(result.pbData, 0, result.cbData)
            free(result.pbData)

def key_path():
    root = Path(os.environ["LOCALAPPDATA"])
    if not root.is_absolute():
        raise RuntimeError("A local Windows user profile is required.")
    return root / "LunarisBuildSigning" / "update-ed25519-v1.dpapi"

def private_key():
    path = key_path()
    if not path.is_file():
        raise RuntimeError("The release-owner signing key is missing. Restore your original DPAPI key.")
    secret = protect(path.read_bytes(), decrypt=True)
    return Ed25519PrivateKey.from_private_bytes(secret)

def public_bytes(key):
    return key.public_key().public_bytes(serialization.Encoding.Raw, serialization.PublicFormat.Raw)

def verify_pin(key):
    if len(key) != 32:
        raise RuntimeError("Invalid pinned public key.")
    value = PIN.read_text(encoding="ascii").strip()
    if value != key.hex():
        raise RuntimeError("Private signing key does not match the pinned public key.")

def init():
    # Key creation is deliberately explicit, never a build-time fallback.
    path = key_path()
    if path.exists():
        public = public_bytes(private_key())
        # Recover an interrupted first initialization only with the exact existing key.
        if not PIN.exists():
            with PIN.open("x", encoding="ascii", newline="\n") as f:
                f.write(public.hex() + "\n")
        verify_pin(public)
        print("Existing Lunaris update signing key matches the public pin.")
        return
    if PIN.exists():
        raise RuntimeError("A public key is already pinned. Restore its private key; refusing key replacement.")
    path.parent.mkdir(parents=True, exist_ok=True)
    key = Ed25519PrivateKey.generate()
    raw = key.private_bytes(serialization.Encoding.Raw, serialization.PrivateFormat.Raw,
                            serialization.NoEncryption())
    protected = protect(raw)
    with path.open("xb") as f:
        f.write(protected)
        f.flush()
        os.fsync(f.fileno())
    # If writing the pin fails, the key remains safe. Never create a replacement.
    with PIN.open("x", encoding="ascii", newline="\n") as f:
        f.write(public_bytes(key).hex() + "\n")
    print("Initialized Lunaris update signing key; public pin saved.")

def message(exe):
    if not NAME.fullmatch(exe.name):
        raise RuntimeError("Expected the final canonical Lunaris Windows EXE filename.")
    size = exe.stat().st_size
    if not 0 < size <= MAX_BYTES:
        raise RuntimeError("Invalid Windows installer size.")
    h = hashlib.sha256()
    actual_size = 0
    with exe.open("rb") as f:
        for chunk in iter(lambda: f.read(1024 * 1024), b""):
            actual_size += len(chunk)
            if actual_size > MAX_BYTES:
                raise RuntimeError("Windows installer is too large.")
            h.update(chunk)
    if actual_size != size:
        raise RuntimeError("Installer changed while being read.")
    return DOMAIN + exe.name.encode("ascii") + b"\0" + size.to_bytes(8, "little") + h.digest()

def sign(exe, verify_only):
    msg = message(exe)
    sig_path = exe.with_name(exe.name + ".sig")
    pin = Ed25519PublicKey.from_public_bytes(bytes.fromhex(PIN.read_text(encoding="ascii").strip()))
    if verify_only:
        pin.verify(sig_path.read_bytes(), msg)
    else:
        key = private_key()
        verify_pin(public_bytes(key))
        signature = key.sign(msg)
        pin.verify(signature, msg)
        # A detached sidecar is replaced atomically only after self-verification.
        with tempfile.NamedTemporaryFile(dir=exe.parent, prefix=".lunaris-sig-", delete=False) as f:
            tmp = Path(f.name)
            f.write(signature)
            f.flush()
            os.fsync(f.fileno())
        try:
            os.replace(tmp, sig_path)
        finally:
            tmp.unlink(missing_ok=True)
        pin.verify(sig_path.read_bytes(), message(exe))
    print("Verified detached Lunaris signature:", sig_path.name)

def main():
    parser = argparse.ArgumentParser(description=__doc__)
    modes = parser.add_mutually_exclusive_group(required=True)
    modes.add_argument("--init", action="store_true")
    modes.add_argument("--exe", type=Path)
    parser.add_argument("--verify", action="store_true")
    args = parser.parse_args()
    try:
        if args.init:
            if args.verify:
                parser.error("--verify requires --exe")
            init()
        else:
            sign(args.exe, args.verify)
    except Exception as error:
        # Keep key paths, private bytes and detailed provider exceptions out of build output.
        if isinstance(error, RuntimeError):
            print("Lunaris signing:", str(error), file=sys.stderr)
        else:
            print("Lunaris signing failed; check the installer, signature and release-owner key.", file=sys.stderr)
        return 1
    return 0

if __name__ == "__main__":
    sys.exit(main())
