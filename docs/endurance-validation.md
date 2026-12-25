# Endurance Validation & Process Cleanup

Branch: `feature/endurance-validation` (branched from `feature/hosting-reliability` at `56fee138`).
Test hardware: iQOO Z9x (`I2219`, Qualcomm `SM6450`, Android 16 / API 36, `10BE6M0LZ0000CK`).
Runtime preserved: Jellyfin `12.4.0`, `.NET/ASP.NET 10.0.16-2`, `FFmpeg 8.1.3-Jellyfin-Fishbowl-8.1.3-2`, `SQLite 3.55.0`, `OpenSSL 3.5.10`, offline `split-components` bundle, EF Core compiled models, plugin discovery caching, lazy dependency loading, fast DB migration path, FFmpeg capability caching, MediaCodec HLS patches, live SW fallback, MKV repair, library health checks, backup/restore, and `BENCH` diagnostics. Target SDK, packaging, and UI design are unchanged.

## Reliability Issues Fixed

1. **Orphan Jellyfin FFmpeg cleanup (`ProcessPortHelper.kt`, `JellyfinController.java`).**
   - Added pure classifier `isOrphanJellyfinFfmpeg(cmdline, ppid, activeJellyfinPids)` matching strictly `ffmpeg` jobs referencing `.cache/jellyfin/transcodes` whose parent PID is NOT a live `jellyfin.dll` process — protecting MKV repair FFmpeg, benchmark probes, and live children.
   - Invoked `cleanupOrphanJellyfinFfmpeg()` (`SIGTERM` -> `150 ms` -> `SIGKILL` if still alive) in `stopAndWait()`, `monitorExit()` (unexpected exit), `handleCrashRecovery()`, and `launchServer()`.

2. **Duplicate `jellyfin.dll` prevention and safer port reclaim (`ProcessPortHelper.kt`, `JellyfinController.java`).**
   - Narrowed `JELLYFIN_PATTERNS` from `["jellyfin.dll", "jellyfin"]` to `["jellyfin.dll"]` so port reclaim can never accidentally kill MKV repair (`opt/jellyfin/bin/ffmpeg`).
   - Added `findJellyfinServerPids()` and `terminateDuplicateJellyfinProcesses()` invoked inside `launchServer()` even when port `8096` is not yet bound (closing duplicate-process races during hung startup/recovery).

3. **Critical `CRASH_LOOP` bypass bug caught live & fixed (`JellyfinController.java`).**
   - During live `KILL[1..4]` testing on SM6450, `KILL[4]` auto-restarted in `1s` instead of tripping `State.CRASH_LOOP` because `BackupRestoreManager.verifyAndHealJellyfinDatabase()` returns `true` even on a healthy database, clearing `autoRestartCount` and `CrashLoopGuard`!
   - Guarded last-resort DB healing in `handleCrashRecovery()` behind `!dbFile.exists() || !BackupRestoreManager.isDatabaseHealthy(dbFile)`. Verified live on SM6450 that `KILL[1..3]` back off (`4s -> 6s -> 12s`) and `KILL[4]` genuinely trips `State.CRASH_LOOP` and disables auto-restart.

4. **fMP4 transcode segment cleanup bug fixed (`HostMaintenance.kt`).**
   - Expanded `pruneSegments()` regex from `[0-9a-fA-F]{32}[0-9]*[.](ts|m4s|m3u8)` to `[0-9a-fA-F]{32}(?:-1|[0-9]*)[.](ts|m4s|mp4|m3u8)` so fMP4 `.mp4` media segments and `-1.mp4` init segments cannot accumulate indefinitely.

## Live SM6450 Validation Results

| Test | Status | Actual Measured Result |
|---|---|---|
| Unit tests (`:app:testDebugUnitTest`) | PASS | `42` suites / `334` tests, `0` failures, `0` errors, `0` skipped (new orphan FFmpeg classifier + fMP4 pruning tests) |
| 3 simultaneous Direct Play clients | PASS (rerun) | Initial run: `DP_1 7/8`, `DP_2 7/8`, `DP_3 8/8` (`0` FFmpeg). Diagnostic rerun: **`DPD_1 8/8`, `DPD_2 8/8`, `DPD_3 8/8` (`24/24`, `0` errors)** |
| 2 simultaneous video transcodes (`h264_mediacodec` fMP4) | PASS | `DUAL_LIVE_FFMPEG_COUNT=2` (`PIDs 9672, 9673`): `Aakasam` `6/6` (`max 5.44s`, `1.63x`, `41 fps`), `Klaus` `6/6` (`max 4.89s`, `1.70x`, `41 fps`), `dotnet` `HWM 264.9 MiB` / `RSS 151.9 MiB` / `Swap 73.4 MiB`, `Thermal Status: 3`, `0` leftover FFmpeg |
| Repeated seek / pause / resume / stop (`fMP4` HW) | PASS | `10/10` (`0/1` `5.19s/2.11s`, `100/101` `7.03s/1.93s`, `250/251` `6.94s/2.00s`, `50/51` `6.60s/1.91s`, `400/401` `7.08s/2.01s`); stayed `mediacodec` / `exp_mc_enabled=true` |
| Orphan FFmpeg cleanup + duplicate guard (`kill -9 dotnet` mid-transcode) | PASS | Killed `dotnet 9322` with active FFmpeg `10731`: recovered `10850` in **`11.74s`**, `DOTNET_COUNT=1`, **`FFMPEG_AFTER=` empty** (`10731` cleaned!) |
| Live HW failure -> SW fallback during active Direct Play | PASS | `ACTIVE_DP_DURING_FB ok=10/10 fail=0`, fallback applied live in **`760 ms`** (`PID 10850 -> 10850`), `hw_accel_mode=none`, `transcode_shift_mode=sw`, `hw_fallback_apply_state=applied_live` |
| Live `CRASH_LOOP` limit & manual recovery (`4` rapid `kill -9 dotnet` after fix) | PASS | `KILL[1]` `4s`, `KILL[2]` `6s`, `KILL[3]` `12s` (`count=1` each), **`KILL[4]` NO auto-restart after `28s`**, UI showed `● CRASH LOOP DETECTED` / `State: CRASH_LOOP — 3 unexpected restarts within 10 min. Auto-restart disabled.`, persisted 3 timestamps. Tapping `RESET CRASH LOOP & RESTART` recovered in **`9s`** (`200/200/200/200`, `DOTNET=20442`, `COUNT=1`, persisted timestamps cleared). |
| 5-minute idle resource stability (`14:40:45 -> 14:45:46`) | PASS (awake caveat) | `mWakefulness=Awake` throughout on USB. `APP`: `PSS 91.9 -> 91.0 MiB`, `RSS 124.6 -> 99.3 MiB`, `SwapPSS 35.9 -> 44.8 MiB`, `Threads 57 -> 57`. `DOTNET`: `HWM 263.5 -> 263.5 MiB`, `RSS+Swap 228.5 -> 174.3 MiB` (`-53.0 MiB`), `Threads 26 -> 19`. CPU `300s`: `dotnet=489` ticks (`1.63%` of 1 core), `app=913` ticks (`3.04%` of 1 core). Battery `99% -> 99%`, `37.0 -> 37.0 C`, `Thermal Status: 3` (USB whole-device reading). `TC_CACHE`: `0 files / 4 KiB`. `HEALTH_AFTER_5M=200`, `DOTNET_COUNT=1`, `FFMPEG=` empty. |
| Startup comparison under equivalent thermal (`Thermal Status: 3`) | PASS | `efbeb401` cool: `7.35s` warm / `8.07s` cold; `56fee138` (`Thermal 3`): `10.32s–12.63s` (`6s` clean restart); `feature/endurance-validation` (`Thermal 3`): `8s` HW start (`12s` first post-install start, `11.58s` post-kill warm recovery) |

## Untested / Not Performed Scenarios (Honest Status)

- **30–60 minute endurance test:** NOT PERFORMED in this session (only the 5-minute idle test and short playback stress suite were executed). Do NOT treat 5-minute testing as 30–60 minute endurance proof.
- **Live `WifiLock` acquisition/release and Wi-Fi ↔ cellular switching:** NOT TESTED — `wlan0` had no active Wi-Fi IP during this test session (Airplane Mode was intentionally never toggled).
- **True screen-off 5-minute idle (separate from USB `Awake`):** The 5-minute idle measurement stayed `mWakefulness=Awake` on USB; true screen-off playback was previously verified in Phase 3 (`HW 30/30`, `DP 15/15`, `mWakefulness=Asleep`).
- **Live OS LMK kill of the Android host process (`START_STICKY` `intent=null`):** Unit-tested in `CrashLoopGuardTest`; real LMK kills cannot be deterministically forced via non-root `adb`.
- **OpenCL `-1001` vendor block:** Deferred outside this branch.
