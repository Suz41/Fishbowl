#!/usr/bin/env python3
"""Read-only auditor for hardcoded /data/data/com.termux paths inside runtime archives.

Known upstream Termux runtime finding (dotnet-runtime-10.0=10.0.16-2):
- lib/dotnet/shared/Microsoft.NETCore.App/10.0.16/System.Net.NetworkInformation.dll
  hardcodes UTF-16LE /data/data/com.termux/files/usr/etc/resolv.conf.
"""
import argparse
import lzma
import pathlib
import re
import sys
import tarfile

PAT_ASCII = re.compile(rb"/data/data/com\.termux[^\x00\r\n\"<> ]{0,80}")
PAT_UTF16 = re.compile(r"/data/data/com\.termux[^\x00\r\n\"<> ]{0,80}".encode("utf-16le"))
NEEDLE_UTF16 = "com.termux".encode("utf-16le")


def scan_archive(path: pathlib.Path, max_entry_bytes: int = 30 * 1024 * 1024) -> dict:
    hits = {}
    with lzma.open(path) as xz, tarfile.open(fileobj=xz, mode="r|") as tf:
        for member in tf:
            if not member.isfile() or member.size > max_entry_bytes:
                continue
            stream = tf.extractfile(member)
            if stream is None:
                continue
            data = stream.read()
            found = set()
            if b"com.termux" in data:
                for m in PAT_ASCII.findall(data):
                    found.add(m.decode("latin1", "replace"))
            if NEEDLE_UTF16 in data:
                for m in PAT_UTF16.findall(data):
                    found.add("(utf16) " + m.decode("utf-16le", "replace"))
            if found:
                hits[member.name] = sorted(found)
    return hits


def main() -> int:
    parser = argparse.ArgumentParser(description="Audit runtime .tar.xz archives for Termux path references.")
    parser.add_argument("archives", nargs="+", type=pathlib.Path)
    args = parser.parse_args()
    total_resolv = 0
    for arc in args.archives:
        if not arc.is_file():
            print(f"MISSING: {arc}", file=sys.stderr)
            return 2
        hits = scan_archive(arc)
        print(f"=== {arc.name} ({len(hits)} files with com.termux) ===")
        for name, values in sorted(hits.items()):
            for v in values:
                if "resolv.conf" in v:
                    total_resolv += 1
            sample = ", ".join(values[:4])
            print(f"  {name}: {sample}")
    print(f"Total resolv.conf Termux references: {total_resolv}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
