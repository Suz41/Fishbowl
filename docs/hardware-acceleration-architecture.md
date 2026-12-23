# Phase 4: Hardware Acceleration, Runtime Architecture, and Diagnostic Fixes

Branch: `feature/hardware-acceleration` (branched from `feature/host-efficiency` commit `39f3cb92`)

This document distinguishes what is **implemented and verified in Fishbowl**, what is **blocked on external source trees and build infrastructure**, and the exact steps required to ship genuine hardware-accelerated Jellyfin transcoding safely.

## 1. Empirical Runtime & Host Blocker Audit

### Bundled runtime in repository
- `app/src/main/assets/` holds only prebuilt compressed archives:
  - `jellyfin-bootstrap.tar.xz.part_aa.xz` (~52.4 MB)
  - `jellyfin-bootstrap.tar.xz.part_ab.xz` (~52.4 MB)
  - `jellyfin-bootstrap.tar.xz.part_ac.xz` (~23.6 MB)
  - matching `.sha256` verification files
- Neither `jellyfin-ffmpeg 7.1.4` source code nor `jellyfin 12.4.0` C# source code is stored in this repository.

### Live device findings (`SM6450` / iQOO Z9x, Android 16, 4 GB RAM class)
- Bundled FFmpeg `7.1.4-Jellyfin` (`libavcodec.so.61.19.101`, `libavutil.so.59.39.100`, `libavformat.so.61.7.103`) was built with Termux NDK r29 API 24 clang 21.0.0 using:
  `--disable-static --enable-shared --enable-gpl --enable-version3 --disable-ffplay --disable-debug --disable-doc --disable-sdl2 --disable-libxcb --disable-xlib --enable-lto=auto --enable-iconv --enable-zlib --enable-libfreetype --enable-libfribidi --enable-gmp --enable-libxml2 --enable-openssl --enable-lzma --enable-fontconfig --enable-libharfbuzz --enable-libvorbis --enable-opencl --enable-chromaprint --enable-libdav1d --enable-libass --enable-libbluray --enable-libmp3lame --enable-libopus --enable-libtheora --enable-libvpx --enable-libwebp --enable-libopenmpt --enable-libsrt --enable-libsvtav1 --enable-libx264 --enable-libx265 --enable-libzimg --enable-neon --disable-indev=android_camera --disable-vulkan`
- Missing flags: `--enable-mediacodec` (and `--enable-jni` is unnecessary when using NDK `AMediaCodec` in a standalone CLI process).
- `/system/lib64/libmediandk.so` and `/vendor/lib64/libOpenCL.so` exist on the device.
- Android Codec2 exposes hardware decoders (`c2.qti.avc.decoder`, `c2.qti.hevc.decoder`, `c2.qti.vp9.decoder`) and encoders (`c2.qti.avc.encoder`, `c2.qti.hevc.encoder`, `c2.qti.hevc.encoder.cq`). No hardware AV1 decoder is exposed on `SM6450` (software `libdav1d` handles AV1).
- `v4l2m2m` wrappers are compiled in, yet fail with `Permission denied` on Android `/dev/video*` permissions and must NOT be enabled as a workaround.

### Host machine build tooling audit (Windows)
- Android NDK `29.0.14206865` is installed (`aarch64-linux-android24-clang`).
- **Missing blockers:**
  - WSL is not installed.
  - Docker is not installed.
  - `.NET` runtime is present, but `dotnet --list-sdks` is empty (cannot rebuild `Jellyfin.Server.Implementations.dll` or `MediaBrowser.MediaEncoding.dll`).
  - Upstream `jellyfin-ffmpeg 7.1.4` and `jellyfin 12.4.0` source repositories plus ARM64 dependency prefix (`libx264`, `libx265`, `libdav1d`, `libsvtav1`, `libvpx`, `libass`, `libzimg`, `openssl`, etc.) are not present locally.

## 2. Reproducible FFmpeg MediaCodec Build Pipeline (Priorities 1 & 2)

See [`scripts/build-ffmpeg-mediacodec.sh`](../scripts/build-ffmpeg-mediacodec.sh).

Design choices:
- Targets standalone CLI execution (`ProcessBuilder` launched by Jellyfin), so it links Android NDK `libmediandk.so` via `--enable-mediacodec` (`AMediaCodec`) rather than requiring an in-process ART JVM/JNI bridge.
- Preserves every existing software codec and filter flag (`libx264`, `libx265`, `libdav1d`, `libsvtav1`, `libvpx`, `libass`, `libzimg`, `opencl`, `neon`) so software fallback stays 100% compatible.
- Keeps `--disable-indev=android_camera` and `--disable-vulkan` to match the existing runtime dependency graph.
- Verifies `DT_NEEDED` contains `libmediandk.so` using `llvm-readelf` and emits `SHA256SUMS`.

## 3. Exact Jellyfin 12.4.0 Integration Path

Even after rebuilding FFmpeg with `--enable-mediacodec`, Jellyfin `12.4.0` does **not** automatically use Android MediaCodec. These server-side changes are required in the upstream `jellyfin 12.4.0` C# codebase (rebuilt with .NET 10 SDK targeting `linux-bionic-arm64` / Android ARM64):

1. **`HardwareAccelerationType` enum (`MediaBrowser.Model.Configuration`):** add `mediacodec`.
2. **`MediaEncoder` (`MediaBrowser.MediaEncoding`):** probe `-decoders` and `-encoders` for `h264_mediacodec`, `hevc_mediacodec`, `vp9_mediacodec` (and future `av1_mediacodec`), recording actual runtime success rather than only compiled presence.
3. **`EncodingHelper` / `TranscodingJobHelper`:**
   - Emit `-c:v <codec>_mediacodec` before `-i` only for hardware-verified input profiles/bit depths (e.g., H.264, HEVC Main10, VP9).
   - Emit `-c:v h264_mediacodec` or `-c:v hevc_mediacodec` for output only when client profile, bitrate control, keyframe GOP alignment (`-force_key_frames`), and HLS segment timing match.
   - Support all hybrid pipelines: HW+HW, HW decode + `libx264`/`libx265` encode, SW decode (`libdav1d` for AV1) + HW encode, and full SW fallback.
   - Keep **Direct Play**, **container remux**, and **audio-only transcode** (`-codec:v:0 copy`) strictly preferred over video transcoding.
   - **Zero-copy vs reduced-copy:** when software filters (`scale`, `subtitles`/libass burn-in, HDR-to-SDR `tonemap`) run on CPU, frames must transfer from MediaCodec buffers to CPU `nv12`/`yuv420p` memory. Benchmark sustained FPS, battery/W, and stride alignment before claiming a net win.
   - **HDR10 / Dolby Vision safety:** never silently strip transfer/primaries metadata or output color-corrupted tone-mapped frames. Route HDR tone mapping to software until hardware tone mapping is empirically validated.
   - **Runtime fallback:** on MediaCodec open failure or mid-init exit, retry automatically with software decode and `libx264` before surfacing a playback error to the client.

### Android-side gate implemented in Fishbowl
[`HardwareAccelerationPolicy.java`](../app/src/main/java/com/fishbowl/app/core/HardwareAccelerationPolicy.java) enforces a four-part gate:
1. Android Codec2 hardware availability (`MediaCodecList`),
2. FFmpeg `*_mediacodec` codec availability (`-decoders` / `-encoders`),
3. Jellyfin server backend support (currently `false` for bundled `12.4.0`),
4. Runtime verification flag (currently `false`).

`JellyfinEncodingConfig.updateTranscodingMode(...)` refuses to write `<HardwareAccelerationType>mediacodec</HardwareAccelerationType>` into `encoding.xml` while any gate is false.

## 4. Runtime Packaging, Integrity, Rollback & Licensing

1. **Packaging:** deliver candidate runtime updates as chunked `.tar.xz` archives with SHA-256 checksums verified by `Archives` and `RuntimeManifest`.
2. **Atomic staging & rollback:** extract into a staging directory via `StagedInstall`, validate ELF headers (`ElfCheck`), symlink layout, `ffmpeg -version`, `ffmpeg -decoders`, and `dotnet --info`, swap atomically while keeping the previous runtime directory for instant rollback if startup or the first health check fails.
3. **Database compatibility:** preserve `files/home/.local/share/jellyfin/data/jellyfin.db` and `files/home/.config/jellyfin/*.xml` across runtime upgrades; never downgrade schema versions without restoring a matching backup.
4. **Licensing (GPLv3 / LGPL):** bundled FFmpeg is built with `--enable-gpl --enable-version3` (`libx264`, `libx265`, etc.). Any distributed release containing a rebuilt FFmpeg binary must publish the exact corresponding source commit, patches, dependency versions, and build flags (matching `scripts/build-ffmpeg-mediacodec.sh`).

## 5. Memory Analysis (Priority 3)

Live idle snapshot on `SM6450` (Android 16, 3.4 GiB usable RAM, 2 GiB swap):
- `dotnet` (`jellyfin.dll`): `PSS ~19.5–52.7 MiB`, `SwapPSS ~331.7–337.2 MiB`, `Threads: 16`.
- `system.xml` findings:
  - `<CacheSize>800</CacheSize>` is Jellyfin's in-process item/object cache limit — **not** SQLite `PRAGMA cache_size`.
  - `<LibraryScanFanoutConcurrency>0</LibraryScanFanoutConcurrency>`, `<LibraryMetadataRefreshConcurrency>0</LibraryMetadataRefreshConcurrency>`, and `<ParallelImageEncodingLimit>0</ParallelImageEncodingLimit>` default to `0` (all 8 cores auto).
- **Important nuance:** Moving anonymous heap pages from physical `PSS` into zram/`SwapPSS` does **not** reduce true memory footprint and can raise `pswpin`/`pgmajfault` wake latency during seeking or library scans.
- Safe future experiments (measure `PSS + SwapPSS`, `pswpin`/`pswpout`, `pgmajfault`, GC pause time, and playback health before adopting):
  - Evaluate explicit conservative values for `LibraryScanFanoutConcurrency` (e.g. `2`), `LibraryMetadataRefreshConcurrency` (e.g. `2`), and `ParallelImageEncodingLimit` (e.g. `1–2`) on 4 GB RAM devices to cut scan spike peaks without touching active Direct Play.
  - Keep `GC` high-memory threshold tuned carefully (no forced `GC.Collect()`, no periodic server restarts).
  - Verify whether installed plugins (`Artwork_3.0.0.0`, `Fanart_15.0.0.0`, `Trakt_33.0.0.0`) increase idle managed heap retention via isolated A/B runs. Note leftover `Jellyfin.Plugin.Lumen.xml` config exists without a matching plugin directory.

## 6. Internal Splashscreen Caching (Priority 4 — Blocked on Jellyfin Source)

- Live device `branding.xml` has `<SplashscreenEnabled>false</SplashscreenEnabled>`, yet `SplashscreenPostScanTask` still runs on full library scans (~8–9 s out of 10 s) and rewrites `splashscreen.png` (~4.8 MB).
- Because Jellyfin `12.4.0` C# source and `.NET 10 SDK` are unavailable locally, internal caching cannot be compiled in this environment.
- Required upstream patch (unchanged design from `docs/upstream-runtime-and-splash-caching.md`): fingerprint `(SplashscreenEnabled, sorted item IDs + primary image tags/timestamps, dimensions)` into `splashscreen.sha256`, short-circuit when unchanged, write atomically via `.tmp` rename, and invalidate on media/artwork changes.

## 7. Priority 5 & 6 Implemented Changes

- **Priority 5 (Thermal/memory-aware transcode guard):** `HardwareAccelerationPolicy.selectPipeline(...)` pairs with `HostResourcePolicy.recommendedSoftwareThreads(...)` to recommend `preferDirectPlayOnly` and capped SW threads under severe thermal or low-memory pressure (`<384 MiB`), without restarting Jellyfin, killing active FFmpeg jobs, or interrupting healthy Direct Play.
- **Priority 6A (Short-lived FFmpeg job detection):** [`TranscodeLogTracker.java`](../app/src/main/java/com/fishbowl/app/diagnostics/TranscodeLogTracker.java) scans up to the 12 newest non-empty `FFmpeg.*.log` files (bounded 64 KiB head + 4 KiB tail, zero paths/filenames/titles stored), classifies `audio_only_transcode` (e.g. `eac3 -> ac3 6ch 640k`, `hls 6s`), `video_transcode`, `container_remux`, and `failed_or_abandoned`, and explicitly marks exit `[q] command received` as `graceful_stop_unconfirmed` (never claiming proof of client playback).
- **Priority 6B (Missing Android font warning):** `JellyfinEncodingConfig.detectSystemFallbackFont()` now returns a readable font **directory** (`/system/fonts`, `/product/fonts`, `/system_ext/fonts`, `/vendor/fonts`) containing `.ttf`/`.otf`/`.ttc` files instead of `/system/fonts/Roboto-Regular.ttf`. `repairFallbackFontIfNeeded()` surgically repairs existing `encoding.xml` on server start without clobbering Jellyfin 12.4.0 tags.
- **Priority 6C (Trakt HTTP 422 errors):** Live logs confirmed 26 errors originate from the user-installed third-party plugin `Trakt_33.0.0.0` (`Trakt.Api.TraktApi.PostToTrakt` / `Trakt.ServerMediator.KernelPlaybackProgress`) sending scrobble/progress updates (with `Scrobble=true` and `ExportMediaInfo=true`), including immediately after truncated `POST /Sessions/Playing/Progress` requests. Fishbowl cannot patch third-party `Trakt.dll`; `TranscodeLogTracker` counts Trakt-attributed 422 errors from the tail 256 KiB of the latest server log and surfaces them honestly in `BENCH` without suppressing errors. User mitigation: update/disable the Trakt plugin or disable `Scrobble`/`ExportMediaInfo` for items missing provider IDs.
- **Priority 6D (`BENCH` reporting accuracy):** `DiagnosticHistory.formatHwVsSwComparison(...)` prints `slower; ratio %.2fx` whenever `hwSpeed < swSpeed` (never `"0.22x faster"`), labels Codec2 availability separately from Jellyfin HW acceleration (`NONE (SW only)`), distinguishes synthetic probe runs from real playback, and labels polling-based stalls as `Est. stalls (~5s poll)`.

## 8. Feature Status Matrix

| Feature | Status | Verification / Blocker |
| --- | --- | --- |
| Android Codec2 inventory & synthetic probes | Implemented | Verified on `SM6450` (Phase 3) |
| FFmpeg `*_mediacodec` HW decode & encode | **Blocked** | Needs Linux/CI + `jellyfin-ffmpeg 7.1.4` source + ARM64 deps (`scripts/build-ffmpeg-mediacodec.sh` ready) |
| Jellyfin `12.4.0` `mediacodec` backend | **Blocked** | Needs `jellyfin 12.4.0` source + `.NET 10 SDK` |
| HW acceleration policy & SW fallback gate | Implemented | Unit tested (`HardwareAccelerationPolicyTest`) |
| Safe thermal/memory pre-launch guard | Implemented | Unit tested; never disrupts Direct Play or restarts Jellyfin |
| `SplashscreenPostScanTask` internal caching | **Blocked** | Needs `jellyfin 12.4.0` source + `.NET 10 SDK` |
| Fallback font directory fix & XML auto-repair | Implemented | Unit tested; device verification pending |
| Short-lived FFmpeg job tracker (no PII/paths) | Implemented | Unit tested on real `EAC3 -> AC3` sample; device verification pending |
| Trakt HTTP 422 attribution in `BENCH` | Implemented | Unit tested; third-party `Trakt.dll` root cause documented |
| `BENCH` ratio & label accuracy fixes | Implemented | Unit tested (`0.22x` -> `4.55x slower; ratio 0.22x`) |
