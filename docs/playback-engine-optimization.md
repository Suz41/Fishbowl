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
