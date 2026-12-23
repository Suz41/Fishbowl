#!/usr/bin/env bash
# Reproducible cross-compile recipe for standalone jellyfin-ffmpeg 8.1.3-2 on Android ARM64
# with NDK AMediaCodec enabled (no root or V4L2; runtime validation required).
#
# Run on Linux x86_64 or GitHub Actions ubuntu-latest (with Android NDK r29 installed).
# This script is a build blueprint; it does NOT run on Windows without WSL/Docker/Linux.
#
# Usage:
#   export ANDROID_NDK_HOME=/path/to/android-ndk-r29   # tested target: 29.0.14206865
#   export FFMPEG_SRC=/path/to/jellyfin-ffmpeg-8.1.3-2
#   export DEPS_PREFIX=/path/to/termux-arm64-prefix    # headers/libs matching bundled runtime
#   export OUT_PREFIX=/path/to/out/opt/jellyfin
#   bash scripts/build-ffmpeg-mediacodec.sh

set -euo pipefail

: "${ANDROID_NDK_HOME:?Set ANDROID_NDK_HOME to Android NDK r29 (29.0.14206865)}"
: "${FFMPEG_SRC:?Set FFMPEG_SRC to extracted jellyfin-ffmpeg 8.1.3-2 source tree}"
: "${DEPS_PREFIX:?Set DEPS_PREFIX to ARM64 dependency prefix (x264/x265/dav1d/svtav1/vpx/ass/ssl/zimg/opencl)}"
: "${OUT_PREFIX:?Set OUT_PREFIX to output installation directory}"

API="${ANDROID_API:-24}"
HOST_TAG="${NDK_HOST_TAG:-linux-x86_64}"
TOOLCHAIN="${ANDROID_NDK_HOME}/toolchains/llvm/prebuilt/${HOST_TAG}"
CC="${TOOLCHAIN}/bin/aarch64-linux-android${API}-clang"
CXX="${TOOLCHAIN}/bin/aarch64-linux-android${API}-clang++"
AR="${TOOLCHAIN}/bin/llvm-ar"
NM="${TOOLCHAIN}/bin/llvm-nm"
RANLIB="${TOOLCHAIN}/bin/llvm-ranlib"
STRIP="${TOOLCHAIN}/bin/llvm-strip"
READELF="${TOOLCHAIN}/bin/llvm-readelf"
SYSROOT="${TOOLCHAIN}/sysroot"

for tool in "$CC" "$CXX" "$AR" "$STRIP" "$READELF"; do
  if [[ ! -x "$tool" ]]; then
    echo "Missing required NDK tool: $tool" >&2
    exit 1
  fi
done

if [[ ! -f "$FFMPEG_SRC/configure" ]]; then
  echo "Missing FFmpeg configure script under FFMPEG_SRC=$FFMPEG_SRC" >&2
  exit 1
fi

export PKG_CONFIG_LIBDIR="${OPENSSL_PREFIX:+${OPENSSL_PREFIX}/lib/pkgconfig:}${DEPS_PREFIX}/lib/pkgconfig:${DEPS_PREFIX}/share/pkgconfig"
export PKG_CONFIG_PATH=""

BUILD_DIR="${BUILD_DIR:-/tmp/fishbowl-ffmpeg-arm64-build}"
mkdir -p "$BUILD_DIR" "$OUT_PREFIX"
cd "$BUILD_DIR"

# Preserves Android-compatible external codec/filter flags from the prior 7.1.4 build
# and adds --enable-mediacodec and --enable-jni. Both upstream 8.1.3-2
# configure require JNI to compile MediaCodec; NDK mode can still be selected at runtime.
"$FFMPEG_SRC/configure" \
  --prefix="$OUT_PREFIX" \
  --target-os=android \
  --arch=aarch64 \
  --enable-cross-compile \
  --cc="$CC" \
  --cxx="$CXX" \
  --ar="$AR" \
  --nm="$NM" \
  --ranlib="$RANLIB" \
  --strip="$STRIP" \
  --sysroot="$SYSROOT" \
  --extra-cflags="-O2 -fPIC ${OPENSSL_PREFIX:+-I${OPENSSL_PREFIX}/include} -I${DEPS_PREFIX}/include" \
  --extra-ldflags="${OPENSSL_PREFIX:+-L${OPENSSL_PREFIX}/lib} -L${DEPS_PREFIX}/lib -Wl,-z,max-page-size=16384" \
  --extra-libs="-lmediandk -llog -ldl -landroid-glob" \
  --disable-static \
  --enable-shared \
  --extra-version=Jellyfin-Fishbowl-8.1.3-2 \
  --enable-gpl \
  --enable-version3 \
  --disable-ffplay \
  --disable-indevs \
  --disable-outdevs \
  --enable-indev=lavfi \
  --disable-debug \
  --disable-doc \
  --disable-sdl2 \
  --disable-libxcb \
  --disable-xlib \
  --enable-lto=auto \
  --enable-iconv \
  --enable-zlib \
  --enable-libfreetype \
  --enable-libfribidi \
  --enable-gmp \
  --enable-libxml2 \
  --enable-openssl \
  --enable-lzma \
  --enable-fontconfig \
  --enable-libharfbuzz \
  --enable-libvorbis \
  --enable-opencl \
  --enable-chromaprint \
  --enable-libdav1d \
  --enable-libass \
  --enable-libbluray \
  --enable-libmp3lame \
  --enable-libopus \
  --enable-libtheora \
  --enable-libvpx \
  --enable-libwebp \
  --enable-libopenmpt \
  --enable-libsrt \
  --enable-libsvtav1 \
  --enable-libx264 \
  --enable-libx265 \
  --enable-libzimg \
  --enable-neon \
  --disable-v4l2-m2m \
  --enable-jni \
  --enable-mediacodec \
  --disable-indev=android_camera \
  --disable-vulkan

make -j"${BUILD_JOBS:-$(nproc)}"
make install

echo "=== Verifying NDK MediaCodec linkage and SONAME compatibility ==="
LIBAVCODEC=$(find "$OUT_PREFIX/lib" -maxdepth 1 -name 'libavcodec.so*' -type f -print -quit)
if [[ -z "$LIBAVCODEC" ]]; then
  echo "libavcodec.so not produced under $OUT_PREFIX/lib" >&2
  exit 1
fi
"$READELF" -d "$LIBAVCODEC" | grep -E "NEEDED|SONAME"

# NDK MediaCodec can resolve libmediandk via dlopen, so its DT_NEEDED entry is
# not an appropriate hard gate. Check the actual generated component config.
for component in H264_MEDIACODEC_DECODER HEVC_MEDIACODEC_DECODER VP9_MEDIACODEC_DECODER H264_MEDIACODEC_ENCODER HEVC_MEDIACODEC_ENCODER LIBX264_ENCODER LIBX265_ENCODER LIBDAV1D_DECODER LIBSVTAV1_ENCODER LIBVPX_VP9_DECODER LIBOPUS_ENCODER SUBTITLES_FILTER ZSCALE_FILTER TONEMAPX_FILTER SCALE_OPENCL_FILTER TONEMAP_OPENCL_FILTER; do
  grep -qx "#define CONFIG_${component} 1" config_components.h || {
    echo "Missing required FFmpeg component: $component" >&2
    exit 1
  }
done

echo "=== Generating SHA256SUMS ==="
(cd "$OUT_PREFIX" && find bin lib -type f -print0 | sort -z | xargs -0 sha256sum > "$OUT_PREFIX/SHA256SUMS")

cat <<'EOF'
Build finished. Next mandatory on-device checks BEFORE enabling in encoding.xml:
  1. Stage binaries through StagedInstall (keep backup of prior opt/jellyfin).
  2. LD_LIBRARY_PATH=$PREFIX/opt/jellyfin/lib:$PREFIX/lib ffmpeg -decoders | grep mediacodec
  3. LD_LIBRARY_PATH=$PREFIX/opt/jellyfin/lib:$PREFIX/lib ffmpeg -encoders | grep mediacodec
  4. Decode H.264, HEVC Main10, and VP9 real fixtures with -xerror and verify frame counts + color metadata.
  5. Encode H.264 and HEVC test clips and verify HLS playback, seeking, and bitrate control.
  6. Confirm AV1 remains on libdav1d software fallback when no HW AV1 decoder exists.
  7. Confirm Jellyfin 12.4.0 backend patch actually passes *-mediacodec flags before enabling HardwareAccelerationType=mediacodec.
  8. Publish exact jellyfin-ffmpeg source commit + patches + build flags with any GPLv3/LGPL release artifact.
EOF

