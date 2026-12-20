<p align="center">
  <img src="art/fishbowl_logo.svg" width="112" height="112" alt="Fishbowl Logo" />
</p>

<h1 align="center">Fishbowl</h1>

<p align="center">
  Standalone Jellyfin Server host for ARM64 Android devices, executing directly on Android Bionic libc without root, containers, or virtualization.
</p>

<p align="center">
  <a href="https://github.com/Suz41/Fishbowl/actions/workflows/build.yml"><img src="https://img.shields.io/github/actions/workflow/status/Suz41/Fishbowl/build.yml?branch=release%2Fv1.4.11-beta.1&style=flat-square&logo=githubactions&logoColor=white&label=CI%20(v1.4.11-beta.1)" alt="CI Status" /></a>
  <a href="https://github.com/Suz41/Fishbowl/releases/tag/v1.4.10-beta.2"><img src="https://img.shields.io/badge/Latest%20Published%20Release-v1.4.10--beta.2-00A4DC?style=flat-square" alt="Latest Published Release" /></a>
  <a href="https://github.com/Suz41/Fishbowl/tree/release/v1.4.11-beta.1"><img src="https://img.shields.io/badge/Branch-release%2Fv1.4.11--beta.1-34D399?style=flat-square" alt="Target Branch" /></a>
  <a href="https://jellyfin.org"><img src="https://img.shields.io/badge/Jellyfin-12.4.0-9B59B6?style=flat-square&logo=jellyfin&logoColor=white" alt="Jellyfin 12.4.0" /></a>
  <a href="https://dotnet.microsoft.com"><img src="https://img.shields.io/badge/.NET-10.0.12%20ARM64-512BD4?style=flat-square&logo=dotnet&logoColor=white" alt=".NET 10.0.12" /></a>
  <a href="https://android.com"><img src="https://img.shields.io/badge/ABI-arm64--v8a%20%7C%20API%2021%2B-3DDC84?style=flat-square&logo=android&logoColor=white" alt="Android ARM64 API 21+" /></a>
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-GPL%20v3.0-F1C40F?style=flat-square" alt="License GPL v3.0" /></a>
</p>

> **Branch & Release Notice:** This README describes branch [`release/v1.4.11-beta.1`](https://github.com/Suz41/Fishbowl/tree/release/v1.4.11-beta.1) (`versionName "1.4.11-beta.1"`, `versionCode 101418` in `app/build.gradle`). The latest published GitHub release tag remains [`v1.4.10-beta.2`](https://github.com/Suz41/Fishbowl/releases/tag/v1.4.10-beta.2).

---

## Overview

Fishbowl packages and supervises a standalone Jellyfin Server instance inside an unprivileged Android application (`com.fishbowl.app`). On branch `release/v1.4.11-beta.1`, the app is dedicated solely to Jellyfin hosting, local media library management, diagnostics, and backups, using a pure-black OLED modular Kotlin and Java UI.

The bundled runtime archive (`app/src/main/assets/jellyfin-bootstrap.tar.xz.part_aa.xz` through `part_ac.xz`, verified by `jellyfin-bootstrap.tar.xz.sha256`) extracts into app-private storage and launches Jellyfin directly via `ProcessBuilder` with explicit environment variables and arguments.

---

## Key Features

- **Unprivileged ARM64 Execution:** Runs Jellyfin (`12.4.0`), Microsoft .NET (`10.0.12` Linux Bionic), and FFmpeg (`7.1.4-Jellyfin`) in standard Android user space without root or unlocked bootloaders.
- **Persistent Foreground Supervision:** `JellyfinServerService` runs as a `mediaPlayback` foreground service holding a `PARTIAL_WAKE_LOCK`, paired with `JellyfinController` single-process supervision and process-tree teardown.
- **Dashboard & Offline Library Cache:** Displays Movies and TV Series horizontal poster strips, watched ticks sorted to the end, poster actions, codec/stream details, and disk-cached snapshots when the server is stopped.
- **Focused Connected Device View:** Shows basic Jellyfin `/Sessions` client info alongside active playback codecs, `Direct` vs. `Transcoded` output resolution, transcoding pipelines, reasons, progress, and hardware acceleration.
- **Authenticated Library Sync & Watch-State Preservation:** Provisions a local `"FishBowl"` API key into `jellyfin.db`, runs storage-guarded Quick/Full scans, and preserves watch progress across deleted or re-added items using Jellyfin's native database, `[tmdbid-...]` tags, and `.nfo` sidecars.
- **Movie & TV Importer:** Supports multi-file selection, batch TV Series importing, TMDb metadata lookup, `MOVE`/`COPY` conflict handling, and auto-clearing recent session history.
- **Native MKV Container Repair:** Inspects EBML/Matroska `SeekHead` health and performs stream-copy remuxing (`-c copy`) with bundled FFmpeg/FFprobe, storage checks, post-remux verification, and explicit confirmation before replacing originals.
- **Backup & Reinstall Recovery:** Creates timestamped ZIP backups (`FishBowl_Backup_*.zip`) with WAL checkpointing, pre-restore snapshot rollback, optional periodic `JobScheduler` runs, SAF folder selection, and automatic discovery during fresh setup.
- **Android Integration:** Includes a Quick Settings tile (`FishbowlQuickSettingsTileService`), home screen widget (`FishbowlWidgetProvider`), Android TV launcher entry (`LEANBACK_LAUNCHER`), and in-app WebView (`JellyfinWebActivity`).

---

## Architecture

Fishbowl separates Android lifecycle/UI management from the native Jellyfin server process inside `com.fishbowl.app`:

```text
Fishbowl Android App (Kotlin + Java)
|-- UI & Navigation (FishbowlActivity)
|   |-- Home tab (HomeScreen, HomeJellyfinSections, HomeLibrarySnapshotCache, HomeImageCache)
|   |-- Logs tab (LogsScreen, BugReportHelper)
|   |-- Settings tab (SettingsScreen, StorageScreen, BackupScreen, AboutScreen)
|   `-- Dedicated Activities (all android:exported="false")
|       |-- JellyfinStorageActivity  -> Sync controls & Connected Displays entry
|       |-- DisplayProbeActivity     -> Local Android / LAN display & protocol probe
|       |-- DeviceDetailActivity     -> Connected device info, playback & transcoding
|       |-- MovieImportActivity      -> Movie & batch TV importer
|       |-- MkvRepairActivity        -> MKV SeekHead inspection & remuxing
|       `-- JellyfinWebActivity      -> Built-in Jellyfin web client wrapper
|-- Runtime & Process Layer
|   |-- install/ (Archives, ElfCheck, StagedInstall, RuntimeUpdater, Downloader)
|   |-- JellyfinBootstrapper -> Extracts split .tar.xz runtime & applies 12.4.0 patcher
|   |-- JellyfinController   -> Launches dotnet + jellyfin.dll on port 8096
|   `-- JellyfinServerService -> Foreground service & PARTIAL_WAKE_LOCK
|-- Jellyfin Data & Sync Layer
|   |-- JellyfinApiClient    -> REST client, API key provisioning & auth retry
|   |-- JellyfinLibrarySync  -> Quick/Full scan + StorageHealthChecker pre-flight
|   `-- PlaybackProgressSync -> Native UserData preservation (.nfo / tmdbid)
`-- Platform Services & Security
    |-- BackupRestoreManager, BackupDiscovery, BackupScheduler, FishbowlBackupJobService
    |-- FishbowlKeystoreCrypto (AndroidKeyStore AES-256-GCM)
    |-- FishbowlQuickSettingsTileService & FishbowlWidgetProvider
    `-- ProcessBuilder -> $PREFIX/lib/dotnet/dotnet jellyfin.dll --ffmpeg $PREFIX/opt/jellyfin/bin/ffmpeg
```

No separate companion automation daemons (such as Radarr, Sonarr, Prowlarr, Jackett, Transmission, Bazarr, Seerr, or Lidarr) exist on this branch.

---

## System Requirements

| Requirement | Specification (from source) |
| :--- | :--- |
| Architecture / ABI | `arm64-v8a` (64-bit ARM; only included ABI in `app/build.gradle`) |
| Minimum Android Version | Android 5.0 (API 21, `minSdkVersion=21`) |
| Target SDK | Android 9.0 (API 28, `targetSdkVersion=28`) |
| Compile SDK | API 36 (`compileSdkVersion=36`) |
| NDK Version | `29.0.14206865` |
| Install Location | Internal storage only (`android:installLocation="internalOnly"`) |

### Key Android Permissions

| Permission | Purpose |
| :--- | :--- |
| `INTERNET`, `ACCESS_NETWORK_STATE`, `CHANGE_WIFI_MULTICAST_STATE` | Local/LAN Jellyfin serving, API access, and multicast discovery for Connected Displays |
| `READ_EXTERNAL_STORAGE`, `WRITE_EXTERNAL_STORAGE`, `MANAGE_EXTERNAL_STORAGE` | Accessing shared storage media libraries, importer sources, MKV repair files, and backups |
| `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_MEDIA_PLAYBACK`, `WAKE_LOCK` | Keeping Jellyfin running reliably in the background with a `PARTIAL_WAKE_LOCK` |
| `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` | Guiding users to disable aggressive battery killing for uninterrupted streaming |
| `POST_NOTIFICATIONS` | Foreground server notification and password reset PIN notification |
| `REQUEST_INSTALL_PACKAGES` | In-app update installation via `UpdateManager` |
| `VIBRATE` | Tactile feedback |

---

## Installation

### Option 1: Latest Published Release (Pre-Release Tag)

Download `Fishbowl-v1.4.10-beta.2-release-universal.apk` from the latest published GitHub release:

- [`v1.4.10-beta.2`](https://github.com/Suz41/Fishbowl/releases/tag/v1.4.10-beta.2)

### Option 2: Build Branch `release/v1.4.11-beta.1` from Source

Branch `release/v1.4.11-beta.1` has not been published as a GitHub release tag. Build it directly using the steps in [Building from Source](#building-from-source).

---

## First-Time Setup

1. Install the APK and launch Fishbowl (`FishbowlActivity`).
2. `SetupScreen` displays a logo-first intro, animates runtime extraction from the bundled `jellyfin-bootstrap.tar.xz` parts into app-private storage, validates required binaries (`dotnet`, `jellyfin.dll`, `ffmpeg`), runs the single-pass `12.4.0` version patcher, shows all four permission rows directly in the dock, and transitions to an `INSTALLED` logo view when ready.
3. If an existing backup archive is detected under `/storage/emulated/0/FishbowlMedia/Backups/`, `BackupDiscovery` offers automatic recovery during setup.
4. Grant **All-Files Access** (`MANAGE_EXTERNAL_STORAGE` on Android 11+), **Notifications** (`POST_NOTIFICATIONS` on Android 13+), and set battery usage to **Unrestricted**.
5. Tap **Start Server** to launch Jellyfin on port `8096`.
6. Tap **Open Jellyfin** (or visit `http://localhost:8096` from a browser) to complete Jellyfin's initial admin/library onboarding inside `jellyfin.db`.

---

## Dashboard and Server Controls

Fishbowl uses a three-tab bottom navigation layout (`FishbowlActivity`):

- **Home (Tab 0):** Server status (`SERVER RUNNING` / `SERVER STOPPED`, uptime), right-aligned streaming endpoint rows (`DEFAULT`, LAN / USB Tether / Tailscale when available) and active `ACCOUNT` row (tap row to copy), shortcut buttons (`MOVIE IMPORTER`, `MEDIA STORAGE`, `OPEN JELLYFIN`), Movies and TV Series strips, conditional `CONNECTED DEVICES` and `NOW PLAYING` sections, and a bottom control dock with a dynamic primary button (`START SERVER` / `RESTART SERVER`), `SCAN LIBRARY`, and `STOP`.
- **Logs (Tab 2):** Minimal live current-session Jellyfin log stream (`LogsScreen`, does not load old disk logs on launch) with `ALL`, `ERR`, `WRN`, and `INF` filters, `AUTO` / `MANUAL` auto-scroll toggle, `COPY`, and `CLEAR`.
- **Settings (Tab 3):** Grouped into `GENERAL` (`Start on App Launch`, Quick Settings Tile shortcut), `SYSTEM` (Storage breakdown via `StorageScreen`, Permissions & Survival, Accounts & Passwords with PBKDF2-SHA512 writes into `jellyfin.db`, Backup & Restore via `BackupScreen`), `MEDIA & PLAYBACK` (Playback & Codecs reference, Movie & TV Importer preferences), and `APP` (Updates via `UpdateManager`, About via `AboutScreen`).

Additional controls:

- **Quick Settings Tile (`FishbowlQuickSettingsTileService`):** Toggle Jellyfin and inspect live state from the Android notification shade; long-press opens Fishbowl (`QS_TILE_PREFERENCES`).
- **Home Screen Widget (`FishbowlWidgetProvider`):** Quick status display and control outside the main app.

---

## Connected Devices

On the home screen, **Connected Devices** and **Now Playing** remain hidden until Jellyfin reports active sessions or playback. Internal Fishbowl REST polling sessions (`fishbowl-android-host`) are filtered out. Tapping any connected client opens `DeviceDetailActivity`.

Fishbowl strictly separates telemetry sources and does not conflate the Android host phone with remote Jellyfin clients:

| Category | Source in Fishbowl | Included in `DeviceDetailActivity`? |
| :--- | :--- | :--- |
| **Jellyfin-reported client information** | Jellyfin `/Sessions` (device name, client app/version, user, connection type, IP address, status, last activity) | Yes (`DEVICE INFO`) |
| **Active playback & stream information** | Jellyfin `/Sessions` `NowPlayingItem` (plus `/Users/{id}/Items/{itemId}` when `mediaStreams` is empty) | Yes (`PLAYBACK & TRANSCODING`) |
| **Transcoding information** | Jellyfin `/Sessions` `PlayState` and `TranscodingInfo` | Yes (`TRANSCODING` subsection) |
| **Local Android host hardware information** | `AndroidLocalDeviceInspector` (`MediaCodecList`, `DisplayManager`, `AudioManager` on the phone running Fishbowl) | No (only used in **Media Storage -> Connected Displays** / analyzer paths) |
| **Remote client physical hardware** (CPU, RAM, GPU, storage, physical panel specs) | Not exposed by Jellyfin `/Sessions`; Fishbowl does **not** remotely inspect client CPU, RAM, GPU, or storage | No |

Note on **Media Storage -> Connected Displays** (`DisplayProbeActivity`): This separate tool inspects local Android external/wireless display sinks (`DisplayManager`, `AudioManager`, `MediaCodecList`) and performs best-effort LAN discovery (`SSDP/UPnP/DLNA` ConnectionManager `GetProtocolInfo`, Samsung Tizen `:8001/api/v2/`, Roku ECP `:8060/query/device-info`, Google Cast / Android TV `:8008/setup/eureka_info`) across Wi-Fi and hotspot interfaces. It is isolated from `DeviceDetailActivity` and does not populate remote client hardware rows there.

---

## Playback and Transcoding Diagnostics

`DeviceDetailActivity` uses a single background daemon thread (`fishbowl-device-playback`) to query Jellyfin `/Sessions` and item stream metadata, with a manual `REFRESH` button and an admin-only `TERMINATE SESSION` action.

### Displayed Fields

- **Idle or Disconnected State:** Displays `Nothing Playing` with an `Idle` or `Disconnected` pill.
- **Active or Paused State:**
  - Media title, `PLAYING` / `PAUSED` badge, `position / duration`, and horizontal progress bar.
  - `Playback Method` (`Direct Play`, `Direct Stream`, or `Transcoding`).
  - `Container`, `Video Codec`, `Source Resolution`, `Output Resolution`, `Video Bitrate`, `Frame Rate`, and `Bit Depth / HDR`.
  - `Audio Codec`, `Audio Channels`, and `Audio Bitrate`.
  - `Subtitle Track` and `Subtitle Format`.
  - **Transcoding subsection:** `Stream Verdict`, `Video Pipeline`, `Audio Pipeline`, `Subtitle Pipeline`, optional `HW Acceleration`, optional `Transcoding Progress`, optional `Transcode Output`, and `Transcoding Reason`.
- **Direct vs. Transcoded Output Resolution:** `JellyfinPlaybackDetector` checks `TranscodingInfo.isVideoDirect == true` before checking `playMethod == "transcode"`, so audio-only transcodes with video copied directly accurately report `(Direct)` instead of `(Transcoded)`.
- **Temporary API Failure Fallback:** If `/Sessions` fails temporarily, the last saved `JellyfinPlaybackInfo` from `DeviceCapabilityStore` is displayed with a warning banner (`Cached`).

---

## Media Library Management

- **Home Library Strips:** Movies and TV Series render in horizontal rows with rounded poster clipping, watched items sorted after unwatched items with a green checkmark badge, and contextual actions (**View Item Details**, **Refresh Metadata**, **Change Poster**, and admin-checked **Delete**).
- **Item Details:** Focuses on technical media details (container, video quality/codec/profile/bit depth/HDR, bitrate, frame rate, file size, duration, audio tracks, subtitle tracks, and file path).
- **Offline Snapshot & Poster Cache:** `HomeLibrarySnapshotCache` stores library snapshots atomically on disk and `HomeImageCache` caches posters locally so previously synced items and details remain viewable when Jellyfin is stopped.
- **Authenticated Library Sync (`JellyfinLibrarySync`):** Accessible via **Scan Library** on the Home dock and **Media Storage** (`JellyfinStorageActivity`).
  - **Quick Scan:** Diffs directory snapshots (skipping symlinks, `.quarantine`, `.fishbowl_quarantine`, `.thumbnails`, `.staging`), reconciles missing DB rows, and sends batched `POST /Library/Media/Updated` notifications.
  - **Full Scan:** Runs `StorageHealthChecker.auditStorage` pre-flight checks (blocking unmounted drives, revoked permissions, or SAF-only paths unless confirmed), calls `POST /Library/Refresh`, and polls `GET /ScheduledTasks` progress.
- **Playback Progress Preservation (`PlaybackProgressSync`):** Tracks and restores watch state using Jellyfin's native `Users`, `BaseItems`, `BaseItemProviders`, and `UserData` tables alongside `[tmdbid-...]` tags and `.nfo` sidecars, with per-user isolation, edition/cut suffixes, and timestamp recency guards.

---

## Movie and TV Importer

`MovieImportActivity` (`com.fishbowl.app.importer`) imports local downloads into the configured Jellyfin library folders:

- Uses `OpenMultipleDocuments` multi-file selection with checkboxes, `SELECT ALL`, and batch import controls.
- Defaults multi-import confirmation dialogs to TV Series mode with shared series name/year, bulk season override, editable per-episode season/episode numbers, live destination preview, shared `MOVE`/`COPY` mode, and conflict handling.
- Supports filename parsing (`MovieFilenameParser`) and optional TMDb metadata lookup (`TmdbMetadataProvider`).
- Writes `[tmdbid-<id>]` folder names and `.nfo` sidecars (`MovieImportManager`) to assist Jellyfin matching and watch-state preservation.
- Keeps recent session display history in memory (`MovieImportJournal.sessionRecords`) so it clears automatically on fresh open/exit while preserving persistent duplicate-import tracking.
- Provides a direct **REPAIR MKV CONTAINER** shortcut launching `MkvRepairActivity`.

---

## MKV Repair

`MkvRepairActivity` (`com.fishbowl.app.repair`) uses Fishbowl's bundled FFmpeg and FFprobe binaries (`7.1.4-Jellyfin` under `$PREFIX/opt/jellyfin/bin/`) to inspect and remux damaged Matroska containers without re-encoding (`-c copy`):

- **EBML/Matroska Inspection (`MatroskaSeekHeadInspector`):** Performs bounded header scanning to detect missing `SeekHead`, missing `Info` / `Tracks` / `Cues` entries, nested `SeekHead` loops, and invalid element offsets.
- **Adaptive Stream-Copy Modes (`MkvRepairEngine`):**
  - `BASELINE`: `-map 0 -c copy -map_metadata 0 -map_chapters 0 -reserve_index_space 200k`
  - `CUES_TO_FRONT`: Moves `Cues` to the front (`-cues_to_front`) when primary remux leaves `SeekHead` unhealthy or fails verification.
  - `SAFE_GENPTS_SKIP_DATA`: Adds `-fflags +genpts` and skips unsupported data streams when timestamp warnings or incompatible data streams are detected.
- **Safety Safeguards:** Pre-checks free storage via `StatFs`, enforces a 45-minute timeout, deletes partial outputs on cancel/failure, verifies post-remux stream counts/codecs and `SeekHead` health, and never overwrites the original file unless the user explicitly confirms **Replace Original**.

---

## Backup and Restore

`BackupRestoreManager`, `BackupDiscovery`, and `BackupScheduler` handle portable ZIP backups (`FishBowl_Backup_*.zip`) containing a manifest (`fishbowl_backup_meta.json`):

- **Default Storage Location:** `/storage/emulated/0/FishbowlMedia/Backups/` (with legacy check for `FishBowl_Backups` and optional user-selected SAF folder).
- **Consistency & Safety:** Optionally stops Jellyfin for consistent snapshots, runs SQLite WAL checkpointing, ignores empty stale `-wal`/`-shm` files, skips transient folders (`cache`, `logs`, `temp`, `mediacover`, `backups`, `update`), keeps `DEFAULT_RETENTION_COUNT = 5` archives by default, and writes a pre-restore rollback journal (`backup_prerestore_snapshot_*`) so interrupted restores roll back cleanly on next check.
- **Scheduled Backups:** Uses Android `JobScheduler` (`FishbowlBackupJobService`, `JOB_ID = 4108`, minimum interval 6 hours) with `.setPersisted(false)` to avoid requiring `RECEIVE_BOOT_COMPLETED`.
- **Reinstall Recovery:** `BackupDiscovery` automatically locates backups in shared storage during fresh setup after uninstall/reinstall.

---

## Storage Structure

### App-Private Runtime Paths (`AppPaths.kt`)

Base directory: `/data/data/com.fishbowl.app/files/`

```text
files/
|-- usr/                          # $PREFIX
|   |-- bin/
|   |-- lib/
|   |   |-- dotnet/dotnet         # Microsoft .NET 10.0.12 Bionic runtime
|   |   `-- jellyfin/             # Jellyfin Server 12.4.0 assemblies
|   |-- opt/jellyfin/
|   |   |-- bin/ffmpeg            # Bundled FFmpeg 7.1.4-Jellyfin
|   |   |-- bin/ffprobe           # Bundled FFprobe
|   |   `-- lib/                  # FFmpeg shared libraries
|   |-- etc/tls/cert.pem          # TLS CA bundle for .NET outbound HTTPS
|   `-- tmp/                      # TMPDIR for Jellyfin/.NET
`-- home/                         # $HOME
    |-- .config/jellyfin/         # Jellyfin configDir
    |-- .local/share/jellyfin/    # Jellyfin dataDir (data/jellyfin.db)
    `-- .cache/jellyfin/transcodes/
```

### Shared Storage Media Root (`MediaStorageManager.java`)

Default root: `/storage/emulated/0/FishbowlMedia/`

```text
/storage/emulated/0/FishbowlMedia/
|-- Movies/       # Movie library
|-- TV/           # TV series library
|-- Music/        # Audio library
|-- Books/        # Books library
|-- Other/        # Other media files
|-- Downloads/    # Download staging directory
|-- Backups/      # FishBowl_Backup_*.zip archives
`-- .quarantine/  # Non-destructive orphan quarantine (7-day retention)
```

---

## Network and Service Endpoints

| Service | Port | Runtime | Launch Arguments / Binding |
| :--- | :--- | :--- | :--- |
| **Jellyfin Core** | `8096` | .NET `10.0.12` ARM64 (`lib/dotnet/dotnet`) | `--nonetchange --ffmpeg <ffmpeg> --datadir <data> --configdir <config> --cachedir <cache> --logdir <logs>` |

- Local health checks in `JellyfinController` poll `http://127.0.0.1:8096/system/info/public` and `http://127.0.0.1:8096/health`.
- `NetworkUtils` resolves active LAN, USB tether, and Tailscale URLs on port `8096` for display on the Home screen.
- `app/src/main/res/xml/network_security_config.xml` permits cleartext HTTP for local/LAN streaming while relying on system trust anchors for HTTPS.

---

## Privacy and Security

- **Local-First Execution:** No Fishbowl cloud backend or telemetry service exists in this repository.
- **Credential Encryption:** `FishbowlKeystoreCrypto` uses Android Keystore-backed `AES/GCM/NoPadding` (12-byte GCM IV) to protect stored secrets.
- **Jellyfin Account Security:** Local password resets in `SettingsScreen` hash new passwords with `PBKDF2-SHA512` directly into `jellyfin.db`.
- **Android Backup & Component Exposure:** `android:allowBackup="false"` prevents cloud app-data backup. Internal activities (`JellyfinStorageActivity`, `MovieImportActivity`, `JellyfinWebActivity`, `MkvRepairActivity`, `DeviceDetailActivity`, `DisplayProbeActivity`), `JellyfinServerService`, `FishbowlBackupJobService`, and `CopyPinReceiver` are declared `android:exported="false"`.
- **API Key Handling:** `JellyfinApiClient` provisions a local `"FishBowl"` API key into `jellyfin.db` for authenticated sync calls; session serialization passed to `DeviceDetailActivity` omits tokens (`serializeSessionInfoNonSensitive`).
- **Reporting Vulnerabilities:** See [`SECURITY.md`](SECURITY.md).

### Disclosures

- **Lawful Media Policy:** Fishbowl is a local personal media server utility for hosting Jellyfin on Android. It does not host, provide, index, download, or distribute copyrighted media or unlawful content. Users are solely responsible for compliance with applicable copyright laws.
- **AI-Assisted Development:** Architecture, code changes, refactoring, bug fixes, and documentation in this repository are developed with AI assistance (including Google DeepMind Antigravity and Gemini CLI) and reviewed against repository code and automated tests.

---

## Building from Source

Toolchain used by this repository (`gradle/wrapper/gradle-wrapper.properties`, `build.gradle`, `.github/workflows/build.yml`):

- **JDK:** 17 (Temurin in CI)
- **Gradle Wrapper:** `9.5.1`
- **Android Gradle Plugin:** `8.13.2`
- **Kotlin:** `2.1.20`
- **NDK:** `29.0.14206865`
- **Compile / Target / Min SDK:** `36` / `28` / `21`

```bash
# Clone branch release/v1.4.11-beta.1
git clone -b release/v1.4.11-beta.1 https://github.com/Suz41/Fishbowl.git
cd Fishbowl

# Compile Kotlin & Java (matches CI)
./gradlew :app:compileDebugKotlin :app:compileDebugJavaWithJavac

# Run unit tests (Robolectric + JUnit 4)
./gradlew testDebugUnitTest

# Generate Android Lint HTML/XML report
./gradlew :app:lintDebug

# Build debug APK (arm64-v8a split by default)
./gradlew assembleDebug

# Validate release build compilation without production keystore
./gradlew assembleRelease -PvalidateReleaseCompilation=true
```

### Release Signing Notes

In CI, `app/build.gradle` refuses to fall back silently to `testkey_untrusted.jks` for release builds unless `FISHBOWL_RELEASE_KEYSTORE_PATH` is configured or `-PvalidateReleaseCompilation=true` (or `FISHBOWL_VALIDATE_RELEASE`) is supplied for compilation validation only. Production signing uses:

- `FISHBOWL_RELEASE_KEYSTORE_PATH`
- `FISHBOWL_RELEASE_KEY_ALIAS`
- `FISHBOWL_RELEASE_STORE_PASSWORD`
- `FISHBOWL_RELEASE_KEY_PASSWORD`

---

## Troubleshooting

`HomeScreen` surfaces categorized diagnostics matching common runtime failures:

- **STORAGE FULL:** Free internal storage before launching or importing (triggered below 50 MB available or full-storage errors).
- **PORT IN USE:** Another process is holding TCP port `8096`. Stop the conflicting process or restart Fishbowl; `JellyfinController` attempts to reclaim orphaned Jellyfin processes before launch.
- **CRASH LOOP:** Inspect the **Logs** tab (`LogsScreen`) and share diagnostics using `BugReportHelper`.
- **SETUP ERROR:** Check that all bundled runtime binaries (`dotnet`, `jellyfin.dll`, `ffmpeg`) finished extracting and try re-running setup.
- **STOPPED BY ANDROID:** Disable battery optimization / set **Unrestricted** battery usage and allow autostart in device settings.
- **STARTUP ISSUE:** Wait for database migration on first launch or after restoring a backup; `JellyfinController` logs port listening and `/system/info/public` health-check timeouts.

---

## Known Limitations

- **Unpublished Beta Branch:** `app/build.gradle` on `release/v1.4.11-beta.1` specifies `versionName "1.4.11-beta.1"` (`versionCode 101418`), while the latest published GitHub release tag remains `v1.4.10-beta.2`.
- **ABI Support:** Only `arm64-v8a` is packaged and supported.
- **Target SDK 28:** `targetSdkVersion` is intentionally pinned at `28` (Android 9) for executing bundled binaries inside app-private storage.
- **FFmpeg Hardware Acceleration:** Although the Settings screen's static reference row displays `MediaCodec / ARM64 NEON`, `TranscodingDiagnostics` inspects `ffmpeg -hwaccels` dynamically and notes that native MediaCodec hardware acceleration may not be compiled into the upstream bundled FFmpeg build.
- **No Remote Client Hardware Inspection:** Fishbowl cannot read CPU, RAM, GPU, storage, or physical display specs from remote Jellyfin clients via `/Sessions`.
- **Cleartext Traffic Scope:** `network_security_config.xml` sets `cleartextTrafficPermitted="true"` on `<base-config>` rather than restricting cleartext strictly to loopback/LAN subnets.
- **Scheduled Backup Persistence:** `BackupScheduler` uses `.setPersisted(false)` to avoid `RECEIVE_BOOT_COMPLETED`, so periodic `JobScheduler` backups (6-hour minimum interval) do not auto-reschedule across device reboots until Fishbowl runs again.
- **Gradle ABI Split Evaluation:** In `app/build.gradle`, `splits.abi.enable` checks `gradle.startParameter.taskNames` for `"Debug"` globally across variants, so running `assembleDebug` and `assembleRelease` in the same Gradle invocation produces an `arm64-v8a` split filename for Release instead of a universal APK.
- **Lint Configuration:** `abortOnError false` and `checkReleaseBuilds false` are configured in Gradle, so `:app:lintDebug` generates reports without blocking builds on existing findings.
- **Runtime Version Patching:** `JellyfinBootstrapper` performs single-pass patching of bundled runtime metadata tokens (`12.3` -> `12.4.0`) during initialization.
- **Legacy Identifiers:** `MediaStorageManager.java` still retains unused folder-name constants (`SUB_DOWNLOADS_RADARR`, `SUB_DOWNLOADS_SONARR`, `SUB_DOWNLOADS_TORRENTS`) and `JellyfinWebActivity.java` contains a stale comment mentioning Radarr/Sonarr, though neither service exists on this branch.

---

## License and Acknowledgements

- **License:** Licensed under the [GNU General Public License v3.0 (GPLv3)](LICENSE). See [`THIRD_PARTY_LICENSES.md`](THIRD_PARTY_LICENSES.md) for upstream notices and attributions.
- **Project Status:** Independent community project, not affiliated with, endorsed by, or sponsored by Jellyfin, Microsoft, Termux, or Google LLC.
- **Author & Maintainer:** Sujal Achari ([@Suz41](https://github.com/Suz41)).

### Upstream Components

- **[Jellyfin Project](https://jellyfin.org):** Media server core (`v12.4.0`, GPL v2.0).
- **[Microsoft .NET](https://dotnet.microsoft.com):** Linux Bionic ARM64 runtime (`v10.0.12`, MIT License).
- **[FFmpeg](https://ffmpeg.org):** Media inspection, remuxing, and transcoding (`7.1.4-Jellyfin`, LGPL v2.1+ / GPL v2.0+).
- **[Termux Project](https://termux.dev):** Foundational Android userland and POSIX execution tooling.
