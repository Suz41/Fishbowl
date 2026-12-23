#!/usr/bin/env python3
"""Remove unversioned Termux .so symlinks that shadow Android /system/lib64 libraries.

Android 16 dynamic linking loads /system/lib64/libgui.so and libunwindstack.so
transitively from libmediandk.so. When LD_LIBRARY_PATH lists $PREFIX/lib first,
unversioned symlinks such as libEGL.so and liblzma.so shadow Android's system
libraries and fail with missing symbols (eglDestroySyncKHR, Xzs_Construct).

Every ELF binary under $PREFIX is scanned via readelf -d first; if any bundled
binary actually requires an unversioned library in DT_NEEDED, pruning fails
closed instead of breaking runtime linkage.
"""
import argparse
import os
import re
import subprocess
from pathlib import Path

# Unversioned names known to collide with Android /system/lib64 (API 24–36).
# Keep libOpenCL.so out of this list because libavutil.so explicitly needs it.
SYSTEM_SHADOW_CANDIDATES = (
    "libEGL.so",
    "libGLESv1_CM.so",
    "libGLESv2.so",
    "libcrypto.so",
    "libexpat.so",
    "libjpeg.so",
    "liblzma.so",
    "libpng.so",
    "libssl.so",
    "libxml2.so",
    "libz.so",
)

NEEDED_RE = re.compile(r"\(NEEDED\)\s+Shared library:\s+\[([^\]]+)\]")


def parse_dt_needed(dynamic_output: str) -> set[str]:
    return set(NEEDED_RE.findall(dynamic_output))


def is_elf_file(path: Path) -> bool:
    if path.is_symlink() or not path.is_file():
        return False
    try:
        with path.open("rb") as f:
            return f.read(4) == b"\x7fELF"
    except OSError:
        return False


def collect_needed(usr_dir: Path, readelf: str) -> set[str]:
    needed: set[str] = set()
    for subdir in ("bin", "lib", "libexec", "opt"):
        root = usr_dir / subdir
        if not root.is_dir():
            continue
        for dirpath, _dirnames, filenames in os.walk(root):
            for name in filenames:
                path = Path(dirpath) / name
                if not is_elf_file(path):
                    continue
                res = subprocess.run(
                    [readelf, "-d", str(path)],
                    capture_output=True,
                    text=True,
                    check=False,
                )
                if res.returncode == 0:
                    needed.update(parse_dt_needed(res.stdout))
    return needed


def prune_shadow_symlinks(
    lib_dir: Path,
    dt_needed: set[str],
    candidates: tuple[str, ...] = SYSTEM_SHADOW_CANDIDATES,
) -> list[str]:
    removed: list[str] = []
    for name in candidates:
        path = lib_dir / name
        if not path.is_symlink():
            continue
        if name in dt_needed:
            raise ValueError(
                f"Cannot remove {name}: explicitly referenced in DT_NEEDED"
            )
        target = os.readlink(path)
        path.unlink()
        removed.append(f"{name} -> {target}")
    return removed


def main() -> None:
    p = argparse.ArgumentParser()
    p.add_argument("--readelf", required=True)
    p.add_argument("--usr", required=True, type=Path)
    p.add_argument("--evidence", type=Path, default=None)
    args = p.parse_args()

    lib_dir = args.usr / "lib"
    if not lib_dir.is_dir():
        p.exit(1, f"Missing lib directory: {lib_dir}\n")

    dt_needed = collect_needed(args.usr, args.readelf)
    try:
        removed = prune_shadow_symlinks(lib_dir, dt_needed)
    except ValueError as exc:
        p.exit(1, f"{exc}\n")

    report = "\n".join(removed) + ("\n" if removed else "")
    if args.evidence is not None:
        args.evidence.parent.mkdir(parents=True, exist_ok=True)
        args.evidence.write_text(report, encoding="utf-8")
    for line in removed:
        print(f"Removed system-shadow symlink: {line}")
    if not removed:
        print("No colliding unversioned system-shadow symlinks found.")


if __name__ == "__main__":
    main()
