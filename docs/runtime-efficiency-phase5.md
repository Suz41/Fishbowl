# Phase 5: Memory Efficiency, Runtime Optimization & Long-Term Reliability

Branch: `feature/runtime-efficiency` (branched from `feature/hardware-acceleration` commit `ec04a5bc`)

## 1. Completed & Verified Changes

### Commit `aa1a267a` — RAM-aware CoreCLR `GCConserveMemory` & `ThreadPool` cap (Priority 1)
- **Original problem:** On 4 GB RAM devices, Jellyfin `.NET 10` retained ~384 MiB combined (`PSS` + `SwapPss`), accounting for ~81% of total host + server memory, with `DOTNET_GCConserveMemory` unset and `DOTNET_ThreadPool_ForceMaxWorkerThreads` fixed at `48` (`0x30`).
- **Implementation:** Added `conserveMemoryLevel()`, `maxWorkerThreads()`, `buildDotnetEnv(pct, total, avail, lowMem)`, and `startupDotnetEnv(ctx, pct)` in `ServerResources.kt`, wired into `JellyfinController.java`. Uses hexadecimal values per .NET 10 specification:
  - `<= 3 GiB` or `lowMemory` or `<10%` free: `GCHighMemPercent=41` (65), `GCConserveMemory=5`, `ForceMaxWorkerThreads=10` (16).
  - `<= 4 GiB` or `<20%` free: `GCHighMemPercent=46` (70), `GCConserveMemory=5`, `ForceMaxWorkerThreads=18` (24).
  - `> 4 GiB` healthy: `GCHighMemPercent=50` (80), `GCConserveMemory` omitted (`0`), `ForceMaxWorkerThreads=30` (48).
  - Never sets `DOTNET_GCHeapHardLimitPercent` (avoids artificial OOM risk). Keeps `DOTNET_DefaultStackSize=200000` (2 MiB) to avoid `StackOverflowException` in deep EF Core/ASP.NET frames.
- **Empirical device verification (`SM6450`, Android 16):** Jellyfin startup log (`17:24:16`) confirmed `[DOTNET_GCConserveMemory, 5]` and `[DOTNET_ThreadPool_ForceMaxWorkerThreads, 18]`.
- **Rollback:** Revert commit `aa1a267a`.

### Commit `2dad675b` — Stop hidden `BENCH` polling & trim cached report text (Priority 2)
- **Original problem:** `LogsScreen.benchRefreshRunnable` continued waking the main thread every 5 seconds even after switching to `Home`/`Settings` or leaving the app (`onStop()`), and `lastBenchReportText` stayed retained in memory indefinitely.
- **Implementation:** Added `onTabDeselected()`, `onActivityStopped()`, `onActivityResumed()`, and `trimMemory()` on `LogsScreen.kt`, wired into `FishbowlActivity.java` including a new `onTrimMemory(TRIM_MEMORY_RUNNING_LOW)` override clearing `HomeImageCache` and hidden benchmark text.
- **Rollback:** Revert commit `2dad675b`.

### Commit `6c8abcf0` — Adaptive idle polling, zero-churn log caching & bounded transcode cache (Priorities 4, 6 & 10)
- **Original problems:**
  - `TranscodeLogTracker` ran `listFiles()` over 156 `FFmpeg.*.log` files, read 256 KiB of `log_*.log`, split strings, and wrote `SharedPreferences` every 60 seconds even when completely idle.
  - `JellyfinServerService` allocated a new `ResourceMonitor(this)` every 15 seconds and polled `/Sessions` every 15 seconds even while idle with screen off.
  - `HostMaintenance.pruneSegments()` had a 24-hour age check only, with no total byte ceiling for crashed sessions, and only ran pre-launch.
- **Implementation:**
  - Cached `lastLogDirModifiedMs` and `lastServerLogSignature` (`name:length:lastModified`) inside `TranscodeLogTracker`, plus `60s` idle screen-off cooldown.
  - Added 4-arg `ServerResources.pollDelayMs(active, severeHeat, screenInteractive, idleMs)` returning `5s` during active playback, `30s` when idle with screen off (`>=60s`) or severe heat, and `15s` when idle with screen on.
  - Reused a single `ResourceMonitor` instance in `JellyfinServerService`, skipped `TranscodeLogTracker` when server is stopped, and cleared `HomeImageCache` + notification bitmaps once after 2m (screen off) / 5m (screen on) idle.
  - Extended `HostMaintenance.pruneSegments()` with a `512 MiB` ceiling trimming oldest matching generated segments down to `256 MiB` (symlink-safe, canonical path verified, only while server stopped) and hooked post-stop cleanup in `JellyfinController.stopAndWait()`.
- **Rollback:** Revert commit `6c8abcf0`.

## 2. Live Measurements (`10BE6M0LZ0000CK`, `I2219`, `SM6450`, Android 16)

| Metric | Prior baseline | Post-Phase 5 | Notes |
| --- | --- | --- | --- |
| `dotnet` footprint | `384.4 MiB` (`52.7 PSS + 331.7 SwapPss`, long-idle) | `324.7 MiB` (`320.6 PSS + 4.1 SwapPss`, fresh boot) | Not fully apples-to-apples (fresh boot vs swapped-out idle); long-idle follow-up needed |
| Fishbowl app footprint | `91.4 MiB` (long-idle) | `117.4 MiB` (`89.3 PSS + 28.1 SwapPss`, foreground Home) | Foreground UI active |
| Combined footprint | `475.8 MiB` | `442.1 MiB` | Still above 350 MiB target due to .NET 10 + ASP.NET + Jellyfin 12.4.0 |
| HTTP startup | `16.38s` (previous start) | `15.82s` (`pre-launch 106ms`, `proc 2ms`, `port 3.28s`) | 99.3% inside `dotnet` |
| Core startup | `15.54s` (`17:11:36`) | `14.91s` (`17:24:29`) | Includes ~3.1s `MediaEncoder` FFmpeg probes |
| `/health` latency | `9–33 ms` | `15.8 ms` (`HTTP 200`) | Healthy |
| `/system/info/public` | `2–13 ms` | `13.0 ms` (`HTTP 200`) | Healthy |
| Font dir warnings | `3` (prior log entries) | `3` (0 new warnings after restart!) | Phase 4 `/system/fonts` fix empirically confirmed |
| Orphan `ffmpeg` | `0` | `0` | Clean |
| `AndroidRuntime:E` | `0` | `0` | Clean |

## 3. Audited Findings & External Blockers (Not Changed Unsafely)

- **SQLite (Priority 3):** Live `database.xml` uses `NoLock` (`jellyfin.db` = `6.2 MiB`, `0` WAL/SHM after clean stop). Jellyfin `12.4.0` logs `PRAGMA locking_mode=NORMAL; journal_size_limit=134217728; synchronous=1; temp_store=2;`. These PRAGMAs live inside Jellyfin DLLs; altering durability (`synchronous=0`) or deleting user DBs would risk corruption.
- **Startup breakdown (Priority 7):** Fishbowl prep is only `47–106 ms` (`<0.7%`). Inside `dotnet`, `SetupServer` takes `~3.3s`, DB + plugin assembly load `~5.1s`, SearchManager + main Kestrel `~4.1s`, and `MediaEncoder` FFmpeg probes `~3.1s`. Getting below `5s` HTTP / `10s` core startup requires Jellyfin `12.4.0` C# source changes (caching FFmpeg probes + deferring optional tasks).
- **Splashscreen caching (Priority 8):** Still blocked on `jellyfin 12.4.0` C# source + `.NET 10 SDK`.
- **Historical `LMK 3` exits (Priority 5):** Occurred at `81.9 MiB`, `84.8 MiB`, and `28.3 MiB` Fishbowl PSS — showing system-wide Android memory pressure on `3.39 GiB` usable RAM rather than an unbounded Fishbowl heap leak. `JellyfinServerService` already uses `START_STICKY`, `mediaPlayback` foreground service type, and `WakeLock` renewal.
- **Plugins (Priority 9):** Installed external plugins: `Artwork_3.0.0.0`, `Fanart_15.0.0.0`, `Trakt_33.0.0.0` (loaded in `~40 ms` total; built-ins `TMDb`, `Studio Images`, `OMDb`, `MusicBrainz`, `ListenBrainz`, `AudioDB` in `~60 ms`). Leftover `Jellyfin.Plugin.Lumen.xml` config exists without a matching plugin directory. `Trakt.xml` has `Scrobble=true`, `ExportMediaInfo=true`, `SynchronizeCollections=true` — Fishbowl never disables user plugins silently.
- **Build & Test Verification:** `38` suites, `298` tests, `0` failures, `0` errors, `0` skipped; `LINT_ERRORS=84`, `LINT_WARNINGS=689`; APK `159,284,783` bytes.
