# Fishbowl Stabilization Report (Phases 8.1 through 10)

Date: 2026-12-27
Repository: `https://github.com/Suz41/Fishbowl`
Branch: `feature/adaptive-reliability-phase8` (branched from `feature/production-readiness-phase7` at `c4964b43`; `feature/production-readiness` at `4a3ac0ec` preserved untouched)
Implementation Checkpoints: `a5f122b9` (Phase 8.1-8.3), `1735a305` (lint constant & codec-set cleanup)
Status: **Ready for Maintainer Review — Do NOT Merge, Tag, or Publish Yet**

## 1. Preserved Runtime Baseline

No runtime archives were rebuilt, mutated, upgraded, or downgraded:
- Jellyfin Server & Web: `12.4.0` (source commit `83d0d0e7f76e23e2e085c8ff67d28b772d35967d`, managed CI `51618647725`)
- .NET / ASP.NET Core Runtime: `10.0.16-2` (`linux-bionic-arm64`)
- Jellyfin FFmpeg: `8.1.3-2` (`Jellyfin-Fishbowl-8.1.3-2`, `--enable-gpl --enable-version3 --enable-jni --enable-mediacodec --enable-opencl`)
- SQLite: `3.55.0` (`libe_sqlite3.so`)
- OpenSSL: `3.5.10` (`libssl.so.3`, `libcrypto.so.3`)
- Native `.NET` launcher: `libdotnethost.so` (adapted from Pocketfin `dotnethost.c`, GPL-3.0)
- Bundled offline `split-components` `xz -7` archives: `109,216,308` B compressed (`343,504,232` B uncompressed, `3,087` entries)
  - `runtime-native.tar.xz`: `36,922,972` B (`258` entries, SHA-256 `126d0bc1e40870fce386c4d1c9e7bec3f89c6edd062474a6ed58c04b83b77b3c`)
  - `runtime-dotnet.tar.xz`: `26,986,860` B (`340` entries, SHA-256 `532cc519835e29d172c9e50cb47b6779e8776f83e2ecdfca5adb3f6556ee1551`)
  - `runtime-jellyfin.tar.xz`: `13,393,856` B (`126` entries, SHA-256 `3fe04455fdda631d409cea78826a8e5752eba85fda7586942e99fd7292077603`)
  - `runtime-web.tar.xz`: `31,912,620` B (`2,363` entries, SHA-256 `6dfbabe81a796e277846e7315cbc9d314393deeff379775cb26ecce61fd78ffd`)
- Android SDK targets: `compileSdkVersion=36`, `targetSdkVersion=35`, `minSdkVersion=21` (runtime `minAndroidApi=24`), `ndkVersion=29.0.14206865`

## 2. Confirmed Root Causes

1. **Historical "44 LMK events" and shrinking BENCH counters:** `dumpsys activity exit-info com.fishbowl.app` on SM6450 (`2026-12-27`) retained `17` records: `1` WebView sandbox process (`imp=400`, `pss=160MB`), `14` cached UI evictions (`imp=400`, `pss=0-73MB`), and `2` genuine server foreground-service LMK kills (`imp=125` at `12:14:06`, `pid=5803`, `pss=22MB`; and `12:22:51`, `pid=21796`, `pss=24MB`, auto-recovered via `START_STICKY` with `libdotnethost.so` PID `30991` up at `12:23:14`). `DiagnosticHistory` previously counted `imp=400` evictions as LMK kills and derived totals from `LIMIT_EVENTS=500`, causing counts to shrink on ring rollover.
2. **Termux `resolv.conf` `DirectoryNotFoundException`:** Byte-level scan of all bundled archives proved `runtime-jellyfin.tar.xz` has `0` Termux paths, whereas `runtime-dotnet.tar.xz` contains `lib/dotnet/shared/Microsoft.NETCore.App/10.0.16/System.Net.NetworkInformation.dll` with hardcoded UTF-16LE `/data/data/com.termux/files/usr/etc/resolv.conf` (and `dhclient.leases`) from Termux's pinned `dotnet-runtime-10.0=10.0.16-2`. `NetworkManager.cs` is not patched in `patches/jellyfin-12.4-native-integration.patch`. The pinned SHA-verified `.tar.xz` archive was intentionally NOT mutated locally. Live `/System/Info/Public` still reports `"LocalAddress":"http://127.0.0.1:8096"` until a reproducible CI runtime rebuild patches that path or `Jellyfin.Networking`.
3. **Standalone `TranscodeAdmissionController`:** Previously had `0` live callers; now integrated directly into `JellyfinServerService`.
4. **`36.47s` startup outlier:** `REINSTALL` runs included `~21.5s` archive extraction and smoke checks inside `benchPrelaunchMs`. Actual Jellyfin start was `~14.5s`.
5. **Unrestored `hardwareDecodingCodecs` after `SW_DECODE_HW_ENCODE`:** `restoreHardwareAfterCooldownIfDue()` and `enableVerifiedMediaCodec()` did not restore `hardwareDecodingCodecs` after `SW_DECODE_HW_ENCODE` cleared them, and `JellyfinApiClient.applyLiveEncodingMode()` needed exact normalized codec-set matching.
6. **Hardcoded public DNS in `resolv.conf`:** `JellyfinBootstrapper.ensureNetworkConfig()` previously wrote `8.8.8.8` / `1.1.1.1` non-atomically.
7. **Stale license versions in `THIRD_PARTY_LICENSES.md`:** Still referenced `.NET 10.0.12`, `FFmpeg 7.1.4`, and `"without --enable-mediacodec"`.
8. **`/proc/pressure/memory` PSI on Android 16:** Denied for untrusted app UID `u0_a1687` (`Permission denied`); cached fallback prevents repeated file errors.

## 3. Changes Applied (`a5f122b9`, `1735a305`)

- `HostMaintenance.kt`: Added cached `readMemoryPsiSomeAvg10()`, `psiSomeAvg10` overload on `observeResources(...)`, and disk-space-aware `pruneSegmentsForStorage()` (`256->128 MiB` when `<1 GiB` free, `512->256 MiB` normal, `STALE_SEGMENT_AGE_MS=12h`).
- `HybridTranscodePolicy.java`, `JellyfinApiClient.kt`, `JellyfinEncodingConfig.java`, `TranscodeLogTracker.java`: Added `FILTER_INIT_FAILURE`, `TONEMAP_FAILURE`, `CORRUPT_MEDIA`, and `NO_FALLBACK_CORRUPT_MEDIA` error taxonomy; skipped HW fallback on corrupt media; restored verified `hardwareDecodingCodecs` on cooldown recovery / manual reactivation with exact normalized codec-set checks in `applyLiveEncodingMode`.
- `NetworkUtils.java`, `JellyfinBootstrapper.java`, `JellyfinController.java`: Added `getAndroidDnsServers(Context)` (`ConnectivityManager.getLinkProperties`) and `getActiveInterfaceAddresses()` (IPv4 + global IPv6 excluding `rmnet`/CLAT/loopback); replaced hardcoded public DNS in `resolv.conf` with atomic `InstallJournal.writeAtomically()` writes; exported `FISHBOWL_LOCAL_ADDRESSES` and `FISHBOWL_DNS_SERVERS` to Jellyfin; switched post-stop cleanup to `pruneSegmentsForStorage()`; reset startup timers right before `launchServer()` after runtime replacement so extraction time is excluded from startup metrics.
- `JellyfinServerService.java`: Integrated `TranscodeAdmissionController` live with device-adaptive `maxHwInstances` (`1` on 2 GiB, `2` on 3-6 GiB, `3` on 8 GiB+), `transcode_admission` event logging, PSI input into `observeResources()`, and adaptive live transcode throttling (`true, 60s` under pressure or `>=2` concurrent transcodes on `<=4 GiB` devices, restoring `false, 180s` after `PRESSURE_RECOVERY_HOLD_MS`).
- `DiagnosticHistory.java`: Split `low_memory` exits using `ApplicationExitInfo.REASON_*` constants into `serverLmk` (`imp<=230/unknown`), `cachedEvictions` (`imp>=300`), and `webviewSandboxedExits` (`:sandboxed_process`); added lock-synchronized monotonic lifetime counters (`diagnostic_lifetime_counters`, reset only in `resetAll()`); corrected `"movies"` mislabel to `"sessions (N unique)"`; added `BUILD`, runtime versions, `ADMISSION`, rolling ring caps, and 5-second-poll accuracy caveat to exported BENCH reports.
- `scripts/audit-termux-paths.py`: Added read-only runtime archive auditor for `/data/data/com.termux` ASCII and UTF-16LE references.
- `THIRD_PARTY_LICENSES.md`: Synchronized versions and build flags with bundled runtime (`12.4.0`, `10.0.16-2`, `8.1.3-2`, `SQLite 3.55.0`, `OpenSSL 3.5.10`, Pocketfin GPL-3.0 `dotnethost.c`).
- `Phase81And83ReliabilityTest.java`: Added 5 regression tests (`50/395 -> 51/400`).

## 4. Build, Test & Lint Verification

| Check | Result | Status |
| --- | --- | --- |
| Unit tests (`:app:testDebugUnitTest`) | `51` suites / `400` tests, `0` failures, `0` errors, `0` skipped | PASS |
| Lint (`:app:lintDebug`, `abortOnError false`) | `0` new errors; `WrongConstant` reduced `4 -> 0`; pre-existing: `84` `NewApi` (`Process#isAlive`/`destroyForcibly`/`waitFor` API 26 vs declared `minSdk=21`, runtime `minAndroidApi=24`), `1` `MissingSuperCall` (`JellyfinWebActivity.java:583`), `1` local `PropertyEscape` (`local.properties:1`) | PASS (with pre-existing warnings/baseline) |
| Clean/incremental Debug APK (`1735a305`) | `130,469,107` B (`SHA-256 ACB9DFCA2B12FBE7E0185736D1E723F6E73F49F5E0B2636DAB301CAA470742F5`) | PASS |
| R8 Release APK (`1735a305`) | `122,429,408` B (`SHA-256 F862C52010A9B7511CBCBD015C68C7E65F286D47AE00C8F897A8719C9AA9A277`) | PASS |
| `zipalign -c -P 16 -v 4` (Release APK) | `7/7` `.so` aligned (`Verification successful`) | PASS |
| Signing certificate (`apksigner verify`) | Local `testkey_untrusted.jks` (`b6da01480eefd5fbf2cd3771b8d1021ec791304bdd6c4bf41d3faabad48ee5e1`) | BLOCKED (prod keystore required) |
| GitHub Actions CI (`a5f122b9`) | Linter Bot `52073254235` PASS (`2m29s`), Build Bot `52073254213` PASS (`5m44s`) | PASS |

## 5. Honest Remaining Limitations & Unverified Items

- **SM6450 upgrade of `1735a305`:** Pending user clearance because the device screen was awake in active foreground apps (`com.github.android` / `com.android.chrome` / `com.instagram.android`) with healthy `ee74bce7` Jellyfin PID `30991` running (`0` active client TCP streams). Live behavior of the new `a5f122b9`/`1735a305` paths is therefore `IMPLEMENTED BUT NOT LIVE VERIFIED`.
- **Termux `resolv.conf` inside `System.Net.NetworkInformation.dll`:** Needs reproducible CI rebuild of `runtime-dotnet` or a `Jellyfin.Networking` patch in `native-runtime-integration.yml`.
- **Declared `minSdkVersion=21` vs `84` `NewApi` calls:** Runtime already enforces `minAndroidApi=24`, and API 24-25 `Process` compatibility (`isAlive`/`destroyForcibly`/`waitFor`) remains unaudited on physical API 24-25 hardware.
- **Unverified matrices:** Multi-hour endurance (`30-60m` HW, `60m` hybrid, `60m` dual HW, `2h` mixed, `8h/24h/72h` soak), live >60s real-client playing card and TV midstream fallback, fresh airplane-mode wipe & fault-injection rollback, live Wi-Fi <-> cellular switch, non-Qualcomm ARM64 SoCs (MediaTek, Exynos, Tensor, Unisoc, Kirin), Android API 24-35, and real 16 KiB kernel hardware remain `NOT TESTED`.
- **Production release signing:** Remains `BLOCKED` on configuring `FISHBOWL_RELEASE_KEYSTORE_PATH` in GitHub Secrets.
