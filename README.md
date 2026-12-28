<p align="center">
  <img src="art/fishbowl_logo.svg" width="108" height="108" alt="Fishbowl Logo" />
</p>

<h1 align="center">Fishbowl</h1>

<p align="center">
  <b>Standalone Jellyfin Server 12.4.0 for Android ARM64</b><br />
  <i>Run your own offline local media server directly on an Android phone or tablet. No root, no Docker, no PC required.</i>
</p>

<p align="center">
  <a href="https://github.com/Suz41/Fishbowl/actions/workflows/build.yml"><img src="https://img.shields.io/github/actions/workflow/status/Suz41/Fishbowl/build.yml?branch=main&style=flat-square&logo=githubactions&logoColor=white&label=CI" alt="Build Status" /></a>
  <a href="https://github.com/Suz41/Fishbowl/releases/tag/v1.5.0-beta.1"><img src="https://img.shields.io/badge/Pre--Release-v1.5.0--beta.1-00A4DC?style=flat-square" alt="v1.5.0-beta.1 Pre-Release" /></a>
  <a href="https://jellyfin.org"><img src="https://img.shields.io/badge/Jellyfin-12.4.0-9B59B6?style=flat-square&logo=jellyfin&logoColor=white" alt="Jellyfin" /></a>
  <img src="https://img.shields.io/badge/Android-Target%20SDK%2035-3DDC84?style=flat-square&logo=android&logoColor=white" alt="Target SDK 35" />
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-GPL--3.0--only-F1C40F?style=flat-square" alt="License" /></a>
</p>

<p align="center">
  <a href="#download">Download</a> ·
  <a href="#screenshots">Screenshots</a> ·
  <a href="#features">Features</a> ·
  <a href="#upgrading-from-older-versions">Upgrade Guide</a> ·
  <a href="#bundled-runtime">Bundled Runtime</a> ·
  <a href="#benchmarks">Benchmarks</a> ·
  <a href="#known-limitations">Known Limitations</a> ·
  <a href="#licenses-and-credits">Licenses</a>
</p>

---

## Overview

Fishbowl turns an ARM64 Android phone or tablet into a self-contained local Jellyfin media server. Store your personal movies, shows, and music on internal storage or an attached drive and stream to smart TVs, browsers, and mobile clients on your Wi-Fi or local network, even with the screen off.

- **Works fully offline:** Everything needed to install and run Jellyfin is bundled inside the APK. No first-run download is required.
- **Standalone and focused:** Dedicated strictly to running Jellyfin Server on Android. No companion automation apps, Docker, root access, or Termux installation needed.
- **Private by default:** Remote Access (WAN) is off by default, there is no Fishbowl cloud service, and no analytics or telemetry SDKs are included.

### System Requirements

- **CPU:** 64-bit ARM (`arm64-v8a` only)
- **Android version:** Runtime requires Android 7.0+ (API 24+); built against target API 35 (declared `minSdkVersion 21`); tested on Android 16 (API 36)
- **RAM:** 3 GB minimum, 4 GB+ recommended for steady hosting, 6 GB+ recommended for heavy concurrent transcoding
- **Network port:** `8096` on local network / loopback

---

## Download

**Latest Pre-Release:** **[Fishbowl v1.5.0-beta.1](https://github.com/Suz41/Fishbowl/releases/tag/v1.5.0-beta.1)** (`versionCode 101500`)

| Detail | Value |
| :--- | :--- |
| APK file | `Fishbowl-v1.5.0-beta.1-release-arm64-v8a.apk` |
| File size | `122,233,365` bytes (`116.57 MiB` — 45% smaller than `v1.4.10-beta.2`) |
| APK SHA-256 | `6861ae06d37bff0c5bbb32a7be01b4cd337f08ac2763ccc6cbddf9952f5c73b6` |
| Signing certificate | `CN=Fishbowl, OU=Release, O=Suz41` (4096-bit RSA, `SHA256withRSA`, `v1`/`v2`/`v3`) |
| Cert SHA-256 | `a5fafa824fb53276b71644129a6cdd76b56345b45493a0ad25d8327735ff350b` |
| Cert SHA-1 | `5c2e8fc7ef01ed1521c29e7689a55cfaf449bd9b` |

Verify your download before installing:

```bash
sha256sum -c release-checksums.sha256
```

---

## Upgrading from Older Versions

> [!IMPORTANT]
> Releases up to `v1.4.10-beta.2` were signed with a shared public development key (`testkey_untrusted.jks`, universal ABIs, target API 28). Starting with `v1.5.0-beta.1`, Fishbowl uses a private production signing key (`arm64-v8a` only, target API 35). Updating in place over `<= v1.4.10-beta.2` fails with `INSTALL_FAILED_UPDATE_INCOMPATIBLE`, so a one-time reinstall is required.

1. **Back up first:** In your existing Fishbowl app, open **Settings -> Backup & Restore** and export a manual backup ZIP to `/storage/emulated/0/FishbowlMedia/Backups`, `Downloads/FishBowl_Backups`, or a folder you choose via the file picker (do not rely on app-private auto-backups).
2. **Uninstall the old version:** Your media files and external backup ZIPs stay untouched.
3. **Verify and install:** Confirm the downloaded APK SHA-256 and certificate fingerprint above, then install `Fishbowl-v1.5.0-beta.1-release-arm64-v8a.apk`.
4. **Restore and sign in:** Open Fishbowl, let the bundled runtime extract, tap **RESTORE BACKUP** when detected (or select the ZIP from **Settings -> Backup & Restore**), wait for the server to come up, and sign into Jellyfin once if prompted. Your users, hashed passwords, libraries, plugins, settings, and watch history restore intact.

Full signing audit and rotation details: [docs/apk-signing-security-audit.md](docs/apk-signing-security-audit.md).

---

## Screenshots

Captured on **iQOO Z9x (`SM6450`, Android 16)** running **Fishbowl `v1.5.0-beta.1`**:

| Home | Setup & Backup Restore | BENCH Summary | BENCH Details |
| :---: | :---: | :---: | :---: |
| <img src="art/screenshots/home-running.png" width="200" alt="Home Running" /> | <img src="art/screenshots/setup-backup-found.png" width="200" alt="Setup Backup Restore" /> | <img src="art/screenshots/bench-summary.png" width="200" alt="BENCH Summary" /> | <img src="art/screenshots/bench-details.png" width="200" alt="BENCH Details" /> |

| Permissions | Accounts & Passwords | About & Runtime Specs |
| :---: | :---: | :---: |
| <img src="art/screenshots/settings-permissions.png" width="200" alt="Permissions" /> | <img src="art/screenshots/settings-accounts.png" width="200" alt="Accounts and Passwords" /> | <img src="art/screenshots/settings-about.png" width="200" alt="About and Runtime Specs" /> |

---

## Features

### Server & Runtime
- **Bundled offline server:** Complete Jellyfin `12.4.0` + .NET `10.0.16-2` + FFmpeg `8.1.3-2` + SQLite `3.55.0` + OpenSSL `3.5.10` packaged inside the APK as split compressed archives with SHA-256 verification.
- **Fast startup:** Precompiled EF Core model, plugin discovery caching, splashscreen artwork caching, lazy dependency loading, database migration fast path, and deferred background tasks.
- **Strict readiness checks:** Reports ready only when `/health`, `/System/Info/Public`, `/Users/Public`, and `/web/index.html` all return HTTP `200`.
- **Safe runtime installation and rollback:** Adaptive parallel extraction, storage preflight checks, persistent installation journal, `.NET` and `FFmpeg` smoke verification, and automatic rollback if a replacement fails.
- **Background hosting:** Foreground service (`specialUse`), playback-scoped Wi-Fi lock, network change handling without unnecessary restarts, bounded crash-loop protection, automatic recovery after Android kills, and orphan FFmpeg cleanup.

### Playback & Transcoding
- **Direct Play first:** Preserves original video, audio, and HDR whenever the client supports it.
- **Hardware acceleration (`AUTO | HW | SW`):** Custom patched `FFmpeg 8.1.3-2` with Android MediaCodec asynchronous decoding and encoding (`-ndk_codec 1 -ndk_async 1`) for both MPEG-TS and fragmented MP4 HLS.
- **Smart fallback:** Detects hardware errors, filter failures, tone-mapping failures, and corrupt media separately; switches smoothly from hardware to software (including software decode + hardware encode) without restarting the entire server, and restores hardware after a cooldown.
- **Adaptive resource control:** 4-tier RAM, swap, and thermal policy with hysteresis, transcode admission limits, live throttling adjustment, and disk-aware transcode segment cleanup.
- **Universal ARM64 capability detection:** Inspects MediaCodec decoders, encoders, aliases, profiles, resolutions, and HDR support at runtime instead of hardcoding a single phone model.

### Library, Tools & Controls
- **Minimal OLED interface:** Clean pitch-black layout with Home, Logs/Terminal/BENCH, and Settings tabs, plus a compact single-line startup progress bar (no blue global header bar).
- **Multi-client Now Playing card:** Shows one selected active stream with compact horizontal client selector chips when multiple devices play simultaneously, keeping live elapsed and remaining timestamps accurate across seeks, pauses, and restarts.
- **Offline Home library view:** Cached posters and details for movies and TV shows (including seasons, episodes, and file sizes) even when the server is stopped.
- **Movie and TV importer:** Pick files manually, scan Downloads, or auto-detect new media with safe verified moves and filename cleanup.
- **External drives and storage tools:** Internal storage, USB OTG drives, and SAF path helpers with storage breakdowns and one-tap cache clearing.
- **MKV repair tool:** Background stream-copy repair utility for broken MKV containers.
- **Quick Connect scanner:** CameraX + on-device ML Kit QR/OCR scanner to pair smart TVs and clients quickly.
- **Selective backups and restore:** Export and restore preferences, Jellyfin config, library folders, SQLite databases (WAL-checkpointed and integrity-checked), plugins, and optional artwork to internal folders, removable drives, or SAF destinations.
- **Account management:** Create/reset accounts, view admin status, and set passwords with masked show/hide input.
- **Home screen widget and Quick Settings tile:** Start, stop, restart, or check server status directly from your launcher or notification shade.
- **Built-in diagnostics:** Live Logs, redacted Terminal mode, and a simplified `BENCH` Summary (2x3 stat grid with combined RAM + swap and deduplicated recent plays) plus a full `DETAILS` tab and ZIP bug-report export.

### Security & Privacy
- Private production signing key (`4096`-bit RSA, `SHA256withRSA`, schemes `v1`/`v2`/`v3`) with public testkey rejection enforced in Gradle and GitHub Actions.
- Android Keystore AES-256-GCM encryption for cached API tokens and saved Fishbowl credentials.
- Automatic backups restricted to app-private owner-only storage (`files/auto_backups/`), with API token preferences excluded from external backup ZIPs.
- HTTPS-only enforcement for remote API domains, loopback-only WebView JS bridge, zip-slip and zip-bomb limits on backup extraction, strict update checksum and certificate checks, and atomic config file writes.

---

## Bundled Runtime

The APK bundles a `split-components` `xz -7` offline runtime (`109,002,352` bytes compressed, `343,412,072` bytes uncompressed, `3,087` entries):

| Component | Version | Notes |
| :--- | :--- | :--- |
| Jellyfin Server & Web | `12.4.0` | Compiled EF Core model, cached plugin discovery, MediaCodec backend |
| .NET / ASP.NET Core | `10.0.16-2` | `linux-bionic-arm64` with CI-built portable `System.Net.NetworkInformation.dll` (zero Termux `resolv.conf` references) |
| Jellyfin-FFmpeg | `8.1.3-2` | `Jellyfin-Fishbowl-8.1.3-2` with MediaCodec HLS patches (`--enable-gpl --enable-version3 --enable-jni --enable-mediacodec --enable-opencl`) |
| SQLite | `3.55.0` | `libe_sqlite3.so` |
| OpenSSL | `3.5.10` | `libssl.so.3`/`libcrypto.so.3` (plus `.so.4` compatibility SONAMEs) |

Archive breakdown:

| Archive | Compressed | Uncompressed | Entries |
| :--- | ---: | ---: | ---: |
| `runtime-native.tar.xz` | `36.92 MB` | `135.26 MB` | `598` |
| `runtime-web.tar.xz` | `31.91 MB` | `57.74 MB` | `2,363` |
| `runtime-dotnet.tar.xz` | `26.77 MB` | `103.76 MB` | `126` |
| `runtime-jellyfin.tar.xz` | `13.39 MB` | `46.66 MB` | `126` |

Checksums live in [app/src/main/assets/runtime-bundle-manifest.json](app/src/main/assets/runtime-bundle-manifest.json) and [docs/runtime-compatibility-manifest.json](docs/runtime-compatibility-manifest.json).

---

## Highlights in `v1.5.0-beta.1`

- Switched releases to a private `4096`-bit RSA production signing key and hardened release workflows to block public testkeys and pin the official certificate fingerprint.
- Cut Release APK size from `~212.6 MB` (`v1.4.10-beta.2` universal) to `116.57 MiB` (`arm64-v8a` split, symbol stripping, resource shrinking, `xz -7`, runtime pruning).
- Upgraded to Android `targetSdk 35` with `16 KiB`-aligned APK-packaged executables (`libdotnethost.so`, `libffmpeg.so`, `libffprobe.so`) and removed all `84` `NewApi` and `1` `MissingSuperCall` lint findings.
- Replaced the hardcoded Termux `resolv.conf` lookup inside .NET with a reproducibly rebuilt portable `System.Net.NetworkInformation.dll` and live Android DNS detection.
- Fixed the `.NET` smoke-check exit-code-1 failure during runtime reinstall, improved rollback safety, and eliminated setup/update overlay loops.
- Fixed the 60-second timestamp snapback on Now Playing cards, notifications, and device details.
- Simplified the UI: removed the global blue header bar, added a minimal single-line startup progress bar, consolidated multi-client Now Playing into one card with selector chips, simplified `BENCH` Summary (combined RAM + swap, deduplicated recent plays), colored granted permissions green, upgraded Accounts & Passwords cards, and unified About Fishbowl specs.
- Improved playback reliability and accuracy: wired live transcode admission, PSI memory probing, adaptive live throttling, software-decode + hardware-encode fallback, cooldown HW recovery, accurate `SW` classification for `libx264`/`libx265`, correlated FFmpeg exit tracking, and cache trimming when backgrounded.
- Hardened backups, Keystore encryption, atomic config writes, update verification, and WebView bridge security.
- Fixed offline TV series details (seasons, episodes, and file sizes without starting the server).

Full change history is in [CHANGELOG.md](CHANGELOG.md) and [docs/release-notes-v1.5.0-beta.1.md](docs/release-notes-v1.5.0-beta.1.md).

---

## Benchmarks

Measured on **iQOO Z9x (`I2219`, Qualcomm Snapdragon 6 Gen 1 / `SM6450`, Android 16 / API 36, `3.39 GiB` usable RAM)**. Non-Qualcomm ARM64 devices are not yet physically verified.

| Metric | Result | Notes |
| :--- | ---: | :--- |
| Published Release APK (`arm64-v8a`) | `122,233,365 B` | `16 KiB` aligned (`7/7` native `.so`), `v1`/`v2`/`v3` signed |
| Automated tests and lint | `52 suites / 402 tests` | `0` failures, `0` app lint errors |
| Clean-break restore + first start | `18 s` | Offline runtime extract + backup restore to 4/4 `HTTP 200` |
| Warm server restart | `9.11 s` | `7.41 s` best prior R8 measurement (`1.59 s` clean stop) |
| Cold server start | `8.51–10.90 s` | `19.28 s` under low swap / high thermal load |
| `/health` response latency | `5–28 ms` | `13.0–16.9 ms` average across runs |
| Idle memory (app) | `27.7 MiB PSS` | `+20.9 MiB` SwapPss (settled idle) |
| Direct Play (`1x` / `3x`) | `206 OK` | Simultaneous HTTP byte ranges |
| H.264 HW transcode (MPEG-TS / fMP4) | `2.53–2.78x / 2.90x` | `1920x872`, MediaCodec async |
| Concurrent Direct Play + HW transcode | `2.79x` | No slowdown vs single HW stream |
| Audio-only Direct Stream | `7.88x` | Video copy + AAC/AC3 audio transcode |
| HEVC HW transcode (MPEG-TS) | `2.45x` | `h264_mediacodec` to `hevc_mediacodec` |
| Hybrid SW decode + HW encode | `3.77x` | MediaCodec async encode |
| Hybrid HW decode + SW encode / Full SW | `2.13x / 2.81x` | `libx264 veryfast` |

---

## Known Limitations

- **Single tested SoC so far:** Physically tested on Qualcomm `SM6450` (Android 16 / API 36). MediaTek, Exynos, Tensor, Unisoc, Kirin, Android 7–15 physical devices, and real `16 KiB` kernel hardware have not yet been tested.
- **Memory limits on 3–4 GB phones:** Dual concurrent 1080p hardware transcodes, 1080p Dolby Vision/HDR10 software tone mapping (`0.447x`), or heavy foreground apps filling zram can trigger Android low-memory kills (the foreground service auto-recovers in `9–11 s`, though LMK kills cannot be completely eliminated on low-RAM phones).
- **Pending long-term testing:** Multi-hour continuous endurance runs (30–60 min HW, 2h mixed, 8–72h idle), fresh airplane-mode wipe testing on primary hardware, live Wi-Fi-to-cellular handoff, and repeating a 3-client concurrent transcode run on `v1.5.0-beta.1` are still pending.
- **Third-party plugin log noise:** `Jellyfin.Plugin.PlaybackReporting` can log an `ArgumentOutOfRangeException` on playback stop when `User` is null; Fishbowl does not modify third-party plugins.
- **Deferred features:** Custom IP/URL/QR connection settings were removed and deferred. Jellyfin's `/System/Info/Public` `LocalAddress` stays `127.0.0.1` under unmodified Jellyfin `NetworkManager`. Kotlin `2.4.21` / Robolectric `4.18.1` bumps are deferred past this beta.

---

## Building From Source

Requires JDK 17, Android SDK (API 36, Build Tools 36.0.0), and NDK `29.0.14206865`:

```bash
git clone https://github.com/Suz41/Fishbowl.git
cd Fishbowl
./gradlew testDebugUnitTest :app:lintDebug assembleDebug
```

Debug builds and CI compile-validation builds use `app/testkey_untrusted.jks`. Official release APKs are built exclusively by `.github/workflows/release.yml` using private signing secrets and must pass certificate verification before publication.

---

## Anti-Piracy & Legal Notice

> [!WARNING]
> Fishbowl is a personal media-server utility intended exclusively for **lawful home-network use** with self-owned, personal, Creative Commons, or public-domain media. It does not host, index, provide, distribute, or endorse pirated content or unauthorized access to copyrighted material.

## AI-Assisted Development Disclosure

> [!IMPORTANT]
> Parts of Fishbowl's code, bug fixes, tests, refactoring, and documentation were developed with AI assistance (including **Google DeepMind Antigravity** and **Gemini CLI**). Changes are reviewed by the maintainer, covered by automated tests, and tested on physical ARM64 Android hardware.

## Privacy & Security

Fishbowl runs locally with no Fishbowl-operated cloud service. The optional Quick Connect scanner uses Google ML Kit on-device models (see [THIRD_PARTY_LICENSES.md](THIRD_PARTY_LICENSES.md)). Do not expose port `8096` directly to the public internet without proper network protection. Report vulnerabilities privately via [SECURITY.md](SECURITY.md).

---

## Licenses and Credits

- **[Jellyfin](https://jellyfin.org):** Server and Web core (`12.4.0`, GPL-2.0)
- **[Microsoft .NET](https://dotnet.microsoft.com):** ARM64 runtime (`10.0.16-2`, MIT)
- **[Jellyfin FFmpeg](https://github.com/jellyfin/jellyfin-ffmpeg):** Probing, remuxing, and transcoding (`8.1.3-2`, GPL-3.0+ with `--enable-gpl --enable-version3`)
- **[Termux Packages](https://github.com/termux/termux-packages):** Android Bionic userland libraries
- **[SQLite](https://www.sqlite.org):** Embedded database (`3.55.0`, Public Domain)
- **[OpenSSL](https://www.openssl.org):** TLS and crypto libraries (`3.5.10`, Apache-2.0)
- **[AndroidX](https://developer.android.com/jetpack/androidx) & [Material Components](https://github.com/material-components/material-components-android):** Core UI and CameraX `1.4.2` (Apache-2.0)
- **[Google ML Kit](https://developers.google.com/ml-kit):** On-device OCR (`16.0.1`) and Barcode Scanning (`17.3.0`)
- **[Kotlin](https://kotlinlang.org)** (`2.1.20`, Apache-2.0), **[Apache Commons Compress](https://commons.apache.org/proper/commons-compress/)** (`1.28.0`, Apache-2.0), and **[XZ for Java](https://tukaani.org/xz/java.html)** (`1.12`, 0BSD / Public Domain)

Original Fishbowl code is licensed under **`GPL-3.0-only`** ([LICENSE](LICENSE)). Copyright (C) 2026 **Sujal Achari** ([@Suz41](https://github.com/Suz41)) and Fishbowl contributors ([COPYRIGHT.md](COPYRIGHT.md)). Full third-party notices: [THIRD_PARTY_LICENSES.md](THIRD_PARTY_LICENSES.md). Fishbowl is an independent community project and is not affiliated with Jellyfin, Microsoft, Termux, or Google LLC.
