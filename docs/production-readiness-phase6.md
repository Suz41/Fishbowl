# Phase 6: Production Readiness, Compatibility & Release Candidate Audit

Branch: `feature/production-readiness` (branched from `feature/runtime-efficiency` commit `98362ee9`)

This document captures the production-readiness audit, security hardening implemented in Phase 6, compatibility matrix, storage breakdown, CI/CD coverage, upgrade/rollback guidance, and release-candidate blockers.

## 1. Security Review & Hardening Implemented

| Area | Finding | Status |
| --- | --- | --- |
| Runtime archive symlinks (`Archives.kt`) | Entry path traversal (`..`) was checked, yet symlink targets were not validated against escaping `$PREFIX` / `destDir`. | **Fixed** via `isSafeSymlinkTarget()` (pure POSIX normalization on absolute paths, blocks `../` escapes and non-runtime absolute paths like `/data/data/com.fishbowl.app/shared_prefs/`). |
| Remote runtime downloads (`Downloader.kt`) | Plaintext `http://` URLs were accepted if passed in a release JSON payload. | **Fixed** via `requireHttpsUrl()` enforcing `https://` for both archive downloads and `.sha256` fetches. |
| Remote runtime checksum (`RuntimeUpdater.kt`) | When both inline `sha256` and `sha256Url` were missing, download proceeded unverified. | **Fixed** (fail-closed: refuses unverified remote runtime updates without a valid 64-hex SHA-256 digest). |
| Compatibility manifest (`RuntimeManifest.kt`) | Missing `abi`, `minAndroidApi`, `targetAndroidApi`, `dotnetVersion`, `ffmpegVersion` metadata. | **Fixed** with backward-compatible JSON defaults + canonical `docs/runtime-compatibility-manifest.json`. |
| Exported Android components (`AndroidManifest.xml`) | Checked all activities, services, providers, receivers. | **Verified:** Only `FishbowlActivity` (launcher/LEANBACK/QS prefs), `FishbowlWidgetProvider`, and `FishbowlQuickSettingsTileService` (`BIND_QUICK_SETTINGS_TILE`) are exported. All others are `exported="false"`. |
| Remote access default | `network.xml` default configuration. | **Verified:** `<EnableRemoteAccess>false</EnableRemoteAccess>` on fresh install. |
| Local HTTP traffic (`usesCleartextTraffic=true`) | Required for LAN `http://<ip>:8096` Jellyfin hosting and local health probes. | **Documented:** Intended for trusted local networks / hotspots only, never public internet exposure without TLS/reverse proxy. |
| Keystore signing (`app/build.gradle`) | Debug and local compilation validation fall back to public `testkey_untrusted.jks`. CI release builds throw `GradleException` without `FISHBOWL_RELEASE_KEYSTORE_PATH` / GitHub Secrets. | **Verified safe in CI** (no credentials modified or exposed). Never publish local testkey builds as production releases. |
| Secrets & diagnostics | `events.json`, `TranscodeLogTracker`, `FishbowlTerminalEngine`. | **Verified:** Zero media path/filename/title leaks (`FishbowlMedia`, `In The Grey`, `4kHdHub` = `0`); `Trakt.xml` tokens never logged. |

## 2. Android Device & Chipset Compatibility Matrix

- **Minimum API:** Android 5.0 (API 21) declared in `gradle.properties` (`compileSdk 36`, `ndkVersion 29.0.14206865`).
- **Target API:** API 28 — intentionally pinned because Android 10+ (API 29+) enforces W^X (`noexec`) on app `filesDir`, blocking execution of extracted `dotnet` and `ffmpeg` binaries without a full `nativeLibraryDir` redesign.
- **Architecture:** `arm64-v8a` only (32-bit ARM and x86 are unsupported).

| Chipset / Platform | Status | Notes |
| --- | --- | --- |
| Qualcomm Snapdragon `SM6450` (iQOO Z9x, Android 16, 4 GB RAM) | **Verified** | 73m Direct Play HEVC 10-bit HDR10 (0 est. stalls), 135/135 health checks, 4.6%/hr unplugged drain, 0.42s clean shutdowns, `c2.qti.*` probed. Historical `LMK 3` recorded under system-wide 4 GB pressure. |
| Other Qualcomm Snapdragon (ARM64) | Unverified | Expected compatible (software transcoding default). |
| MediaTek Dimensity / Helio (ARM64) | Unverified | Expected compatible for software server hosting; HW codecs unverified. |
| Samsung Exynos (ARM64) | Unverified | Expected compatible for software server hosting; HW codecs unverified. |
| Google Tensor (ARM64) | Unverified | Expected compatible for software server hosting; HW codecs unverified. |
| Unisoc / older ARM64 (< Android 10) | Unverified | MediaCodec hardware classification requires API 29+. |

## 3. Hardware Acceleration Status (Honest Production Gate)

- **Jellyfin server hardware acceleration:** **Disabled (`none` / software only).**
- **Exact blockers:** Bundled FFmpeg `7.1.4-Jellyfin` lacks `--enable-mediacodec`, and bundled Jellyfin `12.4.0` lacks a `mediacodec` `HardwareAccelerationType` backend. `v4l2m2m` fails with `Permission denied` on Android `/dev/video*`.
- **Safe guard:** `HardwareAccelerationPolicy` enforces a 4-part gate, and `JellyfinEncodingConfig.updateTranscodingMode()` refuses to write `mediacodec` to `encoding.xml` while any gate is false.
- **Build blueprint ready:** `scripts/build-ffmpeg-mediacodec.sh` (requires Linux/CI runner + `jellyfin-ffmpeg 7.1.4` source + ARM64 deps + `.NET 10 SDK` + `jellyfin 12.4.0` source for full integration).

## 4. CI/CD Improvements (Priority 12)

- Updated `.github/workflows/build.yml` and `.github/workflows/lint.yml` to run on `'feature/**'` and `'fix/**'` branches (in addition to `main`, `develop`, `'release/**'`).
- Added automated **Runtime Archive Integrity & Manifest Validation** in `build.yml`: concatenates `jellyfin-bootstrap.tar.xz.part_*`, verifies SHA-256 against `jellyfin-bootstrap.tar.xz.sha256`, validates `docs/runtime-compatibility-manifest.json` JSON syntax, and runs `bash -n scripts/build-ffmpeg-mediacodec.sh`.
- `release.yml` remains gated behind explicit manual `'RELEASE'` confirmation or release tags plus GitHub Secret signing key.

## 5. Runtime Storage & Upgrade / Rollback Procedure

- **Bundled runtime archives:** 3 `.tar.xz` chunks (`part_aa.xz` 52,428,800 B, `part_ab.xz` 52,428,800 B, `part_ac.xz` 23,560,216 B) = **128,417,816 bytes (122.47 MiB)**; verified SHA-256: `8b220fce8b4f9cf3ea9ea57c98b4ac3257b8fecfc9e9038703ef85c88af99499`.
- **Debug APK (`Fishbowl-v1.4.11-beta.1-debug-arm64-v8a.apk`):** **159,284,783 bytes (151.91 MiB)** — SHA-256 `6b25f61c63d59bd67e6a6e32c47e7b1c05fb70911fdba877053117182d95601e` (testkey, testing only).
- **R8 Release-Validation APK (`Fishbowl-v1.4.11-beta.1-release-arm64-v8a.apk`):** **151,380,478 bytes (144.37 MiB)** — SHA-256 `86f7107f8a6f4421c9be86da97afb6007be492da3bf9e81705a3a88a12c21e9d` (`-7.90 MB` / `-5.0%` vs debug; local validation testkey only, do NOT publish!). Runtime `.tar.xz` chunks represent `84.8%` of the R8 release APK.
- **Verification:** `38` suites, `299` tests, `0` failures, `0` errors, `0` skipped; `LINT_ERRORS=84`, `LINT_WARNINGS=689`.
- **Minimum free internal storage:** `600 MiB` clean install, `850 MiB` staged upgrade.
- **Upgrade safety:** `StagedInstall` extracts to `usr.staging.<tx>`, validates ELF/executables, preserves `usr.old.<tx>` during swap, journals phase in `InstallJournal`, and never overwrites `files/home/` (databases, configs, libraries, plugins, watch history).
- **Database rollback warning:** Never launch an older Jellyfin major/minor build against a migrated `jellyfin.db` without restoring the matching pre-upgrade `v3` backup from `BackupRestoreManager`.

## 6. Release Candidate Recommendation (`v1.4.11-rc.1`)

- Current git tags peak at `v1.4.10-beta.2`. Current code baseline pins `versionName "1.4.11-beta.1"` / `versionCode 101418` (referenced by `BackupRestoreSecurityTest`, `BugReportHelperTest`, and `ServiceLifecycleContractsTest`).
- **Recommended next RC tag (do NOT publish without maintainer sign-off + production keystore):** `v1.4.11-rc.1` (`versionCode 101419`).

### Release Candidate Changelog Summary (vs `v1.4.10-beta.2`)
- Standalone Jellyfin `12.4.0` / `.NET 10.0.12` / `FFmpeg 7.1.4-Jellyfin` ARM64 host (removed companion `*arr` daemons).
- Quick Connect CameraX + ML Kit OCR/QR scanner and `DeviceDetailActivity` playback diagnostics.
- Direct online/offline multi-path library manager, background MKV repair (`MkvRepairService`), and library health checks.
- Minimal OLED `LOGS | TERM | BENCH` tab with auto playback/power/seek/startup/crash reports, multi-select export, and auto-save on reset.
- Phase 4: `/system/fonts` directory fix & surgical XML auto-repair, privacy-safe short-lived FFmpeg job tracking, Trakt HTTP 422 attribution, `BENCH` ratio accuracy fix, `HardwareAccelerationPolicy` 4-part gate, and `scripts/build-ffmpeg-mediacodec.sh`.
- Phase 5: RAM-aware `DOTNET_GCConserveMemory=5` & `ForceMaxWorkerThreads` cap, hidden `BENCH` polling leak fix & `onTrimMemory`, adaptive screen-off idle polling, zero-churn `TranscodeLogTracker` signature cache, reused `ResourceMonitor`, idle bitmap cache trim, and `512 -> 256 MiB` bounded transcode segment cleanup.
- Phase 6: Archive symlink target escape blocking, HTTPS-only remote runtime downloads, fail-closed SHA-256 verification, expanded `RuntimeManifest`, CI coverage for `feature/**` and `fix/**` + archive SHA-256 validation, and updated compatibility/license docs.

## 7. Remaining Blockers Before Public Stable Release
1. Production keystore signing on the release tag (`v1.4.11-rc.1`, `versionCode 101419`) — requires maintainer authorization.
2. External Linux/CI cross-compilation for FFmpeg `--enable-mediacodec`, Jellyfin `12.4.0` `mediacodec` backend, and `SplashscreenPostScanTask` internal caching (requires upstream sources + ARM64 dep prefix + `.NET 10 SDK`).
3. Multi-vendor device validation across MediaTek, Exynos, Tensor, and Unisoc ARM64 hardware, plus a clean-install test and long-idle Phase 5 memory comparison.
4. Maintainer decision on `targetSdkVersion 28` vs long-term `nativeLibraryDir` packaging for distribution channels requiring newer target SDKs.
