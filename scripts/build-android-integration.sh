#!/usr/bin/env bash
# Build isolated, non-installing Android runtime candidate. Never builds an APK.
set -euo pipefail
export LC_ALL=C TZ=UTC
: "${ANDROID_NDK_HOME:?NDK r29 required}"
: "${INTEGRATION_DIR:?empty temporary output directory required}"
HERE=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
ROOT=$(realpath -m "$INTEGRATION_DIR")
[[ ! -e "$ROOT" ]] || { echo "Output directory already exists" >&2; exit 1; }
WORK="$ROOT/work"
OUT="$ROOT/artifact"
mkdir -p "$WORK" "$OUT/evidence" "$OUT/source" "$OUT/usr"
TERMUX_REF=f652a35a54e709e2e24e7685f36ef17dc66cdab7
FFMPEG_REF=7250de8375a4959ac1c25c139ce9789fdac199fb
OPENSSL_REF=938b2b47eb2a7c2d12fd0f23aa14b560249883ca
SQLITE_SHA3=d1ae05ff834bde94ce8d795034d3727ea12fae09711b96703539ba580b824214
TC="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64"
CC="$TC/bin/aarch64-linux-android24-clang"
export PATH="$TC/bin:$PATH"
grep -Eq '^Pkg.Revision[[:space:]]*=[[:space:]]*29\.0\.14206865[[:space:]]*$' "$ANDROID_NDK_HOME/source.properties"
checkout() {
  local url=$1 ref=$2 dest=$3
  git init -q "$dest"
  git -C "$dest" remote add origin "$url"
  git -C "$dest" -c protocol.file.allow=never fetch --depth 1 --no-tags origin "$ref"
  git -C "$dest" checkout --quiet --detach FETCH_HEAD
  [[ $(git -C "$dest" rev-parse HEAD) == "$ref" ]]
  git -C "$dest" archive --format=tar --prefix="$(basename "$dest")/" "$ref" | gzip -n > "$OUT/source/$(basename "$dest").tar.gz"
  printf '%s %s\n' "$url" "$ref" >> "$OUT/evidence/source-revisions.txt"
}
# The APT repository's signed metadata authenticates package bytes. Use only the
# published Termux keys at the pinned source revision, never host APT trust.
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
# Exact Android/Bionic runtime versions; fail rather than silently substituting Linux/glibc.
packages=(dotnet-host-10.0=10.0.16-2 dotnet-hostfxr-10.0=10.0.16-2 dotnet-runtime-10.0=10.0.16-2 aspnetcore-runtime-10.0=10.0.16-2
libesqlite3 libskiasharp libchromaprint fontconfig freetype fribidi harfbuzz libandroid-glob libass libbluray libbz2 libdav1d libgmp libiconv liblzma libmp3lame libopenmpt libopus libsrt libtheora libvorbis libvpx libwebp libx264 libx265 libxml2 libzimg ocl-icd opencl-headers openssl svt-av1 zlib)
apt-get "${apt_opts[@]}" --yes --download-only --no-install-recommends install "${packages[@]}"
for deb in "$APTROOT"/archives/*.deb; do
  dpkg-deb -f "$deb" Package Version Architecture | tr '\n' ' ' >> "$OUT/evidence/termux-packages.txt"
  printf ' %s\n' "$(sha256sum "$deb" | cut -d' ' -f1)" >> "$OUT/evidence/termux-packages.txt"
  # Extract only, never execute Termux maintainer scripts or ARM binaries on host.
  dpkg-deb -x "$deb" "$WORK/extract"
done
DEPS="$WORK/extract/data/data/com.termux/files/usr"
[[ -d "$DEPS/lib/dotnet/shared/Microsoft.NETCore.App/10.0.16" ]]
[[ -d "$DEPS/lib/dotnet/shared/Microsoft.AspNetCore.App/10.0.16" ]]
test -f "$DEPS/lib/libe_sqlite3.so"
printf "%s\n" "Termux Bionic .NET/ASP.NET 10.0.16-2: downloaded and staged" > "$OUT/evidence/dotnet-status.txt"
# Termux's .pc files and linker scripts use absolute prefix paths. Provide the
# exact prefix in the isolated hosted runner; never overwrite a real install.
TERMUX_PREFIX=/data/data/com.termux/files/usr
[[ ! -e "$TERMUX_PREFIX" && ! -L "$TERMUX_PREFIX" ]]
sudo mkdir -p "$(dirname "$TERMUX_PREFIX")"
sudo ln -s "$DEPS" "$TERMUX_PREFIX"
trap 'sudo rm -f "$TERMUX_PREFIX"' EXIT
cp -a "$DEPS/." "$OUT/usr/"
# SSL 3.5 LTS in a separate build prefix, preserving any .so.4 dependency.
checkout https://github.com/openssl/openssl.git "$OPENSSL_REF" "$WORK/openssl"
# Android upstream defaults to unversioned SONAMEs. Preserve OpenSSL 3's
# SONAME (as Termux does) so it can coexist with libssl/libcrypto 4.x.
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
git -C "$WORK/openssl" diff > "$OUT/source/openssl-android-soname.patch"
SSL="$WORK/ssl"
(cd "$WORK/openssl"; export ANDROID_NDK_ROOT="$ANDROID_NDK_HOME"; ./Configure android-arm64 -D__ANDROID_API__=24 shared no-tests --prefix="$SSL" --libdir=lib -fPIC -Wl,-z,max-page-size=16384; make -j"${BUILD_JOBS:-$(nproc)}"; make install_sw)
for soname in libssl.so.3 libcrypto.so.3; do
  python3 "$HERE/verify-android-elf.py" --readelf "$TC/bin/llvm-readelf" "$SSL/lib/$soname"
  "$TC/bin/llvm-readelf" -d "$SSL/lib/$soname" | grep -F "[$soname]"
  cp -L "$SSL/lib/$soname" "$OUT/usr/lib/$soname"
done
printf "%s\n" "OpenSSL 3.5.10 shared Android libraries compiled, verified SONAMEs" > "$OUT/evidence/openssl-status.txt"
# Build the SQLitePCLRaw native ABI, not merely the sqlite3 CLI.
curl -fsSL --proto '=https' --retry 3 https://www.sqlite.org/2026/sqlite-amalgamation-3550000.zip -o "$WORK/sqlite.zip"
python3 - "$WORK" "$SQLITE_SHA3" <<'PY'
import hashlib, pathlib, sys, zipfile
root=pathlib.Path(sys.argv[1])
archive=root/'sqlite.zip'
assert hashlib.sha3_256(archive.read_bytes()).hexdigest()==sys.argv[2], 'SQLite source digest mismatch'
with zipfile.ZipFile(archive) as z:
    for name in ['sqlite3.c','sqlite3.h','sqlite3ext.h']:
        (root/name).write_bytes(z.read('sqlite-amalgamation-3550000/'+name))
PY
cp "$WORK/sqlite.zip" "$OUT/source/"
# SQLitePCLRaw includes four non-encrypting API compatibility stubs.
# Match upstream's SQLITE_ERROR behavior; never accept or emulate encryption.
STUB_REF=cd2922b8867e4360f0976601414bd24a3ad613d8
curl -fsSL --proto '=https' --retry 3 "https://raw.githubusercontent.com/ericsink/cb/$STUB_REF/stubs/stubs.c" -o "$WORK/sqlite-stubs.c"
[[ $(git hash-object "$WORK/sqlite-stubs.c") == eb1df174cb58a14ce3ed7dc54643a4e04bf78444 ]]
cp "$WORK/sqlite-stubs.c" "$OUT/source/"
printf '%s %s\n' "https://github.com/ericsink/cb" "$STUB_REF" >> "$OUT/evidence/source-revisions.txt"
flags=(-O2 -DNDEBUG -DSQLITE_OS_UNIX -DSQLITE_THREADSAFE=1 -DSQLITE_ENABLE_COLUMN_METADATA -DSQLITE_ENABLE_FTS3_PARENTHESIS -DSQLITE_ENABLE_FTS4 -DSQLITE_ENABLE_FTS5 -DSQLITE_ENABLE_JSON1 -DSQLITE_ENABLE_MATH_FUNCTIONS -DSQLITE_ENABLE_RTREE -DSQLITE_ENABLE_SNAPSHOT -DSQLITE_DEFAULT_FOREIGN_KEYS=1)
printf '%s\n' "${flags[@]}" > "$OUT/evidence/sqlite-compile-flags.txt"
"$CC" "${flags[@]}" -fPIC -shared -Wl,-soname,libe_sqlite3.so -Wl,-z,max-page-size=16384 "$WORK/sqlite3.c" "$WORK/sqlite-stubs.c" -lm -ldl -o "$WORK/libe_sqlite3.so"
python3 "$HERE/verify-android-elf.py" --readelf "$TC/bin/llvm-readelf" "$WORK/libe_sqlite3.so"
for lib in "$DEPS/lib/libe_sqlite3.so" "$WORK/libe_sqlite3.so"; do
  "$TC/bin/llvm-nm" -D --defined-only "$lib" | awk '$NF ~ /^sqlite3_/ {print $NF}' | sort -u > "$WORK/$(basename "$(dirname "$lib")")-sqlite-exports.txt"
done
comm -23 "$WORK/lib-sqlite-exports.txt" "$WORK/work-sqlite-exports.txt" > "$OUT/evidence/sqlite-missing-exports.txt"
test ! -s "$OUT/evidence/sqlite-missing-exports.txt"
cp "$WORK/libe_sqlite3.so" "$OUT/usr/lib/libe_sqlite3.so"
sha256sum "$OUT/usr/lib/libe_sqlite3.so" | cut -d" " -f1 > "$OUT/usr/lib/.fishbowl-sqlite-3.55.0"
printf "%s\n" "SQLite 3.55.0 libe_sqlite3 compiled; all prior SQLite exports present" > "$OUT/evidence/sqlite-provider-status.txt"
# Jellyfin's downstream patch series supplies filters not present in stock FFmpeg.
checkout https://github.com/jellyfin/jellyfin-ffmpeg.git "$FFMPEG_REF" "$WORK/ffmpeg"
(cd "$WORK/ffmpeg"; while IFS= read -r patch || [[ -n "$patch" ]]; do
  patch=${patch%%#*}; [[ -z "${patch//[[:space:]]/}" ]] && continue
  git apply --whitespace=nowarn "debian/patches/$patch"
done < debian/patches/series
# Keep SPS/PPS (or VPS/SPS/PPS) prepended on every H.264/HEVC MediaCodec keyframe packet
# so MPEG-TS HLS segments stay standalone-decodable on Codec2 devices (e.g. Qualcomm SM6450).
git apply --check "$HERE/../patches/ffmpeg-mediacodec-hls.patch"
git apply "$HERE/../patches/ffmpeg-mediacodec-hls.patch")
export OPENSSL_PREFIX="$SSL" DEPS_PREFIX="$DEPS" FFMPEG_SRC="$WORK/ffmpeg" BUILD_DIR="$WORK/ffmpeg-build" OUT_PREFIX="$OUT/usr/opt/jellyfin"
bash "$HERE/build-ffmpeg-mediacodec.sh"
cp "$BUILD_DIR/config_components.h" "$BUILD_DIR/config.h" "$BUILD_DIR/ffbuild/config.mak" "$OUT/evidence/"
python3 "$HERE/verify-android-elf.py" --readelf "$TC/bin/llvm-readelf" --executable "$OUT_PREFIX/bin/ffmpeg" "$OUT_PREFIX/bin/ffprobe" "$DEPS/lib/dotnet/dotnet"
# Remove unversioned Termux .so symlinks that shadow Android /system/lib64 libraries
# (e.g. libEGL.so -> eglDestroySyncKHR in libgui.so; liblzma.so -> Xzs_Construct in libunwindstack.so).
python3 "$HERE/prune-system-shadow-links.py" --readelf "$TC/bin/llvm-readelf" --usr "$OUT/usr" --evidence "$OUT/evidence/removed-system-shadow-symlinks.txt"
# Remove unused compile-time static archives (e.g. 675 MB libcoreclr_static.a) that bloat runtime footprint.
find "$OUT/usr" -type f -name '*.a' -print -delete > "$OUT/evidence/removed-static-archives.txt"
# Remove verified build-time headers, pkgconfig/cmake metadata, docs/examples, Python residue, and unused dev CLI tools.
python3 "$HERE/prune-runtime-artifacts.py" --usr "$OUT/usr" --readelf "$TC/bin/llvm-readelf" --evidence "$OUT/evidence/pruned-artifacts.txt"
# Prove FFmpeg loaded the intended SSL ABI at link time (not Android runtime performance).
"$TC/bin/llvm-readelf" -d "$OUT_PREFIX/lib/libavformat.so" | tee "$OUT/evidence/ffmpeg-ssl-linkage.txt"
grep -q 'libssl.so.3' "$OUT/evidence/ffmpeg-ssl-linkage.txt"
printf '%s\n' 'FFmpeg 8.1.3-2; .NET/ASP.NET 10.0.16 Termux Bionic; OpenSSL 3.5.10; SQLite 3.55.0 libe_sqlite3' 'DEVICE AND APK VALIDATION NOT PERFORMED; NOT FOR INSTALLATION' > "$OUT/evidence/status.txt"
cp "$HERE/build-android-integration.sh" "$HERE/build-ffmpeg-mediacodec.sh" "$HERE/verify-android-elf.py" "$HERE/prune-system-shadow-links.py" "$HERE/../patches/ffmpeg-mediacodec-hls.patch" "$OUT/source/"
(cd "$OUT"; find . -type f ! -name SHA256SUMS -print0 | sort -z | xargs -0 sha256sum > SHA256SUMS; sha256sum -c SHA256SUMS > /dev/null)
