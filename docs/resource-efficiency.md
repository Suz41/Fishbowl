# Phase 5: Diagnostic Accuracy and Resource Efficiency

Branch: `feature/resource-efficiency`
Base commit: `3090bba2fa6f6d3248a7ce816e791ba32151045c` (`feature/endurance-validation`)
Device inspected: `SM6450` (`I2219`, Android 16 / API 36, ARM64)
Runtime versions preserved and verified on device:
- Jellyfin Server / Web: `12.4.0`
- .NET / ASP.NET Core: `10.0.16` (bundle `10.0.16-2`)
- FFmpeg: `8.1.3-Jellyfin-Fishbowl-8.1.3-2`
- SQLite: `3.55.0` (`libe_sqlite3.so`, `1,785,856` bytes)
- OpenSSL: `3.5.10` (`libssl.so.3` `1,202,504` bytes, `libcrypto.so.3` `6,510,984` bytes)

## Summary of Root Causes Found on Device Logs

1. **Startup `Core Init` `1558.22s` outlier and duplicate count (19 vs 17 HTTP Ready):**
   Real `log_20261225.log` confirmed two in-process Jellyfin restarts on the same process (`launchGeneration=8`) at `15:17:53` and `15:18:00` (`Main: Preparing the database for shutdown...`). Jellyfin printed `Core startup complete` again with cumulative uptime (`0:25:51.69` = `1552.16s` and `0:25:57.76` = `1558.22s`), which `JellyfinController.readOutput()` appended into `startup_core_complete` without per-generation guarding.

2. **FFmpeg job duplication (`incomplete_or_abandoned` + `graceful_stop_unconfirmed`):**
   `TranscodeLogTracker` keyed `SEEN_FILES` by `name:length:lastModified` and appended new `ffmpeg_job_observed` records every time an active log grew from partial to completed. Real Samsung TV (`Litefin 2.12.0`) logs on `2026-12-25 15:20-15:28` produced 4 resume launches recorded twice each (once partial, once finished).

3. **Initial `pos=0` followed by `-ss` resume double FFmpeg launch:**
   Server logs at `15:20:10 -> 15:20:13` and `15:27:53 -> 15:28:00` confirmed that `Litefin 2.12.0` opens the initial HLS manifest without a start segment offset, triggering a `start_number 0` FFmpeg launch. Once the client opens playback and requests the resume segment (for example segment `30` at `00:03:00.180`), Jellyfin stops the initial job with `q` (exit code `0`, `348ms` stop) and relaunches at `-ss` (`22ms` relaunch). No Samsung-specific workaround was added.

4. **Playback session mode overwrite:**
   `PlaybackReportTracker` previously overwrote `overallMode` and `conversionSummary` on every 5s `/Sessions` poll. Three real reports showed `overallMode=Direct Play` with `modeChanges=1` and empty `conversionSummary`, hiding prior transcode activity. `onPowerChanged()` and `flushAll()` also passed hardcoded `wasScreenOn` values rather than actual `lastScreenInteractive`.

5. **Seek latency conflation:**
   `seekAvgMs`/`seekMaxMs` (~`5042-5075ms`) are bounded by the 5-second `/Sessions` poll interval and represent client progress recovery, not exact server-side FFmpeg seek duration.

6. **Battery drain `0.0%/hr` misrepresentation:**
   `computeUnpluggedDrainPerHour()` extrapolated after only 5 minutes unplugged even when integer battery `%` stayed flat over short windows (device `samples.json` had `129` plugged / `33` unplugged samples with flat `99%`/`100%` stretches). On SM6450, `BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER` is supported (`5,029,247 uAh` live reading, dropping `-8.82 mAh` while integer `%` stayed `100%`).

7. **Thermal status sensor distinction:**
   `dumpsys thermalservice` on SM6450 shows `skin` hot throttling thresholds at `[38.0, 40.0, 42.0, 45.0, 48.0, 60.0, 80.0] C`, whereas `CPU0` and `GPU0` hot throttling thresholds are `95.0 C` and `vbat` was `34-36 C`. Thus `Thermal Status: 2-3` is driven by skin headroom rather than battery or CPU approaching `95 C`.

8. **Trakt.dll HTTP 422 exact 2x double counting:**
   `log_20261225.log` contained `16` lines with `422 (Unprocessable Entity)` corresponding to exactly `8` actual `Trakt.Api.TraktApi: Exception handled in PostToTrakt` rejections because `Trakt.ServerMediator` re-logs the same rejection `~50ms` later on the same thread.

## Code Changes

- `app/src/main/java/com/fishbowl/app/JellyfinController.java`:
  - Emit `startup_core_complete` at most once per `launchGeneration`; log Jellyfin in-process restarts (`Preparing the database for shutdown...`) as `jellyfin_internal_restart` / `jellyfin_internal_restart_complete`.
  - Attach `serverPid`, `fastPath`, `recovery`, and `startupKind` to `startup_http_ready` and `startup_core_complete`.
  - Extract `public static boolean shouldAttemptLastResortDbHeal(boolean dbExists, boolean dbHealthy)` for regression testing of the healthy-DB `CRASH_LOOP` bypass fix.

- `app/src/main/java/com/fishbowl/app/diagnostics/TranscodeLogTracker.java`:
  - Add stable `jobKey = "ffmpeg:" + fileName` and persist via `DiagnosticHistory.eventUpsert()` so growing logs update in place instead of creating duplicate events.
  - Classify active logs without `speed=` modified within `15s` as `in_progress` rather than `incomplete_or_abandoned`.
  - Parse safe metadata without media paths: `hlsPlaylistId` (opaque stem), `isSeekOrResume`, `startNumber`, `segmentType`, `videoBitrate`, `ndkCodec`, `ndkAsync`. Keep `playbackConfirmed = false`.
  - Correlate server-log `Stopping ffmpeg process with q command` + `FFmpeg exited with code N` (bounded 32-entry LRU) onto `ffmpeg_job_observed` as `exitCode` and `stopCorrelation`.
  - Deduplicate timestamped `Trakt.Api.TraktApi` + `Trakt.ServerMediator` HTTP 422 pairs within `2s`, keeping attribution explicitly on third-party `Trakt.dll`.
  - Skip redundant `SharedPreferences.edit().apply()` writes when counts and filename are unchanged within `5 min`.

- `app/src/main/java/com/fishbowl/app/diagnostics/PlaybackReportTracker.java`:
  - Track `lastScreenInteractive` so `onPowerChanged()` and `flushAll()` never misattribute screen-off time to `screenOnMs`.
  - Accumulate exclusive per-mode durations (`directPlayMs`, `directStreamMs`, `audioOnlyTranscodeMs`, `hwVideoTranscodeMs`, `swVideoTranscodeMs`), bounded `modeTransitions` (max `12`), `hadHwVideoTranscode` / `hadSwVideoTranscode` / `hadAudioOnlyTranscode`, and `peakConversionSummary` without double counting.
  - Guard session rewind/restart (`>60s` to `<10s`) from leaving `seekPendingElapsedMs` stuck, and tag poll-bounded seek latency with `seekBasis: "client_poll_5s"`.

- `app/src/main/java/com/fishbowl/app/diagnostics/DiagnosticHistory.java`:
  - Add per-path in-memory `RING_CACHE` and `OBJ_CACHE` (invalidated by file `lastModified` / `length` and cleared on `resetAll()`) to stop re-reading and re-parsing `~280 KiB` of JSON from flash on every sample/event write.
  - Add `eventUpsert()` helper for in-place `ffmpeg_job_observed` updates.
  - Add `filterValidStartupCoreEvents()` deduping `(appPid, launchGeneration)` pairs while explicitly flagging duplicates/in-process restarts and `>120s` anomalies (preserving raw historical events and legitimate slow cold starts). Distinguish `recovery` startups and `Server Ready` (`httpMsFromLaunch`) separately from `HTTP Ready` (`totalMs`).
  - Add `computeBatteryDrainStats()` and `formatBatteryDrainValue()` separating charging/unplugged, idle/playing, charge-counter `mAh/hr`, and confidence (`good`/`low`/`counter_only`/`insufficient`); never reports `0.0%/hr` for short unchanged `%` windows.
  - Update `buildComparisons()`, `buildSelectedReport()`, and `loadDashboardSnapshot()` to preserve mixed/prior transcode classification, show per-mode breakdown and `Prior convert`, count distinct FFmpeg jobs, label `Trakt.dll 422s`, and explain Android skin-headroom `thermalStatus`.

- `app/src/main/java/com/fishbowl/app/diagnostics/PerformanceSampler.java` and `ResourceMonitor.kt`:
  - Add `@JvmStatic ResourceMonitor.getThermalStatus(context)` to avoid allocating `new ResourceMonitor(context)` on every 5s playback / 60s idle sample.
  - Safely read `batteryStatus`, `batteryVoltageMv`, `batteryChargeCounterUah`, `batteryEnergyCounterNwh`, and `batteryCurrentNowUa` via `BatteryManager` (API 21+ guarded).

- Tests:
  - `app/src/test/java/com/fishbowl/app/diagnostics/DiagnosticFeaturesTest.java`: added Phase 5 regression tests for the `1558.22s` in-process restart / `(appPid, launchGeneration)` filter, real Samsung TV `pos=0 -> -ss` FFmpeg upsert/correlation/Trakt pair dedup, `HW -> Direct Play` mode history & comparison classification, and battery drain confidence + charge-counter rate.
  - `app/src/test/java/com/fishbowl/app/core/CrashLoopGuardTest.java`: added `healthyDatabaseCannotBypassCrashLoopLastResortHeal()`.

## Follow-up Verification Audit Fixes

1. **Simultaneous and sequential FFmpeg stop correlation (`TranscodeLogTracker.java`):**
   Auditing `parseCorrelatedFfmpegStops()` revealed that a single scalar `pendingPlaylist` could attribute an exit code to the wrong playlist during interleaved concurrent stops, and a second stop on the same playlist overwrote the first. Updated to track pending stops per Jellyfin Serilog thread ID (`[INF] [16]`), retain up to `4` stops per playlist (`MAX_STOPS_PER_PLAYLIST = 4`), refuse ambiguous untagged exits when multiple stops are active, and select the closest stop within `60s` (`findClosestStop()`). Removed unused `SCALE_FILTER_PATTERN`.

2. **Battery charge-counter reset/glitch guard (`DiagnosticHistory.java`):**
   Added a single-interval sanity guard (`counterDelta <= 250_000L` uAh within `<= 3 min`) in `computeBatteryDrainStats()` so sudden counter resets or glitches cannot inflate `mAh/hr`.

3. **DiagnosticHistory lock audit:**
   Confirmed all `28` `read()` and `readObject()` call sites in `DiagnosticHistory.java` execute strictly inside `synchronized (LOCK)`. `RING_CACHE` and `OBJ_CACHE` remain bounded (`4` rings + `1` baselines object per app data directory) and are explicitly cleared in `resetAll()`.

## Verification Status

| Check | Status | Notes |
| --- | --- | --- |
| Unit tests (`:app:testDebugUnitTest`) | PASS | `42` suites, `339` tests, `0` failures, `0` errors, `0` skipped |
| Debug APK build (`:app:assembleDebug`) | PASS | `Fishbowl-v1.4.11-beta.1-debug-arm64-v8a.apk`, `201,667,547` bytes, SHA-256 `D17DAFB8D6C1A140B2446CAD36EB423F19526CF64E19206547B1DC2E5828D8D4` |
| Runtime assets check (`app/src/main/assets`) | PASS | 5 split-component files only (`115,772,360` B), zero duplicates |
| Upgrade install (`adb install -r`) | PASS | Non-destructive update succeeded; DB (`6,557,696` B), media folders, transcode cache (`4.0K`, empty except `.jellyfin-transcode`), and verified `auto`/`mediacodec`/`applied_live` config preserved |
| Device runtime binary verification | PASS | FFmpeg `8.1.3-Jellyfin-Fishbowl-8.1.3-2`, .NET/ASP.NET `10.0.16`, `libe_sqlite3.so`, `libssl.so.3`, `libcrypto.so.3` |
| Read-only existing log/ring audit | PASS | Confirmed `appPid=19103 launchGeneration=8` contains `9895`, `1552155`, `1558224` ms; `61` legacy FFmpeg events collapse to `41` distinct keys; `16` Trakt 422 lines map to `8` real `TraktApi` rejections; `Charge counter: 5,082,164 uAh`, `vbat: 33.0 C`, `skin: 39.0-41.0 C` (`Thermal Status: 1`) |
| 3x cold / 3x warm starts & 4-endpoint readiness | BLOCKED | Active Instagram voice call (`RtcCallActivity`, `USAGE_VOICE_COMMUNICATION`, `GAIN_TRANSIENT`) held foreground throughout verification window; UI/screen untouched per safety rule |
| 70s settled idle sample & live `BatteryManager` fields | BLOCKED | Deferred until active phone call ends |
| Short playback / transcode / HLS / seek / HW->DP | BLOCKED | Deferred until active phone call ends |
| Live Trakt re-scan & final running server state | BLOCKED | Deferred until active phone call ends (`0` Jellyfin / `0` FFmpeg processes currently running) |
| 30-60 min endurance, real LMK, live Wi-Fi switch | PENDING | Deferred to manual user validation |

## Preserved Baseline and Restrictions

- No runtime version changes, SDK changes, packaging changes, UI redesigns, or emojis.
- Prior optimizations (EF Core compiled model, plugin cache, lazy deps, DB fast path, FFmpeg caps cache, SetupServer skip, splash cache, 4-endpoint readiness, native MediaCodec async HLS, live SW fallback, `CrashLoopGuard`, orphan FFmpeg cleanup, duplicate `jellyfin.dll` prevention, offline split-component installer) remain intact.
- `gradlew.bat` CRLF diff was excluded from commits.
