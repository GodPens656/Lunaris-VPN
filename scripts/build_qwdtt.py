"""Build the pinned qWDTT carrier for Lunaris's Windows and Android clients."""
import argparse
import hashlib
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
from urllib.request import Request, urlopen
import zipfile

ROOT = Path(__file__).resolve().parents[1]
REVISION = "1b4277fda92a8364f17315f6651dd28392a90cfc"
ARCHIVE_SHA256 = "5af8e54438283854768f6a4ddac3637035e74154878902b15a6ee0f5f66ba477"
SOURCE = f"https://codeload.github.com/ttrroyy/Rawline/zip/{REVISION}"
ANDROID = ROOT / "app/plugins/lunaris-native/android/src/main"


def checked_archive(cache):
    archive = cache / f"rawline-{REVISION}.zip"
    if not archive.is_file():
        with tempfile.NamedTemporaryFile(dir=cache, delete=False) as temporary:
            downloaded = Path(temporary.name)
            try:
                request = Request(SOURCE, headers={"User-Agent": "Lunaris qWDTT build"})
                with urlopen(request, timeout=90) as response:
                    shutil.copyfileobj(response, temporary)
                temporary.close()
                verify(downloaded)
                downloaded.replace(archive)
            finally:
                temporary.close()
                downloaded.unlink(missing_ok=True)
    verify(archive)
    return archive


def verify(path):
    with path.open("rb") as stream:
        if hashlib.file_digest(stream, "sha256").hexdigest() != ARCHIVE_SHA256:
            raise SystemExit(f"qWDTT source archive checksum mismatch: {path}")


def prepare_android_source(package):
    # The desktop snapshot dispatches MRTT from main.go, but its implementation
    # is excluded on Android. Lunaris invokes only the qWDTT configuration mode.
    main = package / "main.go"
    code = main.read_text(encoding="utf-8")
    start = code.index('\tif len(os.Args) == 2 && (os.Args[1] == "-mrtt-share-decode"')
    end = code.index('\tif len(os.Args) == 3 && os.Args[1] == "-csqtt-config"', start)
    main.write_text(code[:start] + code[end:], encoding="utf-8", newline="\n")
    (package / "mrtt_bridge.go").unlink()
    (package / "lunaris_network_android.go").write_text(
        """package main

/*
#cgo LDFLAGS: -landroid
#include <android/multinetwork.h>
*/
import "C"

import (
    "log"
    "os"
    "strconv"
)

// A separately exec'd carrier does not share the VPN service's network binding.
func init() {
    if value := os.Getenv("LUNARIS_QWDTT_NETWORK"); value != "" {
        handle, err := strconv.ParseUint(value, 10, 64)
        if err != nil || handle == 0 || C.android_setprocnetwork(C.net_handle_t(handle)) != 0 {
            log.Fatal("[qWDTT] Cannot bind carrier to the physical network")
        }
    }
}
""",
        encoding="utf-8", newline="\n",
    )


def build(target, ndk):
    cache = ROOT / "build/qwdtt"
    cache.mkdir(parents=True, exist_ok=True)
    archive = checked_archive(cache)
    env = dict(os.environ, GOOS=target, GOARCH="amd64", CGO_ENABLED="0", GOTOOLCHAIN="local")
    flags = ["-ldflags=-s -w"]
    binary = ROOT / "assets/core/qwdtt.exe"
    license_path = ROOT / "assets/licenses/qwdtt-LICENSE"
    if target == "android":
        if ndk is None:
            raise SystemExit("Pass the Android NDK path with --ndk")
        clang_name = "clang.exe" if os.name == "nt" else "clang"
        compilers = list(ndk.glob(f"toolchains/llvm/prebuilt/*/bin/{clang_name}"))
        if len(compilers) != 1:
            raise SystemExit(f"Expected one Clang installation under the Android NDK: {ndk}")
        env.update(GOARCH="arm64", CGO_ENABLED="1", CC=f'"{compilers[0]}" --target=aarch64-linux-android26')
        # qWDTT's upstream Android build uses this for anet's net.zoneCache link.
        flags = ["-buildmode=pie", "-ldflags=-s -w -checklinkname=0 -extldflags=-Wl,-z,max-page-size=16384"]
        binary = ANDROID / "jniLibs/arm64-v8a/libqwdtt.so"
        license_path = ANDROID / "assets/licenses/qwdtt-LICENSE"

    with tempfile.TemporaryDirectory(prefix="lunaris-qwdtt-") as working:
        work = Path(working)
        prefix = f"Rawline-{REVISION}/qwdtt/"
        with zipfile.ZipFile(archive) as source:
            source.extractall(work, [name for name in source.namelist() if name.startswith(prefix)])
        package = work / prefix
        if target == "android":
            prepare_android_source(package)
        output = work / binary.name
        subprocess.run(["go", "build", "-trimpath", "-buildvcs=false", "-mod=readonly", *flags,
                        "-o", output, "."], cwd=package, env=env, check=True)
        binary.parent.mkdir(parents=True, exist_ok=True)
        license_path.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(package / "LICENSE", license_path)
        shutil.copyfile(output, binary)
    print(f"Built qWDTT {REVISION[:12]} for {target}: {binary}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("target", choices=["windows", "android"])
    parser.add_argument("--ndk", type=lambda path: Path(path).resolve())
    args = parser.parse_args()
    build(args.target, args.ndk)
