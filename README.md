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
