# Playback Engine Optimization

Branch: `feature/playback-engine-optimization` (branched from `feature/offline-runtime-installation` at `8c6d7eea`).
Test hardware: iQOO Z9x (`I2219`, Qualcomm `SM6450`, Android 16 / API 36, `10BE6M0LZ0000CK`).
Runtime: Jellyfin `12.4.0`, `.NET/ASP.NET 10.0.16-2`, `FFmpeg 8.1.3-Jellyfin-Fishbowl-8.1.3-2`, `SQLite 3.55.0`, `OpenSSL 3.5.10`.

## Root Causes Found and Fixed

1. **Unpatched MediaCodec HLS single-segment stall (two bugs combined).**
   Before patching, real-client Jellyfin 12.4.0 MPEG-TS HLS requests with `h264_mediacodec` and `hevc_mediacodec` ran at `1.39x–1.82x` but timed out serving `0.ts` (HTTP `000` at `30s`) because FFmpeg only opened `0.ts` on `[q] command received`. Inspecting `jellyfin-ffmpeg` (`7250de83`) `libavcodec/mediacodecenc.c` and testing with `ffprobe` / `trace_headers` identified both causes:
   - In synchronous mode, `mediacodec_generate_extradata()` sends a dummy frame and calls `ff_AMediaCodec_flush()`, after which Qualcomm `c2.qti.*.encoder` emits I-frames at `3.0s`, `6.0s`, and `9.0s` without `AV_PKT_FLAG_KEY` (`key_frame=0`). Enabling `-ndk_async 1` skips the dummy-frame flush and restores `key_frame=1` every `3.0s` (`0.0s`, `3.0s`, `6.0s`, `9.0s`).
   - `mediacodec_receive()` zeroes `s->extradata_size` after packet `0`, omitting SPS/PPS (or VPS/SPS/PPS for HEVC) on subsequent keyframes so standalone `1.ts`/`2.ts` fail decoding with `non-existing PPS 0 referenced` / `PPS id out of range: 0`. Added `patches/ffmpeg-mediacodec-hls.patch` to retain `csd` and prepend parameter sets to H.264/HEVC keyframe packets that do not already start with SPS/VPS.

2. **`encoding.xml` vs `fishbowl_transcoding.xml` desync and tag loss.**
   When a runtime upgrade changed FFmpeg's signature, `applyOptInEnv()` called `fallbackToSoftware()` and disabled `exp_mc_enabled`, leaving `encoding.xml` or `transcode_shift_mode` out of sync. Updated `JellyfinEncodingConfig.saveEncodingXml()` to merge Fishbowl-managed tags in-place (preserving `EnableTonemapping`, `TonemappingAlgorithm`, `H264Crf`, `EncoderPreset`, `EncoderAppPathDisplay`, and `mkv` keyframe extensions), added `needs_hw_reverify` background self-check after runtime upgrades in `JellyfinServerService`, and updated `SettingsScreen.kt` to report actual active HW vs SW state.

3. **Automatic HW-to-SW fallback for silent HLS stalls and stale-log protection.**
   `TranscodeLogTracker` now detects MediaCodec HLS jobs that encode `>= 240` frames with `0` segments opened before `[q] command received` (`mediacodec_hls_no_segments`), triggers `fallbackToSoftware()` while preserving other `encoding.xml` tags, checks HW logs during active transcodes, and guards fallback triggers with `logModifiedMs >= verifiedAtMs` so old pre-verification logs cannot disable a newly verified runtime.

4. **Thermal/RAM auto-shift policy was inverted.**
   Empirical SM6450 measurements showed `h264_mediacodec -ndk_async 1` and `hevc_mediacodec -ndk_async 1` use ~6× less CPU (`104%–134%` vs `608%–664%`), ~56% less peak FFmpeg RAM (`110–113 MiB` vs `242–261 MiB`), and run ~22–25 °C cooler on `CPU0` (`44.6–47.3 °C` vs `68.3–74.4 °C`). `JellyfinEncodingConfig.decideAutoShiftTarget()` therefore keeps verified `AUTO` mode on HW under heat and low memory instead of downshifting to heavier software encoding. Unsupported codecs, HDR/Dolby Vision, and runtime failures still fall back to SW safely.

5. **OpenCL unavailable to untrusted app UID on Android 16.**
   Although `/vendor/lib64/libOpenCL.so` exists and FFmpeg compiles `tonemap_opencl`, running `ffmpeg -init_hw_device opencl=ocl` as `u0_a1686` returns `Failed to get number of OpenCL platforms: -1001` (`CL_PLATFORM_NOT_FOUND_KHR`). HDR10/Dolby Vision tone mapping stays on NEON-accelerated SW `tonemapx` (`bt2390`), verified through Jellyfin with `bt709/bt709/bt709/tv` output.

## Real-Client SM6450 Jellyfin 12.4.0 Benchmarks

All transcodes were driven via Jellyfin HTTP HLS API (`http://127.0.0.1:8096/Videos/{itemId}/main.m3u8`, `1280` max width, `4000000` bps video, `192000` bps AAC stereo, `3.0s` MPEG-TS segments).

| Test | Pipeline | Segments | First Seg | Speed | Avg FFmpeg CPU | Peak FFmpeg HWM | CPU0 Temp | `ffprobe` Output | Result |
|---|---|---:|---:|---:|---:|---:|---:|---|---|
| `sw_nirvanna` (H.264 SDR) | `libx264` SW | `10/10` | `3180 ms` | `3.43x` | `664%` | `249.7 MiB` | `55.1 -> 55.1 C` (Skin `39.5 -> 56.5 C` GPU0, Thermal `1 -> 3`) | `h264 High 1280x720 yuv420p tv bt709` | PASS |
| `sw_hope` (HEVC 8b SDR) | `libx264` SW | `10/10` | `3080 ms` | `5.47x` | `642%` | `261.3 MiB` | `43.3 -> 69.0 C` | `h264 High 1280x640 yuv420p tv bt709` | PASS |
| `sw_wildwood` (DV/HDR10+) | `libx264` + `tonemapx` | `10/10` | `2680 ms` | `3.41x` | `616%` | `241.9 MiB` | `45.3 -> 68.3 C` | `h264 High 1280x536 yuv420p tv bt709` | PASS |
| `hw_nirvanna` (unpatched) | `h264_mediacodec` sync | `0/10` | timeout | `1.39x` | N/A | N/A | `42.6 -> 45.6 C` | none (`0.ts` opened on quit) | FAIL (pre-fix) |
| `hw_hope` (unpatched) | `hevc -> h264_mediacodec` sync | `0/10` | timeout | `1.71x` | N/A | N/A | `42.9 -> 44.3 C` | none (`0.ts` opened on quit) | FAIL (pre-fix) |
| `hw_hope_hevc` (unpatched) | `hevc -> hevc_mediacodec` sync | `0/10` | timeout | `1.82x` | N/A | N/A | `41.9 -> 49.0 C` | none (`0.ts` opened on quit) | FAIL (pre-fix) |
| `hw_nirvanna` (patched) | `h264_mediacodec` async | `10/10` | `6930 ms` | `1.39x` | `107%` | `111.4 MiB` | `41.6 -> 44.6 C` (Thermal `2 -> 1`) | `h264 High 1280x720 yuv420p tv bt709` | PASS |
| `hw_hope` (patched) | `hevc -> h264_mediacodec` async | `10/10` | `4130 ms` | `1.69x` | `104%` | `112.5 MiB` | `41.2 -> 46.3 C` (Thermal `1 -> 1`) | `h264 High 1280x640 yuv420p tv bt709` | PASS |
| `hw_hope_hevc` (patched) | `hevc -> hevc_mediacodec` async | `10/10` | `3810 ms` | `1.77x` (`4`-seg check) | `134%` | `110.2 MiB` | `42.2 -> 45.0 C` (Thermal `1 -> 1`) | `hevc Main 1280x640 yuv420p tv bt709` (`4`-seg check) | PASS |
| `hw_wildwood_check` (patched + HW ON) | `libx264` + `tonemapx` (HDR safety) | `4/4` | `1970 ms` | `4.28x` | `608%` | `244.9 MiB` | `45.6 -> 71.0 C` | `h264 High 1280x536 yuv420p tv bt709` | PASS |
| `fmp4_h264` (`Aakasam Lo Oka Tara`, patched) | `h264 -> h264_mediacodec` async (`SegmentContainer=mp4`) | `INIT+3/3` | `6394 ms` (`init`), `49 ms` (`0.mp4`) | `1.36x` | N/A | N/A | N/A | `h264 High 1280x720 yuv420p tv bt709` | PASS |
| `fmp4_hevc` (`Aakasam Lo Oka Tara`, patched) | `h264 -> hevc_mediacodec` async (`SegmentContainer=mp4`) | `INIT+3/3` | `4652 ms` (`init`), `11 ms` (`0.mp4`) | `1.42x` | N/A | N/A | N/A | `hevc Main 1280x720 yuv420p tv bt709` | PASS |
| Direct Play (`nirvanna`, `hope`, `wildwood`) | HTTP `206` Range (`ffmpeg=NONE`) | N/A | `100–750 ms` | `6.1–74.7 MB/s` | `0%` FFmpeg | N/A | idle | passthrough | PASS |

Standalone `testsrc2` 720p24 20s encode comparison (SM6450):
- `libx264 -threads 0`: `4.08x`, `VmHWM=248,684 KiB`
- `libx264 -threads 4`: `4.02x`, `VmHWM=175,324 KiB` (`-29.5%` RAM vs `-threads 0`)
- `h264_mediacodec -ndk_codec 1 -ndk_async 1`: `3.70x`, `VmHWM=93,232 KiB`, `468` CPU ticks
- `hevc_mediacodec -ndk_codec 1 -ndk_async 1`: `4.22x`, `VmHWM=88,908 KiB`, `448` CPU ticks

Standalone patched MPEG-TS segment decode check (no `dump_extra`, no `split_by_time`):
- `h2641.ts`: `h264,1280,720,yuv420p,72` frames (zero decoder errors).
- `hevc1.ts`: `hevc,1280,720,yuv420p,72` frames (zero decoder errors).

Live automatic HW-to-SW fallback check (on unpatched runtime logs):
- Detected `Dec 24 21:23 · h264_mediacodec (mediacodec_hls_no_segments)`.
- Switched `encoding.xml` to `HardwareAccelerationType=none` while preserving `<TonemappingAlgorithm>bt2390</TonemappingAlgorithm>` and `<H264Crf>23</H264Crf>`.
- After patching and re-verifying, running HW MPEG-TS + HDR transcodes kept `exp_mc_enabled=true` with zero false fallbacks.

## Validation Matrix

| Check | Status | Notes |
|---|---|---|
| Local unit tests (`41` suites / `326` tests) | PASS | `0` failures, `0` errors, `0` skipped |
| Local `:app:lintDebug` + `:app:assembleDebug` | PASS | `159,284,807` B debug APK |
| GitHub Actions `Build Bot` (`51618630800`) | PASS | Commit `92398055` (`7m03s`) |
| GitHub Actions `Linter Bot` (`51618630790`) | PASS | Commit `92398055` (`2m38s`) |
| `native-runtime-integration.yml` (`51618647725`) | PASS | Both `managed` and `native` (`9m27s`), SHA-256 verified |
| Real-client Jellyfin MPEG-TS HLS (`H.264 -> H.264`, `HEVC -> H.264`, `HEVC -> HEVC`) | PASS | `10/10` segments each on SM6450 |
| HDR/Dolby Vision safety (`Wildwood` `DOVIWithHDR10Plus`, `Cliff Booth` `DOVIWithHDR10`) | PASS | Automatically kept on `libx264` + NEON `tonemapx` (`bt709`) |
| Direct Play passthrough (`HTTP 206`) | PASS | Zero FFmpeg spawned |
| Live automatic HW -> SW stall fallback | PASS | Triggers cleanly on stalled logs, preserves extra XML tags |
| `fMP4` (`SegmentContainer=mp4`) live Jellyfin HLS with MediaCodec | PASS | Verified on patched runtime (`Aakasam Lo Oka Tara`, `76bf7695b89950dab8455044135cce2f`): `h264_mediacodec` (`INIT=200` `1549` B, `S0..S2=200`, `1.36x`, `bt709`) and `hevc_mediacodec` (`INIT=200` `1713` B, `S0..S2=200`, `1.42x`, `bt709`); earlier timeout was caused by the same unpatched sync-mode keyframe bug |
| OpenCL `tonemap_opencl` under app UID `u0_a1686` | BLOCKED | Vendor driver returns `-1001` (`CL_PLATFORM_NOT_FOUND_KHR`) |
| Bundled APK offline runtime `.tar.xz` assets (`51747357441`) | PASS | `offline-runtime-bundle.yml` updated for `split-components`, rebuilt from `51618647725` (`runtime-native.tar.xz` `42,382,680` B, `runtime-jellyfin.tar.xz` `13,683,084` B, total `115,772,360` B, `3,636` entries), SHA-256 verified and committed into `app/src/main/assets/` |

## Phase 2 Device Validation (`f18b6674`, CI Run `51749164600`)

Quick short-duration validation executed on Qualcomm `SM6450` (`I2219`, `10BE6M0LZ0000CK`, Android 16 / API 36) using the unmodified CI debug APK from run `51749164600`. This section covers short-duration functional verification only; 30–60 minute endurance testing, sustained background/screen-off hosting, and OEM Doze reliability runs are explicitly deferred to the long-term hosting reliability phase.

### Artifact, Backup, and Installation Checks

- **CI Debug APK (`51749164600`):** `Fishbowl-v1.4.11-beta.1-debug-arm64-v8a.apk`, `145,255,432` B, SHA-256 `8749e1b2d3ca254fb78fdd12056a3e5d92d4e477d46d6642ade84b9a6d797482`. Inner `assets/runtime-*` archive sizes matched `f18b6674` with no duplicate runtimes.
- **User Data Backup (verified identical on device + PC):** `131,872,319` B, `1,897` entries, SHA-256 `30f544cd9dca55d971012176430e3b302dfc3001ab4224bb7cf117a100f54b73` (`PRAGMA integrity_check=ok`, `movies=8`, `users=1`, `apikeys=1`, `6` plugins). Device copy `/data/local/tmp/fb_user_backup.tar.gz` and test scripts removed after validation.
- **Upgrade Install (`adb install -r`):** PASS. DB intact (`PRAGMA integrity_check=ok`, `movies=8`, `users=1`, `apikeys=1`), cold launch + Start tap readiness `16,970 ms`, endpoints `200/200/200/200`.
- **Fresh Offline Bundle Extraction (`pm uninstall` + `adb install`):** PASS with caveat (`AIRPLANE_NOW=0` because mobile data/Wi-Fi was kept on by user; extraction read strictly from local APK `assets/runtime-*.tar.xz`; prior true `AIRPLANE=1` proof exists at `8c6d7eea`, `18.82s` extract, `7.25s` cold / `7.21s` warm core startup).
  - Extraction wall time: `87,360 ms`, installed `files/usr`: `373,374 KiB`, `STATIC_A=0`, `PYTHON=0`, `SO_COUNT=283`.
  - Verified runtimes: `.NET/ASP.NET 10.0.16`, `FFmpeg 8.1.3-Jellyfin-Fishbowl-8.1.3-2` (`h264_mediacodec` & `hevc_mediacodec` dec+enc), `MediaBrowser.Controller.dll` `8b541ba3cd3b4721b8dedb503e2092901e0cc2ad470441ffb6e6e54f7c54bd4a`, `libe_sqlite3.so` `7a28d3989d4ae2862d6270d15570c7f4089d8d429c4b908b40160c8cb92f661e`, `libssl.so.3` `d4da8c2a1786d4c9ac585cb3ac3e12ca4598f8d7aba2630a81e2bc858453788a`, `libcrypto.so.3` `1b0f0ac3da582397026e177fe19d83ea1006b1d2f293365a7d40d1315c56c58a`.
  - Standalone freshly extracted MPEG-TS decode check: `h2641.ts` `72` frames and `hevc1.ts` `72` frames, zero errors.
  - Auto-started readiness: `200/200/200/200`.
- **User Data Restore + HW Activation:** PASS (`PRAGMA integrity_check=ok`, `movies=8`, `users=1`, `apikeys=1`, `Settings -> Playback & Codecs -> HW` self-check verified, restart `5s` to `200/200/200/200` with `FISHBOWL_MEDIACODEC_VERIFIED=1`).

### Short-Duration Playback & Recovery Results (`f18b6674`)

| Check | Pipeline / Media | Result & Key Metrics |
|---|---|---|
| Direct Play (`Aakasam Lo Oka Tara`) | HTTP `206` (`ffmpeg=NONE`) | PASS — `4,194,304` B, `17.65 MB/s`, `300 ms` |
| Direct Play (`Wildwood`) | HTTP `206` (`ffmpeg=NONE`) | PASS — `4,194,304` B, `72.50 MB/s`, `130 ms` |
| Audio-only transcode (`Wildwood`) | `v=copy`, `eac3 5.1 -> aac 2ch` | PASS — `4/4` segs (`1760/590/710/330 ms`), `8.54x` (`242 fps`, `30.07s` in `3.52s`) |
| HDR SW tone mapping (`Wildwood`) | `DOVIWithHDR10Plus -> libx264` + `tonemapx` | PASS — `4/4` segs (`2340/450/400/570 ms`), `4.22x` (`103 fps`), `h264 1280x536 yuv420p tv bt709 + aac` |
| 5-min MPEG-TS HW (`ts5m`, `Aakasam`) | `c2.qti.avc.decoder -> h264_mediacodec` async | PASS (screen-off partial caveat) — pre-seek `7,041` frames (`04:53.04`) in `03:25.81` (`1.42x`, `34 fps`); post-seek `900` frames (`36.83s`) in `26.59s` (`1.39x`, `34 fps`); wall `234,550 ms`, `first_seg=5,240 ms`, `resume=170 ms`, `seek=7,600 ms`, `0` errors/stalls; `Thermal Status 3`, `skin=45.114 C`, `bat 37.0 -> 38.0 C`; `dotnet` HWM `249,732 KiB` (`RSS 30.3–224.5 MiB`, `Swap 17.4–130.4 MiB`); `ffmpeg` HWM `199,632 KiB` / `192,940 KiB` (`RSS 62.9–196.7 MiB`, `Swap 0–79.7 MiB`); `bt709` output. Prefs stayed `mediacodec` / `exp_mc_enabled=true`. Note: `mWakefulness` transitioned `Asleep -> Awake` by `s30`, and script subshell `DT=$(fetch_seg)` zeroed summary counters (stderr had `0` `SEG_FAIL`/`STALL` lines). |
| 5-min fMP4 HW (`mp45m`, `Aakasam`) | `h264_mediacodec -> h264_mediacodec` async (`SegmentContainer=mp4`) | PASS playback / FAIL fallback guard — `85/85` segs (`0` fails, `0` stalls, `64,208,683` B), wall `232,100 ms`, `init=4,930 ms`, `first_seg=90 ms`, `resume=220 ms`, `seek=7,230 ms`, `max_seg=7,230 ms`; pre-seek `7,000` frames (`04:51.16`) in `03:24.32` (`1.43x`, `34 fps`); post-seek `911` frames (`37.49s`) in `27.06s` (`1.39x`, `34 fps`); pre-seek FFmpeg CPU **`97%`** (`19,035` ticks / `195,360 ms`); `ffmpeg` HWM `205,528 KiB` (`max_rss=204,460 KiB`, `Swap 0–72.0 MiB`); `dotnet` HWM `377,364 KiB` (`RSS 89.7–200.4 MiB`, `Swap 62.3–129.1 MiB`); `Thermal Status 2 -> 3 -> 4 -> 3`, `bat 38.0 -> 37.0 C`; `bt709` output. Note: `mWakefulness=Awake` throughout (`CPU0`/`skin` dumpsys label returned blank in script). |
| False-positive `.mp4` fallback test (`18s` post-`mp45m`) | `TranscodeLogTracker` | **FAIL (blocker #1)** — healthy `85/85` fMP4 transcode falsely triggered `Dec 25 13:40` and `Dec 25 13:41 · h264_mediacodec (mediacodec_hls_no_segments)`, setting `exp_mc_enabled=false`, `hw_accel_mode=none`, and `encoding.xml` `HardwareAccelerationType=none` (while preserving `TonemappingAlgorithm=bt2390` and `H264Crf=23`). |
| Client recovery after fallback (`swrec`) | Expected `libx264` SW | **FAIL live reload (blocker #2)** — `4/4` `.ts` segments returned HTTP `200` (`5030/2020/2020/2090 ms`, `1.37x`, `392` frames), **but** Jellyfin PID `29700` still spawned `h264_mediacodec` (`-c:v h264_mediacodec -ndk_codec 1`) because `fallbackToSoftware()` wrote `encoding.xml` on disk without pushing/reloading in-memory config or restarting Jellyfin. `transcode_shift_mode` also remained `hw` (`Manual hardware mode`). |
| 30–60 min endurance & sustained screen-off hosting | Long-term reliability | DEFERRED — explicitly deferred to the long-term hosting reliability phase. |

### Remaining Blockers Before `feature/android-modernization`

1. **RESOLVED (post-`f18b6674`) — `TranscodeLogTracker.countOpenedSegments()` fMP4 & job-scoping fix:** Updated `app/src/main/java/com/fishbowl/app/diagnostics/TranscodeLogTracker.java` with quote-aware `extractHlsJobScope()`, `isMediaSegmentPath()` (counts `.ts`, `.m4s`, and numeric `.mp4` segments scoped to `-hls_segment_filename` or path-qualified `.m3u8`, while excluding `-hls_fmp4_init_filename`, `-1.mp4`, `init.mp4`, `*_init.mp4`, `*-init.mp4`, and unrelated job paths), `MAX_TAIL_BYTES = 16 KiB`, and bounded (`4 MiB`) `hasJobMediaSegmentBeforeQuitInFile()` fallback verification before reporting `mediacodec_hls_no_segments`.
2. **RESOLVED (post-`f18b6674`) — `JellyfinEncodingConfig.fallbackToSoftware()` live reload & state sync:** Added authenticated `GET -> patch -> POST /System/Configuration/encoding -> GET` readback verification in `JellyfinApiClient.kt` (`applyLiveEncodingMode()` / `applyLiveSoftwareEncodingFallback()`), patching only `HardwareAccelerationType`, `EnableHardwareEncoding`, `AllowHevcEncoding`, and `AllowAv1Encoding` while preserving all unrelated fields verbatim. Updated `JellyfinEncodingConfig.java` to synchronize `transcode_shift_mode` (`auto` stays `auto`, `hw` becomes `sw`), `hw_accel_mode`, `exp_mc_*`, `transcode_last_shift_note`, `last_hw_fallback_reason`, and `hw_fallback_apply_state` (`applied_live` / `applied_offline` / `restart_deferred_active_clients` / `restart_skipped_loop_guard` / `restarting`), avoid restarting when live update succeeds, defer restarts while active clients are playing, and guard fallback restarts with a `10 min` cooldown and `2/hr` cap. Added `retryPendingSoftwareFallbackIfNeeded()` in `JellyfinServerService.java` and live toggle/status sync in `SettingsScreen.kt`.
3. **VENDOR LIMITATION — OpenCL unavailable to untrusted app UID on Android 16:** `tonemap_opencl` returns `-1001` (`CL_PLATFORM_NOT_FOUND_KHR`). HDR10/Dolby Vision safely stays on NEON `tonemapx` (`bt709`). Deferred out of this fix.
4. **DEFERRED COVERAGE — Sustained screen-off & 30–60 min endurance:** `ts5m` woke `Asleep -> Awake` mid-run and `mp45m` stayed `Awake` throughout; true sustained screen-off HW transcoding and 30–60 min endurance belong to the long-term hosting reliability phase.

## Fallback-Blocker Fix Validation (Post-`f18b6674`, SM6450)

- **Unit tests & debug build:** `41` suites / `329` tests, `0` failures, `0` errors, `0` skipped (`:app:testDebugUnitTest :app:assembleDebug` PASS; local debug APK `201,667,547` B installed via `adb install -r`). Added regression tests covering fMP4 `.mp4`/`.m4s`/`.ts` job-scoped detection, init exclusion, seek/cancel/normal EOF, >16 KiB tail file verification, live JSON field preservation, shift mode sync, active-client deferral, cooldown, and hourly restart cap.
- **Test A — Healthy fMP4 HW playback & seek (zero false fallback):** On `HW` mode (`PID=15926`, live `HardwareAccelerationType="mediacodec"`), streamed `Aakasam Lo Oka Tara` `SegmentContainer=mp4` `INIT` (`200`, `1,549` B) + `0..9` (`200`) + post-seek `200..204` (`200`) = **`15/15`**. Pre-seek log `6feaa8b5.log`: `835` frames, `1.39x`, `.mp4` segs `9..11`. Post-seek log `a17578c6.log`: `2,533` frames (`01:44.79`), `1.41x`, `.mp4` segs `233..235`. After both logs closed with `[q]`, `TranscodeLogTracker` scan advanced (`log_issue_scan_ms=1798187473092`); prefs stayed `hw_accel_mode=mediacodec`, `transcode_shift_mode=hw`, `exp_mc_enabled=true` (no `last_hw_fallback_reason`), and live API stayed `mediacodec` / `EnableHardwareEncoding=true` / `AllowHevcEncoding=true`.
- **Test B — Genuine MediaCodec failure -> live SW fallback -> `libx264` playback (zero restart):** Injected `FFmpeg.Transcode-2026-12-25_23-59-59_fbval_fail01.log` (`h264_mediacodec`, `-542398533`, `Conversion failed!`; deleted after test). Within `57s`, `PID=13582` stayed unchanged (`PID_BEFORE_B=13582`, `PID_AFTER_B=13582`), prefs switched cleanly (`hw_accel_mode=none`, `exp_mc_enabled=false`, `transcode_shift_mode=sw`, `hw_fallback_apply_state=applied_live`, `pending_sw_restart=false`, `exp_mc_decoders/encoders=""`, `last_hw_fallback_reason="Dec 25 13:55 · h264_mediacodec (ffmpeg_error)"`, `transcode_last_shift_note="13:55 · Auto-fell back to SW (h264_mediacodec: ffmpeg_error · applied live)"`), live `GET /System/Configuration/encoding` and `encoding.xml` both switched to `none`/`false`/`false`/`false` while preserving `TonemappingAlgorithm=bt2390`, `H264Crf=23`, `H265Crf=28`, `EncoderPreset=auto`, `FallbackFontPath=/system/fonts`, `HlsAudioSeekStrategy=TrimCopiedAudio`, and `mkv`. Settings UI confirmed `Manual SW ... [applied live]`. Subsequent real-client MPEG-TS transcode on the same `PID=13582` passed **`4/4`** (`200`) using **`-codec:v:0 libx264 -preset veryfast -crf 23`** (`Stream #0:0 -> #0:0 (h264 (native) -> h264 (libx264))`).
- **Device left clean:** Re-verified `HW`, restarted cleanly (`7s` to `200/200/200/200`), passed Test A, `FINAL_DOTNET=15926`, `FINAL_FFMPEG=` empty, synthetic failure log deleted.
