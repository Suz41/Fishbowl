# Phase 8: Adaptive Reliability, P0 Smoke Fix & Intelligent Playback

Date: 2026-12-26
Branch: `feature/adaptive-reliability-phase8` (branched from `feature/production-readiness-phase7` at `c4964b43`; pre-existing `feature/production-readiness` at `4a3ac0ec` preserved untouched)
Status: **Ready for Maintainer Review — Do NOT Merge, Tag, or Publish Yet**
Primary Device: iQOO Z9x (`I2219`, Qualcomm `SM6450` / Snapdragon 6 Gen 1, Android 16 / API 36, `10BE6M0LZ0000CK`, kernel `MemTotal: 3,549,828 KiB`, `SwapTotal: 2,097,148 KiB`)

## 1. Preserved Runtime Baseline

No runtime components were upgraded, downgraded, or rebuilt during Phase 8:
- Jellyfin Server & Web `12.4.0`
- .NET / ASP.NET Core `10.0.16-2` (`linux-bionic-arm64`)
- FFmpeg `8.1.3-2` (`Jellyfin-Fishbowl-8.1.3-2`, custom MediaCodec HLS patches)
- SQLite `3.55.0`
- OpenSSL `3.5.10`
- `targetSdkVersion=35`, `minSdkVersion=21` (runtime `minAndroidApi=24`), `compileSdkVersion=36`
- Offline `xz -7` `split-components` bundle: `109,216,308` B compressed (`3,087` entries)
- Native APK libraries: `7/7` `.so` libraries `16 KiB` aligned (`zipalign -c -P 16` verified on Release APK)

## 2. Phase 8 Commits & CI Status

| Commit | Scope | Tests | CI |
| --- | --- | --- | --- |
| `c4c81c9f` | **P0 Release Blocker:** Fixed `.NET` smoke verification exit-1 banner (`Jellyfin.Server 12.4.0.0`), added full `launchServer()` env parity and stale `DOTNET_ROOT` clearing, bounded sanitized failure diagnostics (`BugReportHelper` + `AboutScreen` + `SetupScreen`), preserved prior `PENDING_VERIFICATION` journal on pre-swap failures, restored native executable links on failure/rollback, prevented overlapping reinstall requests, and restarted previous healthy server after failed replacement when active. Added `11` regression tests in `P0SmokeAndRollbackTest`. | `47` suites / `379` tests PASS | Linter `51970220925` PASS, Build `51970220915` PASS |
| `5c6b5a9a` | **Phase 8A Remainder:** Implemented canonical manifest-aware runtime identity comparison (`RuntimeUpdater.evaluateRemoteUpdate`) preventing cross-layout `single-solid` SHA vs `split-components` `combinedDigest()` mismatches, enforced ABI/minAndroidApi/downgrade/checksum fail-closed checks, and added `componentDigests`, `packageRevision`, and `sourceArchiveSha256` metadata fields. Added `Phase8ARuntimeUpdaterTest`. | Targeted PASS | Linter `51971510959` PASS (Build superseded by `7765121e`) |
| `7765121e` | **Phase 8B Security & Concurrency:** Scoped automatic pre-update and DB backups to app-private owner-only `files/auto_backups/`, excluded `fishbowl_jellyfin_api.xml` from external exports, hardened `FishbowlKeystoreCrypto` (`setRandomizedEncryptionRequired(true)`, Keystore-generated IV, no insecure disk fallback on real Android), encrypted cached `api_token` with `enc1:` AES-256-GCM + transparent migration, added HTTPS-only `<domain-config cleartextTrafficPermitted="false">` for `github.com`/`githubusercontent.com`/`themoviedb.org`/`omdbapi.com` in `network_security_config.xml`, synchronized atomic `network.xml` writes, and moved `getAvailableInternalStorageMb()` / `getDiskLogs()` / `recordKillEvent()` outside `synchronized (JellyfinController.this)` in `monitorExit`. Added `Phase8BSecurityAndConcurrencyTest`. | Targeted PASS | Linter `51972051376` PASS, Build `51972051368` PASS |
| `933a203f` | **Phase 8C-8F & 8I:** Added optional `/proc/pressure/memory` PSI parsing (`HostResourcePolicy.parseMemoryPsiSomeAvg10`, graceful `-1.0` fallback verified against SM6450 API 36 `Permission denied`), thread-safe TTL-bounded `TranscodeAdmissionController` with HDR/DV software tonemap RAM cost scoring, wired the previously unused `HybridTranscodePolicy.FallbackStageAction.SW_DECODE_HW_ENCODE` live fallback path (`HardwareDecodingCodecs: []`, keeping `EnableHardwareEncoding: true`) in `JellyfinApiClient` and `JellyfinEncodingConfig`, and hardened `DiagnosticsOptimizer.buildBoundedDiagnosticsReport` with credential redaction and UTF-8 safe truncation. Added `Phase8AdaptiveAndFallbackTest`. | `50` suites / `395` tests PASS | Linter `51973296223` PASS (Build superseded by `ee74bce7`) |
| `a5f122b9` | **Phase 8.1-8.3 Stabilization:** Integrated live `TranscodeAdmissionController`, PSI feed, and adaptive live throttling in `JellyfinServerService`; added `FILTER_INIT_FAILURE`/`TONEMAP_FAILURE`/`CORRUPT_MEDIA` taxonomy and restored verified `hardwareDecodingCodecs` after cooldown/reactivation; replaced hardcoded public DNS in `resolv.conf` with atomic `LinkProperties` DNS and exported `FISHBOWL_LOCAL_ADDRESSES`/`FISHBOWL_DNS_SERVERS`; excluded replacement extraction time from startup bench timers; added disk-aware `pruneSegmentsForStorage`; split `serverLmk` (`imp<=230`) vs `cachedEvictions` (`imp>=300`), added monotonic lifetime counters, fixed `"movies"` mislabel, added `BUILD`/runtime/`ADMISSION` to BENCH export, updated `THIRD_PARTY_LICENSES.md`, and added `scripts/audit-termux-paths.py` + `Phase81And83ReliabilityTest`. See [docs/stabilization-report.md](stabilization-report.md). | `51` suites / `400` tests PASS | Linter `52073254235` PASS, Build `52073254213` PASS |
| `1735a305` | **Phase 8.3 Cleanup:** Replaced numeric `ApplicationExitInfo` reason literals with named constants (`WrongConstant` `4 -> 0`), synchronized `bumpLifetimeCounter`, tightened `imp<=230/unknown` label, and changed `decAlreadyRestored` in `JellyfinApiClient.kt` to compare normalized codec sets. | `51` suites / `400` tests PASS | Verified live on SM6450 (`a775d720` docs CI: Linter `52074095617` PASS, Build `52074095643` PASS) |
| `cdd8bd29` | **API 21-25 Compat & `.NET` CI:** Added `AndroidCompat.java` eliminating all `84` `NewApi` and `1` `MissingSuperCall` lint findings, fixed `Health Checks` rounding (`99.9%`), added `patches/dotnet-10.0.16-android-portable.patch`, `scripts/build-dotnet-bionic.sh`, and `.github/workflows/dotnet-bionic-runtime.yml` (plus Phase 8.4 UI later removed in `e18ffe15`). | `AndroidCompatTest` PASS | Build `52077892092` PASS (`Linter 52077892083` transient Maven 429) |
| `31edad3b` / `32a52ad3` | **`.NET 10.0.16` CI Hardening:** Added retry/pacing for Termux fetches, host cross-build libs (`liblttng-ust-dev`, `libicu-dev`, `libkrb5-dev`, `libunwind-dev`), and `0004-disable-lttng-fatal-error.patch`. | — | `32a52ad3`: Linter `52080979328` PASS, Build `52080979325` PASS |
| `e18ffe15` | **Revert Phase 8.4 & `.NET` Staging:** Removed Custom IP/URL, endpoint `QR`, and `Settings -> Connection Addresses` per user request; switched `.NET` staging to dynamic `find`. | Clean UI verified on SM6450 | `.NET` `52086705992` PASS (`1769s`), Linter `52086705874` PASS, Build `52086705923` PASS |
| `baf0d677` | **Portable NetInfo Overlay & ELF Guard:** Enforced AArch64 `libhostfxr.so` + `verify-android-elf.py` in `.NET` build and overlaid portable `System.Net.NetworkInformation.dll` (`83,456` B, `0` Termux `resolv.conf`) in `offline-runtime-bundle.yml`. | — | Bundle `52106707752` PASS (`331s`), `.NET` `52106707711` PASS (`1442s`), Linter `52106707743` PASS (`211s`), Build `52106707767` PASS (`366s`) |
| `57864579` | **Zero-Termux `runtime-dotnet.tar.xz`:** Integrated `52106707752`'s archive (`26,772,904` B, `-213,956` B, `340` entries, `0` Termux `resolv.conf`); R8 Release APK `122,216,864` B (`7/7` `16 KiB`). | `52` suites / `401` tests PASS; `0` app lint errors | Linter `52108389222` PASS (`145s`), Build `52108389291` PASS (`332s`); SM6450 `REINSTALL` PASS (`12,009 ms`, `4/4` `200`, `13.0 ms` `/health`) |

## 3. P0 Root Cause & Live SM6450 Proof

Live reproduction on SM6450 (`run-as com.fishbowl.app` on Debug APK, zero data wipe) proved the exact failure mechanism:

- Invoking `libdotnethost.so <prefix>/lib/dotnet <prefix>/lib/dotnet/host/fxr/10.0.16/libhostfxr.so <prefix>/lib/jellyfin/jellyfin.dll --version` loaded CoreCLR and `jellyfin.dll` cleanly in `194 ms`, printed `Jellyfin.Server 12.4.0.0` to **stderr**, and exited with code **`1`** (standard `CommandLineParser` behavior in Jellyfin 12.4.0).
- `ElfCheck.runSmokeChecks()` previously required `exitValue() == 0`, discarded stdout/stderr/exit code, omitted `DOTNET_ROOT`/`DOTNET_EnableWriteXorExecute=0`/`TMPDIR`/`HOME`/TLS env vars, and reported generic `ffmpegOk=true, dotnetOk=false`.
- Validation was NOT bypassed: exit `1` is accepted **only** when using `libdotnethost.so` with a valid `^Jellyfin\.Server\s+\d+\.\d+\.\d+(?:\.\d+)?$` banner line and zero linker/CoreCLR/exception error markers. Bad `libhostfxr.so` (`exit=3`), missing `LD_LIBRARY_PATH` (`exit=137`), bad `dotnet_root` (`exit=150`), bad `jellyfin.dll` (`exit=155`), and arbitrary `exit=1` all remain strictly rejected.

Live `Settings -> Reinstall Runtime` run on SM6450 (`c4c81c9f` Debug APK, preserving all data):
- Adaptive extraction: `workers=2` (`cores=8, availRamMB=672, thermal=1`), extracted `3,087` entries in `20,341 ms`.
- `[INSTALL_BENCH] layout=split-components pendingVerify=true total=21441ms extract=20341ms prep=3ms patch=0ms elf=21ms smoke=1025ms swap=25ms cleanOld=0ms`.
- Manifest upgraded cleanly from `2026-12-25` (`115,772,360` B / `3,636` entries / `targetAndroidApi: 28`) to `109,216,308` B / `3,087` entries / `targetAndroidApi: 35`.
- `PENDING_VERIFICATION` preserved `usr.old.1798300185123` until all 4 strict endpoints passed (`200` across `/health`, `/System/Info/Public`, `/Users/Public`, `/web/index.html`), then `RuntimeCommitConfirm` removed backup and journal cleanly.
- `jellyfin.db` remained intact (`6,557,696` B), `opt/jellyfin/bin/{ffmpeg,ffprobe}` symlinks pointed to the active APK `nativeLibraryDir`, and MediaCodec/OpenCL/tonemapx probes all remained available (`["h264_mediacodec", "hevc_mediacodec", "tonemapx", "tonemap_opencl", "opencl", "mediacodec"]`).
- `Settings -> Check Runtime Update` ran separately without dialog loops or false crashes.

## 4. Phase 8 Build & SM6450 Verification Summary

| Metric / Check | Phase 7 (`baf38449`) | Phase 8 (`933a203f`) | Status |
| --- | ---: | ---: | --- |
| Unit tests | `46` suites / `368` tests | **`50` suites / `395` tests** (`0` fail/err/skip) | PASS |
| Lint (`lintDebug`) | PASS | PASS | PASS |
| Debug APK (`arm64-v8a`) | `130,251,887` B | `130,303,279` B (`BA33186E...`) | PASS |
| R8 Release APK (`arm64-v8a`) | `122,408,637` B | `122,420,383` B (`B2C5CA62...`) | PASS |
| `zipalign -c -P 16` (Release `.so`) | `7/7` | `7/7` | PASS |
| R8 APK cold launch (`adb install -r`) | `+789ms` | `+1s118ms`, zero R8 crashes, `suz (Admin)` & 4 posters intact | PASS |
| First start after upgrade (`thm=2`, `229 MiB` swap) | — | `13.96s` state (`14.48s` wall), 4/4 `200`, `1` `libdotnethost.so`, `0` FFmpeg | PASS |
| `/health` 5x latency (R8 Release) | `16.9 ms` avg | **`17.9 ms` avg** (`11.3-27.3 ms`) | PASS |
| App memory (R8 Release, post-start) | `52.4-67.7 MiB` PSS | `45.3 MiB` PSS + `9.4 MiB` SwapPss (`4.4 MiB` Java Heap) | PASS |
| Live `REINSTALL RUNTIME` (P0) | FAIL (`dotnetOk=false`) | PASS (`smoke=1025ms`, `3087` entries, `PENDING_VERIFICATION` committed) | PASS |
| Live `/proc/pressure/memory` PSI probe | Untested | `Permission denied` on API 36; falls back cleanly to `-1.0` | PASS (fallback) |
| Live >60s real-client playing card check | Pending | Anchor rollover verified in code across Home/notif/DeviceDetail; live >60s watch still pending | PARTIAL |
| `30-60m` HW / `2h` mixed / `8h-72h` soak | Pending | Not executed in session (not simulated) | NOT TESTED |
| Fresh airplane-mode wipe & fault-injection rollback | Pending | Preserved live user data; covered by `P0SmokeAndRollbackTest` + `Phase4InstallTest` | NOT TESTED |
| Non-Qualcomm ARM64 SoCs & API 24-35 | Pending | SM6450 API 36 only | NOT TESTED |
| Production keystore release signing | Blocked | Local builds use `testkey_untrusted.jks` | BLOCKED |

## 5. Rollback & Remaining Items

To roll back Phase 8 code changes, checkout `feature/production-readiness-phase7` at `c4964b43`. No database schema, media folder layout, or offline runtime archive format changed in Phase 8. Note that `RuntimeUpdater.kt` now prevents cross-layout SHA mismatches, while production release tagging remains blocked on configuring the production signing keystore and completing the pending real-client/multi-SoC/soak tests.
