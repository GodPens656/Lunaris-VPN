"""Stage release inputs in an ASCII path for the Android NDK and jpackage."""
import argparse
from pathlib import Path
import shutil

from PIL import Image

ROOT = Path(__file__).resolve().parents[1]
ANDROID = "app/plugins/lunaris-native/android"


def stage(output: Path, target: str):
    output = output.resolve()
    if not str(output).isascii() or output == ROOT or ROOT in output.parents:
        raise SystemExit("Choose a separate ASCII build directory.")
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
        resources = output / "app/compose/ui/build/installer-resources/common"
        resources.mkdir(parents=True, exist_ok=True)
        for relative in ("core", "licenses"):
            shutil.copytree(ROOT / "assets" / relative, resources / "assets" / relative, dirs_exist_ok=True,
                            ignore=shutil.ignore_patterns(".gitkeep"))
        shutil.copy2(ROOT / "LICENSE", resources / "assets/licenses/Lunaris-LICENSE")
        brand = output / "app/compose/ui/src/commonMain/composeResources/drawable/lunaris_brand.png"
        with Image.open(brand) as source:
            icon = source.convert("RGBA")
            icon.save(resources / "lunaris.ico", sizes=[(px, px) for px in (16, 24, 32, 48, 64, 128, 256)])


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("output", type=Path)
    parser.add_argument("target", choices=["all", "windows", "apk"])
    args = parser.parse_args()
    stage(args.output, args.target)
