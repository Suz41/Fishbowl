<p align="center">
  <img src="art/fishbowl_logo.svg" width="88" alt="Fishbowl logo">
</p>

<h1 align="center">Fishbowl</h1>

<p align="center">
  A standalone Jellyfin Server host for ARM64 Android.<br>
  No root, Docker, or separate computer required.
</p>

<p align="center">
  <a href="https://github.com/Suz41/Fishbowl/actions/workflows/build.yml"><img src="https://img.shields.io/github/actions/workflow/status/Suz41/Fishbowl/build.yml?branch=test%2Fopt&style=flat-square&label=Build" alt="Build status"></a>
  <img src="https://img.shields.io/badge/Version-v1.4.11--beta.1-white?style=flat-square" alt="Version">
  <img src="https://img.shields.io/badge/Android-ARM64%20%7C%20API%2021%2B-3DDC84?style=flat-square" alt="Android ARM64">
  <img src="https://img.shields.io/badge/Branch-test%2Fopt-orange?style=flat-square" alt="test/opt branch">
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-GPL--3.0--only-blue?style=flat-square" alt="GPL-3.0-only"></a>
</p>

> [!NOTE]
> This README tracks the `test/opt` development branch (`v1.4.11-beta.1` codebase). Fishbowl is an independent community project and is not affiliated with or endorsed by Jellyfin.

> [!CAUTION]
> **AI Disclosure** — AI tools (including Google DeepMind Antigravity and Gemini CLI) assist with parts of Fishbowl's code, debugging, testing workflows, and documentation. Changes are reviewed and tested by the maintainer.

> [!WARNING]
> **Anti-Piracy Notice** — Fishbowl is solely a personal media-server host. It does not provide, host, index, distribute, or endorse pirated or unauthorized copyrighted content. You are responsible for ensuring you have legal rights to all media you store and stream.

## Features

- **Standalone Jellyfin 12.4.0 host** on ARM64 Android with start, stop, restart, foreground service supervision, Quick Settings tile, home-screen widget, and local/LAN access detection.
- **Connect Device scanner** to authorize TVs and Jellyfin clients by scanning on-screen Quick Connect numeric codes or QR codes (offline on-device) or entering codes manually.
- **Live playback monitoring** with Direct Play, Direct Stream, and Transcoding status, stream conversion details, aspect ratio, transcoding reasons, color-coded codecs, and live elapsed/remaining progress.
- **Direct library and storage management** for multi-path Jellyfin libraries online or offline, drive capacity overview, folder picking, and automatic sync/scan.
- **Media Importer with MKV Repair & Health Check** for importing movies/episodes, stream-copy remuxing without re-encoding, and recursive library health scans running reliably in the background.
- **Logs and Terminal mode** combining minimalist live server logs with an interactive diagnostic shell inside the app.
- **Backup, restore, and offline browsing** supporting selective backups, SAF folder selection, scheduled auto-backups, reinstall recovery, and cached library browsing while the server is stopped.

## What's New Since v1.4.10-beta.2

- **Jellyfin-only focus**: Removed bundled companion automation and download apps (Radarr, Sonarr, Prowlarr, Jackett, Transmission, Bazarr, Seerr, and Lidarr) for a smaller, simpler app dedicated to hosting Jellyfin Server.
- **Redesigned OLED UI and Setup**: Minimalist pure-black 3-tab interface (`Home`, `Logs`, `Settings`), redesigned logo-first Runtime Setup screen with live installation animation and full permissions visibility, consistent buttons and toggles, color-coded About screen, and live 1-second server uptime ticker.
- **Quick Connect Camera Scanner (OCR + QR)**: Added `Connect Device` in the top-right header to authorize Jellyfin clients directly from Fishbowl with simultaneous on-device numeric code and QR scanning, aligned viewfinder cropping, contrast-enhanced second-pass digit recognition, manual pinch and slider zoom, gentle auto-zoom with focus settle, automatic retry, manual code entry, auto-return to Home after connecting, and a dedicated Connected Devices list.
- **Upgraded Playback Monitoring**: Larger `Now Playing` card docked above the Home server controls and a refreshed `Device Detail` screen featuring semantic codec colors, HDR/Dolby Vision to SDR conversion lines, aspect ratio, transcoding reason explanations, and smooth 1-second live playback tickers.
- **Unified Adaptive Notification**: Replaced duplicate playback notifications with one ongoing lockscreen-visible notification using transparent native-adaptive styling, rounded portrait poster artwork, color-coded playback details, live progress, and active library scan status.
- **Multi-Path Library Manager & Refined Media Storage**: Add or remove Jellyfin libraries and assign multiple folders per library directly in `Media Storage` whether the server is online or offline (changes sync and scan automatically). Includes cleaner drive cards with capacity bars and folder previews, hides the storage access card once granted, shows live scan progress across Media Storage, Home (with clear paused-restart feedback), and the ongoing notification, and limits automatic app-open scans to once per launch.
- **Background MKV Repair & Library Health Check**: Consolidated into a single tool inside `Media Importer` backed by a foreground service with WakeLock support, accurate live progress tracking (zero-re-encode stream copy that keeps original codecs), and recursive health checks (`Healthy`, `Warning`, `Broken`) that also run automatically after a successful Home `Scan Library`.
- **Logs Terminal Mode**: Added a `TERM` toggle inside the `Logs` tab providing quick diagnostic commands (`url`, `status`, `health`, `sessions`, `server`, `port`, `heal-db`, `user`, `storage`, `logs`) and a redacted shell fallback for fixing connection or server issues on-device.
- **Offline Library Cache & Stronger Recovery**: Cached library browsing and artwork when Jellyfin is stopped, selective `v3` backups with SAF support, scheduled auto-backups, automatic reinstall recovery for databases/plugins, and Jellyfin-native playback progress preservation.
- **Faster Setup & Reliability**: Leaner runtime packaging and faster repeat setup checks, automatic database health verification, network-change recovery, and cleaner Home-screen widget and notification actions.

## Requirements

| Requirement | Details |
| :--- | :--- |
| Architecture | ARM64 (`arm64-v8a`) |
| Android Version | Android 5.0+ (API 21 min, API 28 target, API 36 compile) |
| Install Location | Internal storage |

> [!TIP]
> Transcoding runs in software on CPU; Direct Play is recommended for smooth playback of high-bitrate and 4K/HDR media.

## Installation

1. Download a build from [Releases](https://github.com/Suz41/Fishbowl/releases) or [Actions](https://github.com/Suz41/Fishbowl/actions).
2. Install the APK on an ARM64 Android device.
3. Open Fishbowl, complete the initial runtime setup, and grant requested permissions.
4. Start Jellyfin Server and connect via the local or LAN address shown in the app (default port `8096`).

Back up your Fishbowl data before installing development builds from `test/opt`.

## Building From Source

Requires JDK 17+, Android SDK/NDK matching the Gradle files, and the bundled Gradle Wrapper.

```bash
git clone --branch test/opt https://github.com/Suz41/Fishbowl.git
cd Fishbowl

./gradlew :app:testDebugUnitTest
./gradlew :app:assembleDebug
```

Debug APKs are written to `app/build/outputs/apk/debug/`.

## Privacy & Security

- Runs locally on your device with no Fishbowl-operated cloud service.
- Do not expose port `8096` directly to the public internet without proper network protection.
- Report vulnerabilities privately via [SECURITY.md](SECURITY.md).

## Maintainer & License

Maintained by **Sujal Achari** ([@Suz41](https://github.com/Suz41)).

Original Fishbowl code is licensed under **GPL-3.0-only** — see [LICENSE](LICENSE), [COPYRIGHT.md](COPYRIGHT.md), and [THIRD_PARTY_LICENSES.md](THIRD_PARTY_LICENSES.md) for third-party notices (including Jellyfin, Termux packages, .NET, FFmpeg, AndroidX, CameraX, ML Kit, Apache Commons Compress, and XZ for Java).
