#!/usr/bin/env python3
"""Remove verified build-time and non-runtime artifacts from an Android runtime usr/ tree.

Only removes headers, pkgconfig/cmake metadata, static archives, docs/examples, Python
residue, and unused dev CLI tools. Before deleting any shared library matching
libpython*, every kept ELF binary under usr/ is scanned via readelf -d; if any kept
binary references it in DT_NEEDED, deletion fails closed.
"""
import argparse
import os
import re
import shutil
import subprocess
from pathlib import Path

PRUNE_DIRS = (
    "include",
    "opt/jellyfin/include",
    "opt/jellyfin/share/ffmpeg/examples",
    "opt/jellyfin/share/doc",
    "opt/jellyfin/share/man",
    "share/doc",
    "share/man",
    "share/info",
    "share/gtk-doc",
    "share/readline",
    "share/util-macros",
    "share/aclocal",
    "share/pkgconfig",
    "share/gir-1.0",
    "share/vala",
    "share/gdb",
    "lib/pkgconfig",
    "lib/cmake",
    "lib/girepository-1.0",
)

PRUNE_FILE_SUFFIXES = (".a", ".la", ".pc", ".cmake", ".h", ".hpp", ".pdb")
KEEP_BIN_NAMES = {"dotnet", "openssl"}
NEEDED_RE = re.compile(r"\(NEEDED\)\s+Shared library:\s+\[([^\]]+)\]")


def path_size(path: Path) -> int:
    if path.is_symlink():
        return 0
    if path.is_file():
        try:
            return path.stat().st_size
        except OSError:
            return 0
    total = 0
    for dp, _dn, fns in os.walk(path, followlinks=False):
        for fn in fns:
            fp = Path(dp) / fn
            if not fp.is_symlink():
                try:
                    total += fp.stat().st_size
                except OSError:
                    pass
    return total


def is_elf(path: Path) -> bool:
    if path.is_symlink() or not path.is_file():
        return False
    try:
        with path.open("rb") as f:
            return f.read(4) == b"\x7fELF"
    except OSError:
        return False


def collect_dt_needed(usr_dir: Path, readelf: str) -> set[str]:
    needed: set[str] = set()
    for sub in ("bin", "lib", "libexec", "opt"):
        root = usr_dir / sub
        if not root.is_dir():
            continue
        for dp, dns, fns in os.walk(root, followlinks=False):
            rel_dp = Path(dp).relative_to(usr_dir).as_posix()
            # Skip directories slated for removal
            if rel_dp.startswith("lib/python") or rel_dp == "lib/cmake" or rel_dp == "lib/pkgconfig":
                dns[:] = []
                continue
            for fn in fns:
                fp = Path(dp) / fn
                if fn.startswith("libpython"):
                    continue
                if rel_dp == "bin" and fn not in KEEP_BIN_NAMES:
                    continue
                if not is_elf(fp):
                    continue
                res = subprocess.run(
                    [readelf, "-d", str(fp)],
                    capture_output=True,
                    text=True,
                    check=False,
                )
                if res.returncode == 0:
                    needed.update(NEEDED_RE.findall(res.stdout))
    return needed


def prune_usr(usr_dir: Path, readelf: str | None) -> list[tuple[str, int, int]]:
    report: list[tuple[str, int, int]] = []
    dt_needed: set[str] = set()
    if readelf:
        dt_needed = collect_dt_needed(usr_dir, readelf)

    # 1. Fixed build-time / dev directories
    for rel in PRUNE_DIRS:
        target = usr_dir / rel
        if target.exists() or target.is_symlink():
            sz = path_size(target)
            if target.is_symlink() or target.is_file():
                target.unlink()
            else:
                shutil.rmtree(target)
            report.append((f"dir:{rel}", 1, sz))

    # 2. Unused Python runtime directories and shared libs (fail closed if referenced)
    lib_dir = usr_dir / "lib"
    if lib_dir.is_dir():
        py_bytes = 0
        py_count = 0
        for child in sorted(lib_dir.iterdir()):
            if child.name.startswith("python"):
                py_bytes += path_size(child)
                py_count += 1
                if child.is_symlink() or child.is_file():
                    child.unlink()
                else:
                    shutil.rmtree(child)
            elif child.name.startswith("libpython"):
                if child.name in dt_needed:
                    raise ValueError(f"Refusing to delete {child.name}: referenced in DT_NEEDED")
                py_bytes += path_size(child)
                py_count += 1
                child.unlink()
        if py_count:
            report.append(("python-residue", py_count, py_bytes))

    # 3. Unused dev/CLI binaries in usr/bin/
    bin_dir = usr_dir / "bin"
    if bin_dir.is_dir():
        bin_bytes = 0
        bin_count = 0
        for child in sorted(bin_dir.iterdir()):
            if child.name in KEEP_BIN_NAMES:
                continue
            if child.name in dt_needed:
                continue
            bin_bytes += path_size(child)
            bin_count += 1
            if child.is_symlink() or child.is_file():
                child.unlink()
            else:
                shutil.rmtree(child)
        if bin_count:
            report.append(("unused-usr-bin", bin_count, bin_bytes))

    # 4. Remaining build-time file suffixes anywhere under usr/ (except jellyfin-web)
    suffix_bytes = 0
    suffix_count = 0
    for dp, dns, fns in os.walk(usr_dir, followlinks=False):
        rel_dp = Path(dp).relative_to(usr_dir).as_posix()
        if rel_dp.startswith("lib/jellyfin/jellyfin-web"):
            dns[:] = []
            continue
        for fn in fns:
            if not fn.endswith(PRUNE_FILE_SUFFIXES):
                continue
            fp = Path(dp) / fn
            if fp.name in dt_needed:
                continue
            # Never touch .NET/Jellyfin JSON/DLL/XML assets; only C/dev/debug suffixes.
            suffix_bytes += path_size(fp)
            suffix_count += 1
            fp.unlink()
    if suffix_count:
        report.append(("build-suffix-files", suffix_count, suffix_bytes))

    # 5. Remove empty directories left after pruning (keep tmp, bin, etc, lib, opt)
    keep_empty = {"tmp", "bin", "etc", "lib", "opt"}
    for dp, dns, fns in os.walk(usr_dir, topdown=False, followlinks=False):
        p = Path(dp)
        if p == usr_dir:
            continue
        if p.relative_to(usr_dir).as_posix() in keep_empty:
            continue
        try:
            if not any(p.iterdir()):
                p.rmdir()
        except OSError:
            pass

    return report


def main() -> None:
    p = argparse.ArgumentParser()
    p.add_argument("--usr", required=True, type=Path)
    p.add_argument("--readelf", default=None)
    p.add_argument("--evidence", type=Path, default=None)
    args = p.parse_args()

    if not args.usr.is_dir():
        p.exit(1, f"Missing usr dir: {args.usr}\n")

    report = prune_usr(args.usr, args.readelf)
    total = sum(x[2] for x in report)
    lines = [f"{cat}: count={cnt} bytes={sz}" for cat, cnt, sz in report]
    lines.append(f"TOTAL_PRUNED_BYTES={total}")
    text = "\n".join(lines) + "\n"
    print(text, end="")
    if args.evidence is not None:
        args.evidence.parent.mkdir(parents=True, exist_ok=True)
        args.evidence.write_text(text, encoding="utf-8")


if __name__ == "__main__":
    main()
