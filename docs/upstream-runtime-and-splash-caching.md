# Upstream Runtime Integration Blueprint (FFmpeg MediaCodec & Jellyfin Splash Caching)

Fishbowl bundles Jellyfin `12.4.0` and `7.1.4-Jellyfin` FFmpeg as prebuilt compressed archives in `app/src/main/assets/` (`jellyfin-bootstrap.tar.xz.part_aa.xz`, `part_ab.xz`, `part_ac.xz`). Because neither upstream source tree nor the Termux/NDK build recipe resides inside this repository, the changes below require an external reproducible runtime build pipeline before Fishbowl can enable them.

## 1. FFmpeg MediaCodec Hardware Decoding & Encoding (Priorities 1 & 2)

### Verified device baseline (`SM6450`, Android 16)
- **Bundled FFmpeg `7.1.4-Jellyfin` build configuration** (measured via `ffmpeg -buildconf` on device):
  - Built with Termux NDK r29 API 24 (`clang 21.0.0`), `--target-os=android`, `--enable-neon`, `--enable-opencl`, `--enable-libdav1d`, `--enable-libx264`, `--enable-libx265`, `--enable-libsvtav1`, `--enable-libvpx`, `--enable-libzimg`, `--enable-libass`, `--disable-vulkan`, `--disable-indev=android_camera`.
  - **Missing flags:** `--enable-jni` and `--enable-mediacodec`.
  - `-hwaccels` lists only `opencl`. `v4l2m2m` wrappers are compiled in, yet fail with `Permission denied` on `/dev/video*` (`0660`, system/camera).
- **Android Codec2 hardware codecs present on the same device:**
  - Decoders: `c2.qti.avc.decoder`, `c2.qti.hevc.decoder`, `c2.qti.vp9.decoder` (no hardware AV1 decoder).
  - Encoders: `c2.qti.avc.encoder`, `c2.qti.hevc.encoder`, `c2.qti.hevc.encoder.cq`.
  - Libraries present: `/system/lib64/libmediandk.so` and `/vendor/lib64/libOpenCL.so`.

### Required external build steps
1. Pin exact upstream `jellyfin-ffmpeg` `7.1.4` source revision and Termux package recipe used to build `opt/jellyfin`.
2. Add `--enable-mediacodec` (and `--enable-jni` only if required; prefer NDK `AMediaCodec` mode for standalone CLI execution without a JVM, since Jellyfin spawns `ffmpeg` via `ProcessBuilder` rather than JNI inside ART).
3. Link against Android NDK API 24+ `libmediandk.so` and verify standalone execution (`LD_LIBRARY_PATH=$PREFIX/opt/jellyfin/lib:$PREFIX/lib ffmpeg -decoders | grep mediacodec` and `-encoders | grep mediacodec`).
4. Validate real decoding/encoding output frames (H.264, HEVC Main 10, VP9, AV1 software fallback via `libdav1d`) including seeking, timestamps, frame stride alignment, and zero-copy or reduced-copy transfer to software filters (`scale`, `tonemap`, `subtitles`).
5. Inspect matching Jellyfin `12.4.0` `MediaBrowser.Controller`/`MediaBrowser.MediaEncoding` source: add an explicit `mediacodec` backend enum, command-line builder, and automatic fallback to software decode/`libx264` encode on codec open failure or unsupported profile/bit depth.
6. Ship the candidate runtime as a staged `.tar.xz` update through existing `StagedInstall` with SHA-256 verification and automatic rollback to the current software runtime.

### Gate before enabling in Fishbowl
Do **not** write `<HardwareAccelerationType>mediacodec</HardwareAccelerationType>` into `encoding.xml` until:
- `ffmpeg -decoders` / `-encoders` list usable `*_mediacodec` codecs;
- Jellyfin's own transcoding logs show real hardware decoder/encoder initialization on sustained playback;
- Automatic fallback to software works cleanly on failure without client playback errors.

## 2. Internal Splash Screen Caching (Priority 4)

### Verified device baseline
- `files/home/.config/jellyfin/branding.xml` already contains `<SplashscreenEnabled>false</SplashscreenEnabled>`.
- Despite that setting, `SplashscreenPostScanTask` still executed on every full scan (`2026-12-23 00:55:41` -> `8s`, `01:01:56` -> `8s`, `12:22:40` -> `9s`) and rewrote `files/home/.local/share/jellyfin/data/splashscreen.png` (`4,796,555` bytes).

### Required Jellyfin server patch design
1. In `SplashscreenPostScanTask`, compute a deterministic SHA-256 fingerprint over:
   - `SplashscreenEnabled` flag (short-circuit immediately when disabled, if safe for clients);
   - Sorted eligible item IDs + primary image tags/last-modified timestamps;
   - Target collage dimensions / branding options.
2. Store the fingerprint in a sibling metadata file (`splashscreen.sha256`).
3. Skip decoding and compositing when `splashscreen.png` exists, is non-empty, and matches the stored fingerprint.
4. Write regenerated artwork to `splashscreen.png.tmp`, flush, atomically rename into `splashscreen.png`, and then update `splashscreen.sha256`.
5. Invalidate automatically whenever items or primary artwork tags change, or when the user deletes `splashscreen.png`.

### Current host-side mitigation
Fishbowl already skips redundant full scans on routine app opens for 30 minutes after a verified clean full scan (`HostResourcePolicy.useQuickAppOpenScan`), which avoids triggering `SplashscreenPostScanTask` on every launch.
