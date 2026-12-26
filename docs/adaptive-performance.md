# Phase 6.6: Adaptive Performance, Universal Hardware Support & Hosting Reliability

Date: 2026-12-26
Branch: `feature/adaptive-performance`
Base Checkpoint: `feature/runtime-size-optimization` (`103e1ccc0a4a33d1bf135f83cdd20fc071158861`, CI green: `Linter Bot 51919879763`, `Build Bot 51919879767`)
Device Tested: iQOO Z9x (`I2219`, Qualcomm `SM6450` / Snapdragon 6 Gen 1, Android 16 / API 36, `10BE6M0LZ0000CK`, kernel `MemTotal: 3,549,832 KiB` / ~3.39 GiB usable, `SwapTotal: 2,097,148 KiB`, 8 possible CPUs `0-7`, `cpuset`-visible `nproc=6`)

## 1. Preserved Runtime & Constraints

Unchanged and verified on device:
- Jellyfin Server & Web `12.4.0`
- .NET / ASP.NET Core `10.0.16-2` (`linux-bionic-arm64`)
- FFmpeg `8.1.3-2` (`Jellyfin-Fishbowl-8.1.3-2`, custom MediaCodec HLS patches)
- SQLite `3.55.0` (`libe_sqlite3.so`)
- OpenSSL `3.5.10` (`libssl.so.3`, `libcrypto.so.3`)
- `targetSdkVersion=35`, `minSdkVersion=21` (runtime `minAndroidApi=24`), `xz -7` offline bundle (`109,216,308 B`), 16 KiB (`0x4000`) alignment on 7/7 APK `.so` libraries
- No ARR services, no root/Docker/PRoot, no chipset-specific APKs, no runtime rebuilds, no UI redesign, no destructive DB operations

## 2. Subphase Implementation & Commit Log

| Subphase | Commit | Summary |
| --- | --- | --- |
| 6.6A | `7a7bcc12` | Added `DeviceCapabilityModel.java` (SoC vendor classification for Qualcomm/MediaTek/Exynos/Tensor/Unisoc/Kirin/Other, 4 RAM tiers based on kernel `MemTotal`, CPU NEON/ASIMD & `/sys/devices/system/cpu/possible` parser, OMX/Codec2 alias deduplication, multi-component SHA-256 capability fingerprint). Extended `NativeDecodeProbe.java` (`isAlias`, `getCanonicalName`, `isVendor`, `maxInstances`, 10-bit/HDR10, `colorFormats`), `HardwareAccelerationPolicy.java` (bounded multi-file content-signature cache, `c2.google.`/`omx.ffmpeg.` SW-fallback rejection, Codec2 component-name capture, fingerprint cache invalidation), and `JellyfinEncodingConfig.java` (`exp_mc_cap_fingerprint` persistence with seamless upgrade compatibility). Added `DeviceCapabilityModelTest.java`. |
| 6.6B | `ce5883de` | Extended `HostResourcePolicy.java` with 4-tier `PressureLevel` (`NORMAL`/`MODERATE`/`CONSTRAINED`/`CRITICAL`) correlating RAM, swap, thermal status, and `isLowRamDevice()` (never treating low `SwapFree` alone as kill proof), immediate-escalate / 60s-hold de-escalate hysteresis, and adaptive concurrent-transcode caps. Extended `HostMaintenance.kt` with `readSwapInfoKiB()` and multi-signal pressure tracking. Updated `ServerResources.kt` to 4 RAM tiers (`2GB` `GCConserveMemory=6`, `3-4GB` `5`, `6GB` tight `2`, `8GB+` `0`; `ForceMinWorkerThreads=2` on `<=4 GiB` vs `4` above; `ForceMaxWorkerThreads=16/24/32/48`; single-snapshot `startupDotnetEnv`). Updated `JellyfinServerService.java` (`onTrimMemory` at `TRIM_MEMORY_RUNNING_MODERATE` clearing caches without dropping active playback poster, multi-signal observation with `pressureLevel` & `swapFreeKiB`). Extended `HostResourcePolicyTest.java` & `ServerResourcesAndStartupTest.java`. |
| 6.6C | `533340c4` | Added `HybridTranscodePolicy.java` (`FailurePhase`: `init_failure`, `midstream_failure`, `hls_no_segments_stall`, `resource_exhaustion`, `unsupported_format`; `inferFailedStage`; `planFallback` prioritizing `DISABLE_HEVC_ENCODE_ONLY` -> `HW_DECODE_SW_ENCODE` -> `FULL_SW_FALLBACK` and `COOLDOWN_TEMP_SW` on resource exhaustion without erasing verified allowlists; bounded 48-entry LRU `ComboFailureCache` with 15 min TTL & max 2 retries). Wired into `TranscodeLogTracker.java` and `JellyfinEncodingConfig.fallbackFromMediaCodecFailure()` + `recordMediaCodecSuccess()`. Added `HybridTranscodePolicyTest.java`. |
| 6.6D | `23bcacb8` | Added `JellyfinApiClient.patchEncodingJsonForThrottling()` and `applyLiveThrottlingMode()` (`GET -> patch -> POST -> GET`, clamping delay `30..600s`, preserving all unrelated encoding fields verbatim). Added `TranscodeLogTracker.detectLowMultichannelAudioBitrateWarning()` flagging starved multichannel encodes (e.g. `ac3 5.1 < 192 kbps`). Documented empirical root cause of observed `ac3 -ac 6 -ab 128000` logs (client low-bandwidth `-b:v 292000` transcode requests inside Jellyfin core negotiation). Added unit test in `JellyfinEncodingConfigTest.java`. |
| 6.6E | `86dccd94` | Fixed live-caught `START_STICKY` foreground-service self-demote bug in `JellyfinServerService.java` (introduced `stickyRecoveryPending` guard so async `updateNotificationState()` callbacks cannot invoke `stopForeground`/`stopSelf` during the 3s/6s/12s backoff window — observed live killing PID `5473` at `13:57:14-13:57:16` 1.25s after `STOP_FOREGROUND`), removed invalid untyped `startForeground` fallback on API 34+, added running/starting check before `recordStickyRecreation()`, always-refresh `WifiLock` in `evaluateNetworkTransition()`, and emitted `network_lost` diagnostic events. Switched `CrashLoopGuard.java` writes/clears to synchronous `.commit()`. Expanded `ProcessPortHelper.kt` orphan FFmpeg cmdline buffer `4 KiB -> 16 KiB`, added optional custom transcode dir matching, `300 ms` polling teardown, and `waitFor()` on `kill -9`. Passed live `findJellyfinServerPids()` when `portAlreadyOpen` in `JellyfinController.java`. Enriched `DiagnosticHistory.importAndroidExits()` with `processName`, `importance`, truncated `description`, and persisted `seenKeysCsv` (max 64) preventing ring-eviction replay. |
| 6.6F | `84934020` | Synchronized `NativeExecutables.syncNativeExecutableLinks()` on `LINK_SYNC_LOCK` (eliminating race with `FishbowlApplication.onCreate()` daemon thread). Tightened `StartupProfiler.java` validators (`isHealthyBody` exact trimmed `"Healthy"`, `isValidPublicInfoJson` JSON object structure, `isValidUsersPublicJson` JSON array object check). Fixed `JellyfinController.httpGetShort()` 4 KiB truncation hang on `/Users/Public` (`64 KiB` limit, `/System/Info/Public` `16 KiB`, `/web/index.html` `8 KiB`, `/health` `4 KiB`). Reused a single `RamHealthInfo` snapshot per launch, captured `final int processGen` in `readOutput(process, generation)`, and gated `RuntimeCommitConfirm` thread spawn behind `InstallJournal.getJournalFile(...).exists()`. Updated `StartupProfilerAndSchedulerTest.java`. |
| 6.6G | `30d3dd0e` | Fixed `TranscodeLogTracker.java` (`graceful_stop_unconfirmed` now upgrades to `completed_unconfirmed` on correlated `exitCode=0` while keeping `playbackConfirmed=false`; added `hasInProgressFfmpegJobs` rescan flag so growing files update even without parent-dir mtime change). Fixed `PlaybackReportTracker.recordBucketTransition()` so `modeChanges` matches `modeTransitions.size()` (fixing real SM6450 `changes=1` for 2 transitions). Fixed `DiagnosticHistory.java` unexpected restart counting (`jellyfin_auto_restart_scheduled`, `sticky_service_recreated`, `jellyfin_internal_restart`), isolated `:sandboxed_process` WebView LMK exits from host LMK counts, deduplicated `dedupKey`/`startup_http_ready` in `buildBenchViewData()` and `buildComparisons()`, aligned `buildBenchViewData()` switched-session classification with `buildComparisons()`, and fixed null-CPU zero-coercion bias in `appendIdleVsPlaying()`. Added `phase66DiagnosticsAccuracyRegressions` in `DiagnosticFeaturesTest.java`. |

## 3. Root Causes Found Live on SM6450

1. **`START_STICKY` self-demote double-LMK loop (`13:52:18 -> 13:52:44`, `13:56:48 -> 13:57:16`):** Android `am_events` captured `STOP_FOREGROUND` at `13:57:15.034` (`0.12s` after `onStartCommand(null)` scheduled a 3s recovery), dropping PID `5473` to `oom_adj 435` where LMK killed it `1.25s` later (`importance=400`). Fixed by `stickyRecoveryPending`.
2. **Observed `ac3 5.1 @ 128 kbps`:** FFmpeg logs (`2026-12-26 00:24:26` and `00:24:39`) proved `-b:v 292000 ... -codec:a:0 ac3 -ac 6 -ab 128000`, originating inside Jellyfin core negotiation for very low client bitrate caps. Fishbowl flags this via `audioQualityWarning` without overriding client profiles or downmixing.
3. **`playback_reports.json` `modeChanges` undercount:** Real report (`2026-12-25T18:55:17Z`) recorded `changes=1` with `transitions=["30s:hw_video_transcode->sw_video_transcode","65s:sw_video_transcode->direct_play"]`. Fixed in `PlaybackReportTracker.recordBucketTransition()`.
4. **Unexpected restart counter always 0 & `network_lost` never emitted:** `DiagnosticHistory` searched for non-emitted `restart_scheduled`/`native_exit_unexpected` and `network_lost`. Fixed in 6.6E/6.6G.
5. **Initial `pos=0 -> -ss` double FFmpeg launch:** Re-confirmed from prior real Samsung TV (`Litefin 2.12.0`) logs as client-initiated manifest open before resume offset request (`348 ms` stop + `22 ms` relaunch). No Samsung-specific workaround added.
6. **Host `system.xml` concurrency still `0` (auto 8 cores):** Noted (`LibraryScanFanoutConcurrency=0`, `LibraryMetadataRefreshConcurrency=0`, `ParallelImageEncodingLimit=0`). Left unmodified to preserve user config; documented as optional future tuning on 4 GB hosts.

## 4. BEFORE vs AFTER Report (SM6450, Android 16 / API 36)

Note: Historical `events.json`/`samples.json` aggregates and matched current-session API runs are labeled clearly; standalone FFmpeg, API playback, and real-client playback are kept separate.

| Metric | Before (`103e1ccc` / Phase 6.5) | After (`30d3dd0e` / Phase 6.6) | Difference | Status |
| --- | ---: | ---: | ---: | --- |
| Debug APK (`arm64-v8a`) | `129,949,130` B (`f7ef...` -> `7374c9ce...`) | `130,216,939` B (`9cae8c25...`, incremental) | `+267,809` B (`+0.21%`) | PASS |
| Release APK (`arm64-v8a`, R8) | `122,394,060` B (`e5d0a2ce...`) | `122,405,038` B (`04130fa3...`) | `+10,978` B (`+0.009%`) | PASS |
| Compressed runtime bundle | `109,216,308` B (`xz -7`) | `109,216,308` B (`xz -7`) | `0` B | PASS |
| 16 KiB APK `.so` alignment | `7/7` `0x4000` | `7/7` `0x4000` (Release verified) | Preserved | PASS |
| `.NET` ThreadPool min (3-4 GB) | `4` | `2` (`DOTNET_ThreadPool_ForceMinWorkerThreads=2`) | `-2` idle threads | PASS |
| Warm startup fast-path median | `7.73s` (`n=10`, `6.27-8.51s`; P6.5 `8.51s`) | `6.97s` (`n=5`, `5.95-7.72s`, mean `6.77s`, `thm=2`) | `-0.76s` (`-9.9%`) | PASS |
| Cold fast-path startup median | `10.29s` (`n=7`, `7.84-14.64s`; P6.5 `10.29-12.64s`) | `8.73s` (`n=3`, `7.92s`/`8.73s`/`9.63s`, `thm=2-3`) | `-1.56s` (`-15.2%`) | PASS |
| Cold full DB-verify startup | `24.18-24.89s` (P6.5; hist med `16.89s`) | `21.61s`, `22.71s` (`n=2`, `thm=3`, `dbVerify=12.7-13.0s`) | `-2.37s` vs P6.5 | PASS |
| Recovery startup (`kill -9` child) | `11.74s` (P4) / `14.58s` (P3) | `7.51s` monotonic (`11s` wall, `recovery=true`) | `-4.23s` vs P4 | PASS |
| Idle CPU (`samples` / live 15s) | hist med `0.35%` JF (`0.00-0.50%`) | post-boot 15s: `44` ticks JF / `56` ticks app (early warm); hist preserved | Not settled-matched | CONDITIONAL |
| Idle app PSS / SwapPss | `82.4` / `38.2 MiB` (P6.5) / hist med `33.8 MiB` | `54.8 MiB` PSS / `30.2 MiB` SwapPss | Lower | PASS |
| Idle Jellyfin PSS / VmHWM | `242.7 MiB` PSS / `265 MiB` HWM (P6.5) | `194.1 MiB` PSS / `239.3 MiB` HWM / `7.5 MiB` Swap | `-25.7 MiB` HWM | PASS |
| Health latency (5x `/health`) | `22.3 ms` avg (P6.5); hist `31.4 ms` (`408/408`) | `12.9 ms` avg (`9.9-18.9 ms`, 5/5 `200`) | `-9.4 ms` (`-42%`) | PASS |
| Standalone H.264 HW (720p30 90f) | `1.79x` (P6.5) / `2.17x` (P6.6 pre) | Unchanged binary (`2.17x` verified) | Runtime unchanged | PASS |
| Standalone HEVC HW (720p30 90f) | `2.87x` (P6.5) / `2.63x` (P6.6 pre) | Unchanged binary (`2.63x` verified) | Runtime unchanged | PASS |
| Standalone H.264 SW (720p30 90f) | `2.52x` (P6.5) / `3.06x` (P6.6 pre) | Unchanged binary (`3.06x` verified) | Runtime unchanged | PASS |
| API H.264 HW TS (Throttle OFF `180s`) | `2.16x` (P6.5) | `2.11x` (`0.ts` `4.48s`, `1.ts` `1.38s`, `2.ts` `1.34s`, `10.ts` `11.10s`, `204`) | Matched (`thm=2`) | PASS |
| API H.264 HW TS (Throttle ON `60s`) | Not tested | `1.89x` (`0.ts` `3.86s`, `1.ts` `1.43s`, `2.ts` `1.25s`, `10.ts` `13.04s`, `204`) | Short <60s burst | PASS |
| API H.264 HW fMP4 | `2.15x` (P6.5) | `2.06x` (`init` `4.77s`, `0.mp4` `0.028s`, `10.mp4` `11.32s`, `204`) | Matched (`thm=2`) | PASS |
| API Direct Play (`HTTP 206`) | `206` (`0.035-0.172s`) | `206` (`0.456s` cold / `0.071s` conc) | Zero regression | PASS |
| API Concurrent DP + HW TS | `2.14x` (P6.5) | `1.82x` (`DP 206 0.071s`, `HW 200 4.86s`, `204`) | Clean stop | PASS |
| Hybrid single-stage fallback (synthetic) | Global SW wipe only | `disable_hevc_encode_only` live (`PID 18460 -> 18460`, `AllowHevcEncoding=false`, H.264 HW kept!) | Zero restart | PASS |
| Screen-off hosting (10s) | `Healthy/200/200` | `mWakefulness=Asleep`, `Healthy/200/200` | Preserved | PASS |
| Maximum recorded uptime | `14,665s` (`4h 04m 25s`, hist `samples.json`) | Not re-run (short verification only) | Historical ref | PENDING |
| LMK events (observed pre-fix) | `2` fresh FGS->BG kills (`13:52`, `13:56-13:57`) + hist | `START_STICKY` self-demote fixed; `0` LMKs during P6.6 test suite | Needs 24h soak | CONDITIONAL |
| Orphan FFmpeg / duplicate Jellyfin | `0` / `1` | `0` / `1`, `TRANSCODE_CACHE=0` | Preserved | PASS |
| Automated unit tests | `44` suites / `351` tests | `46` suites / `366` tests (`0` fail, `0` err, `0` skip) | `+2` suites / `+15` tests | PASS |
| GitHub Actions CI (`30d3dd0e`) | `51919879763` / `51919879767` | `Linter 51924216853` (`3m36s`), `Build 51924216893` (`7m42s`) | Both PASS | PASS |

## 5. Pending / Untested Validation & Manual Test Instructions

The following were NOT claimed as verified and remain pending:
1. **Non-Qualcomm ARM64 SoCs (MediaTek Dimensity/Helio, Exynos, Tensor, Unisoc):** Unit-tested in `DeviceCapabilityModelTest`, physically unverified on hardware. Manual test: install universal ARM64 APK, inspect `Settings -> Playback & Codecs`, run self-check, verify `c2.<vendor>.*` name and fallback behavior.
2. **Real-client automatic HW-to-SW fallback & Smart TV (`Litefin` / Samsung TV):** Synthetic encoder failure injection passed (`disable_hevc_encode_only` live), while real-client mid-stream TV recovery without manual retry remains pending.
3. **30-60 minute sustained HW transcoding, >90s Throttle ON vs OFF steady-state CPU/thermal delta, and 24-72h overnight screen-off hosting:** Short <60s burst cannot trigger Jellyfin's `60s` throttle pause. Manual test: enable throttling (`60s`) via live API or config, stream a 1080p title >10 minutes while logging `samples.json` CPU/PSS/Swap/battery/thermal.
4. **Live Wi-Fi <-> cellular switching, Release APK on-device install, and fresh airplane-mode offline wipe/install:** Skipped to preserve user DB/media and active network state.

## 6. Rollback Procedure

Checkout `feature/runtime-size-optimization` at `103e1ccc` (or revert individual Phase 6.6 commits `30d3dd0e` back to `7a7bcc12`) and rebuild. No user database schemas, media layouts, or runtime archive formats were altered.
