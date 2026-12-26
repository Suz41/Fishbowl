# Phase 6.5: APK & Runtime Size Optimization

Date: 2026-12-26
Branch: `feature/runtime-size-optimization`
Base Checkpoint: `feature/android-modernization` (`99950c9cf262ae654905592b54f3552bdd883eae`)
Device Tested: iQOO Z9x (`I2219`, Qualcomm SM6450, Android 16 / API 36, `10BE6M0LZ0000CK`)

## 1. Objective & Preservation Constraints

Reduce APK download size, compressed runtime bundle size, and installed `files/usr` storage without downgrading any runtime component, removing codecs/filters/fonts/locales/features, weakening integrity checks, or introducing aggressive .NET trimming or Native AOT.

Preserved unchanged:
- Jellyfin Server & Web `12.4.0`
- .NET / ASP.NET Core `10.0.16-2` (`linux-bionic-arm64`)
- FFmpeg `8.1.3-2` (`Jellyfin-Fishbowl-8.1.3-2`, MediaCodec HLS patches)
- SQLite `3.55.0` (`libe_sqlite3.so`)
- OpenSSL `3.5.10` (`libssl.so.3`, `libcrypto.so.3`)
- `targetSdkVersion=35`, `minSdkVersion=21` (runtime `minAndroidApi=24`), 16 KiB `PT_LOAD` alignment on all 7 APK `.so` libraries
- All Jellyfin Web fonts (including CJK WOFF2 slices) and all 95 locale chunks
- All Phase 1 through Phase 6.1 startup, playback, offline-cache, hosting, and diagnostic optimizations

## 2. Phase 6.5A — Byte-Level Size Audit

### Runtime bundle baseline (`runtime-bundle-manifest.json`, `xzLevel: 6`)
| Archive | Compressed Bytes | Compressed MiB | Raw Bytes | Raw MiB | Entries |
| --- | ---: | ---: | ---: | ---: | ---: |
| `runtime-native.tar.xz` | `42,382,680` | `40.42` | `157,506,780` | `150.21` | `782` |
| `runtime-web.tar.xz` | `31,966,692` | `30.49` | `57,737,643` | `55.06` | `2,363` |
| `runtime-dotnet.tar.xz` | `27,739,904` | `26.46` | `108,012,918` | `103.01` | `342` |
| `runtime-jellyfin.tar.xz` | `13,683,084` | `13.05` | `50,461,320` | `48.12` | `149` |
| Total | `115,772,360` | `110.41` | `373,718,661` | `356.41` | `3,636` |

Manifest drift detected and fixed: `docs/runtime-compatibility-manifest.json` previously listed stale `51543672943`/`51342532627` archive digests (`115,772,320` B) instead of `app/src/main/assets/runtime-bundle-manifest.json` (`115,772,360` B, CI run `51618647725`).

### Clean BEFORE APK baseline (local `:app:clean`)
| Artifact | Bytes | MB | MiB | SHA-256 |
| --- | ---: | ---: | ---: | --- |
| Debug APK (`arm64-v8a`) | `136,505,039` | `136.51` | `130.18` | `f7ef86eb266e71310bb7f36dbd0463f773387bc7e501aa7153ca603faccd31ea` |
| Release APK (`arm64-v8a`, built alongside Debug) | `129,519,346` | `129.52` | `123.52` | `f0ad2ac2c62d7c1de6e0eeab4186b86ecce9a76a071866b1a76935f4c4367c3a` |

Important discovery: `app/build.gradle` defaulted `splitAPKsForReleaseBuilds=0`, so standalone `assembleRelease` in CI generated a universal APK carrying unused non-ARM64 ML Kit and CameraX `.so` libraries (explaining why CI's `release-validation-apk` ZIP was `~147.18 MB` while R8 had shrunk `classes*.dex` from `9.32 MB` to `2.88 MB`).

### Candidate Classification (SHA-256, `DT_NEEDED` transitive closure, and string-reference verified)

| Candidate | Path(s) | Raw Bytes | Class | Action & Risk |
| --- | --- | ---: | --- | --- |
| Orphan Termux desktop/dev/CLI ELFs + symlinks (excl. kept conditionals) | `lib/libgio-2.0*`, `libharfbuzz-subset`, `libfftw3{l,f,*_threads}`, `libX11*`, `libXext/render/dmcp/au`, `libcairo*`, `libpixman-1`, `libturbojpeg`, `libGL.so*`, `libGLX*`, `libGLESv1_CM*`, `libGLESv2*`, `libbrotlienc`, `libzstd*`, `libtiff*`, `libpcre2-{16,32,posix}`, `libncursesw*`, `libreadline*`, `libformw*`, `libhistory*`, `libmenuw*`, `libpanelw*`, `libgobject-2.0*`, `libgirepository-2.0*`, `libgmodule-2.0*`, `libgthread-2.0*`, `libffi`, `libwebpdecoder`, `libicu{tu,test,io}*`, `libharfbuzz-{gpu,gobject,vector,raster,cairo}`, `libtheora.so`, `liblzo2`, `libgdbm*`, `libsyn123`, `libout123`, `libgmpxx`, `libgif*`, `libandroid-{execinfo,shmem}`, `libxcb*` (FFmpeg built `--disable-libxcb`), `libexec/gio-launch-desktop` | `18,091,384` | SAFE | Removed via `DT_NEEDED` fail-closed closure + symlink chain cleanup; zero callers in any kept binary or DLL |
| Duplicate SQLite shared library | `lib/libsqlite3.so.3.55.0` (+ `.so`, `.so.0` symlinks) | `1,247,856` | SAFE | Removed; runtime uses `libe_sqlite3.so` (SQLite `3.55.0`). Updated `InstalledRuntimeInfo.detectSqliteVersion()` to recognize `libe_sqlite3.so` + marker/manifest |
| Non-font Termux desktop/dev `share/` data | `share/X11`, `share/glib-2.0/{codegen,valgrind}`, `share/terminfo`, `share/bash-completion`, `share/tabset`, `share/zsh`, 21 unlinked `share/fontconfig/conf.avail/*.conf` (keeping dir + 23 linked configs) | `1,717,127` | SAFE | Removed; zero runtime usage on headless Android |
| Unstripped ELF `.symtab`/`.strtab`/`.comment` | `libcrypto.so.3` (`908,909` B), `libssl.so.3` (`174,692` B), `libe_sqlite3.so` (`108,229` B) | `1,191,272` | SAFE | Stripped via NDK `llvm-strip --strip-unneeded`; `.dynsym` and `0x4000` `PT_LOAD` alignment verified |
| .NET CLR debugger-only libraries | `lib/dotnet/shared/Microsoft.NETCore.App/10.0.16/{libmscordaccore.so,libmscordbi.so}` | `4,163,328` | CONDITIONAL | Removed and verified on SM6450; only used by external debuggers (`lldb`/`dotnet-dump`), zero startup/playback errors |
| Jellyfin Swagger XML doc files | `lib/jellyfin/*.xml` (23 files matching sibling `*.dll`) | `3,803,462` | CONDITIONAL | Removed and verified on SM6450 (`SWAGGER_UI=200`, `OPENAPI=200_1665268`, zero startup/Swagger errors) |
| Release APK ABI filter + `shrinkResources` | `app/build.gradle` (`splitAPKsForReleaseBuilds` default `"1"`, `shrinkResources true`) | `527,502` (+`~18 MB` vs universal) | SAFE | Zero `getIdentifier(` calls in Fishbowl source; removed `321` unused resources (`resources.arsc` `-393,764` B, `res/*` `-107,565` B) |
| `libhdr10plus.so` | `lib/libhdr10plus.so` | `124,208` | CONDITIONAL | Kept (`libx265.so` references `hdr10plus`) |
| `libMonoPosixHelper.so` | `lib/libMonoPosixHelper.so` | `67,728` | CONDITIONAL | Kept (`StagedInstall.kt` references it) |
| `libcrypt.so`, `libcharset.so` | `lib/` | `21,424` | CONDITIONAL | Kept (tiny; string hits in ASP.NET DLLs) |
| `libicu{data,i18n,uc}.so.79.1` | `lib/` | `39,003,088` | REQUIRED | Kept (`libSystem.Globalization.Native.so` `dlopen`s `libicuuc.so` and `libicui18n.so`) |
| `libSkiaSharp.so`, `libOpenGL.so.0`, `libEGL.so.1`, `libGLdispatch.so.0`, `libHarfBuzzSharp.so` | `lib/` | `~11.5 MiB` | REQUIRED | Kept (`libSkiaSharp.so` `DT_NEEDED` `libOpenGL.so.0`, `libEGL.so.1`; live poster resize verified `200_51190`) |
| `libcrypto.so.4`, `libssl.so.4`, `libcrypto.so.3`, `libssl.so.3` | `lib/` | `~14.0 MiB` | REQUIRED | Kept (`libsrt.so` needs `.4`, `libavformat.so` needs `.3`) |
| `libglib-2.0`, `libharfbuzz`, `libass`, `libfontconfig`, `libfreetype`, `share/fonts/TTF` | `lib/`, `share/fonts/TTF/` | `~14.5 MiB` | REQUIRED | Kept (`libavfilter` -> `libass` -> `libharfbuzz` -> `libglib-2.0`; 22 DejaVu TTF fonts kept for subtitle burn-in) |
| Jellyfin Web CJK fonts & 95 locale chunks | `lib/jellyfin/jellyfin-web/` (`noto-sans-{hk,jp,sc,tc,kr}-*`, `*-json.*.chunk.js`) | `20.37 MiB` WOFF2 + `8.59 MB` JSON | REQUIRED | Kept intact per Phase 6.5B preservation rule; accounts for `~30.4 MiB` irreducible floor in `runtime-web.tar.xz` |
| `subtitles-octopus-worker-legacy.js`, `MaterialIcons-Regular.{ttf,woff,eot}` | `lib/jellyfin/jellyfin-web/` | `5.10 MB` raw | CONDITIONAL | Kept for legacy non-WASM / older Smart TV compatibility |
| ML Kit OCR/QR `.so` & `.tflite` assets | `lib/arm64-v8a/lib{mlkit_google_ocr_pipeline,barhopper_v3}.so`, `assets/mlkit*` | `9.08 MiB` comp in APK | REQUIRED | Kept for offline Quick Connect scanner |

Exact SHA-256 duplicate scan across all 4 archives found `24` groups totaling `322,267` B (`0.31 MiB`), all webpack-hashed CSS/JS chunks or favicon pairs inside `jellyfin-web` that are referenced by filename and therefore kept intact.

## 3. Phase 6.5B — Files Changed

1. `scripts/prune-runtime-artifacts.py`: added `PRUNE_ORPHAN_LIBS`, non-font desktop/dev `PRUNE_DIRS`, unlinked `share/fontconfig/conf.avail/*.conf` cleanup (preserving the directory and 23 linked files), fail-closed kept-binary `DT_NEEDED` check, chained symlink removal, optional `--strip`, `--drop-dotnet-debug-libs`, and `--drop-jellyfin-xml-docs`.
2. `app/src/main/assets/runtime-{native,dotnet,jellyfin,web}.tar.xz` and `runtime-bundle-manifest.json`: regenerated with Phase 6.5B pruning, `llvm-strip --strip-unneeded`, and deterministic single-threaded `xz -7`.
3. `docs/runtime-compatibility-manifest.json`: reconciled to exact `runtime-bundle-manifest.json` bytes, SHA-256 digests, `xzLevel: 7`, `entryCount: 3087`, `managedCiRun: 51618647725`, `nativeCiRun: 51618647725`, and `mediacodecAsync: true`.
4. `app/build.gradle`: defaulted `splitAPKsForReleaseBuilds` to `"1"` (`arm64-v8a` only) and enabled `shrinkResources true` on `release`.
5. `app/src/main/java/com/fishbowl/app/core/InstalledRuntimeInfo.java`: added `libe_sqlite3.so` + `.fishbowl-sqlite-*` / `RuntimeManifest.CURRENT_SQLITE_VERSION` fallback in `detectSqliteVersion()`.
6. `.github/workflows/offline-runtime-bundle.yml`: defaulted `xz_level` to `'7'` and wired `llvm-strip`, `--drop-dotnet-debug-libs`, and `--drop-jellyfin-xml-docs`.

## 4. Phase 6.5C — Compression Benchmark (XZ Presets & `org.tukaani:xz:1.12`)

### Multi-thread `xz -T0` across all 4 pruned archives (host XZ 5.8.3)
| Preset | `native` | `dotnet` | `jellyfin` | `web` | Total Compressed | Delta vs `115,772,360` B | Sum Host Decode |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| `-6` | `37,650,676` | `27,265,168` | `13,428,132` | `31,987,420` | `110,331,396` (`105.22 MiB`) | `-5,440,964` (`-4.70%`) | `2,647 ms` |
| `-6e` | `37,666,284` | `27,289,960` | `13,443,696` | `31,955,784` | `110,355,724` (`105.24 MiB`) | `-5,416,636` (`-4.68%`) | `2,689 ms` |
| `-7` | `36,923,576` | `26,986,860` | `13,393,856` | `31,912,620` | `109,216,912` (`104.16 MiB`) | `-6,555,448` (`-5.66%`) | `3,409 ms` |
| `-8` | `36,478,252` | `26,750,916` | `13,357,580` | `31,843,532` | `108,430,280` (`103.41 MiB`) | `-7,342,080` (`-6.34%`) | `4,734 ms` |
| `-9` | `36,283,484` | `26,522,680` | `13,347,988` | `31,768,940` | `107,923,092` (`102.92 MiB`) | `-7,849,268` (`-6.78%`) | `5,410 ms` |

### Fishbowl's actual Java decompressor (`org.tukaani:xz:1.12`, `XZInputStream`, host JVM)
| Archive / Preset | Compressed Bytes | Output Bytes | Decompress Time | Heap Delta / Worker | 3-Worker Peak |
| --- | ---: | ---: | ---: | ---: | ---: |
| `native -6` (8 MiB dict) | `37,650,676` | `135,433,216` | `9,666 ms` | `9.4 MiB` | `~28 MiB` |
| `native -7` (16 MiB dict, 1T final) | `36,922,972` | `135,433,728` | `9,039 ms` | `17.4 MiB` | `~52 MiB` |
| `native -8` (32 MiB dict) | `36,478,252` | `135,433,216` | `9,136 ms` | `33.2 MiB` | `~100 MiB` |
| `native -9` (64 MiB dict) | `36,283,484` | `135,433,216` | `9,528 ms` | `65.2 MiB` | `~196 MiB` |
| `dotnet -7` (1T final) | `26,986,860` | `104,051,200` | `7,737 ms` | `17.4 MiB` | — |
| `jellyfin -7` (1T final) | `13,393,856` | `46,730,240` | `3,007 ms` | `17.3 MiB` | — |
| `web -7` (1T final) | `31,912,620` | `59,566,080` | `6,571 ms` | `17.2 MiB` | — |

Selection: deterministic single-threaded **`xz -7`** (`109,216,308` B = `104.16 MiB`, `-6,556,052` B / `-6.25 MiB` / `-5.66%` vs BEFORE). It was the fastest single-stream decompressor on `org.tukaani:xz:1.12` (`9,039 ms` on `native`), saves `728 KB` over `-6`, and stays safely at `~52 MiB` peak across 3 parallel workers (whereas `-8`/`-9` double/quadruple memory for only `445-640 KB` further savings on `native`).

### Final bundled SHA-256 digests (`xzLevel: 7`, `3,087` entries)
- `runtime-native.tar.xz`: `36,922,972` B, `126d0bc1e40870fce386c4d1c9e7bec3f89c6edd062474a6ed58c04b83b77b3c`
- `runtime-dotnet.tar.xz`: `26,986,860` B, `532cc519835e29d172c9e50cb47b6779e8776f83e2ecdfca5adb3f6556ee1551`
- `runtime-jellyfin.tar.xz`: `13,393,856` B, `3fe04455fdda631d409cea78826a8e5752eba85fda7586942e99fd7292077603`
- `runtime-web.tar.xz`: `31,912,620` B, `6dfbabe81a796e277846e7315cbc9d314393deeff379775cb26ecce61fd78ffd`

## 5. Phase 6.5D — Before vs After Verification & Comparison

| Metric | Before (`99950c9c`) | After (`feature/runtime-size-optimization`) | Difference | Status |
| --- | ---: | ---: | ---: | --- |
| Debug APK (`arm64-v8a`, clean) | `136,505,039` B (`136.51 MB` / `130.18 MiB`) | `129,949,130` B (`129.95 MB` / `123.93 MiB`) | `-6,555,909` B (`-6.25 MiB`, `-4.80%`) | PASS |
| Release APK (`arm64-v8a`, clean) | `129,519,346` B (`129.52 MB` / `123.52 MiB`) | `122,394,060` B (`122.39 MB` / `116.72 MiB`) | `-7,125,286` B (`-6.79 MiB`, `-5.50%`) | PASS |
| Compressed runtime | `115,772,360` B (`110.41 MiB`) | `109,216,308` B (`104.16 MiB`) | `-6,556,052` B (`-6.25 MiB`, `-5.66%`) | PASS |
| Native libraries (compressed / raw) | `42,382,680` / `157,506,780` B | `36,922,972` / `135,259,141` B | `-5.21 MiB` / `-21.22 MiB` | PASS |
| .NET runtime (compressed / raw) | `27,739,904` / `108,012,918` B | `26,986,860` / `103,849,590` B | `-0.72 MiB` / `-3.97 MiB` | PASS |
| Jellyfin Server (compressed / raw) | `13,683,084` / `50,461,320` B | `13,393,856` / `46,657,858` B | `-0.28 MiB` / `-3.63 MiB` | PASS |
| Jellyfin Web (compressed / raw) | `31,966,692` / `57,737,643` B | `31,912,620` / `57,737,643` B | `-0.05 MiB` / `0 B` | PASS |
| Installed `files/usr` storage | `372,757 KiB` (`364.02 MiB`) | `341,920 KiB` (`333.91 MiB`) | `-30,837 KiB` (`-30.11 MiB`, `-8.27%`) | PASS |
| Peak installation storage | `~600 MiB` clean / `850 MiB` upgrade preflight | Unchanged fail-closed preflight | Lower actual peak by `~30 MiB` | PASS |
| Extraction time (JVM `org.tukaani:xz`) | `9,666 ms` (`native -6`) | `9,039 ms` (`native -7`) | `-627 ms` (`-6.5%`) | PASS |
| Peak extraction heap (`org.tukaani:xz`) | `9.4 MiB`/w (`~28 MiB` 3w) | `17.4 MiB`/w (`~52 MiB` 3w) | `+8.0 MiB`/w (`+24 MiB` 3w) | PASS |
| Fresh offline install (airplane mode) | Not repeated | Not repeated (preserves user DB/media) | — | NOT TESTED |
| Upgrade install + pre-start symlink repair | PASS | PASS (`install -r`, auto-repointed before Start) | Zero regression | PASS |
| 4-endpoint readiness (content checked) | `200/200/200/200` | `Healthy`, `Version 12.4.0`, `[]`, `web 5441 B`, plus Swagger `200` / OpenAPI `1,665,268 B` | Zero regression | PASS |
| Warm startup (fast-path, thermal-aware) | `7.82s`, `8.04s` (`thm=2`, `swapFree=286-305 MiB`) | `8.51s` (`thm=3`, `swapFree=383 MiB`) | Expected thermal variance (`+0.5s` at `thm=3`) | PASS |
| Cold startup (fast-path, thermal-aware) | `7.99s` (`thm=1`, `swapFree=283 MiB`) | `10.29s`, `10.71s`, `12.64s` (`thm=3-4`, `swapFree=1-40 MiB`) | Swap exhaustion (`98-100%` full) drove `port` latency | CONDITIONAL |
| Idle CPU (10s settled) | `0.00%` historical low (`0.10-0.50%`) | `0` ticks / `10s` (`0.00%` of 1 core, `pid=10220`) | Zero regression | PASS |
| Idle PSS / SwapPss (post-transcode) | App `84.5` / JF `157.1-194.3 MiB` | App `82.4 MiB` (`38.2` swap) / JF `242.7 MiB` (`38.2` swap, right after HW burst) | Comparable post-burst footprint | PASS |
| Health latency (5x on-device) | `12-37 ms` | `12.3-37.1 ms` (avg `22.3 ms`, warm `15.2 ms`) | Zero regression | PASS |
| Standalone `h264_mediacodec` 720p30 90f | `1.30x` | `1.79x` | Thermal variance | PASS |
| Standalone `hevc_mediacodec` 720p30 90f | `1.73x` | `2.87x` | Thermal variance | PASS |
| Standalone `libx264` 720p30 90f | `0.867x` | `2.52x` | Thermal variance | PASS |
| API Playback & SkiaSharp | DP/Remux/AOT/HW TS/fMP4/Conc PASS | SkiaSharp `200` (`51,190 B`), DP `206`, Remux TS `200`, AOT `200`, HW TS `0.ts`/`10.ts` `200` (`2.16x`), fMP4 `init`/`0.mp4` `200` (`2.15x`), Conc DP+HW `200` (`2.14x`), all stops `204`, `TRANSCODE_CACHE=0` | Zero regression | PASS |
| HDR / Subtitles / Audio (standalone) | PASS | `HDR_HABLE` (`frame=10`), `HDR_TONEMAPX` (`1`), `SRT_LIBASS_BURN_RC=0`, `AAC 2ch` `16 KiB`, `AC3 6ch` `47 KiB` | Zero regression | PASS |
| Background screen-off hosting (10s) | PASS | `Healthy`, `200/200/200` | Zero regression | PASS |
| 16 KiB APK `.so` alignment | 7/7 `0x4000` | 7/7 `0x4000` | Preserved | PASS |
| Automated unit tests | `44` suites / `351` tests | `44` suites / `351` tests (`0` failures, `0` skipped) | Preserved | PASS |

## 6. Unresolved Issues, Limitations & Deferred Tests

1. **Android LMK under severe swap pressure:** Live testing again reproduced Android LMK (`reason: low_memory`, historical 9 records) when `swapFree` dropped below `~105 MiB` (especially when stacking concurrent transcodes during `thermalStatus=3-4`). Not caused by pruning; remains an open platform-memory pressure item.
2. **10-15% APK reduction target not forced:** Safe runtime pruning + ELF stripping + `xz -7` + Release `shrinkResources` + ARM64 release split achieved `-5.66%` on compressed runtime (`-6.25 MiB`), `-4.80%` on clean Debug APK, `-5.50%` on clean arm64 Release APK (`-12.9%` vs old universal release), and `-8.27%` (`-30.11 MiB`) on installed storage. Reaching 10-15% compressed APK reduction would require dropping CJK web fonts (`20.37 MiB` WOFF2) or locales (`8.59 MB`), which was intentionally NOT done to preserve full multilingual support.
3. **Explicitly NOT TESTED in this phase:** Fresh airplane-mode offline wipe/install, interrupted install/rollback fault injection, real Smart TV client playback & real-client automatic HW-to-SW fallback validation, and 30-60 min endurance.
4. **Rollback:** Checkout `feature/android-modernization` at `99950c9c` and rebuild, or revert the Phase 6.5 commits on `feature/runtime-size-optimization`. No user database, media, or plugin formats changed.
