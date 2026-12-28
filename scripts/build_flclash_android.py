"""Build the Windows IPC and Android JNI adapters with the same pinned Mihomo."""
import argparse
import io
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import zipfile

ROOT = Path(__file__).resolve().parents[1]
ANDROID = ROOT / "app/plugins/lunaris-native/android"
CACHE = ROOT / "build/flclash-sources.git"
# v0.9.5 is the final Go adapter. FlClash 0.9.6 switched to Concord.
FLCLASH = "deba70d80d2af509171f9c6465de9d14719f0399"
FORK = "fea29264f541cba170bb8b7dda84697aa1dbcc3b"
BASE = "0455d0d28c4526937380505153e65a843d8612e8"  # upstream v1.19.34
UPSTREAM = "d3dadabf36a8bc9b957f3b023e2b41d47cc17cd0"  # v1.19.36
MERGED_TREE = "f13590b4a84598f84f7f9d24fff433ec5246f569"


def git(*args):
    return subprocess.check_output(["git", "-C", CACHE, *args])


def sources(core):
    if not (CACHE / "HEAD").exists():
        subprocess.run(["git", "init", "--bare", CACHE], check=True)
    for project, commit in [
        ("concord-net/FlClash", FLCLASH),
        ("chen08209/Clash.Meta", FORK),
        ("MetaCubeX/mihomo", BASE),
        ("MetaCubeX/mihomo", UPSTREAM),
    ]:
        if git("for-each-ref", "--format=%(objectname)", f"refs/pins/{commit}").strip() != commit.encode():
            git("fetch", "--no-tags", "--depth=1", f"https://github.com/{project}.git",
                f"{commit}:refs/pins/{commit}")

    # Keep FlClash's platform hooks, including VpnService.protect, on the new
    # upstream sources. Refuse conflicts or any change to the reviewed tree.
    tree = git("merge-tree", "--write-tree", f"--merge-base={BASE}", FORK, UPSTREAM)
    if tree.decode().strip() != MERGED_TREE:
        raise SystemExit("Unexpected FlClash/Mihomo source tree")
    for revision, destination in [(f"{FLCLASH}:core", core), (MERGED_TREE, core / "Clash.Meta")]:
        with zipfile.ZipFile(io.BytesIO(git("archive", "--format=zip", revision))) as archive:
            archive.extractall(destination)
    # Use both pinned go.mod and go.sum files without modifying either checkout.
    (core / "go.work").write_text("go 1.27.0\nuse (\n .\n ./Clash.Meta\n)\n", encoding="ascii")


def build(ndk=None):
    if __package__:
        from .fetch_core import MIHOMO_VERSION
    else:
        from fetch_core import MIHOMO_VERSION

    env = dict(os.environ, GOOS="windows", GOARCH="amd64", CGO_ENABLED="0")
    package = ROOT / "assets/core/FlClashCore.exe"
    command = "./cmd/core"
    flags = []
    if ndk is not None:
        clang = "clang.exe" if os.name == "nt" else "clang"
        compilers = list(ndk.glob(f"toolchains/llvm/prebuilt/*/bin/{clang}"))
        if len(compilers) != 1:
            raise SystemExit(f"Expected one Clang installation under the Android NDK: {ndk}")
        env.update(GOOS="android", GOARCH="arm64", CGO_ENABLED="1",
                   CC=f'"{compilers[0]}" --target=aarch64-linux-android26')
        package = ANDROID / "src/main/jniLibs/arm64-v8a/liblunaris_mihomo.so"
        command = "./cmd/lunaris-android"
        flags.append("-buildmode=c-shared")

    with tempfile.TemporaryDirectory(prefix="lunaris-flclash-") as directory:
        core = Path(directory)
        sources(core)
        if ndk is not None:
            shutil.copytree(ANDROID / "src/main/go/flclash", core / command)
        env["GOWORK"] = str(core / "go.work")
        result = core / package.name
        subprocess.run([
            "go", "build", "-mod=readonly", "-trimpath", "-buildvcs=false", *flags,
            "-tags=with_gvisor", f"-ldflags=-s -w -X github.com/metacubex/mihomo/constant.Version={MIHOMO_VERSION}",
            "-o", result, command,
        ], cwd=core, env=env, check=True)
        package.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(result, package)
    print(f"Built FlClash with Mihomo {MIHOMO_VERSION}: {package}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--ndk", type=Path, required=True)
    build(parser.parse_args().ndk.resolve())
