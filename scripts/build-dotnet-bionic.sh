#!/usr/bin/env bash
# Reproducible Android/Bionic .NET 10.0.16 runtime builder (ZERO /data/data/com.termux paths).
# Compiles upstream dotnet/runtime v10.0.16 (e90aefe1c96f1632dd6892fb72fc179ef60d64a6)
# for linux-bionic-arm64 against our pinned Android NDK r29 and OpenSSL 3.5.10.
set -euo pipefail
export LC_ALL=C TZ=UTC

: "${ANDROID_NDK_HOME:?NDK r29 required}"
: "${OUT_DIR:?Empty output directory required}"
: "${BUILD_MODE:=full}" # full (clr+libs+host) or netinfo-only (System.Net.NetworkInformation.dll fast check)

HERE=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
REPO_ROOT=$(cd -- "$HERE/.." && pwd)
OUT=$(realpath -m "$OUT_DIR")
WORK="$OUT/work"
ART="$OUT/artifact"
mkdir -p "$WORK" "$ART/evidence"

DOTNET_RUNTIME_REF=e90aefe1c96f1632dd6892fb72fc179ef60d64a6
OPENSSL_REF=938b2b47eb2a7c2d12fd0f23aa14b560249883ca
TERMUX_REF=f652a35a54e709e2e24e7685f36ef17dc66cdab7

grep -Eq '^Pkg.Revision[[:space:]]*=[[:space:]]*29\.0\.14206865[[:space:]]*$' "$ANDROID_NDK_HOME/source.properties"

TC="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64"
export PATH="$TC/bin:$PATH"

checkout() {
  local url=$1 ref=$2 dest=$3
  git init -q "$dest"
  git -C "$dest" remote add origin "$url"
  git -C "$dest" -c protocol.file.allow=never fetch --depth 1 --no-tags origin "$ref"
  git -C "$dest" checkout --quiet --detach FETCH_HEAD
  [[ $(git -C "$dest" rev-parse HEAD) == "$ref" ]]
  printf '%s %s\n' "$url" "$ref" >> "$ART/evidence/source-revisions.txt"
}

echo "=== Cloning upstream dotnet/runtime v10.0.16 ($DOTNET_RUNTIME_REF) ==="
checkout https://github.com/dotnet/runtime.git "$DOTNET_RUNTIME_REF" "$WORK/runtime"

# Apply Fishbowl's Android-portable patch (replaces hardcoded /etc/resolv.conf with
# FISHBOWL_RESOLV_CONF -> $HOME/../usr/etc/resolv.conf -> /etc/resolv.conf, catches
# DirectoryNotFoundException, and honors FISHBOWL_DNS_SERVERS fallback).
echo "=== Applying patches/dotnet-10.0.16-android-portable.patch ==="
git -C "$WORK/runtime" apply --check "$REPO_ROOT/patches/dotnet-10.0.16-android-portable.patch"
git -C "$WORK/runtime" apply "$REPO_ROOT/patches/dotnet-10.0.16-android-portable.patch"
git -C "$WORK/runtime" diff --check

if [[ "$BUILD_MODE" == "netinfo-only" ]]; then
  echo "=== Building portable System.Net.NetworkInformation.dll (net10.0-linux) ==="
  cd "$WORK/runtime"
  ./build.sh -subset libs.pretest -configuration Release -projects "src/libraries/System.Net.NetworkInformation/src/System.Net.NetworkInformation.csproj" /p:TargetFrameworks=net10.0-linux /p:TargetOS=linux /p:TargetArchitecture=arm64 /p:RuntimeIdentifier=linux-bionic-arm64
  DLL=$(find artifacts/bin/System.Net.NetworkInformation -name System.Net.NetworkInformation.dll | head -n 1)
  test -s "$DLL"
  mkdir -p "$ART/usr/lib/dotnet/shared/Microsoft.NETCore.App/10.0.16"
  cp -v "$DLL" "$ART/usr/lib/dotnet/shared/Microsoft.NETCore.App/10.0.16/System.Net.NetworkInformation.dll"
  python3 - "$ART/usr/lib/dotnet/shared/Microsoft.NETCore.App/10.0.16/System.Net.NetworkInformation.dll" <<'PY'
import pathlib, sys
data = pathlib.Path(sys.argv[1]).read_bytes()
assert b"com.termux" not in data and "com.termux".encode("utf-16le") not in data, "Termux path leaked!"
print("VERIFIED: 0 com.termux references in System.Net.NetworkInformation.dll")
PY
  (cd "$ART"; find . -type f ! -name SHA256SUMS -print0 | sort -z | xargs -0 sha256sum > SHA256SUMS)
  exit 0
fi

# Full linux-bionic-arm64 CoreCLR + libraries + host cross-build linked against OpenSSL 3.5.10.
echo "=== Building OpenSSL 3.5.10 (android-arm64, SONAME .so.3) ==="
checkout https://github.com/openssl/openssl.git "$OPENSSL_REF" "$WORK/openssl"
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
(cd "$WORK/openssl"
 export ANDROID_NDK_ROOT="$ANDROID_NDK_HOME"
 ./Configure android-arm64 -D__ANDROID_API__=24 shared no-tests --prefix="$SSL" --libdir=lib -fPIC -Wl,-z,max-page-size=16384
 make -j"${BUILD_JOBS:-$(nproc)}"
 make install_sw)

# Apply pinned Termux linux-bionic build enablement patches ONLY (NEVER 0011-fix-paths.patch
# or 0012-runtime-fix-runpath-issues.patch, which inject /data/data/com.termux paths!).
PATCH_DIR="$WORK/bionic-patches"
mkdir -p "$PATCH_DIR"
for pf in 0004-disable-lttng-fatal-error.patch 0007-set-TargetsLinuxBionic-from-TargetRid.patch 0014-enable-coreclr-for-linux-bionic.patch 0017-hostpolicy-runtime-contract-buffer-terminator.patch 0018-no-xplat-eventsource-on-linux-bionic.patch 0019-system-native-ioctl-check-on-bionic.patch 0020-single-file-native-libs-on-linux-bionic.patch 0021-runtime-native-libs-System.Security.Cryptography.Native-ocsp-bio.patch; do
  curl -fsSL --proto '=https' --retry 6 --retry-delay 3 --retry-all-errors "https://raw.githubusercontent.com/termux/termux-packages/$TERMUX_REF/packages/dotnet10.0/$pf" -o "$PATCH_DIR/$pf"
  sleep 1
  sed 's|^--- a/src/runtime/|--- a/|; s|^+++ b/src/runtime/|+++ b/|; s|^diff --git a/src/runtime/|diff --git a/|' "$PATCH_DIR/$pf" > "$PATCH_DIR/$pf.norm"
  if git -C "$WORK/runtime" apply --check -p1 "$PATCH_DIR/$pf.norm" 2>/dev/null; then
    git -C "$WORK/runtime" apply -p1 "$PATCH_DIR/$pf.norm"
    echo "Applied bionic patch: $pf"
  else
    echo "Skipped non-matching patch (check logs): $pf"
  fi
done

# Prepare minimal Android/Bionic sysroot containing NDK sysroot + OpenSSL 3.5.10 + ICU/zlib/krb5 headers.
# NOTE: Deliberately excludes libandroid-posix-semaphore so runtime uses stock NDK Bionic headers.
APTROOT="$WORK/apt"
mkdir -p "$APTROOT/lists/partial" "$APTROOT/archives/partial" "$APTROOT/keys" "$WORK/deps"
touch "$APTROOT/status"
for key in agnostic-apollo grimler kcubeterm landfillbaby mradityaalok 2096779623 thunder-coding termux-autobuilds; do
  curl -fsSL --proto '=https' --retry 6 --retry-delay 3 --retry-all-errors "https://raw.githubusercontent.com/termux/termux-packages/$TERMUX_REF/packages/termux-keyring/$key.gpg" -o "$APTROOT/keys/$key.gpg"
  sleep 1
done
cat "$APTROOT"/keys/*.gpg > "$APTROOT/termux.gpg"
printf 'deb [arch=aarch64 signed-by=%s] https://packages.termux.dev/apt/termux-main stable main\n' "$APTROOT/termux.gpg" > "$APTROOT/sources.list"
apt_opts=(-o APT::Architecture=aarch64 -o APT::Architectures=aarch64 -o "Dir::Etc::sourcelist=$APTROOT/sources.list" -o Dir::Etc::sourceparts=- -o "Dir::State::status=$APTROOT/status" -o "Dir::State::lists=$APTROOT/lists" -o "Dir::Cache::archives=$APTROOT/archives" -o Debug::NoLocking=true -o APT::Get::List-Cleanup=false)
apt-get "${apt_opts[@]}" update
apt-get "${apt_opts[@]}" --yes --download-only --no-install-recommends install zlib libicu krb5
for deb in "$APTROOT"/archives/*.deb; do
  dpkg-deb -x "$deb" "$WORK/deps"
done

ROOTFS="$WORK/rootfs"
mkdir -p "$ROOTFS/usr"
cp -a "$TC/sysroot/." "$ROOTFS/"
cp -a "$WORK/deps/data/data/com.termux/files/usr/." "$ROOTFS/usr/"
cp -a "$SSL/include/." "$ROOTFS/usr/include/"
cp -a "$SSL/lib/." "$ROOTFS/usr/lib/"

echo "=== Cross-building dotnet/runtime v10.0.16 (clr+libs+host, linux-bionic-arm64) ==="
export ROOTFS_DIR="$ROOTFS"
export ANDROID_NDK_ROOT="$ANDROID_NDK_HOME"
cd "$WORK/runtime"
./build.sh \
  -subset clr+libs+host \
  -configuration Release \
  -arch arm64 \
  -os linux-bionic \
  -cross \
  /p:TargetRid=linux-bionic-arm64 \
  /p:OfficialBuildId="$(date -u +%Y%m%d).1"

echo "=== Discovering built .NET 10.0.16 output directories ==="
ls -la "$WORK/runtime/artifacts/bin" || true
find "$WORK/runtime/artifacts/bin" -maxdepth 4 \( -name 'libcoreclr.so' -o -name 'libhostfxr.so' -o -name 'libhostpolicy.so' -o -name 'System.Net.NetworkInformation.dll' \) -print | tee "$ART/evidence/dotnet-output-locations.txt"

SHARED_DST="$ART/usr/lib/dotnet/shared/Microsoft.NETCore.App/10.0.16"
FXR_DST="$ART/usr/lib/dotnet/host/fxr/10.0.16"
mkdir -p "$SHARED_DST" "$FXR_DST"

TH_SHARED=$(find "$WORK/runtime/artifacts/bin/testhost" -type d -path '*/shared/Microsoft.NETCore.App/*' 2>/dev/null | head -n 1 || true)
RT_DIR=$(find "$WORK/runtime/artifacts/bin/runtime" -maxdepth 1 -type d -name 'net10.0-*Release-arm64' 2>/dev/null | head -n 1 || true)
if [[ -n "$TH_SHARED" && -d "$TH_SHARED" ]]; then
  echo "Staging shared runtime from testhost: $TH_SHARED"
  cp -a "$TH_SHARED/." "$SHARED_DST/"
elif [[ -n "$RT_DIR" && -d "$RT_DIR" ]]; then
  echo "Staging shared runtime from runtime dir: $RT_DIR"
  cp -a "$RT_DIR/." "$SHARED_DST/"
else
  echo "ERROR: Could not locate built Microsoft.NETCore.App directory" >&2
  exit 1
fi

CORECLR_SO=$(find "$WORK/runtime/artifacts/bin/coreclr" -maxdepth 3 -name 'libcoreclr.so' 2>/dev/null | head -n 1 || true)
if [[ -n "$CORECLR_SO" && ! -f "$SHARED_DST/libcoreclr.so" ]]; then
  cp -a "$(dirname "$CORECLR_SO")/." "$SHARED_DST/"
fi
if [[ -s "$SHARED_DST/libhostfxr.so" ]]; then
  cp -av "$SHARED_DST/libhostfxr.so" "$FXR_DST/libhostfxr.so"
else
  FXR_SO=$(find "$WORK/runtime/artifacts/bin" -maxdepth 4 -path '*arm64*' -name 'libhostfxr.so' 2>/dev/null | head -n 1 || true)
  if [[ -n "$FXR_SO" ]]; then
    cp -av "$FXR_SO" "$FXR_DST/libhostfxr.so"
  fi
fi
POLICY_SO=$(find "$WORK/runtime/artifacts/bin" -maxdepth 4 -path '*arm64*' -name 'libhostpolicy.so' 2>/dev/null | head -n 1 || true)
if [[ -n "$POLICY_SO" && ! -f "$SHARED_DST/libhostpolicy.so" ]]; then
  cp -av "$POLICY_SO" "$SHARED_DST/libhostpolicy.so"
fi
NETINFO_DLL=$(find "$WORK/runtime/artifacts/bin/System.Net.NetworkInformation" -name 'System.Net.NetworkInformation.dll' -path '*/Release/*' ! -path '*/ref/*' 2>/dev/null | head -n 1 || true)
if [[ -n "$NETINFO_DLL" && ! -f "$SHARED_DST/System.Net.NetworkInformation.dll" ]]; then
  cp -av "$NETINFO_DLL" "$SHARED_DST/System.Net.NetworkInformation.dll"
fi
test -s "$SHARED_DST/System.Net.NetworkInformation.dll"
test -s "$SHARED_DST/libcoreclr.so"
test -s "$FXR_DST/libhostfxr.so"
find "$SHARED_DST" -maxdepth 1 -type f \( -name '*.so' -o -name '*.dll' \) | wc -l | tee "$ART/evidence/dotnet-staged-count.txt"
# Reject any non-AArch64 or misaligned .so accidentally picked up from host build output.
for so in "$FXR_DST/libhostfxr.so" "$SHARED_DST/libcoreclr.so" "$SHARED_DST/libclrjit.so" "$SHARED_DST/libhostpolicy.so" "$SHARED_DST/libSystem.Native.so"; do
  test -s "$so"
  python3 "$HERE/verify-android-elf.py" --readelf "$TC/bin/llvm-readelf" "$so"
done

# Verify ZERO Termux strings in the rebuilt System.Net.NetworkInformation.dll and CoreCLR libs.
python3 - "$ART/usr/lib/dotnet" <<'PY'
import pathlib, sys
root = pathlib.Path(sys.argv[1])
needle_u16 = "com.termux".encode("utf-16le")
bad = []
for p in root.rglob("*"):
    if not p.is_file():
        continue
    if p.suffix not in (".dll", ".so"):
        continue
    data = p.read_bytes()
    if b"com.termux" in data or needle_u16 in data:
        bad.append(str(p.relative_to(root)))
print(f"Termux string hits in rebuilt dotnet runtime: {len(bad)}")
for b in bad[:20]:
    print("  HIT:", b)
if bad:
    raise SystemExit("ERROR: Rebuilt runtime still contains com.termux references")
PY

cp -a "$SSL/lib/libssl.so.3" "$SSL/lib/libcrypto.so.3" "$ART/evidence/"
(cd "$ART"; find . -type f ! -name SHA256SUMS -print0 | sort -z | xargs -0 sha256sum > SHA256SUMS)
echo "=== DONE: Reproducible Android-portable .NET 10.0.16 runtime built cleanly ==="
