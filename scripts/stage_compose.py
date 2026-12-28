"""Stage release inputs in an ASCII path for the Android NDK and jpackage."""
import argparse
import hashlib
from math import hypot
from pathlib import Path
import shutil

from PIL import Image

from optional_core_packaging import check_inputs
from stage_atlas_resources import retire_stale_panorama_inputs

ROOT = Path(__file__).resolve().parents[1]
ANDROID = "app/plugins/lunaris-native/android"


def stage_windows_branding(resources: Path, brand: Path):
    with Image.open(brand) as source:
        icon = source.convert("RGBA")
        icon.save(resources / "lunaris.ico", sizes=[(px, px) for px in (16, 24, 32, 48, 64, 128, 256)])
        icon.resize((64, 64), Image.Resampling.LANCZOS).save(resources / "setup-icon.png")
        mark = icon.resize((132, 132), Image.Resampling.LANCZOS)
    width, height = 328, 628
    for theme, base, glow in (
        ("light", (239, 238, 251), (186, 168, 251)),
        ("dark", (18, 19, 34), (93, 65, 158)),
    ):
        art = Image.new("RGB", (width, height))
        colors = []
        for y in range(height):
            for x in range(width):
                radius = hypot((x - width / 2) / 190, (y - height * .42) / 292)
                light = max(0, 1 - radius) ** 1.6
                colors.append(tuple(round(a + (b - a) * light) for a, b in zip(base, glow)))
        art.putdata(colors)
        art.paste(mark, ((width - mark.width) // 2, round(height * .42 - mark.height / 2)), mark)
        art.save(resources / f"setup-{theme}.png", optimize=True)


def stage(output: Path, target: str):
    output = output.resolve()
    if not str(output).isascii() or output == ROOT or ROOT in output.parents:
        raise SystemExit("Choose a separate ASCII build directory.")
    # Never copy a downloaded engine from the source or reuse one in old staging.
    check_inputs(ROOT, target)
    check_inputs(output, target, staged=True)
    # copytree(dirs_exist_ok=True) does not remove paintings from older staged builds.
    retire_stale_panorama_inputs(ROOT, output)
    for relative in ("app/backend", "app/compose"):
        shutil.copytree(ROOT / relative, output / relative, dirs_exist_ok=True,
                        ignore=shutil.ignore_patterns("build", "target", ".gradle", ".kotlin", "local.properties"))
    if target in ("all", "apk"):
        for relative in ("src/main", "libs"):
            shutil.copytree(ROOT / ANDROID / relative, output / ANDROID / relative, dirs_exist_ok=True,
                            ignore=shutil.ignore_patterns("libmihomo.so", "LunarisPlugin.kt"))
        path = output / "src/assets/icon_android.png"
        path.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(ROOT / "src/assets/icon_android.png", path)
    if target in ("all", "windows"):
        if not (ROOT / "assets/core/zapret2/strategies.json").is_file():
            raise SystemExit("Prepare the Windows zapret 2 core with scripts/fetch_core.py windows --core zapret2.")
        resources = output / "app/compose/ui/build/installer-resources/common"
        resources.mkdir(parents=True, exist_ok=True)
        for relative in ("core", "licenses"):
            shutil.copytree(ROOT / "assets" / relative, resources / "assets" / relative, dirs_exist_ok=True,
                            ignore=shutil.ignore_patterns(".gitkeep"))
        manifest = ROOT / "app/backend/src/windows/service-files.sha256"
        for line in manifest.read_text(encoding="ascii").splitlines():
            expected, name = line.split("  ", 1)
            with (resources / "assets/core" / name).open("rb") as source:
                if hashlib.file_digest(source, "sha256").hexdigest() != expected:
                    raise SystemExit(f"Windows service payload checksum mismatch: {name}")
        shutil.copy2(ROOT / "LICENSE", resources / "assets/licenses/Lunaris-LICENSE")
        brand = output / "app/compose/ui/src/commonMain/composeResources/drawable/lunaris_brand.png"
        stage_windows_branding(resources, brand)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("output", type=Path)
    parser.add_argument("target", choices=["all", "windows", "apk"])
    args = parser.parse_args()
    stage(args.output, args.target)
