# Fishbowl Maximum Startup Performance Optimization (`feature/startup-performance`)

## 1. Summary

Branch `feature/startup-performance` was created from `feature/native-runtime-integration` (`9a5f5e46`) to redesign Fishbowl startup around a Jellyfin-first critical path, add monotonic per-stage profiling and resource-aware deferred scheduling, fix DB pre-launch deadlocks, and eliminate false-positive client readiness ("Server Unavailable").

## 2. Root Causes Identified

1. **Pre-launch filesystem walk regression (`253bd5b3`):** Synchronous `HostMaintenance.pruneUnusedRuntimeArtifacts()` walked `files/usr` (~3,743 files) on every launch, pushing `prelaunchMs` from `37–92 ms` up to `433–959 ms` (and `2,647 ms` max cold).
2. **`State.STARTING` self-deadlock on DB recovery, API key pre-provisioning, and crash playback restore:** `JellyfinController.launchServer()` set `State.STARTING` before calling `BackupRestoreManager.verifyAndHealJellyfinDatabase()`, `JellyfinApiClient.ensureLocalApiKeyIfStopped()`, and `PlaybackProgressSync.restoreCrashSnapshotsIntoDbLocked()` / `preserveAndRestorePlaybackInDbLocked()`. All three checked `isProcessActive()` (which includes `State.STARTING`) and silently aborted.
3. **DB fast-path disabled on all 33 baseline starts:** Because `restoreCrashSnapshotsIntoDbLocked()` silently returned `0`, a stale 175-byte `.last_active_playback.json.pending` file from `2026-12-23 00:51` remained stuck on disk forever, forcing `fastPath=false` (`crash_playback_snapshot`) on every start.
4. **Premature readiness / "Server Unavailable" bug:** Fishbowl previously probed only lowercase `/system/info/public` and flipped to `RUNNING` at `6.8–8.1s` (even before `Main: Kestrel` finished logging in `gen 58`). Live curl probing on SM6450 proved `SetupServer` returned HTTP `200` with body `Degraded` on `/health`, and `Main` returned HTTP `503` (`"Jellyfin Server is loading. Please try again shortly."`) on `/system/info/public`, `/System/Info/Public`, `/health`, and `/Users/Public` until `Core startup complete` (`17.2–19.5s` under `thermalStatus 2–3`).
5. **Polling quantization & repeated checks:** Fixed `250 ms` initial + `500 ms` polling quantized port detection; repeated SHA-256 hashing of unchanged marker binaries in `NativeRuntimeCandidate`; repeated `/system/fonts` scans in `JellyfinEncodingConfig`; duplicate port checks, `Thread.sleep(250)`, and single-use `prepPool` churn.
6. **Thermal/background throttling:** Device `SM6450` ran at `thermalStatus: 2–3` during back-to-back restarts, stretching Jellyfin's core init from ~13–17s to ~24–25s.

## 3. Architecture Before vs After

### Before
```text
Tap Start -> Service (MulticastLock + PasswordResetMonitor)
          -> Port probe + redundant checks + sleep(250)
          -> Synchronous usr/ walk (433-2647ms)
          -> State.STARTING (silently blocked DB heal, API key, crash snapshot restore)
          -> Thread pool prep + uncached SHA-256 + /system/fonts scan
          -> Launch dotnet
          -> Fixed 250ms/500ms poll on /system/info/public ONLY (false RUNNING before 503 gate clears)
          -> Immediate auto-scan trigger
```

### After
```text
Tap Start -> Service (promoteToForeground, markServiceReady, acquireLocks)
          -> Single fast TCP port check (80ms)
          -> Stat-cached marker verification + cached fallback font check + inline dir prep
          -> Clean DB signature check (fastPath=true -> 0ms DB/API/sync; when false -> real heal/API/restore allowed while no live process)
          -> Launch dotnet immediately (prelaunchMs 16-31ms on warm fast path)
          -> Adaptive poller (80-120ms near transition, 450-500ms slow boot):
             /health (must be 200 "Healthy") -> /System/Info/Public (200 JSON w/ jellyfin, id, version) -> /Users/Public (200 JSON array)
          -> State.RUNNING (0ms 503 window on client connect)
          -> Off-critical-path startup_resource_snapshot (daemon thread)
          -> DeferredStartupScheduler (generation-bound, cancels on Stop, defers heavy tasks on playback/transcode/pressure/<200MiB):
             +2s discovery MulticastLock + PasswordResetManager
             +5s runtime-signature-gated artifact prune (heavy)
             +8s TranscodeLogTracker + cached HW capability probe (heavy)
             +15s auto-scan (heavy)
```

## 4. Files Changed

- `app/src/main/java/com/fishbowl/app/core/StartupProfiler.java` (new): monotonic stage trace, cold/warm classifier (5-min window), adaptive poll delay, `computeStats` (`min`, `mean`, `median`, `p95`, `max`, `count`), and client-readiness response validators.
- `app/src/main/java/com/fishbowl/app/core/DeferredStartupScheduler.java` (new): generation-bound single-thread scheduler with cancellation, duplicate prevention, and heavy-task deferral under active playback/transcode/pressure/low storage.
- `app/src/main/java/com/fishbowl/app/core/NativeRuntimeCandidate.java`: stat-keyed cache (`lastModified` + `length` for marker and binary); invalidates immediately on change or deletion.
- `app/src/main/java/com/fishbowl/app/JellyfinEncodingConfig.java`: cached verified font XML signature and `/system/fonts` directory result.
- `app/src/main/java/com/fishbowl/app/BackupRestoreManager.java`: added `isJellyfinProcessRunning(boolean)` and `verifyAndHealJellyfinDatabase(Context, boolean)`.
- `app/src/main/java/com/fishbowl/app/jellyfin/JellyfinApiClient.kt`: added `allowDuringStartingState` overload to `isDatabaseWriteBlocked`, `ensureLocalApiKeyIfStopped`, and `ensureLocalApiKeyInDb`.
- `app/src/main/java/com/fishbowl/app/jellyfin/PlaybackProgressSync.kt`: added `allowDuringStartingState` overload to `restoreCrashSnapshotsIntoDbLocked` and `preserveAndRestorePlaybackInDbLocked`.
- `app/src/main/java/com/fishbowl/app/JellyfinController.java`: wired `StartupProfiler`, eliminated duplicate checks/`prepPool`/`usr/` walk, fixed `State.STARTING` DB guards, added `fastPathSkipReason`, triple-endpoint client-readiness gate, daemon-thread `startup_resource_snapshot`, and `startup_failed` / `startup_bg_complete` events.
- `app/src/main/java/com/fishbowl/app/JellyfinServerService.java`: moved MulticastLock and `PasswordResetManager` off critical path; wired `DeferredStartupScheduler` with cancellation on stop/restart/failure/destroy.
- `app/src/main/java/com/fishbowl/app/diagnostics/PerformanceSampler.java`: exposed `deviceState` and `readProcessMemory` as `public static` for reuse.
- `app/src/main/java/com/fishbowl/app/diagnostics/DiagnosticHistory.java`: added `min/mean/median/p95/max` stats for HTTP Ready, Cold/Warm Ready, Core Init, per-stage breakdown, deferred bg timing, ready snapshot, and failure count.
- `app/src/main/java/com/fishbowl/app/ui/HomeScreen.kt`: distinguishes `CHECKING_READINESS` (`"LOADING JELLYFIN"`) from `WAITING_FOR_SERVER` (`"STARTING JELLYFIN"`) on the primary button so the HTTP 503 startup window is visible and honest.
- `patches/jellyfin-12.4-native-integration.patch`: added stat-keyed FFmpeg capability cache (`CachePath/fishbowl-ffmpeg-caps-v1.json`, keyed by `ffmpeg`/`ffprobe`/`../lib/libavcodec.so` length + mtime, disabled with `FISHBOWL_DISABLE_FFMPEG_CACHE=1`) inside `MediaEncoder.SetFFmpegPath()` and skipped redundant `encoding.xml` writes when `EncoderAppPathDisplay` is unchanged. In `log_20261224.log` (`thermalStatus 3`), `SetFFmpegPath()` accounted for `7.12s` (`11:50:47.904 -> 11:50:55.019`) blocking `CoreStartupHasCompleted` (`41%` of total boot). This patch is verified with `git apply --check` against upstream Jellyfin `83d0d0e7f76e23e2e085c8ff67d28b772d35967d` and `git diff --check`; it still requires a .NET 10 CI build (`native-runtime-integration.yml`) and live SM6450 validation before claiming the runtime gain.
- `app/src/test/java/com/fishbowl/app/core/StartupProfilerAndSchedulerTest.java` (new) & `app/src/test/java/com/fishbowl/app/core/NativeRuntimeCandidateTest.java`: unit test coverage.

## 5. Measured Results on SM6450 (Android API 36)

### Baseline (`no_backup/diagnostics/events.json`, pre-fix)
| Metric | Result |
|---|---|
| HTTP Ready (all, premature `/system/info/public` only) | n=33: min 4.62s, mean 12.86s, med 13.65s, p95 32.11s, max 32.51s |
| Pre-launch overhead (all) | n=33: min 40ms, mean 400ms, med 240ms, p95 1490ms, max 2650ms |
| Pre-launch overhead (`253bd5b3` w/ sync `usr/` walk) | 451ms–959ms (last 6 starts) |
| Core startup complete | n=31: min 13.08s, mean 16.76s, med 16.24s, p95 29.53s, max 30.34s |
| DB fast path hits | 0 / 33 |

### Post-Optimization (Before Strict Triple-Endpoint Gate — `fastPath=true` verified)
- `.last_active_playback.json.pending` restored & cleared on priming start (`playbackSyncMs=329ms`, `apiKeyMs=9ms`, `dbVerifyMs=8ms`).
- Clean stop: `307ms–915ms` (`portReleased=true`, `dotnet` genuinely stopped).
- Warm `fastPath=true` pre-launch overhead: **`16ms–31ms`** (`queueWait 3–6ms`, `rt 0–3ms`, `db 0ms`, `api 0ms`, `sync 0ms`, `sym 0–3ms`, `dir 0–4ms`, `proc 1–5ms`).
- Premature `/system/info/public` ready times (still followed by 503 until Core complete): `5.81s–7.44s` (most runs at `thermalStatus 3`), `14.88s–15.17s` (2 runs).
- `startup_bg_complete` verified (`gen 38`): started `+2016ms` after ready, finished `73016ms` after deferring heavy tasks under `thermalStatus 3`.

### Post-Optimization (With Strict Triple-Endpoint Client-Readiness Gate + Patched Jellyfin 12.4.0 FFmpeg Cache, `7985486c`)

CI verification on commit `7985486c`:
- `Android native runtime integration (experimental)` (run `51528872866`): `completed/success` (6m30s).
- `Linter Bot` (run `51528839987`): `completed/success` (3m2s).
- `Build Bot` (run `51528839912`): `completed/success` (6m38s).
- Artifact `jellyfin-managed-integration`: SHA-256 `46d08b839d3ef974b40375450c758662a66c80359db4f678598606b43f909d2e`, `.fishbowl-mediacodec-backend` matches `MediaBrowser.Controller.dll` (`d0f3e3149e6c295ee74887ef5ddb81b3745e6e305af2a8fe23c8181255691f05`), 0 `.so` files in overlay, confirmed compiled symbols/UTF-16 strings in `MediaBrowser.MediaEncoding.dll`.

Uncached vs invalidation vs cached lifecycle (SM6450, Android API 36, `Thermal Status 2–3`, battery `37–38 C`):
- Uncached cold start (cache deleted): `26s` (`pub=200 hlt=200 usr=200 web=200`), created `fishbowl-ffmpeg-caps-v1.json` (1,308 B).
- Corrupt JSON invalidation (`{corrupt`): cleanly re-probed FFmpeg 8.1.3 (`Core startup complete`: `18.34s`), regenerated valid `v1|` cache (`pub=200 hlt=200 usr=200 web=200`).
- Signature mismatch invalidation (`v0|`): cleanly re-probed FFmpeg 8.1.3 (`Core startup complete`: `16.55s`), regenerated valid `v1|` cache (`pub=200 hlt=200 usr=200 web=200`).
- Cached FFmpeg capability load time: `147–193 ms` (down from `7.12s`, ~48x faster). `27` total cache hits logged.

10 Cold + 10 Warm Cached Benchmark Sweep (SM6450, `Thermal Status 2–3`, battery `37.0–38.0 C`, cooldown capped at 20s while USB-charged at 100%):
| Metric | Historical `Core Complete` Baseline | New Cached (`7985486c`) |
|---|---|---|
| Genuine `Core Init` (Jellyfin) | n=31: min 13.08s, mean 16.76s, med 16.24s, p95 29.53s, max 30.34s | n=19: min 8.16s, mean 9.68s, med 9.81s, p95 11.43s, max 11.43s (fastest `Main: Startup complete` logged: `7.93s`) |
| Cold Total Ready (app force-stopped) | 16–30s+ (old false green hid ~10s of 503s) | n=9 (`COLD#7` tap miss/timeout, 0 `startup_failed` events): min 10.24s, mean 11.04s, med 10.71s, p95 12.34s, max 12.34s |
| Warm Total Ready (same app PID) | 16–22s+ (old false green hid ~10s of 503s) | n=10: min 9.01s, mean 10.09s, med 9.69s, p95 12.49s, max 12.49s |
| Cold Pre-launch Overhead | 451–959 ms (max 2,650 ms) | n=9: min 60ms, mean 70ms, med 70ms, p95 100ms, max 100ms |
| Warm Pre-launch Overhead | 451–959 ms (max 2,650 ms) | n=10: min 13ms, mean 20ms, med 20ms, p95 34ms, max 34ms |
| Clean Stop (`portReleased=true`) | avg 0.76s | n=18: min 0.30s, mean 0.33s, med 0.31s, p95 0.42s, max 0.42s |
| DB Fast Path Hits | 0 / 33 | 19 / 19 (9/9 cold, 10/10 warm) |
| Immediate `pub/hlt/usr/web` check | HTTP 503 for 9–14s after old `RUNNING` | 19 / 19 returned `200/200/200/200` (0 HTTP 503s) |

Live Media, Runtime & Env Verification (exact installed runtime):
- `.NET 10.0.16`, `SQLite 3.55.0` (`FISHBOWL_SQLITE_EXPECTED_VERSION=3.55.0`), `OpenSSL 3/4`, `FFmpeg 8.1.3`.
- Live `dotnet` env: `FISHBOWL_MEDIACODEC_VERIFIED=1`, `FISHBOWL_MEDIACODEC_DECODERS=h264_mediacodec,hevc_mediacodec`, `FISHBOWL_MEDIACODEC_ENCODERS=h264_mediacodec,hevc_mediacodec`.
- FFmpeg 8.1.3 short synthetic checks (6/6 passed): `h264_mediacodec` enc/dec, `hevc_mediacodec` enc/dec, `libx264` enc, HDR10 PQ/BT.2020 -> SDR `tonemapx` SW transcode.
- Note: direct real-MKV probe via `run-as` returned `NO_LOCAL_MKV_FOUND` because `run-as` lacks runtime shared-storage permission; live Smart TV playback session check remains to be verified visually by the user.

### Remaining Breakdown & Path Under 6 Seconds (`9.33s` cached boot at `Thermal Status 2`)
1. `SetupServer` (`~1.25s`): separate Kestrel host bind/teardown before `_jellyfinHost` starts. Skipping when `StartupWizardCompleted=true` and DB clean saves `~1.0–1.2s`.
2. EF Core + SQLite + 12 plugins reflection (`~4.60s`): `PluginManager.LoadAssemblies()` runs `assembly.GetTypes()` eagerly on all plugin DLLs (including `Reports` / `OpenXml`, `Trakt`, `Fanart`, `Artwork`, `Chapter Segments Provider`, `MusicBrainz`, `ListenBrainz`, `AudioDB`), and `.NET 10` JIT-compiles everything (zero ReadyToRun `.ni.dll` images). Disabling unused plugins (`~0.5–1.5s`) and testing `PublishReadyToRun` for `linux-bionic-arm64` in CI (`~2.0–4.0s`) are the top candidates to reach genuine `<6s` client readiness.
3. `_jellyfinHost.StartAsync()` (`~3.33s`): Kestrel + `PlaybackReporting` SQLite check + `LibraryMonitor` watcher + hosted services.
4. Cool-phone (`Thermal Status 0`) testing: all 10x10 tests above ran while USB-charged at 100% under `Thermal Status 2–3` (`37–38 C`).

### Jellyfin 12.4.0 Internal Breakdown (`log_20261224.log`, `thermalStatus 3`)
| Offset | Event |
|---|---|
| `0.02s` | Fishbowl pre-launch (`fastPath=true`) |
| `1.63s` | `SetupServer: Kestrel is listening` (`/health=200 Degraded`, `/Users/Public=503`) |
| `6.39s` | 12 plugins loaded (after EF Core / SQLite init) |
| `7.80s` | `Main: Kestrel is listening` (API endpoints return `503 "Jellyfin Server is loading..."`) |
| `10.06s` | `Running startup tasks` |
| `11.05s–14.70s` | `MediaEncoder` FFmpeg 8.1.3 decoder/encoder/filter/hwaccel probe |
| `17.18s` | `Core startup complete` (all APIs flip to `200` together) |

## 6. Build & Unit Tests
- `.\gradlew.bat testDebugUnitTest assembleDebug --no-daemon`: **BUILD SUCCESSFUL**.
- **40 test suites, 316 tests, 0 failures, 0 errors, 0 skipped**.
- Built APK: `app/build/outputs/apk/debug/Fishbowl-v1.4.11-beta.1-debug-arm64-v8a.apk`.

## 7. Remaining Bottlenecks & Limitations
- Genuine client-ready time is bounded by Jellyfin 12.4.0's own startup (`~15–19s` at `thermalStatus 2–3`, `~24–25s` back-to-back under sustained heat), not Fishbowl overhead (`16–31ms`).
- `MediaEncoder` probes FFmpeg decoders/encoders/filters/hwaccels (~3.6s+) inside Jellyfin's `503` startup gate on every boot.
- `Update Plugins` task runs during startup (~2s).
- Full unthrottled (`thermalStatus 0`) 10-cold / 10-warm run and live TV playback verification after this exact APK install are pending (USB detached mid-run).
- No ReadyToRun (`.ni.dll`) images exist under `files/usr/lib/jellyfin`.

## 8. Rollback
```bash
git checkout feature/native-runtime-integration
```
Or revert the branch commits/working tree without touching user data under `files/home/` or `/storage/emulated/0/FishbowlMedia/`.
