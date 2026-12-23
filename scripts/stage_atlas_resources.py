"""Prevent obsolete atlas paintings in an incremental, external release staging directory."""
from pathlib import Path
import re
import json


def retire_stale_panorama_inputs(root, output):
    root, output = Path(root).resolve(), Path(output).resolve()
    if output == root or output in root.parents or root in output.parents:
        raise ValueError("An atlas staging directory must be separate from the source checkout.")
    rel = Path("app/compose/ui/src/commonMain/composeResources/files")
    known_codes = set(json.loads((root / rel / "landmark-motion.json").read_text("utf-8")))
    for folder in ("landmarks", "realistic"):
        source, staged = root / rel / folder, output / rel / folder
        if not staged.exists():
            continue
        if staged.resolve() != staged or not staged.is_dir():
            raise ValueError(f"Refusing to modify linked or non-directory staging path: {staged}")
        for old in staged.iterdir():
            # Never recursively remove anything. Park only conventional individual panorama
            # files in this generated workspace, leaving user and source files untouched.
            if (not re.fullmatch(r"[a-z]{2}\.(?:webp|png|jpg|jpeg)", old.name)
                    or old.stem not in known_codes or old.resolve() != old or not old.is_file()):
                raise ValueError(f"Unexpected staged atlas entry: {old}. Choose a fresh build directory.")
            if (source / old.name).is_file():
                continue
            backup_dir = output / ".retired-atlas-resources" / folder
            if backup_dir.resolve() != backup_dir:
                raise ValueError(f"Unsafe staged backup directory: {backup_dir}")
            backup_dir.mkdir(parents=True, exist_ok=True)
            dest = backup_dir / old.name
            index = 0
            while dest.exists() or dest.is_symlink():
                index += 1
                dest = backup_dir / f"{old.name}.{index}"
            old.rename(dest)

