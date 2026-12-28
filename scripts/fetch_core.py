"""Download verified releases or build the pinned FlClash adapter with Go."""
import argparse
import hashlib
import gzip
import json
from pathlib import Path
import re
import shlex
import shutil
import tempfile
import urllib.request
import zipfile

ROOT = Path(__file__).resolve().parents[1]
SING_BOX_VERSION = "1.14.11"
LIBBOX_VERSION = "1.14.10"
SING_BOX_WINDOWS = f"sing-box-{SING_BOX_VERSION}-windows-amd64"
ASSETS = {
    "windows": {
        "url": f"https://github.com/SagerNet/sing-box/releases/download/v{SING_BOX_VERSION}/{SING_BOX_WINDOWS}.zip",
        "sha256": "8cccfc8e6c8f1fe5c52095f62140b86c0b507a94b94010db4281b7dec7c27405",
    },
    "android": {
        "url": f"https://github.com/singbox-android/libbox/releases/download/{LIBBOX_VERSION}/libbox.aar",
        "sha256": "31151e3600f6a5844d50cde7b8e5c0b45a45aa0cb4592532898f23f76b0b2326",
    },
}
WINDOWS_FILES = {
    "sing-box.exe": "221a7ecb4e3caa723f77976ed4e085d625f54d776d1425492aeef4a90cb814d6",
    "libcronet.dll": "605af9efeb8daeab3926f6c3f34e0f075edf31645e2952be2e2a5dca13a97fc2",
}
XRAY_VERSION = "26.12.22"
MIHOMO_VERSION = "1.19.36"
ZAPRET_VERSION = "2.0.0"
ZAPRET_RELEASE = f"https://github.com/Flowseal/zapret-discord-youtube/releases/download/{ZAPRET_VERSION}"
ZAPRET_ARCHIVE = f"zapret-discord-youtube-{ZAPRET_VERSION}"
ZAPRET_SHA256 = "d684dd566ff286a4c4fc5615e06455058859f01e98142e2853468a9509ac3d70"
ZAPRET_LICENSES = {
    "Flowseal-LICENSE": (
        f"https://raw.githubusercontent.com/Flowseal/zapret-discord-youtube/{ZAPRET_VERSION}/LICENSE.txt",
        "fe3983a1e91206ad1a530bcfae01fad207020cb61882edd62c1e3cb5f8d5d430",
    ),
    "zapret2-LICENSE": (
        "https://raw.githubusercontent.com/bol-van/zapret2/038c97e5819df10f8e8c22a2f1fffe57f2f7379b/docs/LICENSE.txt",
        "d089978dd77d53cb6aa5dff51cfdbff617e52dd44af1ac44a6df02c6644f17d5",
    ),
    "WinDivert-LICENSE": (
        "https://raw.githubusercontent.com/basil00/WinDivert/v2.2.2/LICENSE",
        "14a0cb5214d536e4fdae6aa3f5696f981eeda106cd026e9794bba489ee79d628",
    ),
}
WINTUN_SHA256 = "e5da8447dc2c320edc0fc52fa01885c103de8c118481f683643cacc3220dafce"
WINTUN_LICENSE_SHA256 = "183adac21e7d96c508c8fd34d394b7b6708bc81564ad1bad61ab66143a008cd2"
MIHOMO_ASSET = {
    "url": f"https://github.com/MetaCubeX/mihomo/releases/download/v{MIHOMO_VERSION}/mihomo-windows-amd64-compatible-v{MIHOMO_VERSION}.zip",
    "sha256": "db4f54de11ebc2e8dcfeb1fe5bee722a4cdcafe66c5f79fc652a55ad98911609",
    "member": "mihomo-windows-amd64-compatible.exe",
    "binary_sha256": "b52a72e207ada0074425e75e7bdf8c0cfdf30d5db507a6d9bc52acd7efa1a74b",
    "license_sha256": "3972dc9744f6499f0f9b2dbf76696f2ae7ad8af9b23dde66d6af86c9dfb36986",
}
MIHOMO_ANDROID = [
    ("arm64-v8", "arm64-v8a", "940699606b2e00110db6190615cac44201b7bc58ad3dac9bf5e0466a112782e2", "c6ed981640f62fe43befc6c455558c1b594869ee152199764465ef9b660f0f40"),
    ("amd64", "x86_64", "1a3e608c47c40f4051d5b614c4f678ff12b4b79a00c80c2269eefcb3e75bcf10", "96f027fccdbd5e53f00b124a4f177b4547f7204cc0f8806628225aa935be83eb"),
    ("armv7", "armeabi-v7a", "ed1c3b6199142379de0826dd1b9e2c275662fe5b0769a261370bcd24ffa335a3", "91a26b797fbb54c9a9734f3e0eb3b2ff6e5f68232dcf1758753b400630a86a2b"),
]
XRAY_ASSETS = {
    "windows": [("Xray-windows-64.zip", "911102b2e68f91e38c44a54081657c25c586a1f4119a809b68e24c2e382a369d", "xray.exe", "ae822a90c80378365c4656b6606b3f226d36aa7cd4c1255c37fb8f031fcab3eb", "")],
    "android": [
        ("Xray-android-arm64-v8a.zip", "ba5dd0993cb79f43f061cdc786d1b01bd7476782696d787b4e43388daf129373", "xray", "d52e809bb9371a3a98902352c46f39f8d13fd13a1610bf583633da4cc044a523", "arm64-v8a"),
        ("Xray-android-amd64.zip", "f64de50be70dbb916ffc1f780e1e69f633026be41939856c6e06039c8bc1d9c3", "xray", "34c7aec256ba06c36b93e8fe7e251acf2da7de95ffdeb7f04bb2683bad1e6a88", "x86_64"),
    ],
}


def cached_files(target, expected):
    for name, checksum in expected.items():
        path = target / name
        if not path.is_file():
            return False
        with path.open("rb") as source:
            if hashlib.file_digest(source, "sha256").hexdigest() != checksum:
                return False
    return True


def download_verified(url, target, checksum):
    request = urllib.request.Request(url, headers={"User-Agent": "LunarisVPN-build/0.1"})
    target.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.NamedTemporaryFile(dir=target.parent, delete=False) as output:
        temporary = Path(output.name)
        try:
            with urllib.request.urlopen(request, timeout=60) as source:
                digest = hashlib.sha256()
                total = 0
                while chunk := source.read(1024 * 1024):
                    total += len(chunk)
                    if total > 200 * 1024 * 1024:
                        raise RuntimeError("Release asset exceeds the 200 MiB limit")
                    digest.update(chunk)
                    output.write(chunk)
            if digest.hexdigest() != checksum:
                raise RuntimeError(f"SHA-256 mismatch for {target.name}")
            output.close()
            temporary.replace(target)
        finally:
            output.close()
            temporary.unlink(missing_ok=True)


def install_zapret_windows():
    source = ROOT / "build/core-downloads" / f"{ZAPRET_ARCHIVE}.zip"
    if not cached_files(source.parent, {source.name: ZAPRET_SHA256}):
        download_verified(f"{ZAPRET_RELEASE}/{source.name}", source, ZAPRET_SHA256)

    destination = ROOT / "assets/core/zapret2"
    with zipfile.ZipFile(source) as archive:
        prefix = f"{ZAPRET_ARCHIVE}/"
        service = archive.read(prefix + "service.bat").decode("utf-8-sig").replace("\r\n", "\n")
        # Use the release defaults with no service installation or update scripts.
        youtube_options = re.search(r'^set "YoutubeWSOptions=(--.+)"$', service, re.M)[1]
        youtube_profile = re.search(r'^set "YoutubeWSProfile=(--.+)"$', service, re.M)[1]
        youtube_actions = re.search(r'^call :youtube_ws_mode ws-disorder "([^"]+)"$', service, re.M)[1]
        variables = {
            "%GameFilterTCP%": "12",
            "%GameFilterUDP%": "12",
            "%YoutubeWSOptions%": youtube_options.replace("..\\lua\\", "../lua/"),
            "%YoutubeWSProfile%": youtube_profile.replace("%YoutubeWSActions%", youtube_actions),
            "%BIN%": "./",
            "%LISTS%": "../lists/",
            "%LUA%": "../lua/",
        }
        strategies = []
        for member in archive.infolist():
            relative = member.filename.removeprefix(prefix)
            match = re.fullmatch(r"general \(((?:FAKE TLS AUTO |SIMPLE FAKE )?ALT)(\d*)\)\.bat", relative)
            if match:
                body = archive.read(member).decode("utf-8-sig")
                _, marker, command = body.partition('start "zapret: %~n0" /min "%BIN%winws2.exe" ')
                if not marker:
                    raise ValueError(f"winws2 arguments missing in {relative}")
                for variable, value in variables.items():
                    command = command.replace(variable, value)
                command = re.sub(r"\^[ \t]*\r?\n", " ", command)
                args = shlex.split(command)
                if not args or any(not arg.startswith("--") or "%" in arg for arg in args):
                    raise ValueError(f"Unexpected winws2 arguments in {relative}")
                family, number = match.groups()
                strategies.append((family, int(number or 1), {"name": family + number, "args": args}))
            elif re.fullmatch(r"(?:bin|lists|lua)/[a-zA-Z0-9_.-]+", relative) and not relative.endswith(".backup"):
                target = destination / relative
                target.parent.mkdir(parents=True, exist_ok=True)
                target.write_bytes(archive.read(member))

    if len(strategies) != 20:
        raise ValueError(f"Expected 20 zapret 2 ALT strategies, got {len(strategies)}")
    notices = destination / "licenses"
    for filename, (url, checksum) in ZAPRET_LICENSES.items():
        if not cached_files(notices, {filename: checksum}):
            download_verified(url, notices / filename, checksum)
    for name, defaults in {
        "ipset-exclude-user.txt": "203.0.113.113/32\n",
        "list-general-user.txt": "domain.example.abc\n",
        "list-exclude-user.txt": "domain.example.abc\n",
    }.items():
        (destination / "lists" / name).write_text(defaults, encoding="ascii")
    manifest = json.dumps([strategy for _, _, strategy in sorted(strategies)], indent=2)
    temporary = destination / "strategies.json.tmp"
    temporary.write_text(manifest + "\n", encoding="utf-8")
    temporary.replace(destination / "strategies.json")
    print(f"Installed zapret 2 ({ZAPRET_VERSION}) for Windows with {len(strategies)} ALT strategies")


def install_flclash_windows():
    if __package__:
        from .build_flclash_android import build
    else:
        from build_flclash_android import build
    build()


def sync_android_asset(relative, checksum):
    """Compose builds read the plugin directory even when Tauri staging never ran."""
    source = ROOT / "extensions/sever_vpn/src/flutter/sever_vpn/android" / relative
    target = ROOT / "app/plugins/lunaris-native/android" / relative
    if cached_files(target.parent, {target.name: checksum}):
        return
    target.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.NamedTemporaryFile(dir=target.parent, delete=False) as output:
        temporary = Path(output.name)
    try:
        shutil.copyfile(source, temporary)
        if not cached_files(target.parent, {temporary.name: checksum}):
            raise RuntimeError(f"Android SHA-256 mismatch for {relative}")
        temporary.replace(target)
    finally:
        temporary.unlink(missing_ok=True)


def install(platform: str):
    info = ASSETS[platform]
    version = SING_BOX_VERSION if platform == "windows" else LIBBOX_VERSION
    target = ROOT / "assets/core" if platform == "windows" else ROOT / "extensions/sever_vpn/src/flutter/sever_vpn/android/libs"
    target.mkdir(parents=True, exist_ok=True)
    cached = WINDOWS_FILES if platform == "windows" else {"libbox.aar": info["sha256"]}
    if cached_files(target, cached) and (ROOT / "assets/licenses/sing-box-LICENSE").is_file():
        if platform == "android":
            sync_android_asset("libs/libbox.aar", info["sha256"])
        print(f"Cached sing-box {version} for {platform}, SHA-256 verified")
        return
    path = target / ("core-download.zip" if platform == "windows" else "libbox.aar.download")
    request = urllib.request.Request(info["url"], headers={"User-Agent": "LunarisVPN-build/0.1"})
    digest = hashlib.sha256()
    with urllib.request.urlopen(request, timeout=60) as source, path.open("wb") as output:
        total = 0
        while data := source.read(1024 * 1024):
            total += len(data)
            if total > 200 * 1024 * 1024:
                raise RuntimeError("Release asset is larger than the allowed 200 MiB")
            digest.update(data)
            output.write(data)
    if digest.hexdigest() != info["sha256"]:
        path.unlink()
        raise RuntimeError("Release asset SHA-256 mismatch; nothing was installed")
    if platform == "windows":
        with zipfile.ZipFile(path) as archive:
            for name in WINDOWS_FILES:
                (target / name).write_bytes(archive.read(f"{SING_BOX_WINDOWS}/{name}"))
            notices = ROOT / "assets/licenses"
            notices.mkdir(parents=True, exist_ok=True)
            for name in archive.namelist():
                if Path(name).name in {"LICENSE", "LICENSE.txt"}:
                    (notices / "sing-box-LICENSE").write_bytes(archive.read(name))
        path.unlink()
    else:
        with zipfile.ZipFile(path) as archive:
            required = {"jni/arm64-v8a/libbox.so", "classes.jar"}
            if not required.issubset(archive.namelist()):
                raise RuntimeError("AAR does not contain the required ABI or Java API")
        path.replace(target / "libbox.aar")
        sync_android_asset("libs/libbox.aar", info["sha256"])
    print(f"Installed sing-box {version} for {platform}, SHA-256 verified")


def install_xray(platform: str):
    for name, checksum, member, binary_checksum, abi in XRAY_ASSETS[platform]:
        target = ROOT / "assets/core" if platform == "windows" else ROOT / "extensions/sever_vpn/src/flutter/sever_vpn/android/src/main/jniLibs" / abi
        target.mkdir(parents=True, exist_ok=True)
        binary = "xray.exe" if platform == "windows" else "libxray.so"
        notices = ROOT / "assets/licenses"
        files = {binary: binary_checksum}
        if platform == "windows":
            files["wintun.dll"] = WINTUN_SHA256
        if (cached_files(target, files) and (notices / "xray-LICENSE").is_file()
                and (platform != "windows" or cached_files(notices, {"wintun-LICENSE": WINTUN_LICENSE_SHA256}))):
            if platform == "android":
                sync_android_asset(f"src/main/jniLibs/{abi}/{binary}", binary_checksum)
            print(f"Cached Xray {XRAY_VERSION} for {platform} {abi}, SHA-256 verified")
            continue
        cache = ROOT / "build/core-downloads"
        path = cache / name
        if not cached_files(cache, {name: checksum}):
            url = f"https://github.com/XTLS/Xray-core/releases/download/v{XRAY_VERSION}/{name}"
            download_verified(url, path, checksum)
        with zipfile.ZipFile(path) as archive:
            data = archive.read(member)
            if hashlib.sha256(data).hexdigest() != binary_checksum:
                raise RuntimeError("Xray binary SHA-256 mismatch")
            if platform == "windows":
                wintun = archive.read("wintun.dll")
                license_data = archive.read("LICENSE-Wintun")
                if (hashlib.sha256(wintun).hexdigest() != WINTUN_SHA256
                        or hashlib.sha256(license_data).hexdigest() != WINTUN_LICENSE_SHA256):
                    raise RuntimeError("Wintun binary or license SHA-256 mismatch")
                notices.mkdir(parents=True, exist_ok=True)
                (target / "wintun.dll").write_bytes(wintun)
                (notices / "wintun-LICENSE").write_bytes(license_data)
            (target / binary).write_bytes(data)
            notices.mkdir(parents=True, exist_ok=True)
            (notices / "xray-LICENSE").write_bytes(archive.read("LICENSE"))
        if platform == "android":
            sync_android_asset(f"src/main/jniLibs/{abi}/{binary}", binary_checksum)
        print(f"Installed Xray {XRAY_VERSION} for {platform} {abi}, SHA-256 verified")


def mihomo_license() -> bytes:
    path = ROOT / "assets/licenses/mihomo-LICENSE"
    if cached_files(path.parent, {path.name: MIHOMO_ASSET["license_sha256"]}):
        return path.read_bytes()
    request = urllib.request.Request(f"https://raw.githubusercontent.com/MetaCubeX/mihomo/v{MIHOMO_VERSION}/LICENSE",
                                     headers={"User-Agent": "LunarisVPN-build/0.1"})
    with urllib.request.urlopen(request, timeout=30) as source:
        data = source.read(1024 * 1024)
    if hashlib.sha256(data).hexdigest() != MIHOMO_ASSET["license_sha256"]:
        raise RuntimeError("Mihomo license SHA-256 mismatch; nothing was installed")
    return data


def install_mihomo_android():
    notices = ROOT / "assets/licenses"
    license_data = mihomo_license()
    notices.mkdir(parents=True, exist_ok=True)
    (notices / "mihomo-LICENSE").write_bytes(license_data)
    for arch, abi, checksum, binary_checksum in MIHOMO_ANDROID:
        target = ROOT / "extensions/sever_vpn/src/flutter/sever_vpn/android/src/main/jniLibs" / abi
        target.mkdir(parents=True, exist_ok=True)
        if cached_files(target, {"libmihomo.so": binary_checksum}):
            print(f"Cached Mihomo {MIHOMO_VERSION} for android {abi}, SHA-256 verified")
            continue
        path = target / "mihomo-download.gz"
        try:
            url = f"https://github.com/MetaCubeX/mihomo/releases/download/v{MIHOMO_VERSION}/mihomo-android-{arch}-v{MIHOMO_VERSION}.gz"
            request = urllib.request.Request(url, headers={"User-Agent": "LunarisVPN-build/0.1"})
            digest = hashlib.sha256()
            with urllib.request.urlopen(request, timeout=60) as source, path.open("wb") as output:
                total = 0
                while data := source.read(1024 * 1024):
                    total += len(data)
                    if total > 200 * 1024 * 1024:
                        raise RuntimeError("Mihomo archive exceeds the 200 MiB limit")
                    digest.update(data)
                    output.write(data)
            if digest.hexdigest() != checksum:
                raise RuntimeError("Mihomo release SHA-256 mismatch; nothing was installed")
            with gzip.open(path, "rb") as source:
                binary = source.read(200 * 1024 * 1024 + 1)
            if hashlib.sha256(binary).hexdigest() != binary_checksum:
                raise RuntimeError("Mihomo binary SHA-256 mismatch; nothing was installed")
            temporary = target / "libmihomo.so.download"
            temporary.write_bytes(binary)
            temporary.replace(target / "libmihomo.so")
        finally:
            path.unlink(missing_ok=True)
        print(f"Installed Mihomo {MIHOMO_VERSION} for android {abi}, SHA-256 verified")


def install_mihomo():
    target = ROOT / "assets/core"
    notices = ROOT / "assets/licenses"
    target.mkdir(parents=True, exist_ok=True)
    notices.mkdir(parents=True, exist_ok=True)
    if cached_files(target, {"mihomo.exe": MIHOMO_ASSET["binary_sha256"]}) and cached_files(notices, {"mihomo-LICENSE": MIHOMO_ASSET["license_sha256"]}):
        print(f"Cached Mihomo {MIHOMO_VERSION} for windows, SHA-256 verified")
        return
    path = target / "mihomo-download.zip"
    try:
        request = urllib.request.Request(MIHOMO_ASSET["url"], headers={"User-Agent": "LunarisVPN-build/0.1"})
        digest = hashlib.sha256()
        with urllib.request.urlopen(request, timeout=60) as source, path.open("wb") as output:
            total = 0
            while data := source.read(1024 * 1024):
                total += len(data)
                if total > 200 * 1024 * 1024:
                    raise RuntimeError("Mihomo archive exceeds the 200 MiB limit")
                digest.update(data)
                output.write(data)
        if digest.hexdigest() != MIHOMO_ASSET["sha256"]:
            raise RuntimeError("Mihomo release SHA-256 mismatch; nothing was installed")
        with zipfile.ZipFile(path) as archive:
            binary = archive.read(MIHOMO_ASSET["member"])
        if hashlib.sha256(binary).hexdigest() != MIHOMO_ASSET["binary_sha256"]:
            raise RuntimeError("Mihomo binary SHA-256 mismatch; nothing was installed")
        license_data = mihomo_license()
        (notices / "mihomo-LICENSE").write_bytes(license_data)
        temporary = target / "mihomo.exe.download"
        temporary.write_bytes(binary)
        temporary.replace(target / "mihomo.exe")
    finally:
        path.unlink(missing_ok=True)
    print(f"Installed Mihomo {MIHOMO_VERSION} for windows, SHA-256 verified")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("platform", choices=list(ASSETS))
    parser.add_argument("--core", choices=["all", "sing-box", "xray", "mihomo", "flclash", "zapret2"], default="all")
    args = parser.parse_args()
    if args.core in {"all", "sing-box"}:
        install(args.platform)
    if args.core in {"all", "xray"}:
        install_xray(args.platform)
    if args.core in {"all", "mihomo"}:
        install_mihomo() if args.platform == "windows" else install_mihomo_android()
    if args.core == "flclash":
        if args.platform != "windows":
            parser.error("FlClashCore executable is a Windows build input")
        install_flclash_windows()
    if args.core == "zapret2":
        if args.platform != "windows":
            parser.error("zapret 2 is a Windows build input")
        install_zapret_windows()
