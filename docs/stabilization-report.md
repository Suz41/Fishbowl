# Fishbowl Stabilization Report (Phases 8.1 through 10)

Date: 2026-12-27
Repository: `https://github.com/Suz41/Fishbowl`
Branch: `feature/adaptive-reliability-phase8` (branched from `feature/production-readiness-phase7` at `c4964b43`; `feature/production-readiness` at `4a3ac0ec` preserved untouched)
Implementation Checkpoints: `a5f122b9` (Phase 8.1-8.3), `1735a305` (lint & codec-set cleanup), `cdd8bd29` (`0 NewApi` / API 21-25 compat + `.NET 10.0.16` CI), `31edad3b` / `32a52ad3` (`.NET` cross-build hardening), `e18ffe15` (Phase 8.4 removal & artifact staging), `baf0d677` (CI portable `System.Net.NetworkInformation.dll` overlay + AArch64 `hostfxr` ELF guard), `57864579` (integrated zero-Termux-`resolv.conf` `runtime-dotnet.tar.xz`)
Status: **Ready for Maintainer Review — Do NOT Merge, Tag, or Publish Yet**

## 1. Runtime Baseline (`57864579`)

All semantic component versions are preserved with zero downgrades. Only the pure-IL `System.Net.NetworkInformation.dll` inside `runtime-dotnet.tar.xz` was reproducibly replaced via GitHub Actions (`52086705992` + `52106707752`) to eliminate hardcoded Termux `resolv.conf` paths:
- Jellyfin Server & Web: `12.4.0` (source commit `83d0d0e7f76e23e2e085c8ff67d28b772d35967d`, managed CI `51618647725`)
- .NET / ASP.NET Core Runtime: `10.0.16-2` (`linux-bionic-arm64`; portable `System.Net.NetworkInformation.dll` CI `52086705992`, `83,456` B, SHA-256 `080D3E1E4DAF2E2453F3EA3DBF05AF550C1FD970300FF5B2388E07027E4194B9`, `com_termux: false`, `Total resolv.conf Termux references: 0`)
- Jellyfin FFmpeg: `8.1.3-2` (`Jellyfin-Fishbowl-8.1.3-2`, `--enable-gpl --enable-version3 --enable-jni --enable-mediacodec --enable-opencl`)
- SQLite: `3.55.0` (`libe_sqlite3.so`)
- OpenSSL: `3.5.10` (`libssl.so.3`, `libcrypto.so.3`; plus `libssl.so.4`/`libcrypto.so.4` retained — see Section 3)
- Native `.NET` launcher: `libdotnethost.so` (adapted from Pocketfin `dotnethost.c`, GPL-3.0)
- Bundled offline `split-components` `xz -7` archives: **`109,002,352` B compressed** (`-213,956` B vs `109,216,308` B baseline), **`343,412,072` B uncompressed**, `3,087` entries
  - `runtime-native.tar.xz`: `36,922,972` B (`258` entries, SHA-256 `126d0bc1e40870fce386c4d1c9e7bec3f89c6edd062474a6ed58c04b83b77b3c`) — unchanged
  - `runtime-dotnet.tar.xz`: **`26,772,904` B** (`340` entries, SHA-256 `9e96634737aac8112c498634c0aaa4eba08f2bbca9bab19601cbae562d779058`, prior `26,986,860` B / `532cc519...`)
  - `runtime-jellyfin.tar.xz`: `13,393,856` B (`126` entries, SHA-256 `3fe04455fdda631d409cea78826a8e5752eba85fda7586942e99fd7292077603`) — unchanged
  - `runtime-web.tar.xz`: `31,912,620` B (`2,363` entries, SHA-256 `6dfbabe81a796e277846e7315cbc9d314393deeff379775cb26ecce61fd78ffd`) — unchanged
- Android SDK targets: `compileSdkVersion=36`, `targetSdkVersion=35`, `minSdkVersion=21` (runtime `minAndroidApi=24`), `ndkVersion=29.0.14206865`

## 2. Confirmed Root Causes

1. **Historical "44 LMK events" and shrinking BENCH counters:** `dumpsys activity exit-info com.fishbowl.app` on SM6450 (`2026-12-27`) retained `17` records: `1` WebView sandbox process (`imp=400`, `pss=160MB`), `14` cached UI evictions (`imp=400`, `pss=0-73MB`), and `2` genuine server foreground-service LMK kills (`imp=125` at `12:14:06` and `12:22:51`, auto-recovered via `START_STICKY`). `DiagnosticHistory` previously counted `imp=400` evictions as LMK kills and derived totals from `LIMIT_EVENTS=500`, causing counts to shrink on ring rollover.
2. **Termux `resolv.conf` `DirectoryNotFoundException` (RESOLVED in `57864579`):** Byte-level audit showed `runtime-jellyfin.tar.xz` had `0` Termux paths, whereas `runtime-dotnet.tar.xz` contained Termux's `System.Net.NetworkInformation.dll` (`175,616` B) with hardcoded UTF-16LE `/data/data/com.termux/files/usr/etc/resolv.conf`. Rebuilt reproducibly in GitHub Actions (`52086705992`, `patches/dotnet-10.0.16-android-portable.patch`, `scripts/build-dotnet-bionic.sh`), verified `83,456` B pure IL reading `FISHBOWL_RESOLV_CONF` / `FISHBOWL_DNS_SERVERS` and catching `DirectoryNotFoundException`, and overlaid reproducibly via `.github/workflows/offline-runtime-bundle.yml` (`52106707752`, failing closed on `Total resolv.conf Termux references: 0`). `System.Private.CoreLib.dll` was intentionally NOT overlaid from `52086705992` to avoid ABI mismatch with Termux's `libcoreclr.so`. Note: `52086705992`'s `host/fxr/10.0.16/libhostfxr.so` picked an `x86-64` host copy; fixed in `baf0d677` with `verify-android-elf.py` and verified green in **`52106707711`** (`24m 02s`, `1442s`).
3. **Phase 8.4 Custom IP/URL & QR (REMOVED / DEFERRED in `e18ffe15`):** On SM6450 (`rmnet_data3` `192.0.0.2`, `rndis0` `10.59.219.207`), testing `10.10.10.9:8096` failed honestly with `SocketTimeoutException`. Per maintainer instruction, Custom IP/URL mode, endpoint `QR` buttons, and `Settings -> Connection Addresses` were cleanly removed for a future update.
4. **Standalone `TranscodeAdmissionController`:** Previously had `0` live callers; now integrated into `JellyfinServerService`.
5. **`36.47s` startup outlier:** `REINSTALL` runs included `~21.5s` archive extraction and smoke checks inside `benchPrelaunchMs`. Actual Jellyfin start was `~14.5s`.
6. **Unrestored `hardwareDecodingCodecs` after `SW_DECODE_HW_ENCODE`:** Restored on cooldown recovery / manual reactivation with exact normalized codec-set matching in `JellyfinApiClient.applyLiveEncodingMode`.
7. **Hardcoded public DNS in `resolv.conf`:** Replaced with atomic `ConnectivityManager.getLinkProperties` DNS writes (`InstallJournal.writeAtomically()`); exported `FISHBOWL_LOCAL_ADDRESSES` and `FISHBOWL_DNS_SERVERS`.
8. **Stale license versions in `THIRD_PARTY_LICENSES.md`:** Synchronized to `12.4.0`, `10.0.16-2`, `8.1.3-2`, `SQLite 3.55.0`, `OpenSSL 3.5.10`, and Pocketfin GPL-3.0 `dotnethost.c`.
9. **`/proc/pressure/memory` PSI on Android 16:** Denied for untrusted app UID (`Permission denied`); cached fallback prevents repeated file errors.
10. **84 `NewApi` lint findings (`minSdkVersion=21`):** Resolved to **`0` `NewApi`**, **`0` `MissingSuperCall`**, and **`0` `WrongConstant`** via `AndroidCompat.java` and API-level guards (`cdd8bd29`).

## 3. Phase 8.2G OpenSSL Audit

Dynamic-section (`llvm-readelf -d`) and managed-string inspection proved why all four OpenSSL SONAMEs must remain in `runtime-native.tar.xz`:
- `libavformat.so` directly links `libssl.so.3` and `libcrypto.so.3` (`OpenSSL 3.5.10`).
- `libcrypt.so` and `libsrt.so` directly link `libcrypto.so.4`.
- `libSystem.Security.Cryptography.Native.OpenSsl.so` probes `libssl.so.4` and `libssl.so.3` via `dlopen`.
- `System.Security.Cryptography.dll` (`1,024,512` B) retains OpenSSL backend references (`mentionsOpenSsl: true`, `mentionsAndroid: false`, `mentionsTermux: false`).
- `OPENSSL_CONF=/dev/null` avoids loading bulky example `etc/tls-3/openssl.cnf` while preserving TLS and certificate validation.

## 4. Key Changes (`a5f122b9` through `57864579`)

- `a5f122b9` / `1735a305`: Live `TranscodeAdmissionController`, cached PSI probe, adaptive throttling (`60s`), `FILTER_INIT_FAILURE`/`TONEMAP_FAILURE`/`CORRUPT_MEDIA` taxonomy + codec restore, atomic `LinkProperties` `resolv.conf` + `FISHBOWL_LOCAL_ADDRESSES`/`FISHBOWL_DNS_SERVERS`, disk-aware `pruneSegmentsForStorage()`, startup timer reset excluding extraction time, `serverLmk` (`imp<=230/unknown`) vs `cachedEvictions` (`imp>=300`) + `ApplicationExitInfo.REASON_*` constants + locked monotonic lifetime counters + `"sessions (N unique)"` + `BUILD`/runtime/`ADMISSION`, `scripts/audit-termux-paths.py`, `THIRD_PARTY_LICENSES.md` sync, and `Phase81And83ReliabilityTest`.
- `cdd8bd29`: Added `AndroidCompat.java` (`isAlive`, `destroyForcibly`, `waitFor`, `readAllBytes`, `moveReplace`) and API guards eliminating all `84` `NewApi` and `1` `MissingSuperCall` findings (`AndroidCompatTest.java`); fixed `DiagnosticHistory` `Health Checks` rounding (`1011 / 1012` -> `99.9%`); added `patches/dotnet-10.0.16-android-portable.patch`, `scripts/build-dotnet-bionic.sh`, and `.github/workflows/dotnet-bionic-runtime.yml`.
- `31edad3b` / `32a52ad3`: Hardened Termux patch/keyring downloads (`--retry 6 --retry-delay 3 --retry-all-errors`, `1s` pacing), installed host cross-build libs (`liblttng-ust-dev`, `libicu-dev`, `libkrb5-dev`, `zlib1g-dev`, `libssl-dev`, `libnuma-dev`, `libunwind-dev`), and applied Termux `0004-disable-lttng-fatal-error.patch`.
- `e18ffe15`: Removed Phase 8.4 (`ConnectionAddressManager.kt`, `ServerReachabilityVerifier.kt`, `QrCodeEncoder.kt`, `Phase84AndCompatTest.java`, Home `QR` buttons, `Settings -> Connection Addresses`) and switched `scripts/build-dotnet-bionic.sh` to dynamic `find` artifact staging (`52086705992` SUCCESS).
- `baf0d677`: Updated `scripts/build-dotnet-bionic.sh` to select AArch64 `libhostfxr.so` and run `verify-android-elf.py`; updated `.github/workflows/offline-runtime-bundle.yml` to reproducibly overlay portable `System.Net.NetworkInformation.dll` (`52086705992`) and fail closed on Termux `resolv.conf` references (`52106707752` SUCCESS, `Total resolv.conf Termux references: 0`).
- `57864579`: Integrated CI `52106707752`'s `runtime-dotnet.tar.xz` (`26,772,904` B, `-213,956` B, `340` entries) and updated `runtime-bundle-manifest.json` and `docs/runtime-compatibility-manifest.json`.

## 5. Build, Test, Lint & CI Verification

| Check | Result | Status |
| --- | --- | --- |
| Unit tests (`:app:testDebugUnitTest`) | `52` suites / `401` tests, `0` failures, `0` errors, `0` skipped | PASS |
| Lint (`:app:lintDebug`, `abortOnError false`) | `0` app errors; `0` `NewApi` (was `84`), `0` `MissingSuperCall` (was `1`), `0` `WrongConstant` (was `4`); only gitignored `local.properties` `PropertyEscape: 1` | PASS |
| Debug APK (`57864579`) | `130,151,001` B (`SHA-256 C8299572D4A3184794557FDDD3404E241BF5442013DBB7A0A06C62323879540B`) | PASS |
| R8 Release APK (`57864579`, `arm64-v8a`) | **`122,216,864` B** (`-213,913` B vs `e18ffe15`, `SHA-256 46CBAD9EC3EA89CF5C4C02CF54CF84048F5CD6F5C19BE823EF453484C90A3726`) | PASS |
| `zipalign -c -P 16 -v 4` (Release APK) | `7/7` `.so` aligned | PASS |
| Signing certificate (`apksigner verify`) | Local `testkey_untrusted.jks` | BLOCKED (prod keystore required) |
| GitHub Actions (`57864579`) | Linter Bot `52108389222` PASS (`145s`), Build Bot `52108389291` PASS (`332s`) | PASS |
| Offline bundle CI (`baf0d677`) | `52106707752` PASS (`331s`, `0` Termux `resolv.conf`), Linter `52106707743` PASS (`211s`), Build `52106707767` PASS (`366s`) | PASS |
| Reproducible `.NET 10.0.16` CI | `52086705992` (`e18ffe15`) PASS (`1769s`); `52106707711` (`baf0d677`, AArch64 `hostfxr` ELF check) **PASS (`1442s`, `24m 02s`)** | PASS |

## 6. Matched SM6450 Live Verification (iQOO Z9x `I2219`, Android 16 / API 36)

| Check / Metric | Phase 8 (`933a203f`) / `1735a305` | Latest (`e18ffe15` / `57864579` R8 Release) | Status |
| --- | ---: | ---: | --- |
| Upgrade install (`adb install -r`) | `Success` (data preserved) | `Success` (data preserved, `WARM TotalTime: 538 ms`) | PASS |
| `REINSTALL RUNTIME` (`split-components`, 2w) | `21,441 ms` total (`20,341 ms` extract, `1,025 ms` smoke, `c4c81c9f` Debug) | **`12,009 ms` total** (`11,441 ms` extract, `522 ms` smoke, `18 ms` swap, `thermal=1`, `availRamMB=865`, `3,087` entries, `network.xml` preserved) | PASS |
| Strict 4-endpoint readiness | `200/200/200/200` | `200/200/200/200` (`/health` `15.5ms`, `/System/Info/Public` `5.0ms`, `/Users/Public` `32.4ms`, `/web/index.html` `8.3ms`) | PASS |
| `/health` latency (5x avg) | `17.9 ms` | **`13.0 ms` avg** (`10.2-18.4 ms`) | PASS |
| App memory (R8 Release) | `45.3 MiB` PSS + `9.4 MiB` SwapPss | `27.7 MiB` PSS + `20.9 MiB` SwapPss (`e18ffe15` settled idle); `71.8 MiB` PSS + `10.2 MiB` SwapPss immediately post-reinstall (`57864579`) | PASS |
| Process hygiene | `1` `libdotnethost.so`, `0` FFmpeg | `1` `libdotnethost.so` (PID `16990`), `0` orphan FFmpeg | PASS |
| `BENCH` accuracy (`cdd8bd29`) | `"movies"` mislabel, `100%` round | Verified live: `1051 / 1052 OK (99.9%)`, `50 sessions (8 unique)`, `13 server LMK` / `35 Cached UI evictions` | PASS |
| Clean Home / Settings (`e18ffe15`) | Custom IP/QR present on `cdd8bd29` | Zero Custom IP, zero QR, zero `Connection Addresses`; `About` shows `Runtime Components Status: VERIFIED`, `3087 entries` | PASS |
| `resolv.conf` runtime logcat (`57864579`) | Hardcoded Termux path in DLL | `0` `resolv.conf` / `DirectoryNotFound` / `com.termux` matches in post-reinstall `logcat` (Release blocks `run-as` for on-disk Jellyfin log check) | PASS (logcat + archive byte scan) |
| 3-client multi-stream + transcoding | User-reported prior success | Not repeated on `57864579` in this session (preserved as user-reported prior evidence) | USER-REPORTED / NOT REPEATED |

Observations noted during live inspection:
- `About Fishbowl` status card wraps the label `Pack\nage` beside `XZ (bundled-xz-split · split-components) · 3087 entries` (cosmetic only).
- `LOGS` tab at `18:02:40` showed a third-party `Jellyfin.Plugin.PlaybackReporting` `ArgumentOutOfRangeException` on `SessionManager_PlaybackStop` (`User null stopped playback of 'Cosmic Samson'`). Not a Fishbowl runtime regression.
- SM6450 (`3.39 GiB` usable RAM) continues to see Android `lmkd` kills under heavy foreground social apps (e.g., Instagram filling zram), with reliable `START_STICKY` auto-recovery (`12:14`, `12:22`, `13:14`, `13:29`, `13:52`, `13:53`, `15:48`, `16:11`, `17:09`). Fishbowl does NOT claim LMK immunity.
- `/System/Info/Public` continues to emit `"LocalAddress":"http://127.0.0.1:8096"` under unmodified `NetworkManager.cs` (`--nonetchange`).

## 7. Honest Remaining Limitations & Unverified Items

- **Phase 9 (Universal Android Compatibility):** Static `NewApi` / `MissingSuperCall` / `WrongConstant` remediation is `PASS` (`0` app lint errors). Physical testing on **Android API 24-35** and **non-Qualcomm ARM64 SoCs** (MediaTek, Exynos, Tensor, Unisoc, Kirin) and **real 16 KiB kernel hardware** remains `NOT TESTED`.
- **Phase 9.1 (Endurance & Live Stress):** `30-60m` HW, `60m` hybrid, `60m` dual HW, `2h` mixed, `8h/24h/72h` soak, live >60s real-client playing card check, live TV midstream fallback, fresh airplane-mode wipe & fault-injection rollback, live Wi-Fi <-> cellular switch, and repeating the user-reported 3-client multi-stream transcode test on `57864579` remain `NOT TESTED`.
- **Phase 8.4 (Custom IP/URL & QR):** Intentionally removed and deferred to a future update (`e18ffe15`).
- **AArch64 `hostfxr` rebuild (`52106707711`):** CI build and `verify-android-elf.py` passed (`24m 02s`); native `hostfxr`/`coreclr` binaries are not yet swapped into the bundled runtime (only pure-IL `System.Net.NetworkInformation.dll` is overlaid in `57864579` to preserve Termux `libcoreclr.so` ABI compatibility).
- **Production release signing:** `BLOCKED` on configuring `FISHBOWL_RELEASE_KEYSTORE_PATH` in GitHub Secrets.
