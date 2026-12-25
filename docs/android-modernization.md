# Phase 6: Android Modernization and Native Executable Packaging

Date: 2026-12-25
Branch: `feature/android-modernization`
Rollback Branch: `feature/resource-efficiency` (`10454f1141f9f32129b01b233782d88be2637571`, code `3b41821faf0f1aceb55f96370ef6874ca5d50597`)
Device Verified: iQOO Z9x (`I2219`, Qualcomm SM6450, Android 16 / API 36, `10BE6M0LZ0000CK`)

## 1. Objective

Migrate Fishbowl off legacy `targetSdkVersion=28` writable-directory execution (`execve()` inside `files/usr`) to modern `targetSdkVersion=35` using APK-packaged, 16 KiB-aligned native executables in `nativeLibraryDir`, while preserving `minSdkVersion=21` (bundled runtime requires API 24+), every existing Jellyfin/FFmpeg/.NET/SQLite/OpenSSL version, all Phase 1 through Phase 5 optimizations, and standalone offline installation.

## 2. Pre-Change Architecture Audit

Before editing code, the following legacy dependencies were audited:
1. `gradle.properties`: `minSdkVersion=21`, `targetSdkVersion=28`, `compileSdkVersion=36`, `ndkVersion=29.0.14206865`.
2. Direct binary execution: `JellyfinController` executed `files/usr/lib/dotnet/dotnet`, and Jellyfin/MKV Repair/BenchmarkRunner executed `files/usr/opt/jellyfin/bin/{ffmpeg,ffprobe}`. On `targetSdk >= 29`, Android W^X (`noexec`/SELinux `app_data_file` execute restriction) blocks `execve()` from writable app directories.
3. ELF compatibility (`llvm-readelf.exe`): `dotnet` (`90,528 B`), `ffmpeg` (`399,696 B`), `ffprobe` (`240,832 B`), `libhostfxr.so` (`444,376 B`), `libavcodec.so` (`13,733,936 B`), `libe_sqlite3.so` (`1,785,856 B`), `libssl.so.3` (`1,202,504 B`), and `libcrypto.so.3` (`6,510,984 B`) are all ELF64 AArch64 PIE (`ET_DYN`), `/system/bin/linker64` (for executables), `0x4000` (16 KiB) `PT_LOAD` aligned, with no `RPATH`/`RUNPATH`.
4. PendingIntent and BroadcastReceiver sites: `JellyfinServerService`, `PasswordResetManager`, `FishbowlWidgetProvider`, `MkvRepairService`, and `DownloadDetectionManager` already apply `FLAG_IMMUTABLE` on API 23+. Runtime receivers in `JellyfinServerService` and `FishbowlActivity` already pass `RECEIVER_NOT_EXPORTED` / `RECEIVER_EXPORTED` on API 33+. (`FishbowlActivity.java:1117` only executes on API `< 24`.)
5. Edge-to-edge (`WindowInsets`): `FishbowlActivity`, `JellyfinStorageActivity`, `DeviceDetailActivity`, `DisplayProbeActivity`, `QuickConnectActivity`, `MovieImportActivity`, and `MkvRepairActivity` already applied insets; `JellyfinWebActivity` did not, and `MovieImportActivity` was missing `WindowCompat.setDecorFitsSystemWindows(window, false)`.
6. Foreground service types: `JellyfinServerService` declared `mediaPlayback` (requiring justification and MediaSession assumptions not matching a continuous LAN server); `MkvRepairService` already declared `dataSync` for bounded remux/scan jobs.
7. Local APK size slack: Phase 5 local debug APK (`201,667,547 B`) contained `56,540,997 B` (`53.92 MiB`) of incremental Gradle ZIP slack. Furthermore, `app/build.gradle` listed `"so"` in `noCompress` even though `useLegacyPackaging true` (`extractNativeLibs=true`) extracts native libraries on install, storing `16,744,944 B` uncompressed inside the APK.

## 3. Competitor Research

1. `waadarsh/Pocketfin` (GPL-3.0): uses `minSdkVersion=29`, `targetSdkVersion=35`, `compileSdk 37`, compiles a small `dotnethost.c` launcher (`dlopen(libhostfxr.so)` + `hostfxr_main_startupinfo`) into `libdotnethost.so` with `-Wl,-z,max-page-size=16384`, packages `libffmpeg.so` and `libffprobe.so` in `nativeLibraryDir`, symlinks runtime bin paths to them, and uses `foregroundServiceType="specialUse"` with `PROPERTY_SPECIAL_USE_FGS_SUBTYPE`.
2. `MedRAM-RAM/Aurel` (GPL-3.0): remained on `minSdkVersion=21`, `targetSdkVersion=28` (legacy W^X execution) at the time of inspection.

Fishbowl adopted the minimal `libdotnethost.so` launcher design (attributed under GPL-3.0) and `specialUse` foreground service declaration without adopting Pocketfin's higher `minSdkVersion`, runtime bundle layout, or UI.

## 4. Gate A: Native Executable Packaging (`21a60890`)

Implemented with `targetSdkVersion` unchanged at `28` to isolate native execution first:
1. Added `app/src/main/native/dotnethost.c` (55 lines, GPL-3.0 attributed to Pocketfin) using `dlopen` + `hostfxr_main_startupinfo`.
2. Added `app/src/main/java/com/fishbowl/app/core/NativeExecutables.kt` providing `newestHostFxrDir`, `resolveHostFxrLibrary`, `buildDotnetCommand` (prefers `libdotnethost.so`, falls back to legacy `prefix/lib/dotnet/dotnet`), `isUsingNativeDotnetHost`, `isDotnetRuntimePresent` (`length() > 0L`), `syncNativeExecutableLinks` (atomic temp-symlink + rename, no-op when target matches, automatically repoints after APK upgrades move `nativeLibraryDir`), `resolveFfmpegExecutable`, `resolveFfprobeExecutable`, and `checkCompatibility`.
3. Added Gradle task `prepareNativeExecutables` in `app/build.gradle`: compiles `dotnethost.c` via NDK API 21 clang (`-O2 -fPIE -pie -Wl,-z,max-page-size=16384 -ldl`), extracts `opt/jellyfin/bin/{ffmpeg,ffprobe}` directly from `app/src/main/assets/runtime-native.tar.xz` using `tar -xJf` (no duplicate binaries committed to Git), verifies ELF64 magic, and uses `keepDebugSymbols` for `libdotnethost.so`, `libffmpeg.so`, and `libffprobe.so`.
4. Wired `JellyfinController`, `JellyfinBootstrapper`, `ElfCheck`, `StagedInstall`, `PerformanceSampler`, `BenchmarkRunner`, and `MkvRepairEngine`.
5. Added `NativeExecutablesTest.java` and updated the 0-byte placeholder in `AppPathsAndBootstrapperTest.java:90` to a 4-byte ELF header.

Verification:
- Local build & unit tests: `43` suites, `343` tests, `0` failures.
- CI (`21a60890`): `Linter Bot 51799679466` PASS (`2m52s`), `Build Bot 51799679467` PASS (`6m18s`). CI artifact zip sizes: debug `134,770,400 B` (`+274,597 B` vs Phase 5 `134,495,803 B`), release-validation `148,348,035 B` (`+267,456 B` vs Phase 5 `148,080,579 B`).
- SM6450 live: Jellyfin launched as `libdotnethost.so .../10.0.16/libhostfxr.so .../jellyfin.dll`, symlinks pointed to `nativeLibraryDir/lib{ffmpeg,ffprobe}.so`, direct `ffmpeg`/`ffprobe -version` reported `8.1.3-Jellyfin-Fishbowl-8.1.3-2`, 4-endpoint readiness `200/200/200/200` (`17,125 ms` cold), Direct Play `206`, HW TS `200`, HW fMP4 init+seg0 `200`.

## 5. Gate B: Modern Android SDK Compatibility (`0bb218b4`)

1. `gradle.properties`: raised `targetSdkVersion` from `28` to `35` while keeping `minSdkVersion=21` (documenting bundled runtime `minAndroidApi=24`).
2. `AndroidManifest.xml`: replaced `FOREGROUND_SERVICE_MEDIA_PLAYBACK` with `FOREGROUND_SERVICE_SPECIAL_USE`, changed `JellyfinServerService` to `android:foregroundServiceType="specialUse"` with `android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE`, kept `MkvRepairService` as `dataSync`, kept `sharedUserId`, `requestLegacyExternalStorage`, `MANAGE_EXTERNAL_STORAGE`, and `POST_NOTIFICATIONS`.
3. `JellyfinServerService.java`: added `resolveForegroundServiceType(int sdkInt)` returning `ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE` on API 34+ and `0` on API 21-33 (avoiding manifest mismatch `IllegalArgumentException` on API 29-33).
4. `JellyfinWebActivity.java` and `MovieImportActivity.java`: added `WindowCompat.setDecorFitsSystemWindows(getWindow(), false)`, dark status/navigation bar appearance, and `systemBars() | displayCutout()` inset handling in `JellyfinWebActivity` (cleared during fullscreen HTML5 video and restored on exit).
5. `RuntimeManifest.kt`: updated `TARGET_ANDROID_API = 35` while keeping `MIN_ANDROID_API = 24`. Un-rebuilt `app/src/main/assets/runtime-bundle-manifest.json` stays immutable with its original build metadata (`targetAndroidApi: 28`).
6. Real-world upgrade bug fixed during Gate B testing: `HardwareAccelerationPolicy.ffmpegSignature(File)` used `lastModified:length`, so migrating from the extracted `files/usr/opt/jellyfin/bin/ffmpeg` (`2026` timestamp) to APK-packaged `libffmpeg.so` (`1981-01-01` ZIP timestamp) falsely triggered `runtime_or_ffmpeg_changed` and fell back to SW. Replaced with a `(canonicalPath, mtime, length)`-cached SHA-256 content signature (`sha256:<hex>`).
7. Tests: added `AndroidModernizationContractsTest.java`, added `ffmpegSignatureIsContentBasedAndTimestampIndependent()` in `HardwareAccelerationPolicyTest.java`, and updated `Phase4InstallTest.java:461` default assertion from `28` to `35`.

Verification:
- Local tests & lint: `44` suites, `347` tests, `0` failures. Android Lint showed zero `ForegroundService`, `RegisterReceiver`, `PendingIntent`, `EdgeToEdge`, `SpecialUse`, `DataSync`, or `ExpiredTargetSdkVersion` errors or warnings. (Pre-existing `MissingSuperCall` at `JellyfinWebActivity.java:572` and `NewApi` baseline under `minSdk=21` remain unchanged.)
- CI (`0bb218b4`): `Linter Bot 51802107025` PASS (`3m23s`), `Build Bot 51802107010` PASS (`7m28s`). CI artifact zip sizes: debug `134,774,094 B`, release-validation `148,349,972 B`.
- SM6450 live (`targetSdk=35` on Android 16): `minSdk=21 targetSdk=35`, `extractNativeLibs=true`, `FOREGROUND_SERVICE_SPECIAL_USE: granted=true`, `isForeground=true foregroundId=1001 types=0x40000000`, symlinks repointed automatically on upgrade, cold 4-endpoint `200/200/200/200` in `14,863 ms`, zero SELinux `avc: denied` or `dlopen` failures on `libhostfxr.so`, `libcoreclr.so`, `libavcodec.so`, `libe_sqlite3.so`, `libssl.so.3`, or `libcrypto.so.3`, Direct Play `206`, direct `H264_HW_OK`, `HEVC_HW_OK`, and `SW_X264_OK`.

## 6. Gate C: Size and Alignment Optimization (`756b5d5d`)

1. Audited `app/src/main/assets/runtime-native.tar.xz`: zero `.a`, `.la`, `.h`, `.pc`, `.cmake`, `include/`, `share/doc`, `share/man`, `pkgconfig`, or Python artifacts.
2. Audited `PT_LOAD` alignment of all APK `lib/arm64-v8a/*.so` files with `llvm-readelf.exe`: `libbarhopper_v3.so`, `libdotnethost.so`, `libffmpeg.so`, `libffprobe.so`, `libimage_processing_util_jni.so`, `libmlkit_google_ocr_pipeline.so`, and `libsurface_util_jni.so` are all `0x4000` (16 KiB) aligned. Only a local gitignored copy of `app/src/main/jniLibs/arm64-v8a/libMonoPosixHelper.so` (`52,248 B` stripped) was `0x1000` (4 KiB) aligned; `grep -r -a -l MonoPosixHelper` found zero references in `lib/dotnet`, `lib/jellyfin`, or `opt/jellyfin`, and `runtime-native.tar.xz` already retains `lib/libMonoPosixHelper.so`. Removing that redundant local ignored file left 7/7 APK `.so` files 16 KiB aligned.
3. Removed `"so"` from `androidResources.noCompress` in `app/build.gradle` (safe because `useLegacyPackaging true` extracts all `.so` files on install).
4. Ran a clean local build (`:app:clean :app:testDebugUnitTest :app:assembleDebug --no-daemon`):
   - `lib/arm64-v8a/*.so` inside APK shrank from `16,744,944 B` uncompressed to `7,220,958 B` compressed (`-9,523,986 B` / `-9.08 MiB`).
   - Incremental ZIP slack dropped from `55,882,819 B` (`53.29 MiB`) to `212,933 B` (`0.20 MiB`).
   - Clean local debug APK: `136,473,864 B` (`130.15 MiB`, SHA-256 `77EEA7D18CD87BF35ECC5421D4D09D0AC3AA67DC10722D179A3FD9D1BBB4717B`), down `65,193,683 B` (`-62.17 MiB`, `-32.3%`) from the incremental Phase 5 local debug APK (`201,667,547 B`).
5. CI (`756b5d5d`): `Linter Bot 51803045313` PASS, `Build Bot 51803045373` PASS (`5m44s`). CI outer-zip artifacts: debug `134,768,634 B`, release-validation `147,175,912 B` (`-1,174,060 B` vs Gate B `148,349,972 B`).

## 7. Gate D: Integration Verification Matrix (SM6450, Android 16, Clean Gate C APK)

Note: Server-API HTTP checks and standalone FFmpeg probes are distinguished explicitly from real client playback.

| Check | Result | Measured Evidence |
| :--- | :--- | :--- |
| Native executable launch (`libdotnethost.so`) | PASS | Process table confirms `libdotnethost.so .../10.0.16/libhostfxr.so .../jellyfin.dll` |
| `ffmpeg`/`ffprobe` symlinks & upgrade repoint | PASS | Automatically repointed from Gate B APK dir to Gate C `nativeLibraryDir/lib/arm64/lib{ffmpeg,ffprobe}.so` on Start |
| Runtime versions preserved | PASS | Jellyfin `12.4.0`, .NET `10.0.16-2`, FFmpeg `8.1.3-Jellyfin-Fishbowl-8.1.3-2`, SQLite `3.55.0`, OpenSSL `3.5.10` |
| APK native lib extraction (`noCompress` drop) | PASS | 7/7 extracted under `nativeLibraryDir/lib/arm64/`; zero `libMonoPosixHelper.so` duplicate; runtime copy intact at `files/usr/lib/libMonoPosixHelper.so` |
| Foreground service `specialUse` | PASS | `isForeground=true foregroundId=1001 types=0x40000000` (`FOREGROUND_SERVICE_SPECIAL_USE: granted=true`) |
| 3x Cold startups (internal monotonic) | PASS | Post-install full `14.11s` (`core=13.43s`); fast-path `8.26s` (`core=7.70s`) and `11.14s` (`core=10.47s`) |
| 3x Warm startups (internal monotonic) | PASS | Fast-path `6.14s` (`core=5.74s`), `6.50s` (`core=6.04s`), `7.31s` (`core=6.94s`), median `6.50s` |
| Strict 4-endpoint readiness | PASS | `/health`, `/System/Info/Public`, `/Users/Public`, `/web/index.html` all `200/200/200/200` |
| Direct Play (server API) | PASS | `206 65536B 0.035s` |
| Direct Stream / remux TS (server API) | PASS | `200 151716B 1.988s`, stop `204` |
| Audio-only transcode TS (server API) | PASS | `200 152092B 0.987s`, stop `204` |
| HW H.264 MPEG-TS + seek #10 (server API) | PASS | `0.ts` `200 82720B 2.905s` (`2.72x`), `10.ts` `200 660444B 3.718s` (`2.73x`), `h264_mediacodec -> h264_mediacodec -ndk_async 1`, `[q]` exit, stop `204` |
| HW H.264 fMP4 (server API) | PASS | `-1.mp4` `200 1548B 2.806s`, `0.mp4` `200 73747B 0.017s` (`2.71x`), `h264_mediacodec -> h264_mediacodec -ndk_async 1`, `[q]` exit, stop `204` |
| HW HEVC encode (standalone FFmpeg) | PASS | `HEVC_HW_OK` (`hevc_mediacodec`, 720p30) |
| SW H.264 encode (standalone FFmpeg) | PASS | `SW_X264_OK` (`libx264`, 720p30) |
| HDR tone mapping SW (standalone FFmpeg) | PASS | `HDR_TONEMAP_HABLE_SW_OK` and `HDR_TONEMAPX_BT2390_SW_OK` |
| Concurrent playback (server API) | PASS | Simultaneous DP `206 65536B 0.069s` + HW TS `200 82720B 2.691s` (`2.74x`), stop `204` |
| HW re-verify & SHA-256 signature | PASS | UI `HW` -> `AUTO` re-verified `h264_mediacodec,hevc_mediacodec`, stored `sha256:aa43027f335f53a35050dc3edcd0143ee355c1e46ac1c957c28d88ab608c7f83`, left `auto`/`mediacodec`/`applied_live` |
| Automatic crash recovery | PASS | `run-as kill -9 11038` recovered to single `libdotnethost.so` PID `12088`, `200/200/200/200` in `10.49s` monotonic (`core=9.24s`, `14.05s` outer stopwatch) |
| Short screen-off hosting (10s) | PASS | `200/200/200/200`, `types=0x40000000` |
| 70s settled idle sample | PASS | Jellyfin `1` tick / `10.08s` (`~0.10%` of 1 core), `PSS 157.1 MiB`, `SwapPss 75.4 MiB`, `22` threads, warm health avg `11.5 ms` (`10.8-13.1 ms`), battery `32.0 C`, `Thermal Status: 2`, App `PSS 84.5 MiB` / `SwapPss 38.2 MiB` |
| Diagnostic accuracy | PASS | `12/12` Phase 6 `startup_http_ready` / `startup_core_complete` 1:1 pairs; zero duplicate records |
| ML Kit & WebView smoke checks | PASS | `QuickConnectActivity` and `JellyfinWebActivity` launched/exited with zero `UnsatisfiedLinkError`, `dlopen`, or `avc: denied` errors |
| Orphan/cache cleanup & final state | PASS | `TRANSCODE_CACHE_FILES=0`, `1` `libdotnethost.so` (PID `13660`), `0` stray `ffmpeg`, `200/200/200/200` |
| Real client TV playback on Phase 6 APK | NOT TESTED | Verified via server-API HLS/DP requests only; real Smart TV client session not repeated in Phase 6 |
| Non-destructive rollback to Phase 5 APK | NOT TESTED | Code fallback (`buildDotnetCommand` legacy path) preserved; downgrade install test not executed |
| Android 7-15 devices / non-Qualcomm SoCs | NOT TESTED | Tested solely on SM6450 Android 16 (API 36) |
| Fresh airplane-mode offline install on Phase 6 APK | NOT TESTED | Upgrade install preserved existing runtime; fresh wipe was not run to protect user data |
| 30-60 min endurance / real LMK / live Wi-Fi switch | NOT TESTED | Deferred by scope restrictions |

## 8. Before vs After Summary

| Metric | Phase 5 Baseline (`3b41821f`) | Phase 6 (`756b5d5d`) | Notes |
| :--- | :--- | :--- | :--- |
| `targetSdkVersion` | `28` | `35` | `minSdkVersion=21` preserved; runtime `minAndroidApi=24` |
| Executable location | `files/usr` (legacy W^X) | `nativeLibraryDir` (`libdotnethost.so`, `libffmpeg.so`, `libffprobe.so`) | Symlinks atomically updated on Start |
| Foreground service type | `mediaPlayback` | `specialUse` | With `PROPERTY_SPECIAL_USE_FGS_SUBTYPE`; API 21-33 untyped |
| APK native lib alignment | 7/8 `0x4000` (local ignored `libMonoPosixHelper.so` `0x1000`) | 7/7 `0x4000` (16 KiB) | Runtime copy retained inside `runtime-native.tar.xz` |
| Local debug APK size | `201,667,547 B` (incremental) | `136,473,864 B` (clean) | `-65.19 MB` (`55.88 MB` slack eliminated + `9.08 MiB` `.so` compression) |
| CI release-validation artifact zip | `148,080,579 B` | `147,175,912 B` | `-904,667 B` net after adding `libdotnethost.so`, `libffmpeg.so`, `libffprobe.so` |
| Warm fast-path startup median | `7.58s` | `6.50s` (`6.14s`, `6.50s`, `7.31s`) | Observed across different thermal/cache sessions; not strictly controlled |
| Cold fast-path startup | `8.19-8.91s` | `8.26s`, `11.14s` | Post-install full-path cold `14.11s` |
| Unit tests | `42` suites / `339` tests | `44` suites / `347` tests | `0` failures, `0` skipped |

## 9. Rollback & Limitations

1. Because `libdotnethost.so`, `libffmpeg.so`, and `libffprobe.so` live in the APK's `nativeLibraryDir`, rolling back to an older Phase 6 APK automatically repoints `files/usr/opt/jellyfin/bin/{ffmpeg,ffprobe}` on the next `Start`. Rolling back to Phase 5 (`feature/resource-efficiency`) leaves regular binaries or re-triggers `StagedInstall` if symlinks point to a removed APK path; `buildDotnetCommand` keeps the legacy fallback path.
2. Users upgrading from Phase 5 hit one `runtime_or_ffmpeg_changed` re-verify event caused by the old `lastModified:length` signature; starting from Phase 6B, `exp_mc_ffmpeg_sig` stores `sha256:<hex>` and remains stable across future APK upgrades.
3. The app still sets `extractNativeLibs=true` (`useLegacyPackaging true`) because `execve()` requires extracted binaries in `nativeLibraryDir`.
4. Only Qualcomm SM6450 on Android 16 (API 36) was tested on hardware. Compatibility on older Android releases (API 24-35) and MediaTek/Exynos/Tensor/Unisoc devices is unverified on hardware.
5. `app/src/main/assets/runtime-bundle-manifest.json` retains `targetAndroidApi: 28` because the prebuilt `.tar.xz` archives were not rebuilt in Phase 6.

## 10. Preservation Checklist

Preserved unchanged: Jellyfin Server/Web `12.4.0`, .NET/ASP.NET Core `10.0.16-2`, FFmpeg `8.1.3-2` with Fishbowl patches, SQLite `3.55.0`, OpenSSL `3.5.10`, EF Core compiled models, plugin discovery cache, lazy plugin deps, migration fast path, FFmpeg capability cache, SetupServer skip, deferred startup scheduler, splash cache, strict 4-endpoint readiness, native MediaCodec async backend, MPEG-TS and fMP4 HLS patches, AUTO/HW/SW modes, live HW->SW fallback, CrashLoopGuard, orphan FFmpeg cleanup, playback-scoped Wi-Fi locks, network recovery, adaptive parallel offline extraction, transactional rollback, backup/restore, MKV repair, library health checks, BENCH diagnostics, ML Kit Quick Connect OCR/QR scanner, and all user data/media/plugins.
