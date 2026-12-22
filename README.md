<p align="center">
  <img src="art/fishbowl_logo.svg" width="120" height="120" alt="Fishbowl Logo" />
</p>

<h1 align="center">Fishbowl</h1>

<p align="center">
  <b>Standalone Jellyfin Server 12.4.0 Host for Android ARM64</b><br>
  <i>Run your personal media server directly on Android without root, Docker, or a separate computer.</i>
</p>

<p align="center">
  <a href="https://github.com/Suz41/Fishbowl/actions/workflows/build.yml"><img src="https://img.shields.io/github/actions/workflow/status/Suz41/Fishbowl/build.yml?branch=fix%2Fplayback-and-startup&style=flat-square&logo=githubactions&logoColor=white&label=CI" alt="Build Status" /></a>
  <a href="https://github.com/Suz41/Fishbowl/tree/fix/playback-and-startup"><img src="https://img.shields.io/badge/Branch-fix%2Fplayback--and--startup-orange?style=flat-square" alt="Branch fix/playback-and-startup" /></a>
  <img src="https://img.shields.io/badge/Version-v1.4.11--beta.1-00A4DC?style=flat-square" alt="Version" />
  <a href="https://jellyfin.org"><img src="https://img.shields.io/badge/Jellyfin%20Core-12.4.0-9B59B6?style=flat-square&logo=jellyfin&logoColor=white" alt="Jellyfin" /></a>
  <a href="https://dotnet.microsoft.com"><img src="https://img.shields.io/badge/.NET-10.0%20ARM64-512BD4?style=flat-square&logo=dotnet&logoColor=white" alt=".NET" /></a>
  <img src="https://img.shields.io/badge/Platform-Android%20ARM64-3DDC84?style=flat-square&logo=android&logoColor=white" alt="Android" />
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-GPL--3.0--only-F1C40F?style=flat-square" alt="License" /></a>
</p>

---

## Overview

Use an ARM64 Android phone or tablet as a **Jellyfin server**. Keep your media on the host or an attached drive and watch it from a TV, browser, or another phone on your local network. The Android host can keep serving media while you use other apps or turn off its screen.

Fishbowl bundles Jellyfin Server 12.4.0, .NET 10.0, and FFmpeg 7.1.4-Jellyfin. It runs without root, Docker, an unlocked bootloader, or companion download services.

- **On-Device Quick Connect Scanner:** Authorize TVs and Jellyfin clients by scanning numeric codes or QR codes directly with the camera, or entering the code manually.
- **Live Playback Monitoring:** Track active sessions, Direct Play / Direct Stream / Transcoding status, HDR/DV-to-SDR conversions, color-coded codecs, aspect ratios, and live playback progress.
- **Direct Library & MKV Tools:** Manage multi-path Jellyfin libraries online or offline, repair MKV containers without re-encoding, and run recursive library health checks in the background.
- **Local-First & Resilient:** No Fishbowl-operated cloud service, with selective backups, scheduled auto-backups, offline library browsing, and automatic database health recovery.

---

## What's New Since v1.4.10-beta.2

- **Standalone Jellyfin-Only App:** Removed bundled companion services (Radarr, Sonarr, Prowlarr, Jackett, Transmission, Bazarr, Seerr, and Lidarr) for a much leaner, simpler server host.
- **Redesigned OLED UI & Setup:** Minimal pure-black 3-tab shell (`Home`, `Logs`, `Settings`), logo-first Runtime Setup screen with live install animation and full permission visibility, consistent buttons and toggles, color-coded About screen, and a live 1-second server uptime ticker.
- **Quick Connect Camera Scanner (OCR + QR):** Added `Connect Device` in the top-right header with simultaneous on-device numeric OCR and QR scanning, aligned viewfinder cropping, contrast-enhanced second-pass digit reading, manual pinch and slider zoom, gentle auto-zoom with focus settle, auto-retry, manual entry fallback, auto-return to Home after connecting, and a hosted `Connected Devices` list.
- **Upgraded Playback Monitoring & Diagnostics:** Expanded `Now Playing` card docked above Home server controls and a matching `Device Detail` view showing playback mode, stream conversions (including HDR/Dolby Vision to SDR), aspect ratio, transcoding reasons, semantic codec colors, and smooth 1-second live elapsed/remaining tickers.
- **Unified Adaptive Notification:** Consolidated into a single ongoing lockscreen-visible notification with transparent native-adaptive styling, rounded portrait poster artwork, color-coded playback details, live progress, and library scan status.
- **Library management** — Use **Media Storage** to manage multiple folders per library. Fishbowl queues offline edits and waits for an idle session check before automatic synchronization and scanning.
- **Playback recovery** — Fishbowl periodically saves eligible resume positions even when notifications are disabled. After an unexpected shutdown, it retries failed database restores on a later startup and respects watched items.
- **Server diagnostics** — The active transcode count comes from Jellyfin playback sessions. Transcode cache size is reported separately. Before launching Jellyfin, Fishbowl can remove matching generated segments and playlists at least 24 hours old.
- **Background MKV Repair & Library Health Check:** Consolidated into one tool inside `Media Importer` powered by a foreground service with WakeLock support, accurate live remux progress tracking (zero-re-encode stream copy preserving original codecs), and recursive health scans (`Healthy`, `Warning`, `Broken`) that also run automatically after a successful Home `Scan Library`.
- **Logs Terminal Mode:** Toggleable `TERM` mode inside Tab 2 offering diagnostic commands (`url`, `status`, `health`, `sessions`, `server`, `port`, `heal-db`, `user`, `storage`, `logs`) plus a redacted shell fallback for troubleshooting directly on-device.
- **Offline Library Cache & Recovery:** Browse cached libraries and artwork when Jellyfin is stopped, create selective `v3` backups with SAF folder selection, schedule auto-backups, recover databases and plugins after reinstall, and preserve native Jellyfin playback progress.
- **Faster Setup & Reliability:** Leaner runtime packaging, faster repeat setup checks, automatic database health checks, network-change recovery, and updated Quick Settings tile and Home-screen widget controls.

### Why Companion (`*arr`) Apps Were Removed

Earlier builds (`v1.4.10-beta.2` and before) shipped optional companion services such as Radarr, Sonarr, Prowlarr, Jackett, Transmission, Bazarr, Seerr, and Lidarr. They were removed starting with the standalone Jellyfin redesign for four practical reasons:

- **Mobile stability & memory pressure:** Running multiple .NET, Python, Node.js, and torrent daemons together on Android consumed significant RAM, storage, and battery, making background kills and broken inter-service setups far more common.
- **Smaller footprint & simpler setup:** Dropping those runtimes, installers, and extra assets keeps the app smaller, faster to install, and easier to configure and back up.
- **Focused reliability:** Concentrating on Jellyfin Server alone lets development focus on dependable hosting, playback monitoring, library management, and recovery instead of maintaining eight separate upstream stacks.
- **Clearer project scope:** Keeping Fishbowl strictly as a personal Jellyfin media server avoids bundling torrent/indexer automation tools and keeps the app focused on lawful self-hosted media.

---

## Quick Start

### Prerequisites
- **Device:** 64-bit ARM (`arm64-v8a` / ARMv8)
- **Android:** Android 5.0+ (API 21 min, API 28 target, API 36 compile; Android 11–16 recommended)
- **Memory:** 3 GB RAM minimum (4 GB+ recommended)
- **Default Port:** `8096` (HTTP on loopback and local LAN)

> **Playback note:** Transcoding runs in software on CPU. Direct Play is recommended for smooth playback of high-bitrate and 4K/HDR media.

### Installation
1. Download a build from [Releases](https://github.com/Suz41/Fishbowl/releases) or [Actions](https://github.com/Suz41/Fishbowl/actions).
2. Install the APK on a compatible ARM64 Android device and grant requested permissions:
   - **All-Files Access:** Required to index and manage media libraries on shared storage.
   - **Notifications:** Required to show server status, live playback, scan, and repair notifications.
   - **Battery usage** — Select **Unrestricted** where available to reduce background interruptions.
   - **Camera (optional):** Requested only when scanning TV Quick Connect codes.
3. Open Fishbowl and let the initial runtime setup finish.
4. Tap **Start Server**. Open Jellyfin to complete the first-time setup and add your media folders.
5. On another device on the same network, enter the host’s LAN address in your Jellyfin client, for example `http://192.168.1.42:8096`. Use the address shown in Fishbowl. On a TV, you can also use **Connect Device** to authorize a Quick Connect code.

**Remote Access (WAN)** is off by default on fresh installations. Leave it off for normal home network streaming. If the client cannot connect, check that both devices are on the same LAN and that the router allows devices to communicate.

### Background hosting and multitasking

Fishbowl runs Jellyfin through a foreground service. Switching apps or swiping Fishbowl out of Recents leaves the service running under normal Android behavior. Use **Stop Server** to stop hosting intentionally.

- **Screen off** — Fishbowl renews its CPU wake lock before the 24-hour timeout. For long sessions, keep the host powered and ventilated. Android or manufacturer battery controls can still stop the service. A force-stop requires reopening the app.
- **Memory pressure** — Fishbowl sets the .NET garbage collection threshold at startup based on available memory and releases cached artwork when Android signals memory pressure. There are no manual resource profiles. Automatic tuning leaves Jellyfin’s encoding preferences alone.
- **Automatic scans** — Startup, app-open, and drive reconnection scans wait until Jellyfin reports no playback. After observing playback, Fishbowl waits at least 60 seconds from the last active sample. Low memory, severe heat, or less than 200 MiB of free internal storage can delay scans further.
- **Removable storage** — The service listens for drive removal even with the app closed. It requests cancellation of Fishbowl scans and blocks cleanup on affected paths. Reconnecting the same mount path queues a rescan. If Android assigns a different path, check **Media Storage** before scanning.

### Real-World Benchmarks & Stability

The reported server startup time was **12.69 seconds** on an **iQOO Z9x 5G**, a budget Android smartphone with **4 GB of RAM**. The phone hosted Jellyfin without dedicated server hardware.

| Test device | Configuration |
| --- | --- |
| Model | iQOO Z9x 5G |
| Processor | Qualcomm Snapdragon 6 Gen 1 |
| Architecture | ARM64 |
| RAM | 4 GB |
| Storage | 128 GB |
| Jellyfin Server | 12.4.0 |
| FFmpeg | 7.1.4 |

> **Build verification pending.** The installed Fishbowl build could not be matched to a Git commit. These device measurements remain unattributed to any branch.

#### Startup performance

| Metric | Reported result |
| --- | ---: |
| **Total server startup** | **12.69 s** |
| Pre-launch preparation | 14 ms |
| Process launch | 2 ms |
| Port availability | 2.28 s |
| Database fast path | Successful |
| HTTP readiness | `200 OK` |
| Initial library scan | 10 s |
| Subsequent library scan | 8 s |

Port availability marks when the server began listening. HTTP readiness confirms that the server responded successfully. Library scan times are reported separately from startup.

#### Background stability

The endurance test began on **December 22, 2026, at 20:49:58 IST (UTC+05:30)**. The following observations cover the test up to the latest report.

| Condition or observation | Reported status |
| --- | --- |
| App and display | Fishbowl in the background, screen on |
| Network | Wi-Fi hotspot enabled with a TV connected |
| Power | Tested while charging and on battery |
| Server workload | Idle |
| Server restarts | 0 reported so far |
| Fatal crashes | None reported in the supplied logs |
| Reported server uptime | Pending |
| Independently verified availability | Pending |
| Screen-off endurance | Pending |

The start time and restart count alone cannot establish continuous availability. Independent verification requires timestamped checks from another device, including any failed checks or gaps in monitoring.

#### Resource consumption

| Metric | Idle | During playback |
| --- | ---: | ---: |
| Server RAM usage (MiB) | Pending | Pending |
| CPU usage (%) | Pending | Pending |
| Battery drain while unplugged (percentage points/hour) | Pending | Pending |

#### Playback performance

The TV was connected during the idle test. Streaming measurements require a separate playback session.

| Playback mode | Time to first frame | Buffering events | Session duration |
| --- | ---: | ---: | ---: |
| Direct Play | Pending | Pending | Pending |
| Direct Stream | Pending | Pending | Pending |
| Transcoding | Pending | Pending | Pending |

<details>
<summary>How to repeat the benchmarks</summary>

#### Measure server startup

After Jellyfin reaches **Running**, open **Settings → Media & Playback → Playback & Codecs** and read **Last start**. The same timing summary appears in **Logs** under `[STARTUP_BENCH]`.

| Field | What Fishbowl measures |
| --- | --- |
| `total` | Seconds from the start request until Fishbowl confirms Jellyfin is ready over HTTP. Use this for comparisons. |
| `pre-launch` | Combined preparation timings in milliseconds, including database checks, API key setup, playback sync, and environment setup. Some work runs in parallel. |
| `proc` | Milliseconds spent starting the Jellyfin process. |
| `port` | Milliseconds from process launch until Fishbowl first detects the listening port. |
| `http` | Milliseconds from process launch until the public system information endpoint passes the readiness check. This includes the wait for the port. |

Compare five starts with the same device and library. Record the median and range, keeping starts marked `fast` separate because they skip redundant database work. Record failed attempts separately. The timing fields overlap, so adding them together would overstate startup time.

#### Test remote streaming and multitasking

1. Record the host model, Android version, Fishbowl commit, library size, network type, and client. Let the server sit idle for 10 minutes and record available system RAM and thermal status in **Playback & Codecs**.
2. Play a known file on another device. In **Logs → TERM**, run `sessions` to confirm the playback mode. Measure time to first frame and count buffering events over 30 minutes. Report Direct Play and transcoding separately.
3. Repeat while switching apps on the host, swiping Fishbowl out of Recents, and locking the screen. Note interruptions, server restarts, and whether playback resumes at the correct position.
4. For endurance testing, keep the host powered and ventilated for 26 hours. Stream across hours 23 and 24 to cover wake-lock renewal and the original timeout. Check playback on the client as well as server health. A successful health check alone cannot confirm uninterrupted streaming.

</details>

#### Separate build and unit test results

At [`4e257fa5`](https://github.com/Suz41/Fishbowl/commit/4e257fa5), the ARM64 debug APK measured **150.4 MiB** (157,710,411 bytes). All **270 JVM unit tests passed** with zero skipped. These checks include simulated Android lifecycle and storage events. These build results do not identify the APK installed on the test phone.

### Building From Source

Use JDK 17 and Android SDK Platform 36. Back up your Fishbowl data before trying a development build. Published releases may differ from this branch.

```bash
git clone --branch fix/playback-and-startup https://github.com/Suz41/Fishbowl.git
cd Fishbowl

./gradlew :app:testDebugUnitTest
./gradlew :app:assembleDebug
```
Debug APKs are generated in `app/build/outputs/apk/debug/`. These builds use a public test key and are for testing only. The unit suite covers simulated service lifecycle and storage events. Long-running, screen-off streaming still needs verification on physical hardware.

---

## Disclaimers & Disclosures

> [!WARNING]
> **Lawful Media & Anti-Piracy Policy**
>
> Fishbowl is a personal media-server hosting utility intended solely for lawful home-network use with self-owned, personal, Creative Commons, or public-domain media. It does not provide, host, index, distribute, or endorse pirated media, torrents, or unauthorized access to copyrighted content. Users are solely responsible for complying with all applicable copyright and intellectual property laws in their jurisdiction.

> [!IMPORTANT]
> **AI-Assisted Development Disclosure**
>
> Parts of Fishbowl's code, bug fixes, refactoring, tests, and documentation are developed with the assistance of AI tools (including Google DeepMind Antigravity and Gemini CLI). All changes undergo maintainer review, automated unit testing, and testing on physical ARM64 Android devices.

> [!NOTE]
> **Privacy & Security**
>
> Fishbowl runs locally with no Fishbowl-operated cloud service. The optional Quick Connect camera scanner uses Google ML Kit on-device models (see [THIRD_PARTY_LICENSES.md](THIRD_PARTY_LICENSES.md) for Google's ML Kit terms regarding diagnostic metrics). Avoid exposing port `8096` directly to the public internet without proper network security, and report vulnerabilities privately via [SECURITY.md](SECURITY.md).

---

## Credits & Acknowledgements

Fishbowl builds on the work of the following projects and libraries:

- **[Jellyfin Project](https://jellyfin.org):** Media streaming server core (`12.4.0`, GPL-2.0).
- **[Microsoft .NET](https://dotnet.microsoft.com):** ARM64 .NET runtime (`10.0.12`, MIT).
- **[Jellyfin FFmpeg](https://github.com/jellyfin/jellyfin-ffmpeg):** Media probing, remuxing, and transcoding (`7.1.4-Jellyfin`, LGPL-2.1+ / GPL-2.0+).
- **[Termux Packages](https://github.com/termux/termux-packages):** ARM64 Android Bionic userland libraries (SQLite, OpenSSL, ICU, FreeType, Fontconfig).
- **[AndroidX](https://developer.android.com/jetpack/androidx) & [Material Components](https://github.com/material-components/material-components-android):** Core Android platform, UI, and CameraX `1.4.2` libraries (Apache-2.0).
- **[Google ML Kit](https://developers.google.com/ml-kit):** On-device Text Recognition (`16.0.1`) and Barcode Scanning (`17.3.0`) for Quick Connect (Google ML Kit Terms of Service).
- **[Kotlin](https://kotlinlang.org):** Kotlin standard library (`2.1.20`, Apache-2.0).
- **[Apache Commons Compress](https://commons.apache.org/proper/commons-compress/):** Archive handling (`1.28.0`, Apache-2.0).
- **[XZ for Java](https://tukaani.org/xz/java.html):** XZ decompression (`1.12`, 0BSD / Public Domain).

---

## License & Project Status

- **Project License:** Original Fishbowl code is licensed under the **GNU General Public License, version 3 only (`GPL-3.0-only`)** — see [LICENSE](LICENSE).
- **Copyright:** Copyright (C) 2026 Sujal Achari and Fishbowl contributors — see [COPYRIGHT.md](COPYRIGHT.md).
- **Third-Party Notices:** Complete component licenses, upstream source links, and trademark disclaimers are maintained in [THIRD_PARTY_LICENSES.md](THIRD_PARTY_LICENSES.md). Third-party components remain governed by their own licenses.
- **Affiliation:** Independent community project, not affiliated with, endorsed by, or sponsored by Jellyfin, Microsoft, Termux, or Google LLC.
- **Maintainer:** **Sujal Achari** ([@Suz41](https://github.com/Suz41)).
