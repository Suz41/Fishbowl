<p align="center">
  <img src="art/fishbowl_logo.svg" width="112" height="112" alt="Fishbowl Logo" />
</p>

<h1 align="center">Fishbowl</h1>

<p align="center">
  <b>Standalone Jellyfin Server 12.4.0 for Android ARM64</b><br>
  <i>Host your personal media library directly on Android without root, Docker, or a separate computer.</i>
</p>

<p align="center">
  <a href="https://github.com/Suz41/Fishbowl/actions/workflows/build.yml"><img src="https://img.shields.io/github/actions/workflow/status/Suz41/Fishbowl/build.yml?branch=feature%2Fnative-runtime-integration&style=flat-square&logo=githubactions&logoColor=white&label=CI" alt="Build Status" /></a>
  <a href="https://github.com/Suz41/Fishbowl/tree/feature/native-runtime-integration"><img src="https://img.shields.io/badge/Branch-feature%2Fnative--runtime--integration-orange?style=flat-square" alt="Branch" /></a>
  <img src="https://img.shields.io/badge/Version-v1.4.11--beta.1-00A4DC?style=flat-square" alt="Version" />
  <a href="https://jellyfin.org"><img src="https://img.shields.io/badge/Jellyfin-12.4.0-9B59B6?style=flat-square&logo=jellyfin&logoColor=white" alt="Jellyfin" /></a>
  <img src="https://img.shields.io/badge/Platform-Android%20ARM64-3DDC84?style=flat-square&logo=android&logoColor=white" alt="Android ARM64" />
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-GPL--3.0--only-F1C40F?style=flat-square" alt="License" /></a>
</p>

---

## About

Fishbowl turns an ARM64 Android phone or tablet into a local Jellyfin media server. Store media on the device or an attached drive and stream to TVs, browsers, and phones on your local network, even with the screen off.

- **Unprivileged & Local-First:** No root, no Docker, and no Fishbowl-operated cloud service. Remote Access (WAN) is off by default.
- **Standalone Jellyfin Hosting:** Direct Play, Direct Stream, audio/video transcoding, Quick Connect camera/QR scanner, and live playback monitoring.
- **Library & Media Tools:** Multi-path library management, offline browsing cache, background MKV stream-copy repair, and recursive library health checks.
- **Built-In Diagnostics:** Automatic `BENCH` tracker with plain-language `SUMMARY` cards, `RESULTS` comparisons, permanent first-run baselines, and selective ZIP/text exports.
- **Resilient Operations:** Foreground service hosting, selective backups, database recovery, redacted Terminal mode, Quick Settings tile, and Home widget.

**Requirements:** 64-bit ARM (`arm64-v8a`), Android 5.0+ (API 21 min, API 28 target; tested on Android 16), 3 GB+ RAM (4 GB+ recommended), port `8096`.

---

## What's Updated (Changelog)

### Native Runtime Integration & UX (`feature/native-runtime-integration`)
- **Opt-In MediaCodec Hardware Acceleration (`AUTO | HW | SW`):** Experimental `h264_mediacodec` and `hevc_mediacodec` transcoding gated by a live 720p30 self-check (rejecting software fallbacks), automatic RAM/thermal hysteresis shifting in `AUTO`, manual `HW` and `SW` modes, and automatic fail-closed fallback to software on runtime codec errors. `VP9`, `AV1`, HDR, 10-bit, and 4K stay on software.
- **Updated Experimental Native Stack:** Patched Jellyfin `12.4.0`, `Jellyfin-FFmpeg 8.1.3-2`, `.NET/ASP.NET 10.0.16-2`, `OpenSSL 3.5.10`, and `SQLite 3.55.0` (verified at startup). Fixed `/system/lib64` unversioned symlink collisions on Android 16.
- **Splashscreen SHA-256 Caching:** Unchanged library artwork skips full regeneration (`SplashscreenPostScanTask`: `9s` down to `~15 ms`, full scan `12s` down to `0s`).
- **Automatic Storage Cleanup:** Strips unused compile-time static `.a` archives (`-684 MB`, shrinking active runtime to `~381 MB`) in both the integration build script and pre-launch maintenance, plus stale staging/temp/export files.
- **Minimal Bench Summary & Results:** Replaced dense monospace dumps with readable OLED cards, a bottom `SUMMARY | RESULTS` toggle inside `BENCH`, locked `baselines.json` for First vs Latest comparisons, higher retention (`500` events, `1440` min samples, `160` speed tests, `120` movies), and `FFmpeg MediaCodec` vs `FFmpeg SW` comparisons (including encode RSS deltas).
- **Live About Specs & Fixed Notifications:** `About Fishbowl` and `Playback & Codecs` now display actual on-device runtime versions instead of hardcoded strings. Fixed stuck scan and Library Health Check notifications so ongoing progress and `Stop`/`Cancel` actions clear immediately when finished.

### Earlier Updates Since `v1.4.10-beta.2`
- **Standalone Jellyfin Focus:** Removed bundled companion apps (Radarr, Sonarr, Prowlarr, Jackett, Transmission, Bazarr, Seerr, Lidarr) to drastically cut RAM, battery, storage, and failure points on mobile hardware and keep Fishbowl focused strictly on lawful personal media hosting.
- **OLED 3-Tab UI & Quick Connect:** Redesigned `Home`, `Logs`, and `Settings` shell with camera OCR + QR Quick Connect scanning and a docked `Now Playing` card.
- **Memory & Startup Efficiency:** RAM-aware CoreCLR tuning (`DOTNET_GCHighMemPercent`, `DOTNET_GCConserveMemory=5`, capped worker pools), idle artwork trimming, bounded transcode segment pruning (`512 -> 256 MiB`), and dynamic `FallbackFontPath` repair in `encoding.xml`.
- **Background MKV Repair & Terminal Mode:** Stream-copy MKV repair and library health scans inside a foreground service, plus sandboxed `TERM` troubleshooting commands with secret redaction.
- **Security Hardening:** HTTPS + fail-closed SHA-256 verification for remote runtime updates and archive symlink escape blocking.

> **Note:** The bundled offline APK asset (`jellyfin-bootstrap.tar.xz`) still ships the stable software baseline (`.NET 10.0.12`, `FFmpeg 7.1.4-Jellyfin`). The experimental `FFmpeg 8.1.3-2` / `.NET 10.0.16-2` / `SQLite 3.55.0` overlay is built and verified on `feature/native-runtime-integration`.

---

## Benchmarks

Measured on **iQOO Z9x (`SM6450`, Android 16, 3.39 GiB usable RAM)**. Only this device is physically verified so far.

### Live Server & Playback
| Metric | Result | Notes |
| --- | ---: | --- |
| Direct Play (1080p HEVC HDR10, EAC3 5.1, SRT) | **1h 13m** | `0` estimated stalls (`~5s` poll), `1h 11m` screen off |
| Health / Public API latency | **6–22 ms / 4–10 ms** | `5/5 HTTP 200` (`135/135` across long session) |
| Idle combined memory (`.NET 10.0.16` stack) | **321.1 MiB** | `dotnet` `189.6 MiB` + app `131.5 MiB` (down from `475.8 MiB`) |
| HTTP / Core startup | **6.4–7.5 s / 15.7–21.6 s** | `0.32 s` clean shutdown, port `8096` released |
| Library scan (Splashscreen cache) | **12 s → 0 s** | Cold `9 s` splash → cached `13–18 ms` |
| Active runtime storage (after `.a` cleanup) | **381 MB** | Down from `1,065 MB` (`-684 MB` unused static archives) |
| Battery drain / peak temp (Direct Play) | **4.6%/hr / 34–35 °C** | Whole-device unplugged drain |

### `1080p30` 3-Second HW vs SW (`FFmpeg 8.1.3-2`, synthetic `testsrc2`, video only)
| Workload | Hardware (`MediaCodec`) | Software | Savings |
| --- | --- | --- | --- |
| Encode H.264 | `1.39x` (`42 fps`), `1.31s` CPU, **142 MiB** RSS | `libx264 veryfast`: `1.78x`, `6.03s` CPU, `446 MiB` RSS | **4.6x less CPU · -304 MiB RAM (-68%)** |
| Encode HEVC | `1.63x` (`49 fps`), `1.31s` CPU, **133 MiB** RSS | `libx265 veryfast`: `0.65x`, `17.54s` CPU, `601 MiB` RSS | **2.5x faster · 13.4x less CPU · -468 MiB RAM (-78%)** |
| Decode H.264 | `2.26x`, `0.45s` CPU, **92 MiB** RSS | `h264`: `5.58x`, `1.18s` CPU, `110 MiB` RSS | **2.6x less CPU · -18 MiB RAM** |
| Decode HEVC | `2.99x` (`90 fps`), `0.51s` CPU, **80 MiB** RSS | — *(final SW line truncated)* | — |
| Transcode HEVC → 720p H.264 HLS | `1.01x` (`31 fps`), `3.12s` CPU, **115 MiB** RSS | `SW veryfast`: `1.82x`, `5.58s` CPU, `302 MiB` RSS | **1.8x less CPU · -187 MiB RAM (-62%)** |

> Synthetic 3-second video-only tests do not replace sustained real-movie playback with audio transcoding or HDR tone mapping. On 3–4 GB RAM devices, the `62%–78%` lower peak RSS is the primary protection against Android low-memory kills.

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
- **[Microsoft .NET](https://dotnet.microsoft.com):** ARM64 runtime (`10.0.12` bundled / `10.0.16-2` experimental, MIT).
- **[Jellyfin FFmpeg](https://github.com/jellyfin/jellyfin-ffmpeg):** Probing, remuxing, and transcoding (`7.1.4-Jellyfin` bundled / `8.1.3-2` experimental, LGPL-2.1+ / GPL-2.0+).
- **[Termux Packages](https://github.com/termux/termux-packages):** Android Bionic userland libraries (OpenSSL, SQLite, ICU, FreeType, Fontconfig).
- **[SQLite](https://www.sqlite.org):** Embedded database engine (`3.55.0` experimental, Public Domain).
- **[OpenSSL](https://www.openssl.org):** TLS/crypto stack (`3.5.10` experimental, Apache-2.0).
- **[AndroidX](https://developer.android.com/jetpack/androidx) & [Material Components](https://github.com/material-components/material-components-android):** Core UI and CameraX `1.4.2` (Apache-2.0).
- **[Google ML Kit](https://developers.google.com/ml-kit):** On-device OCR (`16.0.1`) and Barcode Scanning (`17.3.0`).
- **[Kotlin](https://kotlinlang.org)** (`2.1.20`, Apache-2.0), **[Apache Commons Compress](https://commons.apache.org/proper/commons-compress/)** (`1.28.0`, Apache-2.0), and **[XZ for Java](https://tukaani.org/xz/java.html)** (`1.12`, 0BSD / Public Domain).

Original Fishbowl code is licensed under **`GPL-3.0-only`** ([LICENSE](LICENSE)). Copyright (C) 2026 **Sujal Achari** ([@Suz41](https://github.com/Suz41)) and Fishbowl contributors ([COPYRIGHT.md](COPYRIGHT.md)). Third-party notices are maintained in [THIRD_PARTY_LICENSES.md](THIRD_PARTY_LICENSES.md). Fishbowl is an independent community project and is not affiliated with Jellyfin, Microsoft, Termux, or Google LLC.
