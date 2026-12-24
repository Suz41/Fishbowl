#!/usr/bin/env python3
"""Package a pruned Android runtime usr/ tree into single-solid and independent split
TAR.XZ bundles, and benchmark compression size, extraction time, peak RSS, and CPU time.
"""
import argparse
import concurrent.futures
import hashlib
import json
import os
import re
import shutil
import subprocess
import tarfile
import tempfile
import time
from pathlib import Path

CHUNK_LIMIT_BYTES = 50_000_000  # < 47.7 MiB, safely under GitHub's 50 MiB warning limit
MTIME_EPOCH = 1798070400  # 2026-12-24T00:00:00Z for deterministic archives


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        while True:
            chunk = f.read(1024 * 1024)
            if not chunk:
                break
            h.update(chunk)
    return h.hexdigest()


def collect_usr_stats(usr_dir: Path) -> tuple[int, int]:
    entries = 0
    total_bytes = 0
    for dp, dns, fns in os.walk(usr_dir, followlinks=False):
        for d in dns:
            p = Path(dp) / d
            entries += 1
            if not p.is_symlink():
                pass
        for fn in fns:
            p = Path(dp) / fn
            entries += 1
            if not p.is_symlink():
                total_bytes += p.stat().st_size
    return entries, total_bytes


def classify_relpath(rel_posix: str) -> str:
    if rel_posix == "lib/jellyfin/jellyfin-web" or rel_posix.startswith("lib/jellyfin/jellyfin-web/"):
        return "web"
    if rel_posix == "lib/jellyfin" or rel_posix.startswith("lib/jellyfin/"):
        return "jellyfin"
    if rel_posix == "lib/dotnet" or rel_posix.startswith("lib/dotnet/"):
        return "dotnet"
    return "native"


def add_filtered_tar_xz(usr_dir: Path, out_xz: Path, component: str | None, xz_level: int = 6) -> tuple[int, int]:
    """Create deterministic .tar.xz for all entries (component=None) or one disjoint component."""
    entries = 0
    raw_bytes = 0
    tar_path = out_xz.with_suffix("")
    with tarfile.open(tar_path, "w", format=tarfile.PAX_FORMAT) as tf:
        items: list[tuple[str, Path]] = []
        for dp, dns, fns in os.walk(usr_dir, followlinks=False):
            dns.sort()
            fns.sort()
            base = Path(dp)
            for name in dns:
                p = base / name
                rel = p.relative_to(usr_dir).as_posix()
                if component is not None and classify_relpath(rel) != component:
                    continue
                items.append((rel, p))
            for name in fns:
                p = base / name
                rel = p.relative_to(usr_dir).as_posix()
                if component is not None and classify_relpath(rel) != component:
                    continue
                items.append((rel, p))
        items.sort(key=lambda x: x[0])
        for rel, p in items:
            ti = tf.gettarinfo(str(p), arcname=rel)
            ti.uid = 0
            ti.gid = 0
            ti.uname = ""
            ti.gname = ""
            ti.mtime = MTIME_EPOCH
            if p.is_symlink():
                tf.addfile(ti)
            elif p.is_file():
                with p.open("rb") as f:
                    tf.addfile(ti, f)
                raw_bytes += ti.size
            else:
                tf.addfile(ti)
            entries += 1

    subprocess.run(
        ["xz", f"-{xz_level}", "-f", str(tar_path)],
        check=True,
    )
    return entries, raw_bytes


def split_file(src: Path, prefix: str, out_dir: Path, chunk_size: int = CHUNK_LIMIT_BYTES) -> list[dict]:
    total = src.stat().st_size
    if total <= chunk_size:
        dest = out_dir / f"{prefix}.xz"
        shutil.copy2(src, dest)
        return [{"name": dest.name, "bytes": total, "sha256": sha256_file(dest)}]

    parts: list[dict] = []
    idx = 0
    with src.open("rb") as f:
        while True:
            buf = f.read(chunk_size)
            if not buf:
                break
            suffix = chr(ord("a") + (idx // 26)) + chr(ord("a") + (idx % 26))
            dest = out_dir / f"{prefix}.part_{suffix}.xz"
            dest.write_bytes(buf)
            parts.append({"name": dest.name, "bytes": len(buf), "sha256": sha256_file(dest)})
            idx += 1
    return parts


def parse_time_v(stderr_text: str) -> dict:
    def grab(pattern: str, cast=str):
        m = re.search(pattern, stderr_text)
        return cast(m.group(1)) if m else None

    return {
        "userSec": grab(r"User time \(seconds\):\s*([0-9.]+)", float),
        "sysSec": grab(r"System time \(seconds\):\s*([0-9.]+)", float),
        "maxRssKiB": grab(r"Maximum resident set size \(kbytes\):\s*([0-9]+)", int),
    }


def bench_extract_single(part_paths: list[Path], work_root: Path) -> dict:
    dest = work_root / "ext_single"
    dest.mkdir(parents=True, exist_ok=True)
    cmd_str = "cat " + " ".join(f"'{p}'" for p in part_paths) + f" | tar -xJf - -C '{dest}'"
    t0 = time.monotonic()
    res = subprocess.run(
        ["/usr/bin/time", "-v", "sh", "-c", cmd_str],
        capture_output=True,
        text=True,
        check=True,
    )
    elapsed_ms = (time.monotonic() - t0) * 1000.0
    m = parse_time_v(res.stderr)
    shutil.rmtree(dest)
    return {"mode": "single-solid", "wallMs": round(elapsed_ms, 1), **m}


def extract_one_component(part_paths: list[Path], dest: Path) -> None:
    cmd_str = "cat " + " ".join(f"'{p}'" for p in part_paths) + f" | tar -xJf - -C '{dest}'"
    subprocess.run(["sh", "-c", cmd_str], check=True)


def bench_extract_split(comp_parts: dict[str, list[Path]], work_root: Path, workers: int) -> dict:
    dest = work_root / f"ext_split_w{workers}"
    dest.mkdir(parents=True, exist_ok=True)
    # Run inside a wrapper python/time subprocess so /usr/bin/time -v captures combined peak RSS & CPU.
    script = (
        "import concurrent.futures, subprocess, sys\n"
        "from pathlib import Path\n"
        "dest = sys.argv[1]\n"
        "workers = int(sys.argv[2])\n"
        "jobs = sys.argv[3:]\n"
        "def run(j):\n"
        "    subprocess.run(['sh', '-c', j + ' | tar -xJf - -C ' + repr(dest)], check=True)\n"
        "if workers <= 1:\n"
        "    for j in jobs: run(j)\n"
        "else:\n"
        "    with concurrent.futures.ThreadPoolExecutor(max_workers=workers) as ex:\n"
        "        list(ex.map(run, jobs))\n"
    )
    jobs = ["cat " + " ".join(repr(str(p)) for p in parts) for parts in comp_parts.values()]
    t0 = time.monotonic()
    res = subprocess.run(
        ["/usr/bin/time", "-v", "python3", "-c", script, str(dest), str(workers), *jobs],
        capture_output=True,
        text=True,
        check=True,
    )
    elapsed_ms = (time.monotonic() - t0) * 1000.0
    m = parse_time_v(res.stderr)
    shutil.rmtree(dest)
    label = "split-sequential" if workers <= 1 else f"split-parallel-{workers}"
    return {"mode": label, "workers": workers, "wallMs": round(elapsed_ms, 1), **m}


def main() -> None:
    p = argparse.ArgumentParser()
    p.add_argument("--usr", required=True, type=Path)
    p.add_argument("--out", required=True, type=Path)
    p.add_argument("--metadata-json", required=True, type=Path)
    p.add_argument("--xz-level", type=int, default=6)
    p.add_argument("--skip-bench", action="store_true")
    args = p.parse_args()

    out_dir = args.out
    single_dir = out_dir / "single-solid"
    split_dir = out_dir / "split-components"
    single_dir.mkdir(parents=True, exist_ok=True)
    split_dir.mkdir(parents=True, exist_ok=True)

    meta = json.loads(args.metadata_json.read_text(encoding="utf-8"))
    total_entries, total_raw = collect_usr_stats(args.usr)
    print(f"Input usr/: entries={total_entries} rawBytes={total_raw}")

    with tempfile.TemporaryDirectory(prefix="fb-pkg-") as td:
        tmp = Path(td)

        # 1. Single solid tar.xz
        t0 = time.monotonic()
        single_xz = tmp / "jellyfin-bootstrap.tar.xz"
        s_entries, s_raw = add_filtered_tar_xz(args.usr, single_xz, None, args.xz_level)
        single_compress_ms = (time.monotonic() - t0) * 1000.0
        single_sha = sha256_file(single_xz)
        single_size = single_xz.stat().st_size
        single_parts = split_file(single_xz, "jellyfin-bootstrap.tar.xz", single_dir)
        (single_dir / "jellyfin-bootstrap.tar.xz.sha256").write_text(f"{single_sha}\n", encoding="utf-8")
        print(f"Single solid: bytes={single_size} parts={len(single_parts)} sha256={single_sha} compressMs={single_compress_ms:.0f}")

        # 2. Independent split component tar.xz archives
        t0 = time.monotonic()
        comp_order = ("native", "dotnet", "jellyfin", "web")
        comp_records = []
        comp_part_paths: dict[str, list[Path]] = {}
        split_total_bytes = 0
        for comp in comp_order:
            comp_xz = tmp / f"runtime-{comp}.tar.xz"
            c_entries, c_raw = add_filtered_tar_xz(args.usr, comp_xz, comp, args.xz_level)
            c_sha = sha256_file(comp_xz)
            c_bytes = comp_xz.stat().st_size
            split_total_bytes += c_bytes
            prefix = f"runtime-{comp}.tar"
            parts = split_file(comp_xz, prefix, split_dir)
            comp_part_paths[comp] = [split_dir / pt["name"] for pt in parts]
            comp_records.append({
                "id": comp,
                "archiveSha256": c_sha,
                "compressedBytes": c_bytes,
                "uncompressedBytes": c_raw,
                "entryCount": c_entries,
                "parts": parts,
            })
            print(f"Component {comp}: entries={c_entries} raw={c_raw} xz={c_bytes} parts={len(parts)} sha256={c_sha}")
        split_compress_ms = (time.monotonic() - t0) * 1000.0

        manifest = {
            "schemaVersion": 2,
            "layout": "split-components",
            "version": meta["jellyfinVersion"],
            "runtimeTag": meta["runtimeTag"],
            "abi": "arm64-v8a",
            "minAndroidApi": 24,
            "targetAndroidApi": 28,
            "xzLevel": args.xz_level,
            "totalCompressedBytes": split_total_bytes,
            "totalUncompressedBytes": total_raw,
            "entryCount": total_entries,
            "components": meta["components"],
            "archives": comp_records,
        }
        (split_dir / "runtime-bundle-manifest.json").write_text(
            json.dumps(manifest, indent=2) + "\n", encoding="utf-8"
        )

        # Write single-solid manifest too for apples-to-apples comparison
        single_manifest = {
            "schemaVersion": 2,
            "layout": "single-solid",
            "version": meta["jellyfinVersion"],
            "runtimeTag": meta["runtimeTag"],
            "abi": "arm64-v8a",
            "minAndroidApi": 24,
            "targetAndroidApi": 28,
            "xzLevel": args.xz_level,
            "totalCompressedBytes": single_size,
            "totalUncompressedBytes": s_raw,
            "entryCount": s_entries,
            "archiveSha256": single_sha,
            "parts": single_parts,
            "components": meta["components"],
        }
        (single_dir / "runtime-bundle-manifest.json").write_text(
            json.dumps(single_manifest, indent=2) + "\n", encoding="utf-8"
        )

        benchmarks = {
            "xzLevel": args.xz_level,
            "inputEntries": total_entries,
            "inputRawBytes": total_raw,
            "singleSolid": {
                "compressedBytes": single_size,
                "partCount": len(single_parts),
                "compressMs": round(single_compress_ms, 1),
                "sha256": single_sha,
            },
            "splitComponents": {
                "compressedBytes": split_total_bytes,
                "deltaVsSingleBytes": split_total_bytes - single_size,
                "partCount": sum(len(c["parts"]) for c in comp_records),
                "compressMs": round(split_compress_ms, 1),
                "archives": {c["id"]: c["compressedBytes"] for c in comp_records},
            },
            "extraction": [],
        }

        if not args.skip_bench:
            bench_root = tmp / "bench"
            bench_root.mkdir()
            s_paths = [single_dir / pt["name"] for pt in single_parts]
            benchmarks["extraction"].append(bench_extract_single(s_paths, bench_root))
            for w in (1, 2, 3, 4):
                benchmarks["extraction"].append(bench_extract_split(comp_part_paths, bench_root, w))

        (out_dir / "packaging-benchmarks.json").write_text(
            json.dumps(benchmarks, indent=2) + "\n", encoding="utf-8"
        )
        print(json.dumps(benchmarks, indent=2))


if __name__ == "__main__":
    main()
