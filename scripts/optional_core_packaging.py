"""Reject optional Concord release payloads in shipping inputs (never touches runtime caches)."""
from pathlib import Path
import re

# Shared with the read-only MSI/CAB verifier. Manifests, documentation and loader code are allowed.
NAMES = re.compile(Path(__file__).with_name("optional_core_payload_names.re").read_text("ascii").strip(), re.I)


def assert_not_payload(name):
    leaf = str(name).replace("\\", "/").rsplit("/", 1)[-1]
    if NAMES.fullmatch(leaf):
        raise ValueError(f"Optional Concord must not be bundled: {name}")


def check_inputs(root, target, *, staged=False):
    roots = ["app/compose/ui/src/commonMain/composeResources"]
    if target in ("apk", "all"):
        roots += ["app/plugins/lunaris-native/android/src/main", "app/plugins/lunaris-native/android/libs",
                  "app/compose/androidApp/src/main", "app/compose/androidApp/src/release",
                  "app/compose/ui/src/androidMain"]
        if staged:
            roots += ["app/compose/androidApp/build/rust-jni"]
    if target in ("windows", "all"):
        roots += ["assets/core", "assets/licenses", "app/compose/ui/src/desktopMain/resources"]
        if staged:
            roots += ["app/compose/ui/build/installer-resources/common"]
    for relative in roots:
        for path in (root / relative).rglob("*"):
            if path.is_file():
                assert_not_payload(path)
