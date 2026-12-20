<p align="center">
  <img src="art/fishbowl_logo.svg" width="120" height="120" alt="Fishbowl Logo" />
</p>

<h1 align="center">Fishbowl</h1>

<p align="center">
  <b>Standalone Jellyfin Server 12.4.0 Host for Android ARM64</b><br>
  <i>Native POSIX execution on Android Bionic libc without containers, root, or virtualization.</i>
</p>

<p align="center">
  <a href="https://github.com/Suz41/Fishbowl/actions/workflows/build.yml"><img src="https://img.shields.io/github/actions/workflow/status/Suz41/Fishbowl/build.yml?branch=main&style=flat-square&logo=githubactions&logoColor=white&label=CI" alt="Build Status" /></a>
  <a href="https://github.com/Suz41/Fishbowl/releases/tag/v1.4.10-beta.2"><img src="https://img.shields.io/badge/Latest%20Release-v1.4.10--beta.2-00A4DC?style=flat-square" alt="Latest Release" /></a>
  <a href="https://github.com/Suz41/Fishbowl/tree/release/v1.4.11-beta.1"><img src="https://img.shields.io/badge/Branch-v1.4.11--beta.1-34D399?style=flat-square" alt="Branch" /></a>
  <a href="https://jellyfin.org"><img src="https://img.shields.io/badge/Jellyfin%20Core-12.4.0-9B59B6?style=flat-square&logo=jellyfin&logoColor=white" alt="Jellyfin" /></a>
  <a href="https://dotnet.microsoft.com"><img src="https://img.shields.io/badge/.NET-10.0%20ARM64-512BD4?style=flat-square&logo=dotnet&logoColor=white" alt=".NET" /></a>
  <a href="https://android.com"><img src="https://img.shields.io/badge/Platform-Android%20ARM64-3DDC84?style=flat-square&logo=android&logoColor=white" alt="Android" /></a>
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-GPL%20v3.0-F1C40F?style=flat-square" alt="License" /></a>
</p>

---

## Overview

Fishbowl hosts standalone **Jellyfin Server 12.4.0** directly on ARM64 Android devices using Microsoft .NET 10.0 and Android Bionic libc. On branch `release/v1.4.11-beta.1`, Fishbowl focuses exclusively on Jellyfin hosting with a pure-black OLED modular Kotlin UI, offline-first library access, authenticated library sync, playback progress preservation, media importing, native MKV container repair, and simplified connected-device playback and transcoding diagnostics.

- **Unprivileged Execution:** Runs entirely in standard Android user space without root or unlocked bootloaders.
- **Native .NET 10 Engine:** Optimized ARM64 runtime tailored for Android Bionic environments, with faster archive extraction and single-pass version patching.
- **Homepage Jellyfin Integration & Offline Cache:** Shows Movies and TV Series poster strips, watched ticks sorted to the back, poster actions, codec/stream item details, and disk-cached library snapshots when the server is stopped.
- **Connected Device Playback & Transcoding:** Focused session view showing basic client info, active media codecs, `Direct` vs. `Transcoded` output resolution, pipelines, hardware acceleration, transcoding progress, and reasons directly from Jellyfin `/Sessions` (with cached playback fallback).
- **Authenticated Sync & Progress Preservation:** Dedicated Jellyfin API key provisioning, storage-guarded Quick/Full scans, and native watch-state preservation across deleted or re-added media using Jellyfin's own database, `[tmdbid-...]` tags, and `.nfo` sidecars.
- **Movie & TV Importer:** Batch multi-select TV Series importing, TMDb metadata lookup, move/copy conflict controls, and auto-clearing recent session history.
- **Native MKV Container Repair:** EBML/Matroska `SeekHead` inspection and stream-copy remuxing (`-c copy`) using Fishbowl's bundled FFmpeg/FFprobe binaries, with pre-write free-space checks, post-remux verification, and explicit confirmation before replacing originals.
- **Hardware-Backed Protection:** AndroidKeyStore-backed AES-256-GCM encryption for stored credentials.
- **Crash-Resilient Backups & Recovery:** Automatic backup discovery across reinstalls, WAL checkpointing, stale journal cleanup, and pre-restore rollback snapshots.
- **Zero Cloud Reliance:** Local-network and offline operational with no telemetry or tracking.

---

## Service Endpoint

Fishbowl runs Jellyfin Core directly on loopback and active local network interfaces:

| Service | Port | Runtime | Primary Function |
| :--- | :--- | :--- | :--- |
| **Jellyfin Core** | `8096` | .NET 10.0 ARM64 | Media streaming server, REST API & library management |

---

## Connected Device & Playback Telemetry

Selecting any active Jellyfin client from **Connected Devices** on the home screen opens a focused OLED view backed strictly by Jellyfin `/Sessions` (and item stream metadata when needed):

- **Device Info:** Device name, client app and version, username, connection type, IP address, status, and last activity.
- **Playback & Transcoding:** Active title and playback state (`Playing`, `Paused`, or `Nothing Playing`), progress bar, playback method, container, video codec, source resolution, output resolution (`Direct` vs. `Transcoded`), video bitrate, frame rate, bit depth/HDR, audio codec/channels/bitrate, selected subtitle track and format, stream verdict, video/audio/subtitle pipelines, hardware acceleration, transcoding progress, transcode output summary, and transcoding reason(s).
- **Session Controls:** Manual refresh with last-saved playback fallback when `/Sessions` is temporarily unreachable, plus admin-only session termination.
- **Design Scope:** Host OS hardware probing, remote capability receiver endpoints, and guessed client codec catalogs are intentionally excluded so reported telemetry reflects only what Jellyfin actually reports for the active stream. Local/LAN display checks remain separate under **Media Storage -> Connected Displays**.

---

## Additional Android Controls

- **Quick Settings Tile & Home Screen Widget:** Monitor and control Jellyfin without opening the full dashboard.
- **Dynamic Server Dock:** Single primary `START SERVER` / `RESTART SERVER` toggle alongside `SCAN LIBRARY` and `STOP`.
- **Backup & Reinstall Recovery:** Auto-discovers backups under `/storage/emulated/0/FishbowlMedia/Backups/` during fresh setup so plugins, library definitions, and databases restore cleanly across reinstalls.

---

## Quick Start

### Prerequisites
- 64-bit ARM device (`aarch64` / ARMv8)
- Android 5.0 (API 21) minimum (Android 11–16 recommended)

### Installation
1. Download the latest published APK (`Fishbowl-v1.4.10-beta.2-release-universal.apk`) from [Releases](https://github.com/Suz41/Fishbowl/releases/tag/v1.4.10-beta.2), or build branch `release/v1.4.11-beta.1` from source below.
2. Install the APK and grant required permissions:
   - **All-Files Access (`MANAGE_EXTERNAL_STORAGE`):** Required for indexing media libraries on shared storage.
   - **Battery Optimization Exemption:** Set battery usage to **Unrestricted** for persistent background server execution.
3. Launch Fishbowl and allow initial runtime extraction to complete (if a prior backup exists, recovery is offered automatically).
4. Tap **Start Server** to launch Jellyfin, then tap **Open Jellyfin** to complete or access the web UI at `http://localhost:8096`.

---

## Storage & Backup Structure

Fishbowl provisions a unified repository on shared storage:

```text
/storage/emulated/0/FishbowlMedia/
|-- Movies/       # Movie library collection
|-- TV/           # TV series library collection
|-- Music/        # Audio library collection
|-- Books/        # Books library collection
|-- Other/        # Other media files
|-- Downloads/    # Download staging folder
|-- Backups/      # Timestamped configuration and database backups
`-- .quarantine/  # Safety quarantine for orphaned folders
```

---

## Building from Source

```bash
# Clone the repository on this branch
git clone -b release/v1.4.11-beta.1 https://github.com/Suz41/Fishbowl.git
cd Fishbowl

# Run automated unit test suite
./gradlew testDebugUnitTest

# Assemble debug APK
./gradlew assembleDebug

# Assemble release APK (with R8 shrinking)
./gradlew assembleRelease
```

---

## Compliance & Legal Disclosures

> [!IMPORTANT]
> **Lawful Media & Anti-Piracy Policy**
> Fishbowl is strictly an open-source personal media server utility for hosting Jellyfin locally on Android. Fishbowl does **not** host, stream, provide, index, download, or distribute any copyrighted media files or unlawful content. Users assume sole responsibility for complying with applicable copyright and intellectual property laws in their jurisdictions.

> [!IMPORTANT]
> **AI-Assisted Development Disclosure**
> Architectural design, implementation routines, bug fixes, automated refactoring, and technical documentation across this repository are developed with the assistance of artificial intelligence systems (including Google DeepMind Antigravity and Gemini CLI).
>
> All generated code, build configurations, and cryptographic implementations undergo human technical review, automated unit testing, and hardware validation on physical Android ARM64 devices prior to release.

---

## Acknowledgements

Fishbowl is made possible by the open-source community:

- **[Jellyfin Project](https://jellyfin.org):** For the free software media system and cross-platform streaming server.
- **[Termux Project](https://termux.dev):** For foundational Android userland and POSIX execution tooling.
- **[Microsoft .NET](https://dotnet.microsoft.com):** For high-performance ARM64 Linux and Android runtime environments.

---

## License & Project Status

- **Project Status:** Independent community project. Not affiliated with, endorsed by, or sponsored by Jellyfin, Microsoft, Termux, or Google LLC.
- **License:** Licensed under the [GNU General Public License v3.0 (GPLv3)](LICENSE). See [THIRD_PARTY_LICENSES.md](THIRD_PARTY_LICENSES.md) for complete upstream license notices and source attributions.
- **Author & Maintainer:** Created and maintained by **Sujal Achari** ([@Suz41](https://github.com/Suz41)).
