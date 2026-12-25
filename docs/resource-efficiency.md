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

All verification below ran on SM6450 (`I2219`, Android 16 / API 36, `10BE6M0LZ0000CK`) at commit `3b41821faf0f1aceb55f96370ef6874ca5d50597` after the earlier phone call ended (`mCallState=0`, unlocked, USB powered, `94%`, `vbat 33.0-34.0 C`, `skin 39.0-44.0 C`, `Thermal Status: 1-2`).

| Check | Status | Notes |
| --- | --- | --- |
| Unit tests (`:app:testDebugUnitTest`) | PASS | `42` suites, `339` tests, `0` failures, `0` errors, `0` skipped |
| Debug APK build (`:app:assembleDebug`) | PASS | `Fishbowl-v1.4.11-beta.1-debug-arm64-v8a.apk`, `201,667,547` bytes, SHA-256 `D17DAFB8D6C1A140B2446CAD36EB423F19526CF64E19206547B1DC2E5828D8D4` |
| GitHub Actions CI (`3b41821f`) | PASS | `Linter Bot 51787917341` (`2m47s`), `Build Bot 51787917338` (`6m33s`); initial `8bf3ab81` CI also passed |
| Runtime assets check (`app/src/main/assets`) | PASS | 5 split-component files only (`115,772,360` B), zero duplicates |
| Upgrade install (`adb install -r`) | PASS | Preserved DB (`6,557,696` B), media folders, transcode cache (`4.0K`), and `auto`/`mediacodec`/`applied_live` config |
| Device runtime binary verification | PASS | FFmpeg `8.1.3-Jellyfin-Fishbowl-8.1.3-2`, .NET/ASP.NET `10.0.16`, `libe_sqlite3.so`, `libssl.so.3`, `libcrypto.so.3` |
| Cold startups (`3/3` completed, 4 endpoints `200/200/200/200`) | PASS | `23.22s` (first-after-upgrade full DB verify `14,228ms`, `http 8,524ms`), `8.19s` (`fast`, `pre 117ms`, `http 8,070ms`), `8.91s` (`fast`, `pre 140ms`, `http 8,764ms`). Note: first two script attempts timed out before tapping Start due to `2.5s` post-`force-stop` wait; fixed with `5s` wait |
| Warm startups (`3/3` completed + final restart, `200/200/200/200`) | PASS | `7.70s` (`pre 33ms`), `7.58s` (`pre 37ms`), `7.11s` (`pre 27ms`), final `7.79s` (`4EP 8.03s`). Warm median `7.58s` vs Phase 4 `9.00s` (`-1.42s`) |
| Startup event dedup & anomaly preservation | PASS | `7` new `startup_http_ready` == `7` new `startup_core_complete` (all carry `serverPid`, `startupKind`, `fastPath`, `recovery`); historical `19103:8` (`1,552,155ms`, `1,558,224ms`) remain preserved |
| Settled idle resource & health sample | PASS | Live `samples.json` idle Jellyfin CPU `0.44%` and `0.50%` (Phase 4 ref `0.52%`); health latency `5-22ms` (`13.0ms` avg across 4 samples vs Phase 4 `33ms`); `RAM+Swap` `268.6-297.8 MiB` (`281.7-312.3 MB` vs Phase 4 `345 MB`; fresh boot starts mostly resident before Android swaps cold pages out); external `70.6s` post-warm `/proc/stat` included startup tail (`app 0.46%`, `jf 0.79%`, `Threads 57 / 22`, `VmHWM 181.7 / 232.7 MiB`) |
| Live `BatteryManager` counters | PASS | Captured `batteryStatus="charging"`, `batteryVoltageMv=4346-4351`, `batteryChargeCounterUah=4,637,034->4,648,448` (`+4.67 mAh` in 60s), `batteryCurrentNowUa=+230,716..+366,521` idle charging and `-824,901` during active transcode; unsupported `batteryEnergyCounterNwh` omitted cleanly |
| Direct Play (`HTTP 206`) | PASS | `65,536 B` in `0.172s` on real item `0df16d6da9e267b344ccf1a5da9e5f17` |
| Audio-only / remux HLS TS (`v=copy`, `a=copy` triggered by API profile) | PASS | `AO_SEG0 HTTP 200` (`6,084,056 B` in `1.744s`), `AO_STOP 204`, logged `container_remux` (`6.52x`, `mpegts`) |
| HW H.264 MPEG-TS HLS + seek (`start_number 10`) | PASS | `TS_SEG0 HTTP 200` (`1,259,600 B` in `3.112s`), `TS_SEEK10 HTTP 200` (`1,503,624 B` in `4.211s`), `TS_STOP 204`; logged `h264_mediacodec` (`3.29x` start#0, `3.33x` seek#10, `isSeekOrResume=true`) |
| HW H.264 fMP4 HLS | PASS | `MP4_INIT HTTP 200` (`1,525 B` in `2.780s`), `MP4_SEG0 HTTP 200` (`1,212,894 B` in `0.017s`), `MP4_STOP 204`; logged `h264_mediacodec` `fmp4` (`3.32x`) |
| Direct FFmpeg `hevc_mediacodec` & `libx264` smoke | PASS | `HEVC_HW_OK` (`33,231 B`), `SW_X264_OK` (`53,896 B`), temp files deleted |
| Live FFmpeg job dedup & stop correlation | PASS | All `8/8` historical `15:20-15:28` jobs re-parsed cleanly with `exitCode=0`, `stopCorrelation=graceful_quit_exit_0`, `isSeekOrResume`, `startNumber`, and `hlsPlaylistId`; all `4/4` new `19:31` jobs appeared exactly once with `jobKey` and zero false `hw_fallback_to_sw` |
| Live `Trakt.dll` HTTP 422 dedup | PASS | Tail `256 KiB` had `6` raw `422` lines and `3` `Trakt.Api.TraktApi` rejections; `server_log_issues` recorded exact `trakt422Count=3`, `traktSource="third_party_plugin_trakt_dll"`, `fontDirWarnCount=0` |
| Graceful shutdown, cache cleanup & final server state | PASS | Stops completed in `490-561ms` (avg `518ms`), `0` leftover `jellyfin.dll`/`ffmpeg`; transcode cache `4.0K` (`.jellyfin-transcode` only); final healthy state left running (`Fishbowl PID 21505`, `Jellyfin PID 22164`, `0` FFmpeg, `200/200/200/200` in `9-34ms`, `auto`/`mediacodec`/`applied_live`) |
| Live HW-to-Direct-Play client session transition | UNIT-VERIFIED / PENDING-CLIENT | Covered by unit tests (`PlaybackReportTracker`); live Samsung TV / Litefin session switch not re-run during automated API smoke tests |
| Audio-transcode-specific `a=aac` live API test | PENDING | API query matched `container_remux` (`v=copy, a=copy`) for this item's source stream; historical `15:20` `audio_only_transcode` (`v=copy, a=aac`) re-parsed cleanly (`exitCode=0`) |
| 30-60 min endurance, real LMK, live Wi-Fi switch | PENDING | Deferred to manual user validation |

## Preserved Baseline and Restrictions

- No runtime version changes, SDK changes, packaging changes, UI redesigns, or emojis.
- Prior optimizations (EF Core compiled model, plugin cache, lazy deps, DB fast path, FFmpeg caps cache, SetupServer skip, splash cache, 4-endpoint readiness, native MediaCodec async HLS, live SW fallback, `CrashLoopGuard`, orphan FFmpeg cleanup, duplicate `jellyfin.dll` prevention, offline split-component installer) remain intact.
- `gradlew.bat` CRLF diff was excluded from commits.
