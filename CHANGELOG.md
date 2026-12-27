# Changelog

All notable changes to Fishbowl (standalone Jellyfin Server `12.4.0` for Android ARM64) are documented here.
Versioning follows `app/build.gradle` (`v1.4.11-beta.1`, `versionCode 101418`). Release tags are gated on maintainer approval and production keystore signing.

## Unreleased — Phase 8: Adaptive Reliability, P0 Smoke Fix & Stabilization (`feature/adaptive-reliability-phase8`)

### Added & Fixed (API 21-25 Compat, Portable `.NET 10.0.16`, OpenSSL Audit — `cdd8bd29`..`57864579`)
- **Zero `NewApi` / API 21-25 compatibility (`cdd8bd29`):** Added `AndroidCompat.java` (`isAlive`, `destroyForcibly`, `waitFor`, `readAllBytes`, `moveReplace`) and API guards eliminating all `84` `NewApi` and `1` `MissingSuperCall` lint findings (`0` app lint errors; `AndroidCompatTest.java`); fixed `DiagnosticHistory` `Health Checks` rounding (`1011 / 1012` -> `99.9%`).
- **Reproducible Android-portable `.NET 10.0.16` `System.Net.NetworkInformation.dll` (`cdd8bd29`..`57864579`):** Added `patches/dotnet-10.0.16-android-portable.patch`, `scripts/build-dotnet-bionic.sh`, and `.github/workflows/dotnet-bionic-runtime.yml` (`52086705992` PASS `1769s`; AArch64 `hostfxr` ELF-verified rebuild `52106707711` PASS `1442s`); hardened `offline-runtime-bundle.yml` (`52106707752` PASS `331s`, `Total resolv.conf Termux references: 0`) to reproducibly overlay the `83,456` B pure-IL DLL (`FISHBOWL_RESOLV_CONF`/`FISHBOWL_DNS_SERVERS`, catches `DirectoryNotFoundException`). Integrated `runtime-dotnet.tar.xz` (`26,772,904` B, `-213,956` B, SHA-256 `9e96634737aac8112c498634c0aaa4eba08f2bbca9bab19601cbae562d779058`, total bundle `109,002,352` B).
- **Phase 8.2G OpenSSL audit:** Confirmed `libavformat.so` links `libssl.so.3`/`libcrypto.so.3`, `libcrypt.so`/`libsrt.so` link `libcrypto.so.4`, and `libSystem.Security.Cryptography.Native.OpenSsl.so` probes both via `dlopen`; retained all four SONAMEs with `OPENSSL_CONF=/dev/null`.
- **Phase 8.4 removal (`e18ffe15`):** Removed Custom IP/URL mode, endpoint `QR` buttons, and `Settings -> Connection Addresses` per maintainer request after `10.10.10.9:8096` unreachable timeout on cellular/USB tether; deferred to a future update.
- **Verification (`57864579`):** `52` suites / `401` unit tests (`0` fail/err/skip), `lintDebug` (`0` app errors; only local `PropertyEscape: 1`), Debug APK `130,151,001` B, R8 Release APK `122,216,864` B (`-213,913` B, `7/7` `.so` `zipalign -c -P 16`), CI green (`Linter 52108389222`, `Build 52108389291`), SM6450 live `REINSTALL RUNTIME` PASS (`12,009 ms` total, `11,441 ms` extract, `522 ms` smoke, `4/4` `HTTP 200`, `13.0 ms` avg `/health`, `1` `libdotnethost.so`, `0` orphan FFmpeg, `network.xml` preserved). See [docs/stabilization-report.md](docs/stabilization-report.md).

### Added & Fixed (Phase 8.1-8.3 Stabilization — `a5f122b9`, `1735a305`)
- **Live admission, PSI & adaptive throttling:** Integrated `TranscodeAdmissionController` into `JellyfinServerService` with memory-tier `maxHwInstances` (`1`/`2`/`3`), `transcode_admission` event logging, cached `/proc/pressure/memory` PSI probing (`HostMaintenance.readMemoryPsiSomeAvg10()`), and adaptive live transcode throttling (`true, 60s` under `CONSTRAINED`/`CRITICAL` or `>=2` transcodes on `<=4 GiB` hosts; restores `false, 180s` after recovery hold).
- **Error taxonomy & codec restore:** Added `FILTER_INIT_FAILURE`, `TONEMAP_FAILURE`, `CORRUPT_MEDIA`, and `NO_FALLBACK_CORRUPT_MEDIA` in `HybridTranscodePolicy` (corrupt media skips HW disablement); restored verified `hardwareDecodingCodecs` after cooldown recovery and manual reactivation with exact normalized codec-set matching in `JellyfinApiClient.applyLiveEncodingMode`.
- **Native Android networking & Termux audit:** Added `NetworkUtils.getAndroidDnsServers(Context)` and `getActiveInterfaceAddresses()`; wrote `resolv.conf` and `hosts` atomically without hardcoded `8.8.8.8`/`1.1.1.1`; exported `FISHBOWL_LOCAL_ADDRESSES` and `FISHBOWL_DNS_SERVERS`; added `scripts/audit-termux-paths.py` proving `System.Net.NetworkInformation.dll` in pinned `runtime-dotnet.tar.xz` (`10.0.16-2`) hardcodes `/data/data/com.termux/files/usr/etc/resolv.conf` (upstream runtime rebuild still required).
- **Startup timing & storage cleanup:** Reset startup timers before `launchServer()` after runtime replacement so extraction time is excluded from `.last_startup_bench.txt`; added disk-space-aware `HostMaintenance.pruneSegmentsForStorage()` (`12h` stale cutoff, `256->128 MiB` under `<1 GiB` free).
- **BENCH accuracy & licensing:** Split `low_memory` exits into `serverLmk` (`imp<=230/unknown`), `cachedEvictions` (`imp>=300`), and `webviewSandboxedExits` using `ApplicationExitInfo.REASON_*` constants; added synchronized monotonic lifetime counters (`diagnostic_lifetime_counters`); corrected `"movies"` mislabel to `"sessions (N unique)"`; added `BUILD`, runtime versions, `ADMISSION`, rolling ring caps, and 5-second-poll caveat to exported BENCH reports; updated `THIRD_PARTY_LICENSES.md` to exact bundled versions and flags.
- **Verification:** `51` suites / `400` unit tests (`0` fail/err/skip), `lintDebug` (`0` new errors, `WrongConstant` `4 -> 0`), Debug APK `130,469,107` B, R8 Release APK `122,429,408` B (`7/7` `.so` `zipalign -c -P 16`), CI green on `a5f122b9` (`Linter 52073254235`, `Build 52073254213`). See [docs/stabilization-report.md](docs/stabilization-report.md).

### Fixed (P0 Release Blocker — `c4c81c9f`)
- **Runtime reinstallation `.NET` smoke check failure (`dotnetOk=false`):** Root-caused on SM6450 (`I2219`, Android 16 / API 36): `libdotnethost.so ... jellyfin.dll --version` loads CoreCLR and prints `Jellyfin.Server 12.4.0.0` to stderr while returning exit code `1` (`CommandLineParser` behavior). Updated `ElfCheck.runSmokeChecks()` to match `JellyfinController.launchServer()` environment parity (`DOTNET_ROOT`, `DOTNET_EnableWriteXorExecute=0`, `TMPDIR`, `HOME`, TLS, cleared stale `DOTNET_ROOT` variants), verify the strict `Jellyfin.Server` version banner with zero error markers (never bypassing the check), and emit sanitized actionable diagnostics to logs, `AboutScreen`, `SetupScreen`, and `BugReportHelper`.
- **Pre-swap journal & rollback recovery:** Preserved prior `PENDING_VERIFICATION` journal entries on pre-swap failures, refreshed native executable links on failure/rollback, prevented overlapping replacement requests, reset `isInitializedCached` on failure, and restarted the previous healthy server when active. Added `11` regression tests in `P0SmokeAndRollbackTest`.
- **Live SM6450 verification:** `Settings -> Reinstall Runtime` passed cleanly (`smoke=1025ms`, `3,087` entries, `109,216,308` B runtime manifest upgraded from `3,636` entries, `PENDING_VERIFICATION` confirmed after 4/4 `HTTP 200`, `jellyfin.db` `6,557,696` B preserved).

### Added & Hardened (Phase 8A-8I — `5c6b5a9a`, `7765121e`, `933a203f`)
- **Phase 8A (`5c6b5a9a`):** Canonical manifest-aware runtime identity comparison in `RuntimeUpdater.evaluateRemoteUpdate()` preventing cross-layout `single-solid` SHA vs `split-components` `combinedDigest()` false updates, with ABI/minAPI/downgrade/checksum fail-closed checks (`componentDigests`, `packageRevision`, `sourceArchiveSha256`).
- **Phase 8B (`7765121e`):** Scoped automatic pre-update and DB backups to app-private owner-only `files/auto_backups/`, excluded `fishbowl_jellyfin_api.xml` from external exports, hardened `FishbowlKeystoreCrypto` (`setRandomizedEncryptionRequired(true)`, Keystore IV, no insecure disk fallback on real Android), encrypted cached `api_token` (`enc1:` AES-256-GCM with transparent migration), enforced HTTPS-only `<domain-config cleartextTrafficPermitted="false">` for remote GitHub/TMDb/OMDb domains in `network_security_config.xml`, synchronized atomic `network.xml` writes, and moved `monitorExit` disk I/O outside `synchronized (JellyfinController.this)`.
- **Phase 8C-8F & 8I (`933a203f`):** Added optional `/proc/pressure/memory` PSI parsing in `HostResourcePolicy` (graceful `-1.0` fallback on API 36 `Permission denied`), thread-safe TTL-bounded `TranscodeAdmissionController` with HDR/DV software tonemap RAM cost scoring, wired the previously unused `HybridTranscodePolicy.FallbackStageAction.SW_DECODE_HW_ENCODE` live fallback path (`HardwareDecodingCodecs: []`, keeping `EnableHardwareEncoding: true`), and added credential redaction plus UTF-8 safe truncation to `DiagnosticsOptimizer.buildBoundedDiagnosticsReport`.
- **Verification:** `50` suites / `395` unit tests (`0` fail/err/skip), `lintDebug` PASS, Debug APK `130,303,279` B, R8 Release APK `122,420,383` B (`7/7` `.so` `zipalign -c -P 16`), live SM6450 R8 launch (`+1s118ms`, zero crashes, 4/4 `200`, `17.9 ms` avg `/health`, `45.3 MiB` PSS + `9.4 MiB` SwapPss). See [docs/adaptive-reliability.md](docs/adaptive-reliability.md).

## Phase 7: Production Readiness & Release Candidate Validation (`feature/production-readiness-phase7`)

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
