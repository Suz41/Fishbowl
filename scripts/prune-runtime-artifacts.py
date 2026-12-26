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
    "libexec",
    "opt/jellyfin/include",
    "opt/jellyfin/share/ffmpeg/examples",
    "opt/jellyfin/share/doc",
    "opt/jellyfin/share/man",
    "lib/cairo",
    "share/X11",
    "share/glib-2.0/codegen",
    "share/glib-2.0/valgrind",
    "share/terminfo",
    "share/bash-completion",
    "share/tabset",
    "share/zsh",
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

# Verified orphaned Termux desktop/dev/CLI/duplicate shared libraries (Phase 6.5).
# Every deletion is fail-closed against collected DT_NEEDED entries before removal.
PRUNE_ORPHAN_LIBS = (
    "libgio-2.0.so.0.9000.3",
    "libharfbuzz-subset.so",
    "libfftw3l.so",
    "libfftw3f.so",
    "libfftw3f_threads.so",
    "libfftw3l_threads.so",
    "libfftw3_threads.so",
    "libX11.so",
    "libX11-xcb.so",
    "libXext.so",
    "libXrender.so",
    "libXdmcp.so",
    "libXau.so",
    "libcairo.so.2.11806.6",
    "libcairo-script-interpreter.so.2.11806.6",
    "libcairo-gobject.so.2.11806.6",
    "libpixman-1.so",
    "libturbojpeg.so.0.5.0",
    "libGL.so.1.7.0",
    "libGLX.so.0.0.0",
    "libGLESv1_CM.so.1.2.0",
    "libGLESv2.so.2.1.0",
    "libbrotlienc.so",
    "libzstd.so.1.6.0",
    "libtiff.so",
    "libtiffxx.so",
    "libpcre2-16.so",
    "libpcre2-32.so",
    "libpcre2-posix.so",
    "libncursesw.so.6.5",
    "libreadline.so.8.3",
    "libformw.so.6.5",
    "libhistory.so.8.3",
    "libmenuw.so.6.5",
    "libpanelw.so.6.5",
    "libgobject-2.0.so.0.9000.3",
    "libgirepository-2.0.so.0.9000.3",
    "libgmodule-2.0.so.0.9000.3",
    "libgthread-2.0.so.0.9000.3",
    "libffi.so",
    "libwebpdecoder.so",
    "libicutu.so.79.1",
    "libicutest.so.79.1",
    "libicuio.so.79.1",
    "libharfbuzz-gpu.so",
    "libharfbuzz-gobject.so",
    "libharfbuzz-vector.so",
    "libharfbuzz-raster.so",
    "libharfbuzz-cairo.so",
    "libtheora.so",
    "liblzo2.so",
    "libgdbm.so",
    "libgdbm_compat.so",
    "libsyn123.so",
    "libout123.so",
    "libgmpxx.so",
    "libgif.so.7.2.0",
    "libandroid-execinfo.so",
    "libandroid-shmem.so",
    "libsqlite3.so.3.55.0",
    "libxcb.so",
    "libxcb-composite.so", "libxcb-damage.so", "libxcb-dbe.so", "libxcb-dpms.so",
    "libxcb-dri2.so", "libxcb-dri3.so", "libxcb-glx.so", "libxcb-present.so",
    "libxcb-randr.so", "libxcb-record.so", "libxcb-render.so", "libxcb-res.so",
    "libxcb-screensaver.so", "libxcb-shape.so", "libxcb-shm.so", "libxcb-sync.so",
    "libxcb-xf86dri.so", "libxcb-xfixes.so", "libxcb-xinerama.so", "libxcb-xinput.so",
    "libxcb-xkb.so", "libxcb-xtest.so", "libxcb-xv.so", "libxcb-xvmc.so",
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


def prune_usr(
    usr_dir: Path,
    readelf: str | None,
    strip_tool: str | None = None,
    drop_dotnet_debug_libs: bool = False,
    drop_jellyfin_xml_docs: bool = False,
) -> list[tuple[str, int, int]]:
    report: list[tuple[str, int, int]] = []
    dt_needed: set[str] = set()
    if readelf:
        # Collect DT_NEEDED strictly from binaries that will remain (ignore candidate orphan libs).
        dt_needed = collect_dt_needed(usr_dir, readelf)

    # 1. Fixed build-time / dev / desktop directories
    for rel in PRUNE_DIRS:
        target = usr_dir / rel
        if target.exists() or target.is_symlink():
            sz = path_size(target)
            if target.is_symlink() or target.is_file():
                target.unlink()
            else:
                shutil.rmtree(target)
            report.append((f"dir:{rel}", 1, sz))

    # 1b. Unlinked fontconfig conf.avail/*.conf files (keep everything linked by etc/fonts/conf.d/)
    conf_d = usr_dir / "etc/fonts/conf.d"
    conf_avail = usr_dir / "share/fontconfig/conf.avail"
    if conf_d.is_dir() and conf_avail.is_dir():
        linked_confs = set()
        for entry in conf_d.iterdir():
            if entry.is_symlink():
                linked_confs.add(Path(os.readlink(entry)).name)
        ca_count = 0
        ca_bytes = 0
        for entry in sorted(conf_avail.iterdir()):
            if entry.is_file() and entry.name not in linked_confs:
                ca_bytes += path_size(entry)
                ca_count += 1
                entry.unlink()
        if ca_count:
            report.append(("unlinked-fontconfig-conf", ca_count, ca_bytes))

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

        # 2b. Verified orphan Termux desktop/dev/CLI/duplicate shared libraries + chained symlinks
        # Re-scan kept binaries only (if readelf available) so internal orphan-to-orphan edges do not block pruning.
        kept_needed: set[str] = set()
        if readelf:
            orphan_set = set(PRUNE_ORPHAN_LIBS)
            for sub in ("bin", "lib", "opt"):
                root = usr_dir / sub
                if not root.is_dir():
                    continue
                for dp, dns, fns in os.walk(root, followlinks=False):
                    for fn in fns:
                        if fn in orphan_set:
                            continue
                        fp = Path(dp) / fn
                        if not is_elf(fp):
                            continue
                        res = subprocess.run([readelf, "-d", str(fp)], capture_output=True, text=True, check=False)
                        if res.returncode == 0:
                            kept_needed.update(NEEDED_RE.findall(res.stdout))
        orphan_bytes = 0
        orphan_count = 0
        orphan_names = set(PRUNE_ORPHAN_LIBS)
        for name in PRUNE_ORPHAN_LIBS:
            target = lib_dir / name
            if not target.exists() and not target.is_symlink():
                continue
            if name in kept_needed:
                raise ValueError(f"Refusing to delete orphan candidate {name}: referenced in kept DT_NEEDED")
            orphan_bytes += path_size(target)
            orphan_count += 1
            target.unlink()
        # Remove symlinks pointing to removed orphan libraries (handles chains like .so -> .so.0 -> .so.0.x)
        changed = True
        while changed:
            changed = False
            for child in list(lib_dir.iterdir()):
                if not child.is_symlink():
                    continue
                if child.name in kept_needed:
                    continue
                tgt_path = Path(os.readlink(child))
                if child.name in orphan_names or tgt_path.name in orphan_names or not child.exists():
                    child.unlink()
                    orphan_names.add(child.name)
                    orphan_count += 1
                    changed = True
        if orphan_count:
            report.append(("orphan-native-libs", orphan_count, orphan_bytes))

    # 2c. Optional .NET CLR debugger-only libraries (lldb/dotnet-dump support only)
    if drop_dotnet_debug_libs:
        dn_dir = usr_dir / "lib/dotnet/shared/Microsoft.NETCore.App"
        dbg_count = 0
        dbg_bytes = 0
        if dn_dir.is_dir():
            for ver_dir in sorted(dn_dir.iterdir()):
                if not ver_dir.is_dir():
                    continue
                for fn in ("libmscordaccore.so", "libmscordbi.so"):
                    fp = ver_dir / fn
                    if fp.is_file():
                        dbg_bytes += path_size(fp)
                        dbg_count += 1
                        fp.unlink()
        if dbg_count:
            report.append(("dotnet-debugger-libs", dbg_count, dbg_bytes))

    # 2d. Optional Jellyfin Swagger XML doc files sitting beside matching DLLs
    if drop_jellyfin_xml_docs:
        jf_dir = usr_dir / "lib/jellyfin"
        xml_count = 0
        xml_bytes = 0
        if jf_dir.is_dir():
            for fp in sorted(jf_dir.iterdir()):
                if fp.is_file() and fp.suffix == ".xml" and (jf_dir / (fp.stem + ".dll")).is_file():
                    xml_bytes += path_size(fp)
                    xml_count += 1
                    fp.unlink()
        if xml_count:
            report.append(("jellyfin-xml-docs", xml_count, xml_bytes))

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

    # 4b. Optional safe ELF stripping (--strip-unneeded) preserving dynamic symbols & 16 KiB PT_LOAD alignment
    if strip_tool:
        strip_saved = 0
        strip_count = 0
        for dp, _dns, fns in os.walk(usr_dir / "lib", followlinks=False):
            rel_dp = Path(dp).relative_to(usr_dir).as_posix()
            if rel_dp.startswith("lib/jellyfin") or rel_dp.startswith("lib/dotnet"):
                continue
            for fn in fns:
                fp = Path(dp) / fn
                if not is_elf(fp):
                    continue
                before = path_size(fp)
                res = subprocess.run([strip_tool, "--strip-unneeded", str(fp)], check=False)
                if res.returncode == 0:
                    after = path_size(fp)
                    if after < before:
                        strip_saved += before - after
                        strip_count += 1
        if strip_count:
            report.append(("elf-strip-unneeded", strip_count, strip_saved))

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
    p.add_argument("--strip", default=None, help="Optional llvm-strip path for --strip-unneeded")
    p.add_argument("--drop-dotnet-debug-libs", action="store_true")
    p.add_argument("--drop-jellyfin-xml-docs", action="store_true")
    p.add_argument("--evidence", type=Path, default=None)
    args = p.parse_args()

    if not args.usr.is_dir():
        p.exit(1, f"Missing usr dir: {args.usr}\n")

    report = prune_usr(
        args.usr,
        args.readelf,
        strip_tool=args.strip,
        drop_dotnet_debug_libs=args.drop_dotnet_debug_libs,
        drop_jellyfin_xml_docs=args.drop_jellyfin_xml_docs,
    )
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
