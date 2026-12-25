# Phase 3 — Hosting Reliability

Branch: `feature/hosting-reliability` (branched from `feature/playback-engine-optimization` at `efbeb401`).
Test hardware: iQOO Z9x (`I2219`, Qualcomm `SM6450`, Android 16 / API 36, `10BE6M0LZ0000CK`).
Runtime preserved: Jellyfin `12.4.0`, `.NET/ASP.NET 10.0.16-2`, `FFmpeg 8.1.3-Jellyfin-Fishbowl-8.1.3-2`, `SQLite 3.55.0`, `OpenSSL 3.5.10`, offline `split-components` bundle, EF Core compiled models, plugin discovery caching, lazy dependency loading, fast DB migration path, FFmpeg capability caching, MediaCodec HLS patches, live SW fallback, MKV repair, library health checks, backup/restore, and `BENCH` diagnostics.

## Changes Implemented

1. **Persistent sliding-window crash-loop guard & LMK recovery (`CrashLoopGuard.java`, `JellyfinController.java`, `JellyfinServerService.java`).**
   - Persists unexpected restart timestamps (`unexpected_restart_timestamps_csv`) in `fishbowl_service` prefs so thrashing detection survives Android LMK host-process kills.
   - Enforces `MAX_RESTARTS = 3` within a `10-minute` sliding window with bounded exponential backoff (`3s -> 6s -> 12s`, capped at `30s`).
   - Replaces immediate `autoRestartCount.set(0)` at HTTP readiness with a `2-minute` sustained healthy uptime reset timer (closing the `start -> ready -> crash 2s later -> infinite loop` gap). Manual `Start`, `Restart`, and `Reset Crash Loop` clear the window explicitly.
   - Guards `START_STICKY` (`intent == null`) host recreation with `CrashLoopGuard.recordStickyRecreation()` and `< 50 MB` free-storage check, scheduling delayed recovery without calling `updateNotificationState()` while `controller` is still `STOPPED` (avoiding premature `stopSelf()`).

2. **Fast event-driven hardware fallback (`TranscodeLogTracker.java`, `JellyfinServerService.java`).**
   - Root cause of `57s` latency on `efbeb401`: idle/post-exit `FFmpeg.*.log` failures waited for `diagnosticsExecutor`'s `60s` timer (`IDLE_SCREEN_OFF_COOLDOWN_MS = 60s`, `SCAN_COOLDOWN_MS = 15s`).
   - Added `TranscodeLogTracker.scanFfmpegLogsIfDue()` (`3s` cooldown, skips `256 KiB` server log tail scan) and an event-driven `FileObserver` (`CLOSE_WRITE | MOVED_TO`, `400 ms` debounce) scoped strictly to `FFmpeg.*.log` and enabled ONLY while Jellyfin is `RUNNING` and `isActiveEngineHw()` is `true`. Automatically stops when the server stops or switches to SW.

3. **Screen-off hosting, network recovery, and idle efficiency (`JellyfinServerService.java`).**
   - Added playback-scoped `WifiLock` (`WIFI_MODE_FULL_LOW_LATENCY` on API 29+, `WIFI_MODE_FULL_HIGH_PERF` below), acquired only when active playback is present and Wi-Fi is connected, released immediately when idle/stopped/destroyed.
   - Expanded `ConnectivityManager.NetworkRequest` to include `TRANSPORT_CELLULAR` and `onCapabilitiesChanged` (debounced `350 ms` + IP signature guard) so network transitions refresh notification URLs, multicast discovery, and `WifiLock` without restarting Jellyfin (`--nonetchange` preserved).
   - Updated `activePlaybackSessions` and `activePlaybackSessionCount` before the `!canPostNotifications()` guard so simultaneous-client fallback deferral and `DeferredStartupScheduler` gates remain truthful even if notifications are revoked.
   - Halved idle screen-off `diagnosticsExecutor` sampling cadence (`60s` -> `120s` when idle and screen off; `60s` kept when screen is on or playback is active).

4. **Stale fallback state cleared on manual HW reactivation (`JellyfinEncodingConfig.java`).**
   - Extracted `clearStaleFallbackStateLocked()` invoked by `setShiftModeWithVerified()`, `enableVerifiedMediaCodec()`, and `applyOptInEnv()` (when `enabled == true`), clearing `last_hw_fallback_reason`, `pending_sw_restart`, `needs_hw_reverify`, and fallback restart-loop counters, and promoting `hw_fallback_apply_state` to `applied_live` on clean HW boot.

## Seek Recovery Latency Investigation (`efbeb401` Logs)

Measured from real Jellyfin 12.4.0 logs (`log_20261225.log`, `FFmpeg.Transcode-*a17578c6*.log`, `FFmpeg.Transcode-*b0149f4c*.log`, `Aakasam Lo Oka Tara` `1080p H.264 -> 720p H.264 MediaCodec`):

| Phase | Observed Time | Evidence |
|---|---:|---|
| Previous FFmpeg `[q]` teardown | `1.13s` | `13:59:06.725` (`Stopping ffmpeg`) -> `13:59:07.850` (`exited with code 0`) |
| Process launch + MKV seek + MediaCodec cold init | `~0.5–1.0s` | Seek job prints `frame=18` at `elapsed=1.00s` (vs `frame=12` at `0.50s` at `0:00`) |
| First `3.0s` segment encode (`72` frames @ `26–34 fps` ramp) | `~2.5–3.0s` | `b0149f4c`: `200.mp4` opened between `frame=63` (`2.50s`) and `frame=81` (`3.00s`) |
| HLS segment close / playlist flush / client fetch | `~2.0–2.5s` | Remaining share of `7.23s` fMP4 / `7.60s` TS total seek wall time |

Note: `-analyzeduration 200M -probesize 1G` triggered a harmless warning on an embedded PNG attachment stream (`Video: h264, none`), but accounted for only `~0.5s` difference versus `0:00` startup. Lowering `-hls_time` or `-analyzeduration` globally was deliberately avoided to preserve Smart TV GOP alignment (`-g 72`) and compatibility with MKVs containing delayed audio/subtitle tracks.

## Before vs After Comparison (`efbeb401` vs Phase 3 on SM6450)

| Metric | `efbeb401` Baseline | Phase 3 (`feature/hosting-reliability`) |
|---|---|---|
| Unit tests | `41` suites / `329` tests | **`42` suites / `332` tests** (`0` failures, `0` errors, `0` skipped) |
| Genuine HW->SW fallback latency | `57,000 ms` (`60s` idle timer) | **`770 ms`** (`FileObserver`, **`74x` faster**, zero restart, `PID 9949 -> 9949`) |
| Post-fallback SW playback (`libx264`) | `4/4` HTTP `200` | `3/3` HTTP `200` (`h264 (native) -> h264 (libx264)`) |
| Stale `hw_fallback_apply_state` after HW boot | `pending_restart` (stale) | **`applied_live`** (cleared automatically) |
| Crash-loop window after brief readiness | Reset immediately on HTTP `200` | Persisted `10 min` sliding window (`3` max), `2 min` sustained uptime reset, `3s/6s/12s` capped `30s` backoff |
| `START_STICKY` LMK recreation guard | Unbounded `controller.start()` | Persisted `CrashLoopGuard` + `< 50 MB` storage check + delayed start |
| Startup (3 runs, warm/cold) | `7.35s` warm / `8.07s` cold (cool) | `12.63s` (cold app), `10.32s`, `10.52s` (warm wall @ `Thermal Status: 3`); `7s` clean HW restart |
| Simultaneous 2-client + screen-off (`mWakefulness=Asleep`) | Not tested on `efbeb401` | **PASS** — `HW_OK=30/30` (`max 2.18s`, `0` fails), `DP_OK=15/15` (`15 MiB`), `LOCKS_ACTIVE=2`, `WIFILOCK_ACTIVE=0` (cellular), zero false fallback |
| Controlled child `kill -9 dotnet` recovery | Not tested on `efbeb401` | **PASS** — recovered `PID 7286 -> 9949` in **`14.58s`** (`200/200/200/200`), persisted timestamp cleared on manual Start |
| Idle CPU / RAM / Swap (`10s` sample) | Settled idle: `dotnet=6` ticks (`RSS 23.3 MiB / Swap 138.7 MiB`, `HWM 270.4 MiB`), `app=7` ticks (`RSS 47.7 MiB / Swap 91.4 MiB`, `HWM 204.6 MiB`, `57` threads) | Fresh-boot idle (`Thermal 3`): `dotnet=54` ticks (`RSS 204.2 MiB / Swap 7.2 MiB`, `HWM 241.5 MiB`), `app=22` ticks (`RSS 98.6 MiB / Swap 61.3 MiB`, `HWM 175.6 MiB`, `51` threads). Settled post-idle CPU not yet measured apples-to-apples (see Untested). |

## Untested / Deferred Scenarios

- **Live Wi-Fi disconnect/reconnect switch:** SKIPPED on device because Wi-Fi was off and mobile data was active (Airplane Mode intentionally untouched).
- **Real OS LMK kill of host Android process (`START_STICKY` `intent=null`):** Guard logic unit-tested in `CrashLoopGuardTest`; live host LMK kill cannot be deterministically forced via non-root `adb` without `am kill` caveat.
- **Simultaneous dual video transcoding (2 concurrent HW/SW FFmpeg jobs):** Not run in this short pass (tested 1 fMP4 HW transcode + 1 concurrent Direct Play client).
- **Settled multi-minute idle CPU/RAM/battery & 30–60+ min endurance hosting:** Deferred until extended endurance phase.
- **Orphaned FFmpeg note on `kill -9 dotnet`:** If the parent `dotnet` process receives `SIGKILL` mid-transcode, an active child `ffmpeg` (`PID 8036`) may linger briefly until killed or exited; normal `STOP` / `DELETE /Videos/ActiveEncodings` terminates FFmpeg cleanly.
- **OpenCL `-1001` vendor block:** Deferred as outside Phase 3 scope.
