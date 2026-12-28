"""Reject missing, stale or mixed Compose edition classes before distributing APK/MSI."""
from __future__ import annotations

import argparse
from pathlib import Path
import re
import zipfile


def verify(path: Path, edition: str) -> None:
    classes = {name: f"dev/sever/client/{name.capitalize()}BuildEditionKt" for name in ("standard", "lite")}
    with zipfile.ZipFile(path) as archive:
        if path.suffix.lower() == ".apk":
            seen = set()
            descriptors = {key: ("L" + name + ";").encode("ascii") for key, name in classes.items()}
            for file in archive.namelist():
                if re.fullmatch(r"classes(?:[2-9]|[1-9][0-9]+)?[.]dex", file):
                    data = archive.read(file)
                    seen.update(key for key, desc in descriptors.items() if desc in data)
        elif path.suffix.lower() == ".jar":
            names = set(archive.namelist())
            seen = {key for key, name in classes.items() if name + ".class" in names}
        else:
            raise ValueError(f"Unexpected package type: {path.name}")
    if seen != {edition}:
        raise ValueError(f"{path.name}: expected only {edition} UI edition, found {sorted(seen)}")
    print(f"{path.name}: verified {edition} UI edition")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("package", type=Path)
    parser.add_argument("edition", choices=["lite", "standard"])
    args = parser.parse_args()
    verify(args.package, args.edition)
