#!/usr/bin/env bash
# Build ONLY jellyfin-ffmpeg 8.1.4-1 for Android ARM64 and overlay usr/opt/jellyfin/
# into the verified bundled runtime-native.tar.xz, keeping OpenSSL 3.5.10, SQLite 3.55.0,
# TLS certs, fonts, Mono helper, bin/dotnet, and all non-FFmpeg runtime files unchanged.
set -euo pipefail
export LC_ALL=C TZ=UTC

: "${ANDROID_NDK_HOME:?NDK r29 required}"
: "${INTEGRATION_DIR:?empty temporary output directory required}"
HERE=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
REPO_ROOT=$(cd -- "$HERE/.." && pwd)
ROOT=$(realpath -m "$INTEGRATION_DIR")
[[ ! -e "$ROOT" ]] || { echo "Output directory already exists" >&2; exit 1; }

WORK="$ROOT/work"
OUT="$ROOT/artifact"
mkdir -p "$WORK" "$OUT/evidence" "$OUT/usr"

TERMUX_REF=f652a35a54e709e2e24e7685f36ef17dc66cdab7
FFMPEG_REF=97f6b83c55a4049a96f6358a60c21da14e8b73b6
OPENSSL_REF=938b2b47eb2a7c2d12fd0f23aa14b560249883ca

TC="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64"
export PATH="$TC/bin:$PATH"
grep -Eq '^Pkg.Revision[[:space:]]*=[[:space:]]*29\.0\.14206865[[:space:]]*$' "$ANDROID_NDK_HOME/source.properties"

# 1. Verify and extract the existing bundled runtime-native.tar.xz as the immutable base.
python3 - "$REPO_ROOT" "$OUT/usr" <<'PY'
import hashlib, json, os, sys, tarfile
repo, dest = sys.argv[1], sys.argv[2]
manifest = json.load(open(os.path.join(repo, "app/src/main/assets/runtime-bundle-manifest.json"), encoding="utf-8"))
rec = next(a for a in manifest["archives"] if a["id"] == "native")
src = os.path.join(repo, "app/src/main/assets", rec["parts"][0]["name"])
h = hashlib.sha256()
with open(src, "rb") as f:
    for chunk in iter(lambda: f.read(1024 * 1024), b""):
        h.update(chunk)
assert h.hexdigest().lower() == rec["archiveSha256"].lower(), f"base native sha256 mismatch: {h.hexdigest()}"
with tarfile.open(src, mode="r:xz") as tf:
    tf.extractall(dest, filter="tar")
print(f"VERIFIED base runtime-native.tar.xz ({rec['archiveSha256']})")
PY

# 2. Download ONLY Termux codec/filter headers & libraries (no dotnet packages required).
APTROOT="$WORK/apt"
mkdir -p "$APTROOT/lists/partial" "$APTROOT/archives/partial" "$APTROOT/keys" "$WORK/extract"
touch "$APTROOT/status"
for key in agnostic-apollo grimler kcubeterm landfillbaby mradityaalok 2096779623 thunder-coding termux-autobuilds; do
  curl -fsSL --proto '=https' --retry 3 "https://raw.githubusercontent.com/termux/termux-packages/$TERMUX_REF/packages/termux-keyring/$key.gpg" -o "$APTROOT/keys/$key.gpg"
done
cat "$APTROOT"/keys/*.gpg > "$APTROOT/termux.gpg"
chmod 644 "$APTROOT/termux.gpg"
printf 'deb [arch=aarch64 signed-by=%s] https://packages.termux.dev/apt/termux-main stable main\n' "$APTROOT/termux.gpg" > "$APTROOT/sources.list"
apt_opts=(-o APT::Architecture=aarch64 -o APT::Architectures=aarch64 -o "Dir::Etc::sourcelist=$APTROOT/sources.list" -o Dir::Etc::sourceparts=- -o "Dir::State::status=$APTROOT/status" -o "Dir::State::lists=$APTROOT/lists" -o "Dir::Cache::archives=$APTROOT/archives" -o Debug::NoLocking=true -o APT::Get::List-Cleanup=false)
apt-get "${apt_opts[@]}" update
packages=(libchromaprint fontconfig freetype fribidi harfbuzz libandroid-glob libass libbluray libbz2 libdav1d libgmp libiconv liblzma libmp3lame libopenmpt libopus libsrt libtheora libvorbis libvpx libwebp libx264 libx265 libxml2 libzimg ocl-icd opencl-headers openssl svt-av1 zlib)
apt-get "${apt_opts[@]}" --yes --download-only --no-install-recommends install "${packages[@]}"
for deb in "$APTROOT"/archives/*.deb; do
  dpkg-deb -f "$deb" Package Version Architecture | tr '\n' ' ' >> "$OUT/evidence/termux-ffmpeg-deps.txt"
  printf ' %s\n' "$(sha256sum "$deb" | cut -d' ' -f1)" >> "$OUT/evidence/termux-ffmpeg-deps.txt"
  dpkg-deb -x "$deb" "$WORK/extract"
done
DEPS="$WORK/extract/data/data/com.termux/files/usr"

# 3. Map Termux prefix path for .pc files / linker scripts during build only.
TERMUX_PREFIX=/data/data/com.termux/files/usr
[[ ! -e "$TERMUX_PREFIX" && ! -L "$TERMUX_PREFIX" ]]
sudo mkdir -p "$(dirname "$TERMUX_PREFIX")"
sudo ln -s "$DEPS" "$TERMUX_PREFIX"
trap 'sudo rm -f "$TERMUX_PREFIX"' EXIT

# 4. Build matching OpenSSL 3.5.10 headers + SONAME libs strictly as FFmpeg build prefix
#    (keeps existing runtime-native.tar.xz libssl.so.3/libcrypto.so.3 unchanged).
git init -q "$WORK/openssl"
git -C "$WORK/openssl" remote add origin https://github.com/openssl/openssl.git
git -C "$WORK/openssl" -c protocol.file.allow=never fetch --depth 1 --no-tags origin "$OPENSSL_REF"
git -C "$WORK/openssl" checkout --quiet --detach FETCH_HEAD
[[ $(git -C "$WORK/openssl" rev-parse HEAD) == "$OPENSSL_REF" ]]
python3 - "$WORK/openssl/Configurations/15-android.conf" <<'PYCONFIG'
from pathlib import Path
import sys
p = Path(sys.argv[1])
s = p.read_text()
old = 'shared_extension => ".so",'
new = r'shared_extension => ".so.\$(SHLIB_VERSION_NUMBER)",'
assert s.count(old) == 1
p.write_text(s.replace(old, new))
PYCONFIG
SSL="$WORK/ssl"
(cd "$WORK/openssl"; export ANDROID_NDK_ROOT="$ANDROID_NDK_HOME"; ./Configure android-arm64 -D__ANDROID_API__=24 shared no-tests --prefix="$SSL" --libdir=lib -fPIC -Wl,-z,max-page-size=16384; make -j"${BUILD_JOBS:-$(nproc)}"; make install_sw)

# 5. Checkout jellyfin-ffmpeg v8.1.4-1, apply upstream patch series + Fishbowl HLS patch.
git init -q "$WORK/ffmpeg"
git -C "$WORK/ffmpeg" remote add origin https://github.com/jellyfin/jellyfin-ffmpeg.git
git -C "$WORK/ffmpeg" -c protocol.file.allow=never fetch --depth 1 --no-tags origin "$FFMPEG_REF"
git -C "$WORK/ffmpeg" checkout --quiet --detach FETCH_HEAD
[[ $(git -C "$WORK/ffmpeg" rev-parse HEAD) == "$FFMPEG_REF" ]]
(cd "$WORK/ffmpeg"
  while IFS= read -r patch || [[ -n "$patch" ]]; do
    patch=${patch%%#*}; [[ -z "${patch//[[:space:]]/}" ]] && continue
    git apply --whitespace=nowarn "debian/patches/$patch"
  done < debian/patches/series
  git apply --check "$HERE/../patches/ffmpeg-mediacodec-hls.patch"
  git apply "$HERE/../patches/ffmpeg-mediacodec-hls.patch"
)

# 6. Build FFmpeg 8.1.4-1 into isolated prefix (Vulkan stays disabled).
FF_OUT="$WORK/ffmpeg-out"
export OPENSSL_PREFIX="$SSL" DEPS_PREFIX="$DEPS" FFMPEG_SRC="$WORK/ffmpeg" BUILD_DIR="$WORK/ffmpeg-build" OUT_PREFIX="$FF_OUT"
bash "$HERE/build-ffmpeg-mediacodec.sh"
cp "$BUILD_DIR/config_components.h" "$BUILD_DIR/config.h" "$BUILD_DIR/ffbuild/config.mak" "$OUT/evidence/"

# 7. Strip build-time residue inside FF_OUT before overlaying ONLY usr/opt/jellyfin/.
rm -rf "$FF_OUT/include" "$FF_OUT/share" "$FF_OUT/lib/pkgconfig"
find "$FF_OUT" -type f -name '*.a' -print -delete
find "$FF_OUT" -type f \( -name 'ffmpeg' -o -name 'ffprobe' -o -name '*.so' -o -name '*.so.*' \) -print0 | xargs -0 "$TC/bin/llvm-strip" --strip-unneeded

# 8. Replace ONLY usr/opt/jellyfin/ in the base native tree and verify 16 KiB ELF + DT_NEEDED closure.
rm -rf "$OUT/usr/opt/jellyfin"
mkdir -p "$OUT/usr/opt/jellyfin"
cp -a "$FF_OUT/." "$OUT/usr/opt/jellyfin/"

# Fail closed if any FFmpeg/FFprobe binary or library fails 16 KiB ELF verification.
python3 "$HERE/verify-android-elf.py" --readelf "$TC/bin/llvm-readelf" --executable \
  "$OUT/usr/opt/jellyfin/bin/ffmpeg" "$OUT/usr/opt/jellyfin/bin/ffprobe"
find "$OUT/usr/opt/jellyfin/lib" -maxdepth 1 -type f -name '*.so*' -print0 | \
  xargs -0 python3 "$HERE/verify-android-elf.py" --readelf "$TC/bin/llvm-readelf"

# Fail closed if any DT_NEEDED library from FFmpeg is missing from base runtime-native lib/ or NDK system libs.
python3 - "$TC/bin/llvm-readelf" "$OUT/usr" "$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/sysroot/usr/lib/aarch64-linux-android/24" <<'PY' | tee "$OUT/evidence/ffmpeg-dt-needed-audit.txt"
import os, re, subprocess, sys
readelf, usr, syslib = sys.argv[1], sys.argv[2], sys.argv[3]
search_dirs = [os.path.join(usr, "opt/jellyfin/lib"), os.path.join(usr, "lib"), syslib]
available = set()
for d in search_dirs:
    if os.path.isdir(d):
        available.update(os.listdir(d))
# Standard Android platform/APEX runtime libs resolved via linker namespace
platform_ok = {"libmediandk.so", "liblog.so", "libdl.so", "libc.so", "libm.so", "libz.so", "libandroid.so", "libc++_shared.so", "libstdc++.so", "libOpenSLES.so", "libEGL.so", "libGLESv2.so"}
targets = [os.path.join(usr, "opt/jellyfin/bin/ffmpeg"), os.path.join(usr, "opt/jellyfin/bin/ffprobe")]
for fn in sorted(os.listdir(os.path.join(usr, "opt/jellyfin/lib"))):
    p = os.path.join(usr, "opt/jellyfin/lib", fn)
    if os.path.isfile(p) and not os.path.islink(p) and ".so" in fn:
        targets.append(p)
missing = []
for t in targets:
    out = subprocess.check_output([readelf, "-d", t], text=True)
    for m in re.finditer(r"\(NEEDED\)\s+Shared library:\s+\[([^\]]+)\]", out):
        lib = m.group(1)
        if lib not in available and lib not in platform_ok:
            missing.append((os.path.basename(t), lib))
if missing:
    for binname, lib in sorted(set(missing)):
        print(f"MISSING_DT_NEEDED: {binname} -> {lib}")
    sys.exit(1)
print(f"VERIFIED: all DT_NEEDED entries resolved across {len(targets)} FFmpeg binaries/libs")
PY

"$TC/bin/llvm-readelf" -d "$OUT/usr/opt/jellyfin/lib/libavformat.so" | tee "$OUT/evidence/ffmpeg-ssl-linkage.txt"
grep -q 'libssl.so.3' "$OUT/evidence/ffmpeg-ssl-linkage.txt"

# Verify immutable base files are still present.
for must in bin/dotnet etc/tls/cert.pem etc/fonts/fonts.conf lib/libe_sqlite3.so lib/libssl.so.3 lib/libcrypto.so.3 lib/.fishbowl-sqlite-3.55.0 lib/.fishbowl-openssl-3.5.10; do
  test -e "$OUT/usr/$must" || { echo "Missing base file: $must" >&2; exit 1; }
done

# 9. Repack deterministic runtime-native.tar.xz matching package-offline-runtime.py.
python3 - "$OUT/usr" "$OUT" <<'PY'
import hashlib, json, os, subprocess, sys, tarfile
usr_dir, out_dir = sys.argv[1], sys.argv[2]
MTIME_EPOCH = 1798070400
tar_path = os.path.join(out_dir, "runtime-native.tar")
xz_path = os.path.join(out_dir, "runtime-native.tar.xz")
items = []
for dp, dns, fns in os.walk(usr_dir, followlinks=False):
    dns.sort(); fns.sort()
    for name in dns + fns:
        p = os.path.join(dp, name)
        rel = os.path.relpath(p, usr_dir).replace(os.sep, "/")
        items.append((rel, p))
items.sort(key=lambda x: x[0])
raw_bytes = 0
with tarfile.open(tar_path, "w", format=tarfile.PAX_FORMAT) as tf:
    for rel, p in items:
        ti = tf.gettarinfo(p, arcname=rel)
        ti.uid = 0; ti.gid = 0; ti.uname = ""; ti.gname = ""; ti.mtime = MTIME_EPOCH
        if os.path.islink(p):
            tf.addfile(ti)
        elif os.path.isfile(p):
            with open(p, "rb") as f:
                tf.addfile(ti, f)
            raw_bytes += ti.size
        else:
            tf.addfile(ti)
subprocess.run(["xz", "-7", "-f", tar_path], check=True)
subprocess.run(["xz", "-t", xz_path], check=True)
h = hashlib.sha256()
with open(xz_path, "rb") as f:
    for chunk in iter(lambda: f.read(1024 * 1024), b""):
        h.update(chunk)
meta = {
    "id": "native",
    "ffmpegVersion": "8.1.4-1",
    "ffmpegCommit": "97f6b83c55a4049a96f6358a60c21da14e8b73b6",
    "extraVersion": "Jellyfin-Fishbowl-8.1.4-1",
    "archiveSha256": h.hexdigest(),
    "compressedBytes": os.path.getsize(xz_path),
    "uncompressedBytes": raw_bytes,
    "entryCount": len(items),
}
with open(os.path.join(out_dir, "native-overlay-meta.json"), "w", encoding="utf-8") as f:
    json.dump(meta, f, indent=2)
    f.write("\n")
print(json.dumps(meta, indent=2))
PY
