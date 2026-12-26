# Phase 7: Production Readiness & Release Candidate Validation

Date: 2026-12-26
Branch: `feature/production-readiness-phase7` (branched from `feature/adaptive-performance` at `2b7cbbf1`; pre-existing Phase 6 branch `feature/production-readiness` at `4a3ac0ec` preserved untouched)
Bug-Fix Checkpoint: `baf38449`
Status: **Conditional RC Review Only — Do NOT Merge, Tag, or Publish Yet**
Primary Device: iQOO Z9x (`I2219`, Qualcomm `SM6450` / Snapdragon 6 Gen 1, Android 16 / API 36, `10BE6M0LZ0000CK`, kernel `MemTotal: 3,549,832 KiB`, `SwapTotal: 2,097,148 KiB`, 8 possible CPUs `0-7`, `cpuset`-visible `nproc=6`)

## 1. Preserved Runtime & Build Baseline

No runtime dependencies were upgraded, downgraded, or rebuilt during Phase 7:
- Jellyfin Server & Web `12.4.0` (source commit `83d0d0e7f76e23e2e085c8ff67d28b772d35967d`, managed CI `51618647725`)
- .NET / ASP.NET Core `10.0.16-2` (`linux-bionic-arm64`)
- FFmpeg `8.1.3-2` (`Jellyfin-Fishbowl-8.1.3-2`, custom MediaCodec HLS patches, `-ndk_codec 1 -ndk_async 1`)
- SQLite `3.55.0` (`libe_sqlite3.so`)
- OpenSSL `3.5.10` (`libssl.so.3`, `libcrypto.so.3`)
- `targetSdkVersion=35`, `minSdkVersion=21` (runtime `minAndroidApi=24`), `compileSdkVersion=36`, `ndkVersion=29.0.14206865`
- Self-contained offline `xz -7` `split-components` bundle: `109,216,308` bytes compressed (`343,504,232` bytes uncompressed, `3,087` entries)
- Native APK libraries: `7/7` `.so` libraries `16 KiB` (`0x4000`) aligned (`libdotnethost.so`, `libffmpeg.so`, `libffprobe.so`, ML Kit OCR/barcode, image/surface JNI)
- `main` comparison: read-only audit of `origin/main` (12 commits) confirmed zero missing non-ARR bugfixes (`462910dd` `TMPDIR` and `7b7a58b9` hex stack size already present; `afaab7bc` targets removed `*ARR`/Termux code; `3463ac66`/`ff5b4377`/`f6c83f71` are dep/CI bumps only).

## 2. Phase 7 Commits & GitHub Actions CI

| Commit | Scope | Linter Bot | Build Bot |
| --- | --- | --- | --- |
| `2af548ac` | Phase 7G security hardening: `Archives.kt` trailing `/` norm, `createdDirs` symlink-replacement invalidation, `entry.mode and 0x1ED`; `RuntimeUpdater.kt` strict assetName + canonical parent check; `UpdateManager.java` strict `.sha256` suffix & fail-closed HTTPS/signing cert (`GET_SIGNING_CERTIFICATES` API 28+); `JellyfinWebActivity.java` UI-thread `@Volatile lastMainFrameUrl`, loopback-only `FishbowlBridge`, `MIXED_CONTENT_NEVER_ALLOW`, scheme/host check; `PasswordResetManager.java` & `CopyPinReceiver.java` filename sanitization, 64-entry cap, `VISIBILITY_PRIVATE`, PIN removed from Toast, `EXTRA_IS_SENSITIVE` API 33+; `BackupRestoreManager.java` & `BackupDiscovery.kt` zip-bomb caps (`20,000` entries, `512 MiB` total, `64 MiB` entry). | Covered in `04aa2c34` | Covered in `04aa2c34` |
| `04aa2c34` | Phase 7A stability fixes: `JellyfinServerService.java` destroyed/shutdown/`RejectedExecutionException` guards on playback & FFmpeg log runnables, `screenReceiver` offloaded to `networkExecutor`, reused `lockHandler`, wired `restoreHardwareAfterCooldownIfDue`; `TranscodeLogTracker.java` cross-day server log stop merge (`mergeStopHistoryInto`, 24h prev-day log window, dedup by `stopAtMs`, cap 4), fallback dispatch outside `SCAN_LOCK`; `JellyfinEncodingConfig.java` `KEY_HW_COOLDOWN_UNTIL_MS` persistence & `restoreHardwareAfterCooldownIfDue` in `AUTO`/`HW`; `JellyfinController.java` release-build `Log.i` stdout suppression. Added 2 regression tests (`366 -> 368`). | `51927247485` PASS | `51927247444` PASS |
| `baf38449` | Phase 7 bug fixes: playing card 15s anchor rollover with consistent 60s cap across `HomeJellyfinSections.kt`, `JellyfinServerService.java`, and `DeviceDetailActivity.kt` (fixes elapsed/remaining snapback after 60s); `JellyfinBootstrapper.java` holds back `100%` callback until `isInitializedCached=true` and `installInProgress=false`, adds `isInstallInProgress()`; `SetupScreen.kt` avoids reopening on 0%/error callbacks over healthy installs and routes 0% errors to `renderState()` instead of `PREPARING...`; `FishbowlActivity.java` removes duplicate `controller.start()` alongside `ACTION_START` and guards `isInstallInProgress()`; `RuntimeUpdater.kt` enables `keepBackupUntilReadinessVerified=true` on online updates. | `51966244558` PASS | `51966244578` PASS |

Phase 6.6 reference CI on `2b7cbbf1`: `Linter Bot 51925678357` PASS, `Build Bot 51925678329` PASS.

## 3. Side-by-Side Comparison: Phase 6.5 vs Phase 6.6 vs Phase 7

Note: Separate standalone FFmpeg, API playback, and real-client playback explicitly. Historical and live-run metrics are labeled with workload/thermal context.

| Metric | Phase 6.5 (`103e1ccc`) | Phase 6.6 (`30d3dd0e` / `2b7cbbf1`) | Phase 7 (`04aa2c34` / `baf38449`) | Status |
| --- | ---: | ---: | ---: | --- |
| Automated unit tests | `44` suites / `351` tests | `46` suites / `366` tests | `46` suites / `368` tests (`0` fail/err/skip) | PASS |
| Clean Debug APK (`arm64-v8a`) | `129,949,130` B | `130,216,939` B (inc.) | `129,980,001` B clean (`04aa2c34`, `7fd4b7d8...`); `130,251,887` B inc. (`baf38449`, `b3c0fb2c...`) | PASS |
| Clean Release APK (`arm64-v8a`, R8) | `122,394,060` B | `122,405,038` B | `122,407,981` B (`04aa2c34`, `c30acf5a...`); `122,408,637` B (`baf38449`, `55b945e4...`) | PASS |
| Compressed offline runtime | `109,216,308` B (`xz -7`) | `109,216,308` B (`xz -7`) | `109,216,308` B (`xz -7`, unchanged) | PASS |
| 16 KiB APK `.so` alignment | `7/7` `0x4000` | `7/7` `0x4000` | `7/7` `0x4000` (Release verified) | PASS |
| 4-endpoint strict readiness | 200 x4 | 200 x4 | 200 x4 (Debug `04aa2c34` & R8 Release `baf38449`: `Healthy`, PublicInfo `12.4.0`, Users/Public JSON array, Web HTML `5,441` B) | PASS |
| `/health` 5x latency (avg) | `22.3 ms` | `12.9 ms` | Debug `21.3 ms` (`15.0-31.1`); R8 Release `04aa2c34` `16.8 ms`; R8 Release `baf38449` `16.9 ms` (`13.0-19.5`) | PASS |
| Warm startup (tap-to-Healthy) | `8.51s` | `6.97s` med (`5.95-7.72s`, `n=5`) | R8 Release `baf38449`: `7.41s` wall (`n=1`, `thm=1`) | PASS |
| Cold startup (`fastPath=false`) | `10.29-12.64s` (fast) / `24.18-24.89s` (full) | `8.73s` fast / `21.61-22.71s` full | `8.51s` (`647 MiB` swap, `thm=2`), `10.90s` (`466 MiB` swap, `thm=2`), `19.28s` (`836 KiB` swap, `thm=4`, `GC 65%`) | PASS |
| Clean stop wall time | ~`0.52s` avg (P5) | ~`0.5s` | R8 Release `baf38449`: `1.59s` wall (incl. 1s poll step, `0` stray `libdotnethost.so`) | PASS |
| Settled idle CPU / PSS / SwapPss | `99 MiB` hist / `82.4+242.7 MiB` | `54.8+194.1 MiB` PSS | Debug 30s idle (`thm=2`): App `0.046%` total CPU (`56.7` PSS + `19.1` Swap), JF `0.55%` (`172.8` PSS + `38.6` Swap); R8 Release App `52.4` PSS + `8.3` Swap (`60.8` MiB vs Debug `75.8` MiB, then `67.7`+`14.2` after restart) | PASS |
| API Direct Play (`1x` / `3x`) | `206` | `206` (`0.456s`) | `1x` `206` (`280.5 ms`); `3x` simultaneous `206` (`46.3-52.2 ms`) | PASS |
| API H.264 HW MPEG-TS + seek | `2.16x` | `2.11x` | `2.53x` (earlier `2.78x`), `0/1/2/10.ts` all `200`, `stop 204` (`-c:v h264_mediacodec -ndk_codec 1 -codec:v:0 h264_mediacodec -ndk_async 1`) | PASS |
| API H.264 HW fMP4 | `2.15x` | `2.06x` | `2.90x` (`1920x872`, `-ndk_codec 1 -ndk_async 1`) | PASS |
| API Concurrent DP + HW TS | `2.14x` | `1.82x` (1-seg ramp) | `2.29x` (P7C) / **`2.79x`** (P7, no slowdown vs `2.78x` single!) | PASS |
| API Audio-only DirectStream | PASS | PASS | **`7.88x`** (`-codec:v:0 copy -codec:a:0 ac3 -ac 2 -ab 256000`, `0/1.ts` `200`, `stop 204`) | PASS |
| API HEVC HW MPEG-TS | `2.87x` standalone | `2.63x` standalone | **`2.45x`** (`h264_mediacodec -> hevc_mediacodec -tag:v:0 hvc1 -ndk_async 1`, `0/1/2.ts` `200`, `stop 204`) | PASS |
| API SW decode + HW encode | Not tested | Not tested | **`3.77x`** (`HardwareDecodingCodecs: []`, `EnableHardwareEncoding: true`, `0` FFmpeg warnings, `0.ts` `2.88s`, `1.ts` `0.67s`, `2.ts` `0.69s`, `MemAvailable 711 MiB`) | PASS |
| API HW decode + SW encode | Not tested | Not tested | **`2.13x`** (`0/1/2.ts` `200`, `MemAvailable 565 MiB`) | PASS |
| API Full SW (`libx264 veryfast`) | `2.52x` standalone | `3.06x` standalone | **`2.81x`** (`0/1/2.ts` `200`, `MemAvailable 563 MiB`, thermal `1 -> 2`) | PASS |
| API Dual 1080p HW concurrent | Not re-run | Not re-run | LMK killed PID `25084` at `15:09:56.728` (`adj=200`, `56.8 MiB` RSS, `MemFree 18.7 MiB`, `SwapFree 189 MiB`); auto-recovered in `11s` (`0` orphan FFmpeg) | FAIL (3.4 GiB limit) |
| API 1080p `DOVIWithHDR10` SW `tonemapx` | `4.22x` (lighter clip) | Not re-run | **`0.447x`**, wrote `0.ts` & `1.ts`, then LMK killed PID `679` at `15:12:47.791` (`adj=200`, `65 MiB` RSS, `MemFree 24.5 MiB`, `Thrashing 58.9%`); auto-recovered in `9s` (`encoding.xml` intact) | CONDITIONAL |
| Adaptive pressure & hysteresis | Basic | Verified | Verified live in `events.json`: `critical` (`thm=4`, `383 MiB`) -> `recovered` (`thm=1`, `534 MiB`) -> `moderate` (`thm=2`) | PASS |
| Background hosting (Settings + idle Instagram) | Not tested | Not tested | Survived at `oom_score_adj=200` (`FGS`, `67 MiB` PSS, `15 MiB` SwapPss), `Healthy 200` after 15s Settings + 25s cold Instagram + 10s Home (`0` LMKs) | PASS (idle Instagram) |
| R8 Release APK on-device upgrade | Not tested | Not tested | `adb install -r` matched cert `b6da0148...`; `04aa2c34` (`+1s143ms`) & `baf38449` (`+789ms`) launched with zero R8 crashes, preserved `suz (Admin)`, `jellyfin.db` `6,557,696` B, 6 plugins, all 4 movie posters, `mediacodec`/`auto` | PASS (testkey only) |
| Playing card timestamp >60s / seek / pause / resume | Bug present | Bug present | Code fixed in `baf38449` (`15s` anchor rollover across Home, notification, Device Detail); live client >60s watch check pending active playback session | CONDITIONAL |
| Real-client playback (Chrome / Samsung TV `Litefin`) | Partial (P4 TV) | Not re-run | Chrome `Direct Play` screenshot verified (`Adhure Hum Adhure Tum`, `AUTO -> HW`); full TV matrix (`PGS`/`ASS`/`DV`/midstream auto-fallback) pending | CONDITIONAL |
| 30-60 min HW / 2h mixed / 8h-72h soak | Pending | Pending | Not executed in session (not simulated or extrapolated) | NOT TESTED |
| Throttle ON vs OFF (>90s / 15-30m) | Pending | Short `<60s` only | Not executed >90s in session | NOT TESTED |
| Destructive airplane-mode wipe & fault-injection rollback | Pending | Pending | Preserved live DB/media; pending-verification rollback verified in `Phase4InstallTest` | NOT TESTED |
| Non-Qualcomm ARM64 SoCs & API 24-35 & real 16 KiB kernel | Pending | Pending | SM6450 API 36 only | NOT TESTED |
| Live Wi-Fi <-> cellular switch | Pending | Pending | Tested on cellular only | NOT TESTED |
| Production-keystore-signed release APK | Pending | Pending | Local builds use `testkey_untrusted.jks`; CI rejects release builds without `FISHBOWL_RELEASE_KEYSTORE_PATH` | BLOCKED (release gate) |

## 4. LMK Root-Cause Audit (SM6450, 3.39 GiB Usable RAM)

No Fishbowl memory leak was found (`Java Heap 5.8 MiB`, `7` bitmaps totaling `1.09 MiB`, `0` WebViews, Jellyfin `82.8 MiB` RSS / `161.7 MiB` PSS at idle; R8 Release app `52.4 MiB` PSS + `8.3 MiB` SwapPss). All observed `importance=125` (`oom_score_adj=200`) kills occurred when kernel memory/zram/thrashing exhausted the device:

| Timestamp | PID | RSS / PSS | `oom_score_adj` | `MemFree` / `SwapFree` / Thrashing | Trigger & Recovery |
| --- | ---: | ---: | ---: | --- | --- |
| `14:47:08` – `14:52:39` | `24895`, `8067`, `9444`, `11349`, `12411` | `23-68 MiB` RSS / `55-67 MiB` PSS | `200` (`imp=125`) | Heavy dual-app Instagram (`556+ MiB` RSS) + GMS/Gboard | Killed under system zram pressure (earlier `13:57` drop to `imp=400` already fixed by `stickyRecoveryPending`). |
| `14:54:29` | `14181` | `28.6 MiB` RSS | `200` (`imp=125`) | `75.8 MiB` / `35.4 MiB` (`98.3%` full) / `28.7%` | Killed after `lmkd` killed WhatsApp, GMS (6x), Instagram helpers, and Gboard; Instagram itself died `14s` later (`14:54:43`). |
| `15:02:08` | `17806` | `33.7 MiB` RSS | `200` (`imp=125`) | `12.1 MiB` / `1.6 MiB` (`99.92%` full) / `73.4%` | Auto-recovered via `START_STICKY` at `15:02:51` (`PID 25084`), Jellyfin up at `15:03:00` (`19.28s` cold, `GC 65%`, `thm=4`, no restart loop). |
| `15:09:56` | `25084` | `55.5 MiB` RSS / `124 MiB` PSS | `200` (`imp=125`) | `18.3 MiB` / `184.6 MiB` / `8.2%` | Dual simultaneous 1080p `h264_mediacodec` transcodes exhausted non-swappable DMA-BUF/Codec2 memory; auto-recovered in `11s` (`PID 679/2226`, `0` orphan FFmpeg). |
| `15:12:47` | `679` | `65.0 MiB` RSS / `70 MiB` PSS | `200` (`imp=125`) | `24.5 MiB` / `312.1 MiB` / `58.9%` | 1080p `DOVIWithHDR10 -> libx264 + tonemapx` (`0.447x`, `-threads 0`); auto-recovered in `9s` (`PID 4496/4608`, `8.51s` cold, `encoding.xml` intact). |

Additional post-stop background kills (`16:48`, `16:54`, `19:37`, `imp=400`, `7-70 MiB` PSS) occurred after Settings/user force-stop when no foreground server was hosting. Note: Fishbowl does **not** claim LMK immunity on 3-4 GiB devices when heavy foreground apps or concurrent 1080p pipelines exhaust system memory.

## 5. Runtime Installation Audit (3 Scenarios, Separated)

All 28 relative symlinks in `runtime-native.tar.xz` (`etc/fonts/conf.d/*`, `etc/tls-3/*`, `lib/openssl-3/*`, `lib/terminfo`) were audited safe under Phase 7G `Archives.kt` rules.

1. **Fresh installation:** `onCreate()` -> `showSetupOverlay(false)` -> `coordinateStartupRecoveryAndLaunch()` -> `ensureBootstrapStartedIfNeeded()` -> single `triggerServerAction(ACTION_START)` (duplicate `controller.start()` removed in `baf38449`). `StagedInstall` `100%` callback is held back until `isInitializedCached=true` and `installInProgress=false`, fixing premature overlay reopening and stuck `INSTALLED` state.
2. **Settings runtime reinstall (offline):** `AboutScreen` -> `REINSTALL` -> `controller.reinstallRuntime()` -> `stopAndWait()` -> pre-op backup -> `StagedInstall.installFromComponents(..., keepBackupUntilReadinessVerified=true)`. Same `100%` ordering fix and `0%` error routing (`renderState()` instead of `PREPARING...`) apply in `baf38449`.
3. **Settings Check Runtime Update (online):** `RuntimeUpdater.downloadAndInstall()` now sets `keepBackupUntilReadinessVerified=true` (`baf38449`), and `SetupScreen` will not pop over a healthy existing install on `0%` error callbacks. **Open Phase 8 defect found during audit:** `RuntimeUpdater.kt:52` compares a single-solid release tarball SHA-256 against `split-components` `combinedDigest()` when semver matches (`12.4.0 == 12.4.0`), which can falsely offer same-version updates (`UpdateAvailable`). Guard `differentSha` with `installed.layout != "split-components"` in Phase 8.

`Phase4InstallTest` verifies Zip-Slip rejection, SHA-256 mismatch rejection, atomic swap & rollback, `PENDING_VERIFICATION` backup retention, `confirmPendingCommit` cleanup, adaptive workers, and concurrent lock rejection.

## 6. Key Findings & Open Blockers Before Public Stable Release

1. **Production signing keystore (`BLOCKED`):** Local Release APKs use `testkey_untrusted.jks`. Public release tags require `FISHBOWL_RELEASE_KEYSTORE_PATH` in GitHub Secrets.
2. **Phase 8 candidate — `SW_DECODE_HW_ENCODE`:** Proven **`3.77x`** (`+49%` vs `HW_DEC_HW_ENC` `2.53x`, zero `Failed to getCodecNameByType` warnings, `711 MiB` avail). Evaluate sustained CPU/thermal/battery before wiring into `HybridTranscodePolicy` (`SW_DECODE_HW_ENCODE` enum currently unused).
3. **Phase 8 candidate — `RuntimeUpdater.kt:52`:** Exclude `split-components` vs `single-solid` SHA comparison at equal semver.
4. **Open Phase 7G/7A audit items (documented, deferred):**
   - `BackupRestoreManager.java:134-142`: unencrypted `jellyfin.db` auto-backup on shared external storage (scope auto-recovery snapshots to `noBackupFilesDir` or document/encrypt).
   - `network_security_config.xml:7-11`: global `cleartextTrafficPermitted="true"` (required for arbitrary LAN HTTP IPs since NSC cannot wildcard RFC1918).
   - `FishbowlKeystoreCrypto.java:113-135`: plaintext disk fallback on Keystore error + `setRandomizedEncryptionRequired(false)`.
   - `JellyfinApiClient.kt:47`: plaintext `api_token` in `SharedPreferences`.
   - `system.xml` concurrency (`LibraryScanFanoutConcurrency=0`, `LibraryMetadataRefreshConcurrency=0`, `ParallelImageEncodingLimit=0` auto-uses all cores during scans).
   - `JellyfinController.java:1617,1849-1851,1884`: `getDiskLogs()`, `isPortListening()`, `isHealthy()` still run inside `synchronized (JellyfinController.this)`.
5. **Hardware ceiling note:** Limit concurrent 1080p HW transcodes to `1` on 3-4 GiB devices unless free memory/zram headroom is verified high; 1080p `DOVIWithHDR10 -> libx264 + tonemapx` runs below real-time (`0.447x`).

## 7. Manual Test Instructions for Pending Validation

1. **Fresh airplane-mode install & interrupted rollback:** Back up data via `Settings -> Backup`, uninstall Fishbowl, enable Airplane Mode, install Release APK, confirm offline extraction and first-run server start without network.
2. **Real-client playing card >60s & TV matrix:** Stream a movie >3 minutes via Chrome / Samsung TV (`Litefin`), verify Home card, notification `1001`, and Device Detail timestamps advance smoothly past 60s without snapping back, and verify seek, pause/resume, `ASS`/`PGS`/`DV`, and midstream fallback.
3. **Endurance & Throttle ON vs OFF:** Run 15-30 min per throttle setting (`EnableThrottling=true/false`, `60s`), 30-60 min sustained HW transcode, 2h mixed playback, 8h screen-off idle, and 24-72h hosting while recording `samples.json`.
4. **Multi-SoC & network switch:** Repeat self-check and playback on MediaTek, Exynos, Tensor, and Unisoc ARM64 devices, older Android APIs (24-35), real 16 KiB kernel hardware, and live Wi-Fi <-> cellular transitions.

## 8. Rollback Procedure

Checkout `feature/adaptive-performance` at `2b7cbbf1` (Phase 6.6) or `feature/runtime-size-optimization` at `103e1ccc` (Phase 6.5) and rebuild. No database schema, media layout, or runtime archive format changed in Phase 7.

## 9. Phase 8 Follow-Up Status

Phase 8 (`feature/adaptive-reliability-phase8`, see [adaptive-reliability.md](adaptive-reliability.md)) resolved the P0 runtime reinstall smoke-check regression (`c4c81c9f`, live-verified on SM6450), fixed `RuntimeUpdater.kt` cross-layout digest comparison (`5c6b5a9a`), completed the Phase 7G/7A security & concurrency items in section 6 item 4 (`7765121e`), and wired `SW_DECODE_HW_ENCODE`, `TranscodeAdmissionController`, optional PSI parsing, and diagnostics redaction (`933a203f`). Production keystore signing, multi-SoC testing, fresh airplane-mode wipe, and multi-hour endurance soaks remain pending.
