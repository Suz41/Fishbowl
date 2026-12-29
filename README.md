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
  <a href="https://github.com/Suz41/Fishbowl/releases/tag/v1.5.0-beta.2"><img src="https://img.shields.io/badge/Pre--Release-v1.5.0--beta.2-00A4DC?style=flat-square" alt="v1.5.0-beta.2 Pre-Release" /></a>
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

**Latest Pre-Release:** **[Fishbowl v1.5.0-beta.2](https://github.com/Suz41/Fishbowl/releases/tag/v1.5.0-beta.2)** (`versionCode 101501`)

| Detail | Value |
| :--- | :--- |
| APK file | `Fishbowl-v1.5.0-beta.2-release-arm64-v8a.apk` |
| File size | `122,228,472` bytes (`116.57 MiB`) |
| APK SHA-256 | `0a0ac3063a4915df12adc1d8129cfad1f2ad5d033d834e79dbcd8fce32e92c18` |
| Release build | Commit `7ddbdbce` (`Release Bot` [`52484177099`](https://github.com/Suz41/Fishbowl/actions/runs/52484177099)) |
| Previous pre-release | `v1.5.0-beta.1` (`versionCode 101500`, `122,233,365` B, SHA-256 `6861ae06d37bff0c5bbb32a7be01b4cd337f08ac2763ccc6cbddf9952f5c73b6`) |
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
> Users on `v1.5.0-beta.1` can upgrade directly in place (same production signing key). Releases up to `v1.4.10-beta.2` were signed with a shared public development key (`testkey_untrusted.jks`, universal ABIs, target API 28), so updating in place from `<= v1.4.10-beta.2` fails with `INSTALL_FAILED_UPDATE_INCOMPATIBLE` and requires a one-time reinstall.

1. **Back up first:** In your existing Fishbowl app, open **Settings -> Backup & Restore** and export a manual backup ZIP to `/storage/emulated/0/FishbowlMedia/Backups`, `Downloads/FishBowl_Backups`, or a folder you choose via the file picker (do not rely on app-private auto-backups).
2. **Uninstall the old version (`<= v1.4.10-beta.2` only):** Your media files and external backup ZIPs stay untouched.
3. **Verify and install:** Confirm the downloaded APK SHA-256 and certificate fingerprint above, then install `Fishbowl-v1.5.0-beta.2-release-arm64-v8a.apk`.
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

The APK bundles a `split-components` `xz -7` offline runtime (`108,990,580` bytes compressed, `343,419,648` bytes uncompressed, `3,087` entries):

| Component | Version | Notes |
| :--- | :--- | :--- |
| Jellyfin Server & Web | `12.4.0` | Compiled EF Core model, cached plugin discovery, MediaCodec backend, opt-in HDR `tonemapx + h264_mediacodec` patch (**OFF by default**) |
| .NET / ASP.NET Core | `10.0.16-2` | `linux-bionic-arm64` with CI-built portable `System.Net.NetworkInformation.dll` (zero Termux `resolv.conf` references) |
| Jellyfin-FFmpeg | `8.1.3-2` | `Jellyfin-Fishbowl-8.1.3-2` with MediaCodec HLS patches (`--enable-gpl --enable-version3 --enable-jni --enable-mediacodec --enable-opencl`) |
| SQLite | `3.55.0` | `libe_sqlite3.so` |
| OpenSSL | `3.5.10` | `libssl.so.3`/`libcrypto.so.3` (plus `.so.4` compatibility SONAMEs) |

Archive breakdown:

| Archive | Compressed | Uncompressed | Entries |
| :--- | ---: | ---: | ---: |
| `runtime-native.tar.xz` | `36.92 MB` | `135.26 MB` | `258` |
| `runtime-web.tar.xz` | `31.91 MB` | `57.74 MB` | `2,363` |
| `runtime-dotnet.tar.xz` | `26.77 MB` | `103.76 MB` | `340` |
| `runtime-jellyfin.tar.xz` | `13.38 MB` | `46.67 MB` | `126` |

Checksums live in [app/src/main/assets/runtime-bundle-manifest.json](app/src/main/assets/runtime-bundle-manifest.json) and [docs/runtime-compatibility-manifest.json](docs/runtime-compatibility-manifest.json).

---

## Highlights in `v1.5.0-beta.2`

- **Incremental SHA-256 runtime component updates (`UPDATE BUNDLE`):** Reuses unchanged verified components on future updates while preserving full fresh `REINSTALL`, atomic swaps, smoke checks, and rollback.
- **Persistent `INSTALL_BENCH` outside logcat:** Writes structured install timing records to `files/install_bench_history.jsonl` (20-entry ring buffer) and `DiagnosticHistory`.
- **Fail-closed production signing:** Explicit production signing requests (`FISHBOWL_REQUIRE_PRODUCTION_SIGNING` / `-PrequireProductionSigning`) now fail closed instead of falling back to `testkey_untrusted.jks`.
- **Memory-pressure & WebView hardening:** Releases notification poster bitmaps at `TRIM_MEMORY_RUNNING_CRITICAL`, trims diagnostics caches at `TRIM_MEMORY_BACKGROUND`, and completes `WebView.onDestroy()` cleanup with a `WeakReference` static bridge.
- **Opt-in HDR `tonemapx + h264_mediacodec` patch (OFF by default):** Rebuilt only `runtime-jellyfin.tar.xz` (`patches/jellyfin-12.4-hdr-tonemap-mediacodec.patch`), excluding Dolby Vision Profile 5 (`DOVI`), `DOVIInvalid`, and `Unknown`, honoring `HardwareDecodingCodecs`, and keeping experimental mode fail-closed **OFF by default** (no UI toggle yet, zero OpenCL).
- **Codec allowlist backfill, DNS & diagnostics accuracy:** Auto-populates empty `<HardwareDecodingCodecs>` allowlists, refreshes `resolv.conf` atomically on DNS changes, refines subtitle burn-in/tonemap telemetry, and confirms zero volume-forcing code across the repository.

Full change history is in [CHANGELOG.md](CHANGELOG.md), [docs/release-notes-v1.5.0-beta.2.md](docs/release-notes-v1.5.0-beta.2.md), and [docs/release-notes-v1.5.0-beta.1.md](docs/release-notes-v1.5.0-beta.1.md).

---

## Benchmarks

Measured on **iQOO Z9x (`I2219`, Qualcomm Snapdragon 6 Gen 1 / `SM6450`, Android 16 / API 36, `3.39 GiB` usable RAM)**. Non-Qualcomm ARM64 devices are not yet physically verified.

| Metric | Result | Notes |
| :--- | ---: | :--- |
| Published Release APK (`arm64-v8a`) | `122,228,472 B` | `116.57 MiB`, `16 KiB` aligned (`zipalign -P 16`), `v1`/`v2`/`v3` signed |
| Automated tests & `EncodingHelperTests` | `54 suites / 410 tests` | Full Phase 4 suite + `54/54` post-incremental targeted + `30/30` Jellyfin `EncodingHelperTests` |
| `v1.5.0-beta.2` `REINSTALL` (Thermal 4) | `58.2 s` ready | `workers=1`, `totalMs=30958`, `extractMs=30444`, `smokeMs=415`, `swapMs=63`, 4/4 `componentDigests` matched |
| `v1.5.0-beta.2` idle / endpoints | `41.3 MiB PSS` | `+7.4 MiB` SwapPss (`HOME`), `/health` `12.0 ms`, `16/16` concurrent HTTP burst in `184 ms` |
| `tonemapx + h264_mediacodec` (30s HDR-DV, FFmpeg probe) | `1.07x` (`26 fps`) | vs `0.342x` `libx264` @ Thermal 4 (`-64.1%` CPU, `-51.0%` RSS, `SSIM 0.9921`, `PSNR 49.45 dB`) |
| Synthetic HDR10 / HLG (FFmpeg probe) | `SSIM 0.9957 / 0.9963` | `YAVG 95.47 vs 95.48` (HDR10), `110.50 vs 110.51` (HLG), `tv bt709` |
| Audio copy / transcode (FFmpeg probe) | `4.3x / 9.5x` | `eac3 5.1` copy verbatim; `eac3 -> aac 5.1` `4.3x`, `aac 2.0` `9.5x`, `ac3 5.1` decode OK |
| Clean-break restore (`v1.5.0-beta.1` baseline) | `18 s` | Offline runtime extract + backup restore to 4/4 `HTTP 200` |
| Warm server restart (`v1.5.0-beta.1` baseline) | `9.11 s` | `7.41 s` best prior R8 measurement (`1.59 s` clean stop) |
| Direct Play / H.264 HW TS / fMP4 (`v1.5.0-beta.1`) | `206 OK / 2.53–2.78x / 2.90x` | MediaCodec async (`1920x872`), HEVC HW `2.45x`, SW dec + HW enc `3.77x` |

---

## Known Limitations

### Untested on `v1.5.0-beta.2` (Device / Environment Constraints)
- **On-device delta single-component swap:** All 4 installed component digests match the current bundle (unit-tested in `Beta2StabilizationTest`).
- **Real-client UI HDR playback (opt-in OFF vs ON):** Not executed interactively during freeze (`bt_a2dp` connected with audio controls left untouched); `exp_hdr_tonemap_enc_enabled` defaults **OFF** with no UI toggle yet.
- **Dolby Vision Profile 5 & HDR10+ real media samples:** No samples available on device (DV Profile 5 / `DOVIInvalid` exclusion is unit-tested in `EncodingHelperTests`).
- **Live automatic HW->SW fallback & cooldown restoration during playback:** Unit-tested; no live MediaCodec failure reproducer triggered during freeze.
- **Concurrent multi-client video transcoding:** HTTP burst (`16/16` in `184 ms`) verified; dual/multi-client video UI playback untested.
- **Screen-off (`KEYCODE_SLEEP`) hosting & live Wi-Fi-to-cellular DNS switch on `v1.5.0-beta.2`:** No Wi-Fi AP connected during validation (`wlan0: NO-CARRIER`).

### Platform & Deferred Limitations
- **Single tested SoC so far:** Physically tested on Qualcomm `SM6450` (Android 16 / API 36, `3.39 GiB` usable RAM). MediaTek, Exynos, Tensor, Unisoc, Kirin, Android 7–15 physical devices, and real `16 KiB` kernel hardware have not yet been tested.
- **Memory limits on 3–4 GB phones:** Heavy foreground apps filling zram, dual concurrent 1080p hardware transcodes, or 1080p software HDR tone mapping can still trigger Android `lmkd` kills (even at `~36 MB` PSS on Vivo Android 16; `START_STICKY` + `CrashLoopGuard` auto-recovers).
- **Deferred architecture items:** OpenCL under `untrusted_app` (blocked by Android 16 linker namespace isolation), separate `:web` WebView process, and multi-hour endurance soaks remain deferred.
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
