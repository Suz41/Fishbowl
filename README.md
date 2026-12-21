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
  <img src="https://img.shields.io/badge/Version-1.4.11--beta.1-orange?style=flat-square" alt="Version 1.4.11 beta 1">
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-GPL--3.0-blue?style=flat-square" alt="GPL 3.0 license"></a>
</p>

> **Development branch:** This README describes `test/opt`. The Android project currently declares version `1.4.11-beta.1` (version code `101418`). This branch is under development and is not a published stable release. The latest published release referenced by this repository is [v1.4.10-beta.2](https://github.com/Suz41/Fishbowl/releases/tag/v1.4.10-beta.2).

## What is Fishbowl?

Fishbowl packages and manages a Jellyfin Server installation inside an Android application. It uses an ARM64 runtime built for Android's Bionic environment and launches the server as an app-managed process.

The goal is straightforward: turn a compatible Android phone or tablet into a personal media server that can be accessed from browsers and Jellyfin clients on your local network.

Fishbowl is an independent project. It is not an official Jellyfin app and is not affiliated with or endorsed by the Jellyfin project.

## Features

- **Standalone server:** Runs Jellyfin directly on Android without root, Docker, or virtualization.
- **Server controls:** Start, stop, and restart the server from the app, with foreground-service supervision and crash recovery.
- **Local and LAN access:** Open Jellyfin on the device or connect from supported clients on your network.
- **Media library tools:** Import movies and TV episodes, scan libraries, and manage media stored on the device.
- **Playback diagnostics:** Inspect connected sessions, playback methods, stream details, and transcoding information reported by Jellyfin.
- **Media repair:** Inspect Matroska files and remux supported files with stream copy, without re-encoding.
- **Backup and restore:** Create and restore Fishbowl data backups, with recovery support during setup.
- **Dashboard caching:** Keep previously loaded library information and artwork available when the server is stopped.
- **Android integration:** Includes a foreground service, Quick Settings tile, home-screen widget, and Android TV launcher support.

This branch focuses on hosting Jellyfin. It does not include or run companion services such as Radarr, Sonarr, Prowlarr, Jackett, Transmission, Bazarr, Seerr, or Lidarr.

## Changes since v1.4.10-beta.2

This section documents changes across the `test/opt` development line after the v1.4.10-beta.2 baseline. Items are attributed to the development line where applicable; they should not be read as features already present in v1.4.10-beta.2.

### 1. Java and Kotlin hybrid architecture

- **Kotlin added alongside Java:** Integrated Kotlin 2.1.20 and the Android Kotlin Gradle plugin. Existing Java components and the Termux/Bionic runtime remain in place; this is an incremental migration, not a complete rewrite.
- **Shared core packages:** Added dedicated `core`, `services`, `diagnostics`, `process`, `storage`, and `ui` packages to separate application configuration, lifecycle rules, monitoring, process results, storage outcomes, and presentation logic.
- **Typed runtime configuration:** Added an immutable `RuntimeConfig` model for shared application constants, default ports, and concurrency limits.
- **Structured operation results:** Added typed result models for service lifecycle and storage operations. Service operations can explicitly report `Success`, `Failure`, or `Skipped` instead of relying only on loosely interpreted strings or booleans.
- **Java/Kotlin interoperability:** Added a bridge and automated tests to verify that Java code can call Kotlin APIs and Kotlin code can consume existing Java utilities.

### 2. Service lifecycle and process execution

- **Explicit lifecycle contracts:** Added service lifecycle and registry interfaces defining start, stop, restart, state inspection, service discovery, and status reporting. This gives service management a consistent contract.
- **Bounded lifecycle executor:** Replaced the cached, effectively unbounded worker model with a bounded thread pool configured for 2–4 lifecycle workers and a queue capacity of 64 tasks. This limits thread growth and reduces memory spikes when multiple operations are requested together.
- **Separate process-I/O workers:** Long-running stdout/stderr readers and blocking process-wait operations run in a dedicated process-I/O executor. Lifecycle workers therefore remain available for short start/stop/readiness operations instead of being occupied by continuous output streams.
- **Duplicate-operation protection:** Start and stop requests are guarded during state transitions. Repeated requests are deduplicated or rejected cleanly rather than launching duplicate processes or competing lifecycle operations.
- **Executor cleanup:** Added explicit shutdown handling so worker threads can be released during teardown and restart, reducing the risk of thread leaks.
- **Structured process information:** Added `ProcessResult` to represent exit status, standard output, standard error, and execution duration in a consistent form.

### 3. Multi-stage service health monitoring

- **More than a process check:** A running process or open TCP port is not treated as proof that Jellyfin is ready. The health monitor separately evaluates process state, port occupancy, HTTP responsiveness, and API readiness.
- **HTTP response validation:** The beta.2 health-check implementation validates HTTP response codes; documented accepted readiness responses include 200–399, 401, and 409. This avoids reporting a service as healthy merely because something has bound the port.
- **Eight lifecycle states:** Added a granular service-health state model and immutable health snapshots so the app can represent different stages of startup, readiness, failure, and shutdown instead of reducing everything to a binary running/stopped state.
- **Credential-aware readiness checks:** API credentials are supplied through request headers for health/API checks rather than being embedded in URL query strings.
- **Faster optimized polling:** The optimized development line documents a 200 ms health-check polling interval to make state changes visible more quickly while the service is starting.

### 4. Network and LAN address detection

- **One network-resolution path:** Added `NetworkUtils` and routed LAN address display and service/widget address lookups through a shared implementation instead of several independent interface-enumeration methods.
- **Interface prioritization:** The resolver prioritizes Wi-Fi interfaces (`wlan*`), then USB/Ethernet-style interfaces (`rndis*`, `usb*`, `eth*`), followed by hotspot interfaces (`ap*`, `softap*`).
- **Avoids misleading addresses:** Cellular interfaces such as `rmnet*`, `ccmni*`, and `pdp*), along with virtual/tunnel interfaces such as `tun*`, Tailscale, and dummy interfaces, are filtered out of the preferred LAN-address result.
- **Consistent display and access:** The same resolved LAN address is used by the main app, Jellyfin server service, and home-screen widgets, reducing inconsistent URLs across the UI.

### 5. Android foreground-service and widget reliability

- **Modern widget launch behavior:** Home-screen widgets now use `PendingIntent.getForegroundService()` when starting the Jellyfin foreground service.
- **Android background restrictions:** This addresses the documented `ForegroundServiceStartNotAllowedException` risk on newer Android versions when a widget attempts to start the server using an ordinary service intent.
- **Shared network handling:** Widget address handling also uses the centralized network resolver, keeping the displayed connection information aligned with the main app.

### 6. Resource monitoring and diagnostics (`test/opt`)

This monitoring work belongs to the `test/opt` development line; it should not be attributed to the v1.4.10-beta.2 release.

- **System resource snapshots:** Adds a structured snapshot model with calculated memory utilization, storage metrics, and active-service information.
- **RAM monitoring:** Samples memory usage and exposes utilization as a percentage for diagnostics.
- **Storage monitoring:** Tracks available storage and storage thresholds so low-space conditions can be identified.
- **Thermal monitoring:** Samples device thermal status to provide visibility into heat-related operating conditions.
- **Dashboard presentation helper:** Extracts service brand-color selection, status-badge presentation, OLED-oriented status styling, and byte formatting into `DashboardPresenter`. This removes presentation-specific formatting from the main activity and makes it easier to maintain.

### 7. API-key handling and Seerr integration

- **Header-based API-key transmission:** The beta.2 modernization moved API-key checks from URL query parameters to the `X-Api-Key` request header. Query-string credentials can be copied into URLs, logs, browser history, and diagnostic traces; header-based transmission reduces that exposure.
- **Copyable Seerr API key:** Added a UI control to copy the configured Seerr API key without manually exposing or retyping it.
- **Diagnostics cleanup:** The diagnostics area was streamlined as part of the same UI maintenance work.

### 8. Runtime installation and extraction performance

- **Skip redundant companion package downloads:** Setup checks whether a companion Debian package is already installed before downloading its archive again. This avoids unnecessary network transfer and repeated setup work.
- **Larger extraction buffers:** Archive extraction buffers were increased from 8 KB to 64 KB and 128 KB in the documented modernization work, reducing small-buffer overhead during unpacking.
- **Repeat-launch fast path:** The optimized development work adds a check for the runtime marker and required binaries. When the existing runtime is already present, Fishbowl can bypass unnecessary setup/extraction work rather than treating every launch like a first installation.
- **Startup profiling:** Startup timing instrumentation was added to help identify slow launch stages and measure optimization work. Profiling is diagnostic; it does not itself guarantee a particular startup time.

### 9. Playback and Now Playing workflow

- **Playback synchronization fast path:** The optimized development work adds a fast path for playback synchronization to avoid repeating unnecessary work when the relevant playback state is already available.
- **Cached API-key validation:** Reuses a previously validated API-key result where appropriate instead of repeatedly performing the same validation during the workflow.
- **Now Playing interface updates:** The Now Playing presentation was updated to improve the in-app view of active playback.
- **Notification presentation:** The related playback notification presentation was also updated so the notification and in-app playback surface remain aligned.
- **Mobile encoding defaults:** Encoding defaults were adjusted for mobile-device usage. Actual playback and transcoding behavior still depends on the source media, selected client, codec support, and device capability.

### 10. Build pipeline, tests, and engineering documentation

- **Joint Kotlin/Java compilation:** The build workflow compiles Kotlin and Java together, checking that the mixed-language application remains buildable.
- **Interoperability tests:** Added tests for Java-to-Kotlin and Kotlin-to-Java calls.
- **Lifecycle contract tests:** Added automated coverage for lifecycle result models, service states, and health-monitor behavior. Resource-monitoring coverage belongs to the `test/opt` development work and should be checked against that branch's current tests.
- **Staged lint checks:** Added Android lint configuration and CI quality-gate steps. Lint configuration is staged; it should not be interpreted as proof that every lint warning is currently treated as a build failure.
- **Architecture documentation:** Added engineering documentation covering the hybrid architecture, Termux boundaries, concurrency rules, health states, dependencies, upstream components, testing commands, and diagnostic procedures.
- **Upstream and dependency records:** Added references for upstream components, versions, patch-maintenance policy, and dependency inventory.

### 11. Verification recorded for v1.4.10-beta.2

The beta.2 engineering report records the following verification results:

- Gradle help/build configuration completed successfully.
- Java/Kotlin interoperability unit tests passed.
- Service lifecycle contract unit tests passed.
- Debug ARM64 APK assembly completed successfully.
- In-place installation over beta.1 succeeded using `adb install -r`.
- The app launched on an ARM64 Vivo/iQOO device running Android 16 (API 36), with the application process remaining active and no startup crash reported.
- The upgrade preserved Jellyfin configuration, companion XML files, and the existing Termux/Bionic runtime tree without requiring app-data removal or runtime re-extraction.
- The bytecode target remained Java 8, consistent with the project's Android API 21 minimum.

These are results recorded by the beta.2 engineering report, not a statement that the current `test/opt` branch has just rerun every test. Check the Actions tab and the current build output for the latest CI status.

## Requirements

| Requirement | Details |
|---|---|
| Device architecture | ARM64 (`arm64-v8a`) |
| Minimum Android | Android 5.0 (API 21) |
| Target Android SDK | API 28 |
| Compile SDK | API 36 |
| NDK | `29.0.14206865` |
| Install location | Internal storage |

Only ARM64 devices are supported by the current build configuration. Actual performance depends on the device's CPU, memory, storage speed, Android background-process restrictions, and media being served or transcoded.

## Getting started

1. Download the APK from the [Releases](https://github.com/Suz41/Fishbowl/releases) page.
2. Install Fishbowl and open it.
3. Complete the initial runtime setup and grant the permissions requested by Android.
4. Allow unrestricted battery usage if your device aggressively stops background apps.
5. Start the Jellyfin Server from the Home screen.
6. Open Jellyfin in Fishbowl, or connect from another device using the address and port shown in the app.

The default Jellyfin HTTP port is `8096`.

**Important:** Keep the app's data intact if you want to preserve the installed runtime, Jellyfin configuration, database, and media-server settings. Create a backup before reinstalling or clearing app data.

## Building from source

### Build environment

- JDK 17
- Gradle Wrapper 9.5.1
- Android Gradle Plugin 8.13.2
- Kotlin 2.1.20
- Android NDK 29.0.14206865

### Clone the development branch

```bash
git clone --branch test/opt https://github.com/Suz41/Fishbowl.git
cd Fishbowl
```

### Build and test

On Linux or macOS:

```bash
chmod +x gradlew

# Compile Kotlin and Java
./gradlew :app:compileDebugKotlin :app:compileDebugJavaWithJavac

# Run unit tests
./gradlew testDebugUnitTest

# Run Android Lint
./gradlew :app:lintDebug

# Build the debug APK
./gradlew assembleDebug

# Validate release compilation (not a production-signed release)
./gradlew assembleRelease -PvalidateReleaseCompilation=true
```

The debug APK is generated under:

```
app/build/outputs/apk/debug/
```

The release validation build is for checking compilation only. A production release must be signed with the project's configured release keystore. Do not distribute a validation APK as a production release.

## Project structure

The Android application is primarily written in Kotlin and Java.

- `app/src/main/java/` — application, server lifecycle, Jellyfin API, UI, media tools, and diagnostics.
- `app/src/main/res/` — Android layouts, drawables, resources, and configuration.
- `app/src/main/assets/` — bundled runtime and bootstrap assets.
- `app/src/test/` — unit tests.
- `.github/workflows/` — GitHub Actions build workflow.

## Privacy and security

- Fishbowl is designed to run locally on the Android device. This repository does not describe a Fishbowl-hosted cloud service.
- Jellyfin access and network exposure depend on the server and network configuration chosen by the user.
- Keep your device, Jellyfin account, backups, and network access secure.
- Do not expose the Jellyfin port directly to the public internet unless you understand and have configured the necessary network security.
- Report security issues privately using the instructions in [SECURITY.md](SECURITY.md).

## Credits and acknowledgements

Fishbowl is built on the work of many open-source projects and their maintainers. Thank you to the developers and contributors who make these tools available.

- **[Jellyfin](https://jellyfin.org/)** — the free software media server at the core of Fishbowl.
- **[Termux](https://termux.dev/) and [termux-packages](https://github.com/termux/termux-packages)** — Android userland packages and foundational runtime work.
- **[Microsoft .NET](https://dotnet.microsoft.com/)** — the .NET runtime used by the server.
- **[Jellyfin FFmpeg](https://github.com/jellyfin/jellyfin-ffmpeg)** — media probing, remuxing, and transcoding tools.
- **[AndroidX](https://developer.android.com/jetpack/androidx)** and **[Material Components](https://github.com/material-components/material-components-android)** — Android UI and platform libraries.
- **[CameraX](https://developer.android.com/training/camerax)** and **[Google ML Kit](https://developers.google.com/ml-kit)** — camera, text-recognition, and barcode-scanning capabilities.
- **[Apache Commons Compress](https://commons.apache.org/proper/commons-compress/)** and **[XZ for Java](https://tukaani.org/xz/java.html)** — archive handling.

Additional component notices, upstream source references, and license information are maintained in [THIRD_PARTY_LICENSES.md](THIRD_PARTY_LICENSES.md).

### Project maintainer

**Sujal Achari** — [@Suz41](https://github.com/Suz41)

Fishbowl is an independent community project and is not affiliated with, endorsed by, or sponsored by Jellyfin, Google, or Microsoft.

## License

Fishbowl is licensed under the [GNU General Public License v3.0](LICENSE).

See [THIRD_PARTY_LICENSES.md](THIRD_PARTY_LICENSES.md) for third-party notices and component licensing details.
