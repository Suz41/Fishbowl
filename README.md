<p align="center">
  <img src="art/fishbowl_logo.svg" width="112" height="112" alt="Fishbowl Logo" />
</p>

<h1 align="center">Fishbowl</h1>

<p align="center">
  <b>Standalone Jellyfin Server 12.4.0 for Android ARM64</b><br>
  <i>Fully offline, unprivileged personal media server for Android without root, Docker, or a separate computer.</i>
</p>

<p align="center">
  <a href="https://github.com/Suz41/Fishbowl/actions/workflows/build.yml"><img src="https://img.shields.io/github/actions/workflow/status/Suz41/Fishbowl/build.yml?branch=feature%2Fadaptive-reliability-phase8&style=flat-square&logo=githubactions&logoColor=white&label=CI" alt="Build Status" /></a>
  <a href="https://github.com/Suz41/Fishbowl/tree/feature/adaptive-reliability-phase8"><img src="https://img.shields.io/badge/Branch-feature%2Fadaptive--reliability--phase8-orange?style=flat-square" alt="Branch" /></a>
  <img src="https://img.shields.io/badge/Version-v1.5.0--beta.1-00A4DC?style=flat-square" alt="Version" />
  <a href="https://jellyfin.org"><img src="https://img.shields.io/badge/Jellyfin-12.4.0-9B59B6?style=flat-square&logo=jellyfin&logoColor=white" alt="Jellyfin" /></a>
  <img src="https://img.shields.io/badge/Target%20SDK-35%20(Android%2015)-3DDC84?style=flat-square&logo=android&logoColor=white" alt="Target SDK 35" />
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-GPL--3.0--only-F1C40F?style=flat-square" alt="License" /></a>
</p>

---

## About

Fishbowl turns an ARM64 Android phone or tablet into a self-contained local Jellyfin media server. Store personal media on internal storage or an attached drive and stream to TVs, browsers, and mobile clients on your local network, even with the screen off.

- **Fully Offline & Unprivileged:** No root, no Docker, no mandatory internet download on first setup, and no Fishbowl-operated cloud service. Remote Access (WAN) is disabled by default.
- **Modern Android Architecture (`targetSdk 35`):** APK-packaged 16 KiB-aligned native executables (`libdotnethost.so`, `libffmpeg.so`, `libffprobe.so`) with atomic symlink sync, `specialUse` foreground service, and transactional staged installation with rollback.
- **Adaptive Hardware Acceleration (`AUTO | HW | SW`):** Patched `FFmpeg 8.1.3-2` MediaCodec integration with `-ndk_codec 1 -ndk_async 1`, live 720p30 self-check, `DeviceCapabilityModel` alias deduplication, fingerprinted capability caching, hybrid single-stage fallback, and resource-aware 4-tier RAM/swap/thermal management.
- **Library, Playback & Diagnostics:** Multi-path library management, offline Home snapshot with TV seasons/episodes, Quick Connect camera OCR/QR scanner, background MKV stream-copy repair, live `NOW PLAYING` card and unified notification `1001`, redacted Terminal mode, selective backups, and `BENCH` diagnostics.

**Requirements:** 64-bit ARM (`arm64-v8a`), Android 5.0+ declared min SDK (`minAndroidApi 21`; runtime requires Android 7.0+ / API 24+, target API 35, tested on Android 16 / API 36), 3 GB+ RAM (4 GB+ recommended for hosting; 6 GB+ recommended for heavy concurrent transcoding), port `8096`.

---

## Bundled Offline Runtime

The APK bundles a self-contained `split-components` `xz -7` runtime (`109,002,352` bytes compressed, `343,412,072` bytes uncompressed, `3,087` entries; zero internet required to install):

| Component | Version |
| --- | --- |
| Jellyfin Server & Web | `12.4.0` (EF Core compiled model, plugin discovery cache, splashscreen SHA-256 cache, MediaCodec async backend) |
| .NET / ASP.NET Core | `10.0.16-2` (`linux-bionic-arm64`, CI-built portable `System.Net.NetworkInformation.dll` with `0` Termux `resolv.conf` references) |
| Jellyfin-FFmpeg | `8.1.3-2` (`Jellyfin-Fishbowl-8.1.3-2`, MediaCodec HLS patches) |
| SQLite | `3.55.0` (`libe_sqlite3.so`) |
| OpenSSL | `3.5.10` (`libssl.so.3`, `libcrypto.so.3`) |

See [docs/runtime-compatibility-manifest.json](docs/runtime-compatibility-manifest.json) and [app/src/main/assets/runtime-bundle-manifest.json](app/src/main/assets/runtime-bundle-manifest.json) for full SHA-256 checksums.

---

## What's Updated

Full history is maintained in [CHANGELOG.md](CHANGELOG.md), Phase 8 details in [docs/adaptive-reliability.md](docs/adaptive-reliability.md), Phase 8.1-8.3 stabilization details in [docs/stabilization-report.md](docs/stabilization-report.md), and the Phase 7 RC report in [docs/production-readiness.md](docs/production-readiness.md).

- **Phase 8.5 & v1.5.0-beta.1 Preparation (`feature/adaptive-reliability-phase8`):** Removed global blue header progress bar and replaced boxy startup card with minimal unboxed inline strip (`1/4`–`4/4`, `2dp` white bar); replaced stacked multi-client Now Playing cards with a single card and selector chip strip; simplified `BENCH` Summary (2x3 grid, combined `RAM + swap`, deduplicated `Recent Plays`, `DETAILS` tab preserving lifetime counters and full technical specs); turned granted permissions green; upgraded `Accounts & Passwords` (avatar cards, masked password with `SHOW`/`HIDE`); unified `About Fishbowl` `RUNTIME & SPECS` card; fixed `libx264` HW/SW classification, `completed_exit_0` status, battery counter caveat, and `DiagnosticHistory.trimMemoryCaches()` on `TRIM_MEMORY_UI_HIDDEN`. Prepared version `1.5.0-beta.1` (`101500`); see [docs/release-notes-v1.5.0-beta.1.md](docs/release-notes-v1.5.0-beta.1.md).

- **API 21-25 Compat, Portable `.NET 10.0.16` & OpenSSL Audit (`cdd8bd29`..`57864579`):** Eliminated all `84` `NewApi` and `1` `MissingSuperCall` lint findings via `AndroidCompat.java` (`0` app lint errors); fixed `Health Checks` rounding (`99.9%`); reproducibly rebuilt and overlaid portable `System.Net.NetworkInformation.dll` (`83,456` B, `0` Termux `resolv.conf` references, `-213,956` B `runtime-dotnet.tar.xz`); audited and preserved OpenSSL `libssl/libcrypto` `.so.3`/`.so.4`; removed/deferred Custom IP/URL & QR UI (`e18ffe15`). Verified on SM6450 (`REINSTALL RUNTIME` `12,009 ms`, `4/4` `200`, `13.0 ms` `/health`, `52` suites / `401` tests, R8 Release APK `122,216,864` B, CI green).

- **Phase 8.1-8.3 (`a5f122b9`, `1735a305`):** Integrated live `TranscodeAdmissionController`, cached PSI probing, and adaptive live throttling in `JellyfinServerService`; added `FILTER_INIT_FAILURE`/`TONEMAP_FAILURE`/`CORRUPT_MEDIA` taxonomy and codec-list restoration; replaced hardcoded public DNS in `resolv.conf` with atomic `LinkProperties` DNS and exported `FISHBOWL_LOCAL_ADDRESSES`/`FISHBOWL_DNS_SERVERS`; excluded extraction time from replacement startup metrics; added disk-aware `pruneSegmentsForStorage()`; split `serverLmk` vs `cachedEvictions` with `ApplicationExitInfo.REASON_*` constants and synchronized monotonic lifetime counters; updated `THIRD_PARTY_LICENSES.md` and added `scripts/audit-termux-paths.py` (`51` suites / `400` tests, R8 Release APK `122,429,408` B).

- **Phase 8 (`feature/adaptive-reliability-phase8`):** Fixed P0 `.NET` smoke-check exit-1 banner (`Jellyfin.Server 12.4.0.0`) with full env parity, rollback safety, and live reinstall proof (`3,087` entries); canonical manifest-aware `RuntimeUpdater` identity checks; app-private `auto_backups/`, Keystore AES-256-GCM `api_token` encryption, HTTPS-only domain configs, atomic `network.xml`, and unlocked `monitorExit` I/O; optional PSI pressure parsing, `TranscodeAdmissionController`, wired `SW_DECODE_HW_ENCODE` live fallback path, and redacted diagnostics truncation.

- **Phase 7 (`feature/production-readiness-phase7`, checkpoint `baf38449`):** Security hardening (`Archives.kt` symlink/mode checks, updater fail-closed HTTPS/cert checks, loopback-only WebView bridge, PIN privacy, zip-bomb caps), cross-day FFmpeg stop correlation, unlocked fallback dispatch, cooldown HW restoration, release logcat guard, playing card 15s anchor rollover (fixing 60s snapback across Home/notification/Device Detail), and runtime install overlay loop fixes across offline and online paths.
- **Phase 6.6 (`feature/adaptive-performance`):** Universal ARM64 `DeviceCapabilityModel`, 4-tier RAM/swap/thermal `HostResourcePolicy`, `HybridTranscodePolicy` single-stage fallback, live throttling API controls, `START_STICKY` FGS self-demote fix, `CrashLoopGuard` `.commit()`, and diagnostic accuracy fixes.
- **Phase 6.5 (`feature/runtime-size-optimization`):** Byte-level pruning, symbol stripping, `xz -7`, `arm64-v8a` release split, and `shrinkResources true` cutting Release APK to `~122.4 MB` (`122,408,637` B on `baf38449`).
- **Phase 6 & 6.1 (`feature/android-modernization`):** `targetSdkVersion 35`, 16 KiB-aligned native executables, and offline-capable TV seasons/episodes details.

---

## Benchmarks (SM6450, Android 16 / API 36)

Measured on **iQOO Z9x (`I2219`, Snapdragon 6 Gen 1 / `SM6450`, 3.39 GiB usable RAM)**. Non-Qualcomm ARM64 devices are not yet physically verified.

| Metric | Result | Notes |
| --- | ---: | --- |
| Clean R8 Release APK (`arm64-v8a`) | **122,216,864 B** | `7/7` native `.so` libraries `16 KiB` aligned (`57864579`, `46CBAD9E...`) |
| Unit tests / CI | **52 suites / 401 tests** | `0` failures, `0` app lint errors (`0` `NewApi`); `57864579` Linter & Build CI green |
| Warm startup / Clean stop | **7.41 s / 1.59 s** | R8 Release APK wall time (`6.97s` warm med in P6.6; `12.0s` full reinstall+extract on `57864579`) |
| Cold startup (`fastPath=false`) | **8.51–10.90 s** | `19.28 s` under `836 KiB` swap / thermal status 4 |
| `/health` latency (5x avg) | **13.0 ms** | `10.2–18.4 ms` post-reinstall on `57864579` R8 Release (`16.9 ms` in P7) |
| Idle memory (R8 Release app) | **27.7 MiB PSS** | `+20.9 MiB` SwapPss (`e18ffe15` settled idle; `52.4 + 8.3 MiB` in P7) |
| API Direct Play (`1x` / `3x`) | **206 (`280.5 ms` / `46–52 ms`)** | Simultaneous HTTP byte ranges |
| API H.264 HW MPEG-TS / fMP4 | **2.53–2.78x / 2.90x** | `1920x872`, `-ndk_codec 1 -ndk_async 1` |
| API Concurrent DP + HW TS | **2.79x** | Zero slowdown vs single `2.78x` stream |
| API Audio-only DirectStream | **7.88x** | Video copy + `AC3 256k` |
| API HEVC HW MPEG-TS | **2.45x** | `h264_mediacodec` -> `hevc_mediacodec` |
| API SW decode + HW encode | **3.77x** | Zero FFmpeg errors, `711 MiB` avail (Phase 8 candidate) |
| API HW decode + SW encode / Full SW | **2.13x / 2.81x** | `libx264 veryfast` |

**Known Limits (3.4 GiB RAM):** Dual simultaneous 1080p HW transcodes and 1080p `DOVIWithHDR10 -> libx264 + tonemapx` (`0.447x`) triggered Android `lmkd` kills at `oom_score_adj=200` on SM6450 before automatically recovering in `9–11s` via `START_STICKY`. Heavy foreground social apps filling zram (`98–99.9%`) can also cause Android to kill foreground services on 3–4 GiB phones. Multi-hour endurance runs (30–60 min HW, 2h mixed, 8–72h idle) and production keystore release signing remain pending.

---

## Anti-Piracy & Legal Disclaimer

> [!WARNING]
> Fishbowl is a personal media-server hosting utility designed exclusively for **lawful home-network use** with self-owned, personal, Creative Commons, or public-domain media. It does not host, index, provide, distribute, or endorse pirated content, torrents, or unauthorized access to copyrighted material. Users are solely responsible for complying with applicable copyright and intellectual property laws in their jurisdiction.

## AI-Assisted Development Disclosure

> [!IMPORTANT]
> Parts of Fishbowl's source code, bug fixes, tests, refactoring, and documentation are developed with the assistance of AI tools (including **Google DeepMind Antigravity** and **Gemini CLI**). Changes are reviewed by the maintainer, covered by automated unit tests, and verified on physical ARM64 Android hardware.

## Privacy & Security

Fishbowl runs locally with no Fishbowl-operated cloud service. The optional Quick Connect camera scanner uses Google ML Kit on-device models (see [THIRD_PARTY_LICENSES.md](THIRD_PARTY_LICENSES.md)). Do not expose port `8096` directly to the public internet without proper network protection. Report vulnerabilities privately via [SECURITY.md](SECURITY.md).

---

## Credits & Licenses

- **[Jellyfin Project](https://jellyfin.org):** Media streaming server core (`12.4.0`, GPL-2.0).
- **[Microsoft .NET](https://dotnet.microsoft.com):** ARM64 runtime (`10.0.16-2`, MIT).
- **[Jellyfin FFmpeg](https://github.com/jellyfin/jellyfin-ffmpeg):** Probing, remuxing, and transcoding (`8.1.3-2`, GPL-3.0+ with `--enable-gpl --enable-version3`).
- **[Termux Packages](https://github.com/termux/termux-packages):** Android Bionic userland libraries (OpenSSL, SQLite, ICU, FreeType, Fontconfig).
- **[SQLite](https://www.sqlite.org):** Embedded database engine (`3.55.0`, Public Domain).
- **[OpenSSL](https://www.openssl.org):** TLS/crypto stack (`3.5.10`, Apache-2.0).
- **[AndroidX](https://developer.android.com/jetpack/androidx) & [Material Components](https://github.com/material-components/material-components-android):** Core UI and CameraX `1.4.2` (Apache-2.0).
- **[Google ML Kit](https://developers.google.com/ml-kit):** On-device OCR (`16.0.1`) and Barcode Scanning (`17.3.0`).
- **[Kotlin](https://kotlinlang.org)** (`2.1.20`, Apache-2.0), **[Apache Commons Compress](https://commons.apache.org/proper/commons-compress/)** (`1.28.0`, Apache-2.0), and **[XZ for Java](https://tukaani.org/xz/java.html)** (`1.12`, 0BSD / Public Domain).

Original Fishbowl code is licensed under **`GPL-3.0-only`** ([LICENSE](LICENSE)). Copyright (C) 2026 **Sujal Achari** ([@Suz41](https://github.com/Suz41)) and Fishbowl contributors ([COPYRIGHT.md](COPYRIGHT.md)). Third-party notices are maintained in [THIRD_PARTY_LICENSES.md](THIRD_PARTY_LICENSES.md). Fishbowl is an independent community project and is not affiliated with Jellyfin, Microsoft, Termux, or Google LLC.
