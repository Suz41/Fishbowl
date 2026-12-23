# Phase 6.5: native runtime integration candidate (items 1–8)
 
Branch-only engineering candidate, not a stable release. The earlier matrix verified the
minimal FFmpeg 8.1.3-2 and 7.1.4 and SQLite 3.55.0 cross-compilation. This branch goes
further with a **full dependency build** and source-level Jellyfin integration. The
bundled archive, installed runtime, version codes, and default HW policy are unchanged.
 
## Build inputs
- Android arm64, minimum build API 24, NDK 29.0.14206865 (not an API 21 claim).
- Jellyfin source at 83d0d0e7f76e23e2e085c8ff67d28b772d35967d (12.4).
- Jellyfin-FFmpeg 8.1.3-2 at 7250de8375a4959ac1c25c139ce9789fdac199fb,
  with its downstream Debian patch series, MediaCodec NDK/JNI and the previous
  Android-compatible libraries/filters. V4L2 and desktop-only Vulkan remain disabled.
- .NET CoreCLR and ASP.NET Core 10.0.16-2 from signed Termux AArch64 packages.
  Exact versions required: no glibc substitution and no forced fallback to another
  runtime. Termux dependencies are recorded with versions and SHA-256. A moving
  repository may remove pinned versions; the build must then fail, not downgrade.
- OpenSSL 3.5.10 from source commit 938b2b47eb2a7c2d12fd0f23aa14b560249883ca.
  FFmpeg links the 3.x shared ABI; dependencies needing 4.x retain their own soname.
- SQLite 3.55.0 amalgamation source digest pinned, with SQLitePCLRaw provider
  build flags (including FTS, snapshots, column metadata and foreign keys);
  compare exported sqlite3 symbols against the previous Termux provider.
 
## Integration
- New Jellyfin MediaCodec hardware-acceleration enum; codec detection and explicit
  NDK decoder/encoder arguments. Software-memory copy-back, no zero-copy promise.
  H.264/HEVC encoding and H.264/HEVC/VP9/AV1 decode are individually gated by
  FFmpeg support, verified allowlists and conservative SDR 8-bit input limits
  (up to 1920x1080, 60 fps). HDR, Dolby Vision, interlaced, unsupported and
  unverified inputs stay on software. No forced transcoding of Direct Play.
- Hardware default remains NONE. The candidate does NOT set
  FISHBOWL_MEDIACODEC_VERIFIED or the comma-separated FISHBOWL_MEDIACODEC_DECODERS /
  FISHBOWL_MEDIACODEC_ENCODERS allowlists. These are reserved for later real-device
  qualification. A codec appearing in FFmpeg's list does not activate it.
  Failed hardware initialization at runtime is not yet an automatic retry.
- The SQLite provider checks its actual connected native version when
  FISHBOWL_SQLITE_EXPECTED_VERSION is set to 3.55.0. No database PRAGMA/durability changes.
- Splashscreen artwork selection is stable; a hash of paths/order/length/mtime avoids
  regeneration when inputs remain unchanged. Changes invalidate the stamp. The
  previous image is preserved on rendering failure; the output and stamp are
  replaced separately by rename. A same-size image with deliberately preserved mtime
  is not detected. Existing image selection becomes stable rather than random.
 
## CI and outputs
Run Android native runtime integration workflow. It compiles managed Jellyfin source,
runs targeted server tests, and builds the isolated Android native runtime. It records
source versions, ELF checks, library exports, configure flags and artifact SHA-256.
Artifacts are **experimental overlays** with existing web assets required, not
Fishbowl bootstrap archives. Do not install them over the current runtime until
native loading/relocation, database compatibility, codec behavior and rollback are checked.
Fully reproducible distribution also requires preserving dependency corresponding
sources, runtime relocation patches and exact package inputs. No APK build, signing,
release tag or public release is part of this branch.

## Verified SM6450 (Android 16) isolated overlay evidence (run 51342532627)
Tested from Fishbowl UID (`u0_a1686`) in an isolated app-owned directory (no root, no JVM, live `files/usr` untouched):
- **Dynamic linker collision found & fixed:** Termux `usr/lib` ships unversioned symlinks (`libEGL.so`, `libGLESv1_CM.so`, `libGLESv2.so`, `libcrypto.so`, `libexpat.so`, `libjpeg.so`, `liblzma.so`, `libpng.so`, `libssl.so`, `libxml2.so`, `libz.so`) that shadow Android `/system/lib64` when `LD_LIBRARY_PATH` puts `usr/lib` first, causing `libgui.so` (`eglDestroySyncKHR`) and `libunwindstack.so` (`Xzs_Construct`) link failures via `libmediandk.so`. `scripts/prune-system-shadow-links.py` scans all ELF `DT_NEEDED` entries first and removes unused colliding unversioned symlinks (keeping `libOpenCL.so` and all versioned `.so.*` SONAMEs). `StagedInstall.repairExpatSymlinks()` no longer recreates unversioned `libexpat.so`.
- **`h264_mediacodec -ndk_codec 1` (1080p30):** encode `1.11x` (34 fps, 60 frames, `ffprobe` verified `1920x1080 yuv420p`), decode `2.67x` (60 frames, HW color-format 21).
- **`hevc_mediacodec -ndk_codec 1` (1080p30):** encode `1.44x` (44 fps, 60 frames), decode `2.42x` (60 frames, HW color-format 21).
- **1080p HEVC -> 720p H.264 HW-to-HW HLS transcode:** `1.09x` (33 fps, 60 frames, `out.m3u8` + `109 KiB` `out0.ts`).
- **720p HEVC Main10 (`yuv420p10le`) decode:** `1.44x` (30 frames, decoded to 8-bit `nv12`).
- **`vp9_mediacodec -ndk_codec 1` (1080p WebM):** FAILED (`-542398533` / `-22`, 0 frames). Keep VP9 off the verified SM6450 allowlist until WebM extradata/profile handling is diagnosed.
- **`av1_mediacodec -ndk_codec 1` (360p):** decoded 30 frames at `2.37x` using `color-format 19`, `max 640x360` — Android's **software** `c2.android.av1.decoder`, NOT hardware. Keep AV1 on `libdav1d`.
- **Software codecs/filters/OpenSSL 3.5.10 verified:** `libx264`, `libx265`, `libsvtav1`, `libdav1d`, `libvpx-vp9`, `aac`, `ac3`, `libopus`, `ass`, `subtitles`, `zscale`, `tonemapx`, `scale_opencl`, `tonemap_opencl`, `https`, `tls`, `srt`.
- **`.NET 10.0.16` note:** `dotnet --info` booted cleanly (`linux-bionic-arm64`, `Microsoft.NETCore.App` and `Microsoft.AspNetCore.App` 10.0.16 via `DOTNET_ROOT`). Cross-arch `install_location_*` permission warnings target the compiled Termux prefix and do not block `arm64` runtime resolution.
- **Recommended initial SM6450 allowlist (only after full live server validation):** `h264_mediacodec,hevc_mediacodec` (do NOT include `vp9_mediacodec` or `av1_mediacodec`).
- **Build Bot / Linter Bot re-enabled** on pushes to `feature/native-runtime-integration` so Java/Kotlin changes compile and test on CI.
