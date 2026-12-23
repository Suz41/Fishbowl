#!/usr/bin/env bash
# Experimental standalone Android candidate. Never installs/replaces Fishbowl's runtime.
# Build from exact checked upstream Git objects and verify SQLite release archive digest.
set -euo pipefail
export LC_ALL=C TZ=UTC
SCRIPT_DIR=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
MODE=${1:-}
case "$MODE" in
  ffmpeg7) FFMPEG_REF=d4590e12452f94d40e413caecb34b08de608353b; FFMPEG_TAG=v7.1.4-3 ;;
  ffmpeg8) FFMPEG_REF=7250de8375a4959ac1c25c139ce9789fdac199fb; FFMPEG_TAG=v8.1.3-2 ;;
  sqlite) ;;
  *) echo 'Usage: build-native-candidate.sh ffmpeg7|ffmpeg8|sqlite' >&2; exit 2 ;;
esac
X264_REF=31e19f92f00c7003fa115047ce50978bc98c3a0d
OPENSSL_REF=938b2b47eb2a7c2d12fd0f23aa14b560249883ca
SQLITE_SHA3=d1ae05ff834bde94ce8d795034d3727ea12fae09711b96703539ba580b824214
: "${ANDROID_NDK_HOME:?NDK r29 is required}"
: "${CANDIDATE_DIR:?Set CANDIDATE_DIR to a new, empty directory}"
NDK_VERSION=29.0.14206865
API=24
TC="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64"
BIN="$TC/bin"
CC="$BIN/aarch64-linux-android${API}-clang"
CXX="$BIN/aarch64-linux-android${API}-clang++"
READELF="$BIN/llvm-readelf"
JOBS=${BUILD_JOBS:-$(nproc)}
[[ "$JOBS" =~ ^[1-9][0-9]*$ ]] || { echo 'Invalid BUILD_JOBS' >&2; exit 2; }
grep -Eq "^Pkg.Revision[[:space:]]*=[[:space:]]*${NDK_VERSION//./\\.}[[:space:]]*$" "$ANDROID_NDK_HOME/source.properties" || { echo 'Incorrect NDK revision' >&2; exit 1; }
for tool in "$CC" "$CXX" "$READELF" "$BIN/llvm-ar" "$BIN/llvm-ranlib"; do
  [[ -x "$tool" ]] || { echo "Missing tool: $tool" >&2; exit 1; }
done
mkdir -p "$CANDIDATE_DIR"
ROOT=$(cd "$CANDIDATE_DIR" && pwd)
[[ -z $(find "$ROOT" -mindepth 1 -maxdepth 1 -print -quit) ]] || { echo 'CANDIDATE_DIR must be empty' >&2; exit 1; }
WORK="$ROOT/work"
OUT="$ROOT/artifact"
DEPS="$WORK/deps"
mkdir -p "$WORK" "$DEPS" "$OUT/bin" "$OUT/lib" "$OUT/evidence" "$OUT/source"
export PATH="$BIN:$PATH"
# Never resolve host x86 pkg-config metadata.
export PKG_CONFIG_PATH= PKG_CONFIG_LIBDIR="$DEPS/lib/pkgconfig:$DEPS/share/pkgconfig"
unset PKG_CONFIG_SYSROOT_DIR

checkout() {
  local url=$1 ref=$2 dest=$3
  git init -q "$dest"
  git -C "$dest" remote add origin "$url"
  git -C "$dest" -c protocol.file.allow=never fetch --depth 1 --no-tags origin "$ref"
  git -C "$dest" checkout --quiet --detach FETCH_HEAD
  [[ $(git -C "$dest" rev-parse HEAD) == "$ref" ]] || { echo 'Source pin mismatch' >&2; exit 1; }
  git -C "$dest" archive --format=tar --prefix="$(basename "$dest")/" "$ref" | gzip -n > "$OUT/source/$(basename "$dest").tar.gz"
  printf '%s %s\n' "$url" "$ref" >> "$OUT/evidence/source-revisions.txt"
}

if [[ "$MODE" == sqlite ]]; then
  ZIP="$WORK/sqlite-amalgamation-3550000.zip"
  curl --fail --location --proto '=https' --tlsv1.2 --retry 3 --output "$ZIP" 'https://www.sqlite.org/2026/sqlite-amalgamation-3550000.zip'
  python3 - "$ZIP" "$SQLITE_SHA3" "$WORK" <<'PY'
import hashlib, pathlib, sys, zipfile
path, digest, destination = sys.argv[1:]
if hashlib.sha3_256(pathlib.Path(path).read_bytes()).hexdigest() != digest:
    raise SystemExit("SQLite source SHA3 mismatch")
with zipfile.ZipFile(path) as z:
    for name in ("sqlite3.c", "sqlite3.h", "sqlite3ext.h", "shell.c"):
        (pathlib.Path(destination) / name).write_bytes(z.read("sqlite-amalgamation-3550000/" + name))
PY
  cp "$ZIP" "$OUT/source/"
  printf 'SQLite 3.55.0 archive SHA3-256 %s\n' "$SQLITE_SHA3" > "$OUT/evidence/source-revisions.txt"
  flags=(-O2 -DSQLITE_THREADSAFE=1 -DSQLITE_ENABLE_FTS5 -DSQLITE_ENABLE_FTS3 -DSQLITE_ENABLE_FTS4 -DSQLITE_ENABLE_RTREE -DSQLITE_ENABLE_COLUMN_METADATA -DSQLITE_ENABLE_DBSTAT_VTAB -DSQLITE_ENABLE_UNLOCK_NOTIFY -DSQLITE_ENABLE_MATH_FUNCTIONS)
  printf '%s\n' "${flags[@]}" > "$OUT/evidence/sqlite-compile-flags.txt"
  "$CC" "${flags[@]}" -fPIC -shared -Wl,-soname,libsqlite3.so -Wl,-z,max-page-size=16384 "$WORK/sqlite3.c" -ldl -lm -o "$OUT/lib/libsqlite3.so"
  "$CC" "${flags[@]}" -fPIE -pie -Wl,-z,max-page-size=16384 "$WORK/sqlite3.c" "$WORK/shell.c" -ldl -lm -o "$OUT/bin/sqlite3"
  python3 "$SCRIPT_DIR/verify-android-elf.py" --readelf "$READELF" "$OUT/lib/libsqlite3.so"
  python3 "$SCRIPT_DIR/verify-android-elf.py" --readelf "$READELF" --executable "$OUT/bin/sqlite3"
else
  checkout https://github.com/mirror/x264.git "$X264_REF" "$WORK/x264"
  checkout https://github.com/openssl/openssl.git "$OPENSSL_REF" "$WORK/openssl"
  checkout https://github.com/jellyfin/jellyfin-ffmpeg.git "$FFMPEG_REF" "$WORK/ffmpeg"
  # Build PIC static dependencies to avoid changing the installed runtime's libssl ABI.
  (cd "$WORK/x264"; CC="$CC" CXX="$CXX" AR="$BIN/llvm-ar" RANLIB="$BIN/llvm-ranlib" STRIP="$BIN/llvm-strip" \
    ./configure --host=aarch64-linux-android --prefix="$DEPS" --enable-static --enable-pic --disable-cli --disable-opencl; \
    make -j"$JOBS"; make install)
  (cd "$WORK/openssl"; export ANDROID_NDK_ROOT="$ANDROID_NDK_HOME"; \
    ./Configure android-arm64 -D__ANDROID_API__="$API" no-shared no-tests no-module --prefix="$DEPS" --libdir=lib -fPIC; \
    make -j"$JOBS"; make install_sw)
  mkdir "$WORK/ffmpeg-build"
  (cd "$WORK/ffmpeg-build"; \
    "$WORK/ffmpeg/configure" --prefix="$WORK/ffmpeg-install" --target-os=android --arch=aarch64 --enable-cross-compile \
    --cc="$CC" --cxx="$CXX" --ar="$BIN/llvm-ar" --nm="$BIN/llvm-nm" --ranlib="$BIN/llvm-ranlib" --strip="$BIN/llvm-strip" \
    --sysroot="$TC/sysroot" --extra-cflags="-O2 -I$DEPS/include" --extra-ldflags="-L$DEPS/lib -Wl,-z,max-page-size=16384" \
    --pkg-config-flags=--static --disable-autodetect --enable-static --disable-shared --enable-gpl --enable-version3 \
    --disable-doc --disable-debug --disable-ffplay --disable-indev=android_camera --disable-v4l2-m2m \
    --enable-jni --enable-mediacodec --enable-libx264 --enable-openssl --enable-zlib --extra-version=Jellyfin-Fishbowl-candidate; \
    for component in H264_MEDIACODEC_DECODER HEVC_MEDIACODEC_DECODER VP9_MEDIACODEC_DECODER H264_MEDIACODEC_ENCODER HEVC_MEDIACODEC_ENCODER LIBX264_ENCODER; do
      grep -qx "#define CONFIG_${component} 1" config_components.h || { echo "Missing $component" >&2; exit 1; }
    done; \
    cp config.h config_components.h ffbuild/config.mak "$OUT/evidence/"; \
    make -j"$JOBS" ffmpeg ffprobe; cp ffmpeg ffprobe "$OUT/bin/")
  python3 "$SCRIPT_DIR/verify-android-elf.py" --readelf "$READELF" --executable "$OUT/bin/ffmpeg" "$OUT/bin/ffprobe"
  printf 'Jellyfin FFmpeg %s\nOpenSSL 3.5.10 (static candidate)\n' "$FFMPEG_TAG" > "$OUT/evidence/component-versions.txt"
fi
printf 'NDK %s, API %s, mode %s\nAndroid runtime / real Jellyfin playback: NOT VERIFIED\n' "$NDK_VERSION" "$API" "$MODE" > "$OUT/evidence/status.txt"
cp "$SCRIPT_DIR/build-native-candidate.sh" "$SCRIPT_DIR/verify-android-elf.py" "$OUT/source/"
(cd "$OUT"; find . -type f ! -name SHA256SUMS -print0 | sort -z | xargs -0 sha256sum > SHA256SUMS; sha256sum -c SHA256SUMS)
echo "Candidate built at $OUT (not a deployable Fishbowl runtime)"
