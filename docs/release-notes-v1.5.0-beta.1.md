# Fishbowl v1.5.0-beta.1 — Native Runtime, Private Signing & Performance Overhaul

**Pre-release beta** of **Fishbowl** — standalone, fully offline Jellyfin Server `12.4.0` for Android ARM64.

| Field | Verified Value |
| :--- | :--- |
| Version | `1.5.0-beta.1` (`versionCode 101500`) |
| Commit / CI | `1e7e0be8` (`Release Bot 52253197889` PASS) |
| Previous Pre-Release | `v1.4.10-beta.2` (`versionCode 101418`, legacy public testkey, universal ABIs, `targetSdk 28`) |
| Asset | `Fishbowl-v1.5.0-beta.1-release-arm64-v8a.apk` (`122,233,365` bytes / `116.57 MiB`) |
| APK SHA-256 | `6861ae06d37bff0c5bbb32a7be01b4cd337f08ac2763ccc6cbddf9952f5c73b6` |
| Signing Certificate | `CN=Fishbowl, OU=Release, O=Suz41` (`4096`-bit RSA, `SHA256withRSA`, `v1`/`v2`/`v3`) |
| Cert SHA-256 | `a5fafa824fb53276b71644129a6cdd76b56345b45493a0ad25d8327735ff350b` |
| Cert SHA-1 | `5c2e8fc7ef01ed1521c29e7689a55cfaf449bd9b` |

---

## Important Upgrade & Signing Notice (One-Time Clean Break)

Prior releases (`v1.4.0` through `v1.4.10-beta.2`) were signed with the legacy public Termux development key (`testkey_untrusted.jks`, `b6da01480eefd5fbf2cd3771b8d1021ec791304bdd6c4bf41d3faabad48ee5e1`). Starting with `v1.5.0-beta.1`, Fishbowl rotates cleanly to a private production signing key (`targetSdk 35`, `arm64-v8a` only) and blocks `testkey_untrusted.jks` in both `release.yml` and `app/build.gradle`.

Existing installs from `<= v1.4.10-beta.2` **cannot upgrade in place** (`INSTALL_FAILED_UPDATE_INCOMPATIBLE`). Migrate once safely:

1. In your current Fishbowl install, open **Settings -> Backup & Restore** and export a manual backup snapshot to `/storage/emulated/0/FishbowlMedia/Backups`, `Downloads/FishBowl_Backups`, or a user-chosen SAF folder (do not rely on app-private `files/auto_backups/`).
2. Confirm the backup completes cleanly, and verify your downloaded `v1.5.0-beta.1` APK checksum (`sha256sum -c release-checksums.sha256`) and signing certificate fingerprint above.
3. Uninstall the previous Fishbowl app (media libraries and external backup ZIPs remain untouched).
4. Install `Fishbowl-v1.5.0-beta.1-release-arm64-v8a.apk` (`arm64-v8a` required).
5. Launch Fishbowl, allow offline runtime extraction, tap **RESTORE BACKUP** in the recovery prompt (or select the ZIP via **Settings -> Backup & Restore -> CHOOSE FROM FILES... (SAF)**), wait for server readiness, and sign back into the Jellyfin UI once if prompted. Jellyfin accounts, hashed passwords, libraries, plugins, configs, and watch history restore intact.

Full forensic report: [`docs/apk-signing-security-audit.md`](https://github.com/Suz41/Fishbowl/blob/main/docs/apk-signing-security-audit.md).

---

## Changelog, Updates & Improvements (since `v1.4.10-beta.2`)

### 1. Security, Signing & Supply-Chain Hardening
- **Private Production Signing (Option C):** Generated a dedicated `PKCS12` `4096`-bit RSA (`SHA256withRSA`) release keystore valid through 2054, enabled APK Signature Schemes `v1`, `v2`, and `v3`, and explicitly rejected the public Termux `testkey_untrusted.jks` fingerprint (`b6da0148...`) in Gradle and CI.
- **Release Workflow Hardening (`release.yml`, `nightly.yml`):** Removed password exports from `GITHUB_ENV` (scoped strictly to the Gradle build step `env:`), decoded the keystore into `chmod 600` runner temp storage with `if: always()` cleanup, added mandatory `apksigner` certificate pinning (handles both legacy and build-tools 36.1+ label formats), and updated `nightly.yml` to `-PvalidateReleaseCompilation=true`.
- **App & Runtime Security:** Scoped automatic backups to owner-only `files/auto_backups/`, excluded `fishbowl_jellyfin_api.xml` from external exports, hardened `FishbowlKeystoreCrypto` (randomized Keystore IV, no insecure Android fallback), encrypted cached `api_token` with AES-256-GCM (`enc1:`), enforced HTTPS-only remote domain configs, added atomic `network.xml` writes, zip-bomb extraction bounds (`20,000` entries / `512 MiB` total / `64 MiB` single entry), loopback-only WebView JS bridge, PIN notification privacy, strict `.sha256` & signing-cert checks in `UpdateManager`, and unlocked `monitorExit` disk I/O.
- **CI Maintenance:** Integrated `actions/setup-java@v5` and `actions/github-script@v9` from `main` while preserving standalone Fishbowl architecture (companion `*arr` stack removed).

### 2. Modern Android Native Runtime (`targetSdk 35`, `16 KiB` Aligned)
- **Bundled Fully Offline Runtime (`split-components`, `xz -7`):** `109,002,352` bytes compressed / `343,412,072` bytes uncompressed / `3,087` entries; zero mandatory download on initial setup.
  - **Jellyfin Server & Web `12.4.0`:** EF Core compiled model, plugin discovery cache, splashscreen SHA-256 cache, MediaCodec async backend.
  - **.NET / ASP.NET Core `10.0.16-2` (`linux-bionic-arm64`):** Reproducibly rebuilt portable `System.Net.NetworkInformation.dll` (`83,456` B, **`0` Termux `resolv.conf` references**, `-213,956` B archive reduction).
  - **Jellyfin-FFmpeg `8.1.3-2` (`Jellyfin-Fishbowl-8.1.3-2`):** Custom MediaCodec HLS patches (`-ndk_codec 1 -ndk_async 1`, `--enable-gpl --enable-version3 --enable-jni --enable-mediacodec --enable-opencl`).
  - **SQLite `3.55.0`** (`libe_sqlite3.so`) and **OpenSSL `3.5.10`** (`libssl.so.3`/`libcrypto.so.3` plus `.so.4` compatibility).
- **Modern `execve()` Packaging:** APK-packaged `16 KiB`-aligned native executables (`libdotnethost.so`, `libffmpeg.so`, `libffprobe.so`) with `useLegacyPackaging=true`, atomic symlink sync, and `specialUse` foreground service.
- **API 21–25 Compatibility:** Added `AndroidCompat.java` and API guards, clearing all `84` `NewApi` and `1` `MissingSuperCall` lint findings (`0` app lint errors; declared `minSdkVersion 21`, runtime requires Android 7.0+ / API 24+).
- **APK Size Optimization:** Byte-level pruning, symbol stripping, `xz -7`, `arm64-v8a` release split, and `shrinkResources true` reduced the Release APK from `~212.6 MB` (`v1.4.10-beta.2` universal) to **`116.57 MiB` (`122,233,365` bytes)**.

### 3. Startup, Reliability & Adaptive Playback
- **P0 `.NET` Smoke Check & Rollback Fix:** Fixed false `dotnetOk=false` reinstall failures (`Jellyfin.Server 12.4.0.0` banner with exit code `1`), matched `JellyfinController.launchServer()` env parity in `ElfCheck.runSmokeChecks()`, preserved pre-swap `PENDING_VERIFICATION` journal entries, enforced canonical manifest-aware `RuntimeUpdater` identity checks, and prevented setup overlay loops on healthy installs.
- **Adaptive Hosting & Transcoding:** Added `DeviceCapabilityModel` with alias deduplication and fingerprinted capability caching; 4-tier RAM/swap/thermal `HostResourcePolicy` with hysteresis and cached `/proc/pressure/memory` PSI probing; live `TranscodeAdmissionController`; adaptive live transcode throttling; `HybridTranscodePolicy` single-stage fallback including wired `SW_DECODE_HW_ENCODE`; error taxonomy (`FILTER_INIT_FAILURE`, `TONEMAP_FAILURE`, `CORRUPT_MEDIA`); cooldown HW restoration; and disk-aware `pruneSegmentsForStorage()`.
- **Networking & Background Survival:** Atomic `LinkProperties` DNS writes to `resolv.conf` (no hardcoded `8.8.8.8`/`1.1.1.1`), exported `FISHBOWL_LOCAL_ADDRESSES`/`FISHBOWL_DNS_SERVERS`, `START_STICKY` FGS self-demote fix, `CrashLoopGuard` `.commit()`, cross-day FFmpeg stop correlation, and orphan FFmpeg cleanup.
- **Playing Card Timestamp Fix:** 15-second playback anchor rollover across Home, notification `1001`, and Device Detail eliminating 60s elapsed/remaining snapback.

### 4. Minimal OLED UI & `BENCH` Diagnostics
- **Single Selected `NOW PLAYING` Card:** Replaced stacked multi-client play cards with one active card and a compact horizontal chip selector (`X / Y CLIENTS`, hidden when `<= 1` client plays).
- **Header & Startup Cleanup:** Removed the global blue header progress bar and replaced the boxy startup card with a minimal unboxed single-line progress row (`1/4`–`4/4`) over a `2dp` white bar.
- **Simplified `BENCH` Summary:** Added a 2x3 quick-glance stat grid (showing combined `RAM + swap` total instead of bare RAM), plain-English stability line, and deduplicated `Recent Plays`; moved full technical history, monotonic lifetime counters, and battery charge-counter caveats to `DETAILS`. Added `DiagnosticHistory.trimMemoryCaches()` on `TRIM_MEMORY_UI_HIDDEN`.
- **Settings & About Polish:** Green granted/exempt permission indicators; upgraded `Accounts & Passwords` avatar cards with status dots and masked password `SHOW`/`HIDE` toggle; unified `About Fishbowl` `RUNTIME & SPECS` card (fixed `Pack`/`age` wrap, monochrome `OPEN SOURCE`); streamlined TV series details with seasons, episodes, sizes, and offline snapshot parity.
- **Diagnostic Accuracy Fixes:** Split `serverLmk` vs `cachedEvictions` vs `webviewSandboxedExits`, fixed `Health Checks` rounding (`99.9%`), emitted `completed_exit_0` for correlated graceful FFmpeg exits, and classified explicit software encoders (`libx264`, `libx265`, `libvpx`, `libsvtav1`) honestly as `SW`.

---

## Verified Live Results (SM6450, Android 16 / API 36)

Tested on **iQOO Z9x (`I2219`, Qualcomm `SM6450`, `3.39 GiB` usable RAM)** with the production-signed `v1.5.0-beta.1` Release APK:

- **CI & Automated Checks:** `52` suites / `402` unit tests (`0` fail/err/skip), `0` app lint errors, `7/7` native `.so` libraries `16 KiB` aligned, `Release Bot 52253197889` PASS, published APK SHA-256 and cert independently verified.
- **Clean-Break Migration & Restore:** Verified `FishBowl_Backup_20261228_120151.zip` (`538/538` entry SHA-256 `BAD=0`), uninstalled legacy app, installed production-signed `v1.5.0-beta.1`, restored via 1-tap **RESTORE BACKUP** + offline runtime extract -> **4/4 `HTTP 200` in `18s`** with identical `ServerName: suz` and `Id: 634f726426af4d08b5f5d8b35ef03c30`.
- **Playback, Background & Restart:** `Continue Watching` restored (`Bang Bang (2014)` resumed at `01:19:10.292` and rendered cleanly at `1:19:43 / -1:14:06` via patched `fMP4 HLS` + AAC audio transcode, clean FFmpeg shutdown on Back), background hosting (`KEYCODE_HOME`) 4/4 `HTTP 200`, warm restart **`9.11 s`**, `/health` `5–28 ms`, `0` crashes, `0` ANRs, `0` orphan FFmpeg, `0` Termux `resolv.conf` hits.
- **Prior SM6450 Benchmark Matrix (Phase 7):** Direct Play `1x`/`3x` (`206`), H.264 HW TS (`2.53–2.78x`), fMP4 (`2.90x`), concurrent DP+HW (`2.79x`), audio-only DirectStream (`7.88x`), HEVC HW TS (`2.45x`), SW decode + HW encode (`3.77x`), HW decode + SW encode (`2.13x`), full SW (`2.81x`).

---

## Known Beta Limitations

- **Hardware testing scope:** Physically validated on `I2219` (Qualcomm `SM6450`, Android 16 / API 36, `3.39 GiB` usable RAM). Non-Qualcomm ARM64 SoCs (MediaTek, Exynos, Tensor, Unisoc, Kirin), Android API 24–35 physical devices, and real `16 KiB` kernel hardware are not yet physically verified.
- **3–4 GiB RAM devices:** Heavy foreground social apps filling zram, dual simultaneous 1080p HW transcodes, or 1080p Dolby Vision / HDR10 software `tonemapx` (`0.447x`) can still trigger Android `lmkd` kills (`START_STICKY` auto-recovers in `9–11s`; Fishbowl does not claim LMK immunity).
- **Pending endurance matrix:** Multi-hour continuous soaks (30–60m HW, 60m hybrid/dual, 2h mixed, 8h/24h/72h idle), fresh airplane-mode wipe/rollback test on primary device, live Wi-Fi to cellular switch, and repeating the 3-client concurrent transcode test on `1.5.0-beta.1` remain unverified.
- **Third-party plugin observation:** `Jellyfin.Plugin.PlaybackReporting` can log an `ArgumentOutOfRangeException` on `SessionManager_PlaybackStop` when `User` is null; Fishbowl does not modify third-party plugins.
- **Excluded / deferred items:** Custom IP/URL configuration and endpoint QR buttons were removed and deferred. Jellyfin `/System/Info/Public` `LocalAddress` (`127.0.0.1`) under unmodified `NetworkManager.cs` is intentionally unchanged. Kotlin `2.4.21` / Robolectric `4.18.1` dependency bumps were deferred post-beta.

---

## Checksum Verification

```bash
sha256sum -c release-checksums.sha256
```

```text
6861ae06d37bff0c5bbb32a7be01b4cd337f08ac2763ccc6cbddf9952f5c73b6  Fishbowl-v1.5.0-beta.1-release-arm64-v8a.apk
```

## Third-Party Licenses & GPL Compliance

Original Fishbowl code is licensed under `GPL-3.0-only`. Bundled Jellyfin Server (`GPL-2.0`), FFmpeg (`GPL-3.0+` with `--enable-gpl --enable-version3`), `.NET` (`MIT`), SQLite (Public Domain), OpenSSL (`Apache-2.0`), and native `dotnethost.c` (`GPL-3.0`) comply with source attribution in [`THIRD_PARTY_LICENSES.md`](https://github.com/Suz41/Fishbowl/blob/main/THIRD_PARTY_LICENSES.md), [`COPYRIGHT.md`](https://github.com/Suz41/Fishbowl/blob/main/COPYRIGHT.md), `patches/`, and `scripts/`.

## Reporting Issues

Include device model, Android version, `BENCH` `EXPORT` ZIP, and exact steps via **Settings -> Report Bug** or [GitHub Issues](https://github.com/Suz41/Fishbowl/issues).
