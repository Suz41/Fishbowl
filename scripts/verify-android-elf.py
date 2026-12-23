#!/usr/bin/env python3
"""Fail closed on wrong ABI, non-PIE executables, or non-16 KiB load segments."""
import argparse
import re
import subprocess
from pathlib import Path


def validate(header: str, segments: str, executable: bool) -> None:
    if not re.search(r"Class:\s+ELF64\b", header) or not re.search(r"Machine:\s+AArch64\b", header):
        raise ValueError("expected ELF64 AArch64")
    if not re.search(r"Type:\s+DYN\b", header):
        raise ValueError("expected position-independent ELF DYN")
    if executable and not re.search(r"Requesting program interpreter:\s*/system/bin/linker64\]", segments):
        raise ValueError("expected Android linker64, not a host/Linux executable")
    loads = [line.split() for line in segments.splitlines() if line.strip().startswith("LOAD ")]
    if not loads:
        raise ValueError("no PT_LOAD segments")
    for fields in loads:
        offset, virtual, alignment = int(fields[1], 16), int(fields[2], 16), int(fields[-1], 16)
        if alignment < 16384 or (offset - virtual) % 16384:
            raise ValueError(f"PT_LOAD not 16 KiB compatible: {' '.join(fields)}")


def main() -> None:
    p = argparse.ArgumentParser()
    p.add_argument("--readelf", required=True)
    p.add_argument("--executable", action="store_true")
    p.add_argument("files", nargs="+", type=Path)
    args = p.parse_args()
    for path in args.files:
        try:
            header = subprocess.check_output([args.readelf, "-hW", str(path)], text=True)
            segments = subprocess.check_output([args.readelf, "-lW", str(path)], text=True)
            validate(header, segments, args.executable)
        except (OSError, ValueError, subprocess.CalledProcessError) as exc:
            p.exit(1, f"{path.name}: {exc}\n")
        print(f"{path.name}: AArch64, PIE/DYN, 16 KiB PT_LOAD alignment OK")


if __name__ == "__main__":
    main()
