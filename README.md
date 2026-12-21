# Fishbowl

<p align="center">
  <img src="art/fishbowl_logo.svg" width="104" alt="Fishbowl logo">
</p>

<p align="center">
  <strong>A standalone Jellyfin Server host for ARM64 Android.</strong><br>
  Run your personal media server directly on Android — without root, Docker, or a separate computer.
</p>

<p align="center">
  <a href="https://github.com/Suz41/Fishbowl/actions/workflows/build.yml"><img src="https://img.shields.io/github/actions/workflow/status/Suz41/Fishbowl/build.yml?branch=test%2Fopt&style=flat-square&label=Build" alt="Build status"></a>
  <img src="https://img.shields.io/badge/Android-ARM64%20%7C%20API%2021%2B-3DDC84?style=flat-square&logo=android&logoColor=white" alt="Android ARM64">
  <img src="https://img.shields.io/badge/Branch-test%2Fopt-orange?style=flat-square" alt="test/opt branch">
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-GPL--3.0-blue?style=flat-square" alt="GPL 3.0 license"></a>
</p>

> **Development build:** This README describes the `test/opt` branch. It is an active development and optimization branch, not a published stable release. The app version declared by the project may differ from the latest public release.

<p align="center">
  <strong>AI DISCLOSURE</strong><br>
  <span style="color:#d32f2f"><strong>RED NOTICE</strong></span><br>
  AI tools are used to assist with parts of Fishbowl's development, including code assistance, debugging, documentation, and testing workflows. Changes are reviewed and integrated by the project maintainer.
</p>

<p align="center">
  <strong>ANTI-PIRACY NOTICE</strong><br>
  <span style="color:#d99a00"><strong>YELLOW NOTICE</strong></span><br>
  Fishbowl is a media-server hosting application. It does not provide, host, distribute, or endorse pirated media or unauthorized access to copyrighted content. Users are responsible for ensuring they have the legal rights to the media they store and stream.
</p>

## Overview

Fishbowl packages and manages Jellyfin Server inside an Android application. It uses an ARM64 runtime built for Android's Bionic environment and launches the server as an app-managed process.

The aim is to turn a compatible Android phone or tablet into a personal media server that can be accessed from browsers and Jellyfin clients on the local network.

Fishbowl is an independent project. It is not an official Jellyfin app and is not affiliated with or endorsed by the Jellyfin project.

## Features

### Server and device integration
- Standalone Jellyfin Server runtime for ARM64 Android.
- No root access, Docker, or separate computer required.
- In-app start, stop, and restart controls.
- Foreground-service supervision and server-state handling.
- Local access and LAN address detection.
- Quick Settings tile, home-screen widget, and Android TV launcher support.

### Media management
- Import movies and TV episodes.
- Scan and manage media libraries stored on the device.
- Browse cached library information and artwork when the server is stopped.
- Inspect active Jellyfin sessions, playback methods, stream details, and transcoding information.
- Inspect Matroska files and remux supported media with stream copy, without re-encoding.
- Backup and restore Fishbowl data.

### Playback and diagnostics
- Now Playing interface and playback notification updates.
- Playback-session synchronization optimizations.
- Server readiness checks that distinguish process state, port availability, HTTP response, and API readiness.
- Structured process and service diagnostic information.

### Resource diagnostics
- Internal RAM usage sampling and utilization calculations.
- Available-storage metrics and low-space threshold checks.
- Android thermal-status sampling.
- Structured system-resource snapshots and active-service information.

Resource monitoring is an internal diagnostics capability. It should not be interpreted as a promise of a complete, continuously updating user-facing hardware-monitor dashboard.

## Development-line improvements

The following describes the engineering and optimization work in `test/opt`. It is not a changelog for v1.4.10-beta.2.

### Startup and runtime setup
- **Existing-runtime fast path:** Checks the runtime marker and required binaries so an already-installed runtime can avoid unnecessary extraction and setup work.
- **Reduced repeated setup:** Checks whether required package components are already installed before downloading or extracting them again.
- **Extraction throughput:** Uses larger extraction buffers to reduce small-buffer overhead during archive unpacking.
- **Startup profiling:** Adds timing instrumentation to help identify expensive launch stages and measure optimization results.

### Service lifecycle and concurrency
- **Bounded lifecycle workers:** Uses a bounded executor for service lifecycle operations to prevent uncontrolled thread creation during repeated or concurrent requests.
- **Dedicated process I/O:** Separates long-running stdout/stderr handling and process waiting from short lifecycle operations.
- **Duplicate-operation protection:** Guards start and stop transitions to avoid competing requests and duplicate process launches.
- **Explicit cleanup:** Shuts down managed executors during teardown to reduce thread leaks.
- **Structured results:** Uses typed lifecycle and process-result models to represent success, failure, skipped operations, exit codes, output, and execution duration.

### Health monitoring
- **Multi-stage readiness:** Evaluates process state, port occupancy, HTTP responsiveness, and API readiness independently.
- **Granular service states:** Represents service startup, readiness, failure, and shutdown through a dedicated state model.
- **HTTP validation:** Uses HTTP response validation rather than treating an open TCP port as proof that Jellyfin is ready.
- **Responsive polling:** The optimized development line uses a shorter health-check polling interval to make state transitions visible sooner.

### Network handling
- **Centralized LAN resolution:** Uses a shared network utility for the app, server service, and widget.
- **Interface prioritization:** Prefers Wi-Fi, USB/Ethernet, and hotspot interfaces for local network address selection.
- **Address filtering:** Avoids selecting cellular and virtual/tunnel interfaces as the preferred LAN address.

### Resource and device diagnostics
- **RAM:** Samples memory usage and calculates utilization for diagnostics.
- **Storage:** Tracks available storage and configured thresholds to identify low-space conditions.
- **Thermal state:** Samples Android thermal status.
- **System snapshots:** Groups resource and active-service information into a structured model.
- **Presentation separation:** Uses dedicated presentation helpers for status styling, badges, and byte formatting.

These models provide diagnostic data. The availability of a particular value on screen depends on the UI surface that consumes it.

### Playback workflow
- **Synchronization fast path:** Avoids repeating playback synchronization work when the relevant state is already available.
- **Validation reuse:** Reuses validated API-key state where appropriate to reduce repeated checks.
- **Now Playing updates:** Refines the in-app playback view and its related notification presentation.
- **Mobile-oriented encoding defaults:** Adjusts encoding defaults for mobile-device usage. Actual playback and transcoding still depend on the source media, client support, codecs, and device capability.

### Application architecture
- **Java/Kotlin hybrid:** Kotlin is integrated alongside the existing Java application rather than replacing the project wholesale.
- **Separated responsibilities:** Core configuration, service contracts, diagnostics, process handling, storage results, and UI presentation are organized into dedicated packages.
- **Typed configuration:** Shared runtime constants, default ports, and concurrency limits are represented in a configuration model.
- **Java/Kotlin interoperability:** Bridge code and tests support interaction between existing Java components and newer Kotlin code.

### Android reliability and security
- **Foreground-service widget launches:** Widgets use foreground-service launch behavior to align with modern Android background execution restrictions.
- **Header-based API credentials:** API-key checks use request headers rather than putting credentials in URL query parameters.
- **Consistent network display:** The app, service, and widget use the same network-resolution implementation.

## What Fishbowl does not provide

Fishbowl is focused on hosting Jellyfin Server on Android. It does not bundle or run companion automation/download services such as Radarr, Sonarr, Prowlarr, Jackett, Transmission, Bazarr, Seerr, or Lidarr.

## Requirements

| Requirement | Details |
|---|---|
| Device architecture | ARM64 (`arm64-v8a`) |
| Minimum Android | Android 5.0 (API 21) |
| Target Android SDK | API 28 |
| Compile SDK | API 36 |
| Install location | Internal storage |

Only ARM64 devices are supported by the current build configuration. Actual performance depends on CPU, available memory, storage speed, Android background restrictions, network conditions, and the media being served or transcoded.

## Installation

1. Open the repository's [Actions](https://github.com/Suz41/Fishbowl/actions) page or [Releases](https://github.com/Suz41/Fishbowl/releases) page.
2. Select a build or release appropriate for testing.
3. Install the APK on a compatible ARM64 Android device.
4. Open Fishbowl and complete the initial runtime setup.
5. Grant the permissions requested by Android.
6. Start Jellyfin Server from the app.
7. Connect locally or use the LAN address and port shown by Fishbowl.

The default Jellyfin HTTP port is `8096`.

**Development builds may contain incomplete features or regressions.** Back up important Fishbowl data before installing a test build. Avoid clearing app data unless you intend to remove the installed runtime and server configuration.

## Building from source

### Build environment
- JDK 17
- Gradle Wrapper
- Android Gradle Plugin
- Kotlin plugin
- Android NDK configured by the project

Use the versions declared in the repository's Gradle build files and version catalog, rather than substituting newer versions independently.

### Clone the branch

```bash
git clone --branch test/opt https://github.com/Suz41/Fishbowl.git
cd Fishbowl
```

### Build and test

```bash
# Compile Kotlin and Java
./gradlew :app:compileDebugKotlin :app:compileDebugJavaWithJavac

# Run unit tests
./gradlew testDebugUnitTest

# Run Android Lint
./gradlew :app:lintDebug

# Build the debug APK
./gradlew assembleDebug
```

The debug APK is generated under:

```
app/build/outputs/apk/debug/
```

A debug build is intended for development and testing. A distributable production release must be built and signed using the project's release configuration.

## Project structure

- `app/src/main/java/` — application code, server lifecycle, Jellyfin integration, UI, media tools, and diagnostics.
- `app/src/main/res/` — Android layouts, drawables, resources, and configuration.
- `app/src/main/assets/` — bundled runtime and bootstrap assets.
- `app/src/test/` — unit tests.
- `.github/workflows/` — GitHub Actions workflows.

## Privacy and security

- Fishbowl is designed to run locally on the Android device; this repository does not describe a Fishbowl-hosted cloud service.
- Jellyfin access and network exposure depend on the server and network configuration selected by the user.
- Protect your device, Jellyfin account, API keys, backups, and network access.
- Do not expose the Jellyfin port directly to the public internet unless you understand and have configured the necessary network security.
- Report security issues privately using the instructions in [SECURITY.md](SECURITY.md).

## Credits

- [Jellyfin](https://jellyfin.org/) — the media server at the core of Fishbowl.
- [Termux](https://termux.dev/) and [termux-packages](https://github.com/termux/termux-packages) — Android userland packages and runtime foundations.
- [Microsoft .NET](https://dotnet.microsoft.com/) — the .NET runtime used by the server.
- [Jellyfin FFmpeg](https://github.com/jellyfin/jellyfin-ffmpeg) — media probing and transcoding tools.
- [AndroidX](https://developer.android.com/jetpack/androidx) and [Material Components](https://github.com/material-components/material-components-android) — Android platform and UI libraries.
- [CameraX](https://developer.android.com/training/camerax) and [Google ML Kit](https://developers.google.com/ml-kit) — camera and recognition capabilities.
- [Apache Commons Compress](https://commons.apache.org/proper/commons-compress/) and [XZ for Java](https://tukaani.org/xz/java.html) — archive handling.

Additional component notices and license information are maintained in [THIRD_PARTY_LICENSES.md](THIRD_PARTY_LICENSES.md).

## Maintainer

**Sujal Achari** — [@Suz41](https://github.com/Suz41)

Fishbowl is an independent community project and is not affiliated with, endorsed by, or sponsored by Jellyfin, Google, or Microsoft.

## License and copyright

<sup>SPDX-License-Identifier: GPL-3.0-only</sup>

Fishbowl's original project code is licensed under the **GNU General Public License, version 3 only (GPL-3.0-only)**. The complete, unmodified license text is in [LICENSE](LICENSE).

Copyright (C) 2026 Sujal Achari and Fishbowl contributors.

Third-party components retain their own copyright notices and licenses. The project-wide GPL notice does not replace or override those component-specific terms. See [THIRD_PARTY_LICENSES.md](THIRD_PARTY_LICENSES.md) for the available attribution and license information.

When redistributing a modified build, comply with the GPLv3 requirements, including providing the Corresponding Source where required and preserving applicable notices.
