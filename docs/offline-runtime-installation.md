# Fishbowl Complete Offline Runtime Installation (`feature/offline-runtime-installation`)

## 1. Summary

Branch `feature/offline-runtime-installation` was created from `feature/core-startup-optimization` (`d8c51376`) to replace the outdated legacy offline runtime (`dotnet 10.0.12` / `ffmpeg 7.1.4-Jellyfin`) with the complete, pruned, optimized ARM64 Bionic runtime inside the APK so initial installation and local server startup require zero internet connectivity.

No competitor UI, ARR services, profiles, subtitle systems, Stremio, or Nuvio integrations were imported. A public web and GitHub check for "Pocketfin" found only `CidVonHighwind/pocketfin`, a PlayStation Portable homebrew client rather than an Android Jellyfin server, so no external packaging code was imported.

No merge, tag, or release publication was performed.

## 2. Root Cause: Why Bundled Offline Runtime Differed from Active Device Runtime

1. `app/src/main/assets/` still shipped the legacy `jellyfin-12.4.0-dotnet10.0.12-ffmpeg7.1.4-arm64` archive (`128,417,816` B, SHA-256 `8b220fce8b4f9cf3ea9ea57c98b4ac3257b8fecfc9e9038703ef85c88af99499`).
2. The active optimized runtime on SM6450 had been built by manually layering two out-of-band CI overlays (`native-runtime-integration` run `51342532627` and managed run `51543672943`) over that legacy base. Fresh offline installs therefore missed `.NET 10.0.16-2`, `FFmpeg 8.1.3-2`, `SQLite 3.55.0`, `OpenSSL 3.5.10`, MediaCodec support, EF Core 10 compiled models, plugin discovery caching, lazy dependency loading, deferred `RecordingsHost`/`StartupTrigger`, `SetupServer` skip, `FAST_PATH_SKIP_DI`, FFmpeg capability caching, and splashscreen caching.
3. Overlaying onto the legacy base left stale `files/.fishbowl_runtime_manifest.json` (`10.0.12`/`7.1.4`) and leftover non-runtime residue (`python3.14` `17.5 MiB` + `libpython3.14.so` `5.7 MiB`, `pkgconfig`, `cmake`, `opt/jellyfin/include`, dev CLI binaries).
4. `RuntimeManifest.kt`, `docs/runtime-compatibility-manifest.json`, `TranscodingDiagnostics.java`, and `SetupScreen.kt` still contained hardcoded `10.0.12` / `7.1.4-Jellyfin` defaults.

## 3. Verified Bundled Runtime Components

All binaries were assembled in GitHub Actions run `51602732194` (`.github/workflows/offline-runtime-bundle.yml`) from pinned verified CI artifacts (`51342532627` native SHA-256 `41790153a1bbd406bf265552a5141478a78743bdd375d0aeebcc10f140d24746`, `51543672943` managed SHA-256 `641c9e22c8daf3302e0eae5af14304ba9a09cebe002d88eba6311c6e5d0f331b`) plus verified `jellyfin-web` `12.4.0` and TLS/font assets from the baseline archive:

| Component | Version / Build ID | Verification |
|---|---|---|
| Jellyfin Server | `12.4.0` (`83d0d0e7f76e23e2e085c8ff67d28b772d35967d`) | `.fishbowl-mediacodec-backend` (`d0f3e314...`) + `.version_12_4_0_patched` |
| Jellyfin Web | `12.4.0` | `2,363` entries, `55.1 MiB` raw, `index.html` served HTTP `200` offline |
| .NET / ASP.NET Runtime | `10.0.16-2` (`linux-bionic-arm64`, commit `70751fcf86`) | `dotnet --info` verified on SM6450 |
| FFmpeg / FFprobe | `8.1.3-Jellyfin-Fishbowl-8.1.3-2` (`libavutil 60.26.103`, `libavcodec 62.28.103`) | `--enable-jni --enable-mediacodec --disable-v4l2-m2m --enable-opencl --enable-neon` |
| SQLite | `3.55.0` (`libe_sqlite3.so`) | `.fishbowl-sqlite-3.55.0` + Jellyfin log `verified: "3.55.0"` |
| OpenSSL | `3.5.10` (`libssl.so.3`, `libcrypto.so.3`) | `.fishbowl-openssl-3.5.10`, SONAMEs verified |
| ABI / API | `arm64-v8a`, `16 KiB` `PT_LOAD` aligned | Runtime compiled for API `24+`; APK `minSdkVersion=21`, `targetSdkVersion=28` |

Preserved optimizations verified inside the bundle: EF Core 10 compiled model (`Jellyfin.Database.Providers.Sqlite.dll` `1,216,000` B), `PluginDiscoveryCache`, lazy plugin dependencies, upstream `meta.json` fix, `DeferredRecordingsHost`, cancellable `StartupTrigger`, `SetupServer` skip, `FAST_PATH_SKIP_DI` (`jellyfin.dll` `535,040` B), FFmpeg capability cache, splashscreen cache, MediaCodec opt-in backend, MKV repair, Library Health Check, BENCH diagnostics, strict four-endpoint readiness checks, and `AUTO/HW/SW` modes.

## 4. Build-Time Artifact Pruning (`scripts/prune-runtime-artifacts.py`)

Before packaging, `readelf -d` scanned every kept ELF binary and refused to remove any referenced library. Removed **`805,836,959` bytes (`768.5 MiB`)** (`1,179,574,257` B -> `373,721,478` B):

| Category | Bytes Removed |
|---|---:|
| Build suffixes (`.a` static libs, `.la`, `.pc`, `.cmake`, `.h`, `.hpp`, `.pdb`) | `716,370,213` |
| `include/` headers | `25,082,410` |
| Unused Python residue (`lib/python*`, `libpython*`) | `22,522,584` |
| `share/doc/` | `19,393,278` |
| `share/gir-1.0/` | `13,766,263` |
| `share/man/` + `share/info/` | `4,224,388` |
| Unused `usr/bin/` dev/CLI tools (`61` items) | `1,707,284` |
| `opt/jellyfin/include/` + `examples/` | `1,557,900` |
| `lib/girepository-1.0/` + `cmake/` + `pkgconfig/` + `aclocal/` + `readline/` + `util-macros/` | `1,128,537` |

System-shadow symlink pruning (`scripts/prune-system-shadow-links.py`) also removed all `11` unversioned colliding symlinks while keeping `libOpenCL.so` and all versioned `.so.*` SONAMEs. `scripts/verify-android-elf.py` passed on `ffmpeg`, `ffprobe`, `dotnet`, `libe_sqlite3.so`, `libssl.so.3`, and `libcrypto.so.3`.

## 5. Packaging Comparison: Single TAR.XZ vs Split Components vs Parallel

Measured on `ubuntu-24.04` (CI run `51602732194`) from the exact same pruned `usr/` tree (`3,636` entries, `373,718,261` payload bytes, `xz -6` / `8 MiB` dictionary safe for 4 GB RAM devices):

| Mode | Compressed Size | Parts | Wall Time | User / Sys CPU | Peak RSS |
|---|---:|---:|---:|---:|---:|
| `single-solid` | `115,759,980` B (`110.40 MiB`) | `3` | `5,381.2 ms` | `5.23s / 0.83s` | `10,540 KiB` |
| `split-sequential` (1w) | `115,772,320` B (`110.41 MiB`) | `4` | `5,491.8 ms` | `5.35s / 0.85s` | `13,104 KiB` |
| `split-parallel-2` (2w) | `115,772,320` B (`110.41 MiB`) | `4` | `3,479.7 ms` | `5.38s / 0.86s` | `13,492 KiB` |
| **`split-parallel-3` (3w, selected)** | **`115,772,320` B (`110.41 MiB`)** | **`4`** | **`2,290.2 ms` (`2.35x`)** | **`5.80s / 0.86s`** | **`13,376 KiB`** |
| `split-parallel-4` (4w) | `115,772,320` B (`110.41 MiB`) | `4` | `2,369.4 ms` | `5.90s / 0.85s` | `13,388 KiB` |

- Selected **`split-components` (`3` parallel workers)** because it costs only `+12,340` B (`+0.01%`) versus `single-solid`, saves `12,645,496` B (`-9.8%`) versus the legacy bundle, cuts extraction time by **`2.35x` on CI** and **`2.36x` on SM6450 ART**, fits every archive cleanly under GitHub's `50 MiB` warning limit without chunking, and unlocks independent future component updates (for example, `runtime-jellyfin.tar.xz` is only `13.1 MiB`):

### On-Device SM6450 ART Benchmark (`org.tukaani:xz:1.12` + `commons-compress:1.28.0`)

Measured directly on `10BE6M0LZ0000CK` (`SM6450`, Android 16 / API 36) via standalone `app_process` (`BenchExtract.dex`) extracting the exact `3,636`-entry archives:

| Mode | Workers | Wall Time | User / Sys CPU | Peak RSS (`VmHWM`) | Thermal Before -> After | Battery Temp |
|---|---:|---:|---:|---:|---|---:|
| `single-solid` | `1` | `25,279 ms` (`25.28s`) | `23.32s / 1.26s` | `140,976 KiB` (`137.7 MiB`) | `2 -> 2` | `36.0 C -> 36.0 C` |
| `split-components` | `1` | `24,967 ms` (`24.97s`) | `22.98s / 1.25s` | `136,640 KiB` (`133.4 MiB`) | `2 -> 2` | `36.0 C -> 36.0 C` |
| `split-components` | `2` | `12,829 ms` (`12.83s`, `1.97x`) | `22.92s / 1.13s` | `143,912 KiB` (`140.5 MiB`) | `2 -> 2` | `36.0 C -> 36.0 C` |
| **`split-components` (max default)** | **`3`** | **`10,724 ms` (`10.72s`, `2.36x`)** | `25.53s / 0.98s` | **`146,640 KiB` (`143.2 MiB`)** | `2 -> 3` | `36.0 C -> 36.0 C` |
| `split-components` | `4` | `11,734 ms` (`11.73s`, `2.15x`) | `26.20s / 1.21s` | `153,296 KiB` (`149.7 MiB`) | `3 -> 3` | `36.0 C -> 36.0 C` |

Because `split-3w` beat `split-4w` with `6.5 MiB` lower peak RSS while `split-2w` held `Thermal Status: 2 -> 2` and `split-1w` minimized peak RSS (`133.4 MiB`), `StagedInstall.selectExtractionWorkers(...)` selects `3w` when cool/healthy, `2w` at `Thermal Status == 2` or `< 900 MiB` free RAM, and `1w` at `Thermal Status >= 3` or `< 512 MiB` free RAM.

| Archive | Compressed Bytes | Uncompressed Bytes | Entries | SHA-256 |
|---|---:|---:|---:|---|
| `runtime-native.tar.xz` | `42,381,140` | `157,506,380` | `782` | `457a29fcdf1f41302809ddb5ba3391e6d5f51156956f1d3a6413095527332ed4` |
| `runtime-web.tar.xz` | `31,966,692` | `57,737,643` | `2,363` | `9630519f53f45a26a4beb50cb8ffa8448f30ac2f6fd14e0d52e5b3b6b92eea95` |
| `runtime-dotnet.tar.xz` | `27,739,904` | `108,012,918` | `342` | `d0f4c76bbf5aa775193d1373a0b5002f40d9cef4ebb0bdb5997270101c2e3338` |
| `runtime-jellyfin.tar.xz` | `13,684,584` | `50,461,320` | `149` | `cf06bc0fc5ad935d0e287bdec1440ed579eb750959c00d4061a615dfa2ff911c` |

## 6. Installer & Verification Hardening

1. `RuntimeManifest.kt`: updated defaults to `10.0.16-2`, `8.1.3-2`, `3.55.0`, `3.5.10`, `12.4.0` web, `minAndroidApi=24`, added `@JvmOverloads` for Java interop, `BundledRuntimeBundle` JSON parsing, and `fsync` manifest writes via `InstallJournal.writeAtomically`.
2. `Archives.kt`: added `readBundledRuntimeBundle(context)` and fixed thread-safe `destDir.mkdirs()` handling for parallel extraction.
3. `StagedInstall.kt`: added `installFromComponents(...)` with descending-size scheduling, per-component SHA-256 verification, full offline layout check (`13` required files), pre-created staging directory, storage preflight fix rejecting genuinely `0`-byte free disks (`available in 0 until requiredFree`), concurrent transaction lock (`AtomicBoolean` + cross-process `FileChannel.tryLock()` on `.fishbowl_install.lock`), RAM/thermal adaptive `selectExtractionWorkers(...)`, and two-phase `keepBackupUntilReadinessVerified` preserving `usr.old.*` + `.fishbowl_manifest.bak.*` until strict readiness passes.
4. `InstallJournal`: added `Phase.PENDING_VERIFICATION`, `previousManifestPath`, `writeAtomically` with `fd.sync()`, `hasPendingVerification`, `confirmPendingCommit`, `rollbackPending`, and journal-less backup recovery (`usr.old.*`) when the journal file itself is missing or corrupt.
5. `JellyfinBootstrapper.java` & `JellyfinController.java`: prefers `runtime-bundle-manifest.json` (`split-components`, adaptive `3w/2w/1w`), preserves legacy single-archive fallback and optional `RuntimeUpdater` online updates, checks all **4** strict readiness endpoints (`/health` `Healthy`, `/System/Info/Public` JSON, `/Users/Public` JSON array, `/web/index.html` HTML `200`), confirms pending commits only after strict readiness passes, and automatically rolls back pending upgrades on startup failure.
6. `NativeRuntimeCandidate.java`: fixed same-tick, same-length marker cache invalidation bug (root cause of prior CI run `51545627593` failure at `NativeRuntimeCandidateTest.java:44`) by reading the 65-byte marker text on every call while caching only the expensive multi-MB binary SHA-256 digest.
7. `InstalledRuntimeInfo.java`, `TranscodingDiagnostics.java`, `SetupScreen.kt`, `AboutScreen.kt`: added `.fishbowl-openssl-*` marker detection and removed hardcoded `7.1.4-Jellyfin` UI/diagnostic strings.
8. `.github/workflows/build.yml` & `scripts/build-android-integration.sh`: updated CI integrity check to verify `runtime-bundle-manifest.json` and every part's SHA-256, cached `~/.m2/repository/org/robolectric`, added 3-attempt retry with Google Maven Central mirror fallback (zero skipped tests), and wired `prune-runtime-artifacts.py` into fresh native builds.

## 7. Before-and-After Comparison (`SM6450`, Android 16 / API 36)

| Metric | Before | After |
|---|---:|---:|
| Compressed runtime assets | `128,417,816` B (`122.47 MiB`) | `115,772,320` B (`110.41 MiB`, `-9.8%`) |
| Debug APK (`arm64-v8a`) | `159,284,783` B (`151.91 MiB`) | `159,284,807` B (`151.91 MiB`, all 4 `.tar.xz` `STORED`) |
| Release-Validation APK (`arm64-v8a`) | `151,380,478` B (`144.37 MiB`) | `138,785,262` B (`132.36 MiB`, `-8.3%` / `-12.60 MB`) |
| Installed `files/usr` size | `390,040 KiB` (`380.9 MiB`, w/ Python/dev residue) | `373,373 KiB` (`364.6 MiB`, `0` `.a`, `0` Python) |
| Offline extraction time (SM6450, 3w) | Not previously measured on unified bundle | `18,823 ms` extract / `19,785 ms` total (`prep=2ms`, `patch=0ms`, `elf=12ms`, `smoke=931ms`, `swap=1ms`) |
| Peak installation RAM (SM6450) | Not previously measured | `159,814 KiB` PSS + `31,018 KiB` SwapPSS (`185,672 KiB` peak RSS) |
| First-start time (airplane mode, uncached FFmpeg) | Legacy bundle lacked optimized runtime | `13,232 ms` HTTP / `15.18s` core (`setFFmpeg=6,947.3 ms`) |
| Cold cached startup (SM6450, Status 2, 35 C, 7 cores) | `9.32s` core baseline (`d3d2c290`) | **`7.25s` core** (`FAST_PATH_SKIP_DI=154.1ms`, `setFFmpeg=31.9ms`, `hit=0/6` post-swap) |
| Warm cached startup (SM6450, Status 2, 35 C, 8 cores) | `7.37s` core (`76befb99`) | **`7.21s` core** (`FAST_PATH_SKIP_DI=134.7ms`, `PluginCache=6/6` `62.2ms`, `setFFmpeg=34.3ms`, `DeferredRecordingsHost=18.0ms`) |
| Idle Jellyfin RAM (fresh boot) | `216–259 MiB` PSS | `216,231 KiB` PSS + `2,952 KiB` SwapPSS (airplane first boot); `233,606 KiB` PSS, `0` Swap (warm cached) |
| CPU usage during extraction | Not measured on device | SM6450 ART: `23.32s/1.26s` (`single`), `22.92s/1.13s` (`split-2w`), `25.53s/0.98s` (`split-3w`), `26.20s/1.21s` (`split-4w`) |

## 8. Validation Matrix

| Check | Status | Evidence |
|---|---|---|
| Fresh APK install in airplane mode (`airplane_mode_on=1`) | **PASS** | `10BE6M0LZ0000CK`: streamed all 4 `.tar.xz` archives offline in `18.82s` (`19.79s` total), `3,636` entries |
| Runtime extraction without internet | **PASS** | `StagedInstall` + `ElfCheck` + smoke checks passed offline (`patch=0ms`, `elf=12ms`, `smoke=931ms`, `swap=1ms`) |
| SM6450 `single-solid` vs `split` `1/2/3/4`w benchmark | **PASS** | `single 25.28s`, `split-1w 24.97s`, `split-2w 12.83s`, `split-3w 10.72s`, `split-4w 11.73s` (`VmHWM 133.4–149.7 MiB`) |
| First-run Jellyfin setup and local playback | **PASS (setup/API) / NOT TESTED (TV playback)** | Auto-backup recovery restored `suz` offline and served `200/200/200/200`; live TV playback and empty wizard without local backup were not run |
| Interrupted installation, process death & recovery | **PASS (unit tests)** | `Phase4InstallTest`: `testJournalRecoveryRestoresInterruptedSwap`, `testCorruptJournalStillRestoresBackupWhenLiveMissing`, `testExtractionCancellationAbortsSafelyWithoutCorruptingPrefix`; live `SIGKILL` on phone not executed |
| Concurrent install transaction locking | **PASS (unit test)** | `Phase4InstallTest`: `testAdaptiveWorkerSelectionAndConcurrentLockRejection` |
| Insufficient storage handling | **PASS (unit check + preflight code)** | `StagedInstall.beginTransaction` rejects `available in 0 until requiredFree`; destructive device disk-fill test not performed |
| Corrupted runtime archive rejection | **PASS (unit tests)** | `Phase4InstallTest`: `testZipSlipAndShaMismatchRejectedCleanly`, `testSplitComponentParallelExtractionIntegrityAndCorruptionRejection` |
| Two-phase `PENDING_VERIFICATION` confirm & rollback | **PASS (unit tests)** | `Phase4InstallTest`: `testPendingVerificationPreservesBackupConfirmAndRollback` (preserves `usr.old.*` + restores previous manifest) |
| Existing installation upgrade without data loss | **PASS** | `adb install -r` over active app preserved `jellyfin.db` (`6,557,696` B), `11` subtitle dirs, `5` attachment dirs, and booted `200/200/200/200` |
| Runtime pruning audit (native libs, `etc`, `usr/bin`, plugins) | **PASS** | `255` `.so*` intact (`libSkiaSharp`, `libHarfBuzzSharp`, `libOpenCL`, `libe_sqlite3`, `libssl.so.3`, `libcrypto.so.3`, `libicudata/i18n/uc`, `libfontconfig`, `libfreetype`, `libharfbuzz`, `libfribidi`, `libass`, `libexpat.so.1`, `libxml2.so.16`, `libz.so.1`, `libMonoPosixHelper`); `6/6` plugin cache hits; `0` `.a`, `0` Python |
| Actual installed dependency versions | **PASS** | Verified live: Jellyfin `12.4.0`, `.NET`/`ASP.NET 10.0.16`, `FFmpeg/FFprobe 8.1.3-Jellyfin-Fishbowl-8.1.3-2`, `SQLite 3.55.0`, `OpenSSL 3.5.10`, `jellyfin-web 12.4.0` |
| All four readiness endpoints | **PASS** | `/System/Info/Public`, `/health`, `/Users/Public`, `/web/index.html` all `200` and enforced inside `JellyfinController.probeClientReadinessStatus()` |
| Direct Play and software transcoding | **PASS (SW encode) / NOT TESTED (live Direct Play)** | `libx264` 720p30 SW encode verified (`7453.99 kb/s`) from fresh offline `files/usr`; live movie Direct Play session not run |
| Existing hardware acceleration integration | **PASS (FFmpeg MediaCodec probe/encode)** | `hwaccel types: ["opencl", "mediacodec"]`, `h264_mediacodec` 720p30 `1.37x` (`42 fps`), `hevc_mediacodec` 720p30 `2.3x`; opt-in gating preserved |
| MediaCodec same-tick SHA-256 marker fix | **PASS** | `NativeRuntimeCandidateTest.matchCacheInvalidatesOnBinaryOrMarkerChangeAndRemoval` includes same-tick same-length overwrite check |
| Unit tests (local) | **PASS** | `41` suites, `324` tests, `0` failures, `0` errors, `0` skipped |
| Android Lint (local) | **PASS (zero new errors)** | `86` errors (`84` pre-existing `NewApi`, `1` `PropertyEscape`, `1` `MissingSuperCall`) |
| Debug & Release-Validation APK builds | **PASS (CI + local Debug)** | Final Debug `159,284,807` B (`73f8d161...`); Release-Validation `138,785,262` B (`f61b8525...`, verified on `6341b3a0` CI `51607778538`; local R8 cancelled after stalling >6m30s at `-Xmx2048M`) |
| GitHub Actions CI (`6341b3a0`) | **PASS** | `Build Bot 51607778538` PASS (`6m9s`), `Linter Bot 51607778474` PASS (`2m1s`), `Bundle 51602732194` PASS (`4m21s`) |
| Pocketfin comparison | **BLOCKED / N/A** | Public search found only `CidVonHighwind/pocketfin` (PSP client), not an Android Jellyfin server |
