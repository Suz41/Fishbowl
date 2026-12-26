# Changelog

All notable changes to Fishbowl (standalone Jellyfin Server `12.4.0` for Android ARM64) are documented here.
Versioning follows `app/build.gradle` (`v1.4.11-beta.1`, `versionCode 101418`). Release tags are gated on maintainer approval and production keystore signing.

## Unreleased — Phase 7: Production Readiness & Release Candidate Validation (`feature/production-readiness-phase7`)

### Fixed
- **Playing card 60s timestamp snapback (`baf38449`):** Rolled the playback anchor forward every 15s across `HomeJellyfinSections.kt`, `JellyfinServerService.java`, and `DeviceDetailActivity.kt` with consistent 60s capping so elapsed/remaining timestamps no longer jump ahead on polls and snap back after 1 minute.
- **Offline/online runtime installation overlay loop (`baf38449`):** Held back `100%` progress callbacks in `JellyfinBootstrapper.java` until `isInitializedCached=true` and `installInProgress=false`; added `isInstallInProgress()`; prevented `SetupScreen.kt` from reopening over healthy installs on `0%` error callbacks or replacing errors with `PREPARING...`; removed duplicate `controller.start()` alongside `ACTION_START` in `FishbowlActivity.java`; enabled `keepBackupUntilReadinessVerified=true` on online runtime updates in `RuntimeUpdater.kt`.
- **Cross-day FFmpeg correlation & fallback lock safety (`04aa2c34`):** Merged previous-day server log stop events within 24h (`mergeStopHistoryInto`, deduped by `stopAtMs`, capped at 4), moved fallback HTTP calls outside `SCAN_LOCK`, added `KEY_HW_COOLDOWN_UNTIL_MS` restoration (`AUTO`/`HW` when idle), guarded service poll/scan runnables against shutdown/destruction, offloaded `screenReceiver` off main thread, and gated raw Jellyfin stdout `Log.i` behind `BuildConfig.DEBUG`.

### Security (`2af548ac`)
- Normalized trailing slashes, invalidated `createdDirs` on symlink replacement, and masked tar modes with `0x1ED` in `Archives.kt`.
- Enforced strict asset naming and canonical parent checks in `RuntimeUpdater.kt`.
- Hardened `UpdateManager.java` with strict `.sha256` suffix matching and fail-closed HTTPS/signing-cert verification (`GET_SIGNING_CERTIFICATES` on API 28+).
- Restricted `JellyfinWebActivity.java` `FishbowlBridge` to loopback (`127.0.0.1`/`localhost:8096`), moved URL tracking to UI-thread `@Volatile`, enforced `MIXED_CONTENT_NEVER_ALLOW`, and rejected non-http(s)/empty hosts.
- Sanitized PIN reset filenames, capped `processedPins` at 64, set `VISIBILITY_PRIVATE`, removed PIN text from Toasts, and marked clipboard copies sensitive (`EXTRA_IS_SENSITIVE`, API 33+).
- Added zip-bomb extraction limits (`20,000` entries, `512 MiB` total, `64 MiB` per entry) in `BackupRestoreManager.java` and `BackupDiscovery.kt`.

### Verified (SM6450, Android 16 / API 36)
- `46` suites / `368` unit tests passing, `7/7` `.so` `16 KiB` aligned, Linter Bot (`51966244558`) and Build Bot (`51966244578`) green.
- R8 Release APK (`122,408,637` B) validated preserving user data, 4/4 readiness endpoints `200`, `16.9 ms` avg `/health`, `7.41s` warm start, `1.59s` stop.
- Live API probes: Direct Play `1x`/`3x`, H.264 HW TS (`2.53x`/`2.78x`), fMP4 (`2.90x`), concurrent DP+HW (`2.79x`), audio-only DirectStream (`7.88x`), HEVC HW TS (`2.45x`), SW decode + HW encode (`3.77x`), HW decode + SW encode (`2.13x`), full SW (`2.81x`).
- Honest hardware limits documented: dual 1080p HW and 1080p `DOVIWithHDR10` SW `tonemapx` (`0.447x`) triggered `lmkd` at `adj=200` on 3.4 GiB usable RAM with automatic `START_STICKY` recovery (`9-11s`). Multi-hour endurance, fresh airplane-mode wipe, non-Qualcomm SoCs, and production keystore signing remain pending.

## Phase 6.6: Adaptive Performance & Hosting Reliability (`feature/adaptive-performance`, `2b7cbbf1`)
- Added `DeviceCapabilityModel`, OMX/Codec2 alias deduplication, and multi-file SHA-256 capability fingerprinting.
- Added 4-tier `HostResourcePolicy` (correlated RAM+swap+thermal, 60s hysteresis) and `ServerResources` (`ForceMinWorkerThreads=2` on `<=4 GiB`).
- Added `HybridTranscodePolicy` single-stage fallback (`disable_hevc_encode_only`, `hw_decode_sw_encode`, `cooldown_temp_sw`).
- Added live throttling API controls (`30..600s`) and starved multichannel audio diagnostics.
- Fixed `START_STICKY` FGS self-demote race (`stickyRecoveryPending`), switched `CrashLoopGuard` to `.commit()`, expanded `ProcessPortHelper` cmdline buffer to 16 KiB, and added `seenKeysCsv` exit deduplication plus restart/modeChanges/CPU accuracy fixes (`46` suites / `366` tests).

## Phase 6.5: APK & Runtime Size Optimization (`feature/runtime-size-optimization`, `103e1ccc`)
- Pruned orphan libs, duplicates, `.NET` debugger libs, and XML docs; stripped symbols (`llvm-strip --strip-unneeded`); switched to `xz -7` (`109,216,308` B compressed, `333.91 MiB` installed).
- Enabled `arm64-v8a` release split and `shrinkResources true`: Release APK `129.52 -> 122.39 MB`, Debug APK `136.51 -> 129.95 MB`.

## Phase 6 & 6.1: Android Modernization & TV Series Details (`feature/android-modernization`, `99950c9c`)
- Raised `targetSdkVersion` to `35` via APK-packaged 16 KiB-aligned `libdotnethost.so`, `libffmpeg.so`, and `libffprobe.so` (`useLegacyPackaging=true`) with atomic symlink sync and `specialUse` foreground service.
- Added streamlined TV series details with seasons, episodes, sizes, and offline snapshot parity.

## Earlier Milestones (Phases 2-5)
- Complete offline `split-components` runtime bundling (`Jellyfin 12.4.0`, `.NET 10.0.16-2`, `FFmpeg 8.1.3-2`, `SQLite 3.55.0`, `OpenSSL 3.5.10`).
- EF Core compiled model, plugin discovery caching, deferred startup, splashscreen SHA-256 caching, strict 4-endpoint readiness, `MediaCodec` HLS patches (`-ndk_codec 1 -ndk_async 1`), live HW-to-SW fallback, `CrashLoopGuard`, orphan FFmpeg cleanup, and diagnostic accuracy overhauls.
- Removed companion `*arr` apps to keep Fishbowl focused on standalone personal Jellyfin hosting.
