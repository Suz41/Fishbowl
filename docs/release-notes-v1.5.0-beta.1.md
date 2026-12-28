# Fishbowl v1.5.0-beta.1

**Pre-release beta** — standalone, fully offline Jellyfin Server `12.4.0` for Android ARM64.

| Field | Value |
| :--- | :--- |
| Version | `1.5.0-beta.1` (`versionCode 101500`) |
| APK Asset | `Fishbowl-v1.5.0-beta.1-release-arm64-v8a.apk` |
| File Size | `122,233,365` bytes (`116.57 MiB` — 45% smaller than `v1.4.10-beta.2`) |
| APK SHA-256 | `6861ae06d37bff0c5bbb32a7be01b4cd337f08ac2763ccc6cbddf9952f5c73b6` |
| Previous Pre-Release | `v1.4.10-beta.2` (`versionCode 101418`, `212.6 MB` universal, target API 28, legacy public key) |
| Signing Certificate | `CN=Fishbowl, OU=Release, O=Suz41` (4096-bit RSA, `SHA256withRSA`, schemes `v1`/`v2`/`v3`) |
| Cert SHA-256 | `a5fafa824fb53276b71644129a6cdd76b56345b45493a0ad25d8327735ff350b` |
| Cert SHA-1 | `5c2e8fc7ef01ed1521c29e7689a55cfaf449bd9b` |

---

## Important: One-Time Reinstall Required (`<= v1.4.10-beta.2`)

Previous Fishbowl releases (`v1.4.0` to `v1.4.10-beta.2`) were signed with the shared public Termux development key (`testkey_untrusted.jks`). Starting with `v1.5.0-beta.1`, Fishbowl uses a **private production signing key** (`arm64-v8a` only, target API 35) and rejects the legacy testkey in Gradle and GitHub Actions.

Because the signing key changed, Android will refuse an in-place upgrade (`INSTALL_FAILED_UPDATE_INCOMPATIBLE`). Follow these steps once:

1. In your current Fishbowl app, go to **Settings -> Backup & Restore** and export a manual backup ZIP to `/storage/emulated/0/FishbowlMedia/Backups`, `Downloads/FishBowl_Backups`, or a folder selected with the file picker (do not rely on app-private auto-backups).
2. Verify the downloaded `v1.5.0-beta.1` APK SHA-256 and signing certificate fingerprint above.
3. Uninstall the previous Fishbowl app (your media files and external backup ZIPs remain safe).
4. Install `Fishbowl-v1.5.0-beta.1-release-arm64-v8a.apk` (`arm64-v8a` required).
5. Launch Fishbowl, let the offline runtime extract, tap **RESTORE BACKUP** when detected (or pick the ZIP in **Settings -> Backup & Restore -> CHOOSE FROM FILES... (SAF)**), wait for server startup, and sign into Jellyfin once if prompted. Your users, hashed passwords, libraries, plugins, settings, and watch history restore intact.

Full signing audit: [docs/apk-signing-security-audit.md](https://github.com/Suz41/Fishbowl/blob/main/docs/apk-signing-security-audit.md).

---

## Screenshots (`v1.5.0-beta.1` on `SM6450`, Android 16)

| Home | Setup & Backup Restore | BENCH Summary | BENCH Details |
| :---: | :---: | :---: | :---: |
| <img src="https://raw.githubusercontent.com/Suz41/Fishbowl/main/art/screenshots/home-running.png" width="190" alt="Home Running" /> | <img src="https://raw.githubusercontent.com/Suz41/Fishbowl/main/art/screenshots/setup-backup-found.png" width="190" alt="Setup Backup Restore" /> | <img src="https://raw.githubusercontent.com/Suz41/Fishbowl/main/art/screenshots/bench-summary.png" width="190" alt="BENCH Summary" /> | <img src="https://raw.githubusercontent.com/Suz41/Fishbowl/main/art/screenshots/bench-details.png" width="190" alt="BENCH Details" /> |

| Permissions | Accounts & Passwords | About & Runtime Specs |
| :---: | :---: | :---: |
| <img src="https://raw.githubusercontent.com/Suz41/Fishbowl/main/art/screenshots/settings-permissions.png" width="190" alt="Permissions" /> | <img src="https://raw.githubusercontent.com/Suz41/Fishbowl/main/art/screenshots/settings-accounts.png" width="190" alt="Accounts and Passwords" /> | <img src="https://raw.githubusercontent.com/Suz41/Fishbowl/main/art/screenshots/settings-about.png" width="190" alt="About and Runtime Specs" /> |

---

## What's New & Improved (since `v1.4.10-beta.2`)

### Security & Signing
- Moved all official releases to a new private `4096`-bit RSA (`SHA256withRSA`) production keystore with APK Signature Schemes `v1`, `v2`, and `v3`.
- Blocked the legacy public Termux `testkey_untrusted.jks` (`b6da0148...`) in both `app/build.gradle` and GitHub Actions `release.yml`.
- Added mandatory `apksigner` certificate fingerprint pinning in `release.yml` (handles both legacy and newer build-tools output formats).
- Stopped exporting keystore passwords to `GITHUB_ENV`; passwords are now scoped only to the Gradle build step and the temporary keystore file uses `chmod 600` with guaranteed cleanup.
- Fixed `nightly.yml` to pass `-PvalidateReleaseCompilation=true` so scheduled compile checks stay green.
- Scoped automatic backups to app-private owner-only storage (`files/auto_backups/`) and excluded `fishbowl_jellyfin_api.xml` from external backup ZIPs.
- Hardened `FishbowlKeystoreCrypto` with randomized Keystore IVs and removed insecure disk fallback on real Android devices.
- Encrypted cached Jellyfin API tokens with Android Keystore AES-256-GCM (`enc1:`) with automatic migration from legacy plaintext entries.
- Enforced HTTPS-only access for remote domains (GitHub, TMDb, OMDb) in `network_security_config.xml`.
- Added strict `.sha256` verification and signing-certificate checks (fail-closed) in the app updater.
- Restricted the WebView JavaScript bridge strictly to loopback (`127.0.0.1` / `localhost:8096`), enforced `MIXED_CONTENT_NEVER_ALLOW`, and rejected invalid hosts/schemes.
- Hardened tar extraction (`Archives.kt`) against symlink escapes and unsafe modes.
- Added zip-slip and zip-bomb limits (`20,000` entries, `512 MiB` total, `64 MiB` per file) to backup inspection and restore.
- Protected password-reset PINs with private notifications, sensitive clipboard flags (Android 13+), sanitized filenames, and no PIN text in Toasts.
- Synchronized atomic writes for `network.xml` and moved blocking disk I/O out of controller lock sections.
- Redacted sensitive values and added UTF-8 safe truncation to exported diagnostics reports.
- Updated GitHub Actions workflows to `actions/setup-java@v5` and `actions/github-script@v9`.

### Modern Android Support & Smaller APK
- Upgraded from `targetSdk 28` to **`targetSdk 35` (Android 15)** while maintaining compatibility down to Android 7.0+ (API 24+ runtime; declared `minSdkVersion 21`).
- Packaged `16 KiB`-aligned native executables (`libdotnethost.so`, `libffmpeg.so`, `libffprobe.so`) inside `jniLibs/arm64-v8a` with `useLegacyPackaging=true` and atomic symlink sync for modern Android `execve()` rules.
- Migrated foreground hosting to Android's `specialUse` foreground service type with clear policy declaration.
- Eliminated all `84` `NewApi` and `1` `MissingSuperCall` lint findings via `AndroidCompat.java` and API guards (`0` app lint errors).
- Reduced Release APK size from `212.6 MB` (`v1.4.10-beta.2` universal) to **`116.57 MiB` (`122,233,365` bytes)** via `arm64-v8a` split packaging, `shrinkResources`, symbol stripping (`llvm-strip`), duplicate/debug-artifact pruning, and `xz -7` compression.

### Fully Offline Bundled Runtime
- Bundled a complete `split-components` offline runtime (`109,002,352` bytes compressed, `343,412,072` bytes uncompressed, `3,087` entries) requiring zero internet download on first setup:
  - **Jellyfin Server & Web `12.4.0`** (EF Core compiled model, plugin discovery cache, splashscreen SHA-256 cache, MediaCodec async backend)
  - **.NET / ASP.NET Core `10.0.16-2`** (`linux-bionic-arm64`)
  - **Jellyfin-FFmpeg `8.1.3-2`** (`Jellyfin-Fishbowl-8.1.3-2` with MediaCodec HLS patches, `--enable-gpl --enable-version3 --enable-jni --enable-mediacodec --enable-opencl`)
  - **SQLite `3.55.0`** (`libe_sqlite3.so`)
  - **OpenSSL `3.5.10`** (`libssl.so.3`/`libcrypto.so.3` plus `.so.4` compatibility libraries retained for runtime callers)
- Reproducibly rebuilt and overlaid a portable .NET `System.Net.NetworkInformation.dll` (`83,456` bytes, **`0` hardcoded Termux `resolv.conf` references**, `-213,956` bytes smaller `.NET` archive).
- Added live Android DNS resolution from `LinkProperties` into atomic `resolv.conf` and `hosts` writes (removing hardcoded `8.8.8.8` / `1.1.1.1`) and exported `FISHBOWL_LOCAL_ADDRESSES` and `FISHBOWL_DNS_SERVERS`.
- Implemented adaptive parallel runtime extraction, SHA-256 verification, storage preflight checks, and atomic staged activation with rollback.

| Bundled Archive | Compressed | Uncompressed |
| :--- | ---: | ---: |
| `runtime-native.tar.xz` | `36.92 MB` | `135.26 MB` |
| `runtime-web.tar.xz` | `31.91 MB` | `57.74 MB` |
| `runtime-dotnet.tar.xz` | `26.77 MB` | `103.76 MB` |
| `runtime-jellyfin.tar.xz` | `13.39 MB` | `46.66 MB` |

### Startup, Install & Background Reliability
- Fixed the `.NET` smoke-check failure (`dotnetOk=false`) during runtime reinstall caused by Jellyfin printing `Jellyfin.Server 12.4.0.0` while exiting `1`; smoke checks now match full server launch environment variables and report clear actionable errors without bypassing verification.
- Fixed offline and online runtime install overlay loops by holding back `100%` completion until initialization finishes, blocking overlapping installs, and keeping the previous backup active until all 4 readiness endpoints pass.
- Added canonical manifest-aware runtime update identity checks so split and solid archive hashes are never mistakenly compared.
- Preserved pre-swap pending-verification journals and refreshed native executable symlinks on rollback or failure.
- Fixed the `START_STICKY` foreground service self-demotion race during recovery.
- Switched crash-loop protection persistence to synchronous `.commit()` so rapid crashes cannot reset retry counters.
- Expanded process cmdline inspection buffer to `16 KiB` for accurate duplicate-process and orphan-FFmpeg detection.
- Added cross-day FFmpeg stop-event correlation (24h window) and excluded runtime extraction time from server startup timing benchmarks.
- Added disk-aware transcode segment pruning (`12h` stale cutoff, tightened cap when under `1 GiB` free).
- Kept existing server optimizations intact: EF Core compiled model, plugin caching, lazy dependency loading, DB migration fast path, FFmpeg capability caching, deferred startup tasks, splashscreen caching, backup/restore, and MKV repair.

### Playback, Transcoding & Hardware Acceleration
- Added universal ARM64 `DeviceCapabilityModel` with OMX/Codec2 alias deduplication and multi-file SHA-256 capability fingerprinting.
- Added 4-tier RAM, swap, and thermal `HostResourcePolicy` with 60-second hysteresis, optional `/proc/pressure/memory` PSI probing (with graceful fallback on Android 16 permission restrictions), and tuned worker-thread minimums for low-RAM phones.
- Integrated live `TranscodeAdmissionController` into the running server with memory-tier concurrency limits and HDR/Dolby Vision software tone-mapping RAM cost scoring.
- Added adaptive live transcode throttling under memory or thermal pressure (`60s` throttle window under pressure, `180s` normal after recovery).
- Wired hybrid single-stage fallback paths including software decode + hardware encode (`SW_DECODE_HW_ENCODE`), hardware decode + software encode, and HEVC-only encode disablement without unnecessary full server restarts.
- Added error taxonomy (`FILTER_INIT_FAILURE`, `TONEMAP_FAILURE`, `CORRUPT_MEDIA`) so corrupt media files do not falsely disable healthy hardware acceleration.
- Restored verified hardware codecs automatically after cooldown recovery or manual reactivation.
- Improved fMP4 HLS segment tracking (excluding init segments) so healthy fMP4 playback no longer triggers false software fallback.
- Fixed the 60-second elapsed/remaining timestamp snapback on Now Playing cards, notification `1001`, and device details via consistent 15-second anchor rollover.

### UI, Library & Usability
- Removed the global blue header progress bar and replaced the bulky startup card with a minimal unboxed single-line progress indicator (`1/4`–`4/4`) over a `2dp` white bar (emerald briefly when Ready).
- Replaced stacked multi-client Now Playing cards with one active card and a compact horizontal client selector strip (`X / Y CLIENTS`, hidden when only one client is playing).
- Simplified `BENCH` Summary into a clean 2x3 stat grid showing combined `RAM + swap` usage, plain-English stability line, and deduplicated `Recent Plays`, keeping full technical metrics and raw sessions inside `DETAILS` and `EXPORT`.
- Turned granted/exempt permission labels green (`All Files Access`, `Battery Exemption`, `Notifications`) in Settings.
- Upgraded `Accounts & Passwords` into clean bordered cards with circular initial avatars, `ADMIN`/`USER` badges, green/amber password status dots, compact `SET PASSWORD` + `RESET` buttons, and masked password input with `SHOW`/`HIDE` toggle.
- Unified `About Fishbowl` into one `RUNTIME & SPECS` card, fixed `Package` label wrapping, switched `OPEN SOURCE` to monochrome (`FFmpeg GPL-3.0+`), and fixed branding consistency (`Fishbowl`).
- Tinted poster update and OLED modal progress bars white to match the monochrome dark theme.
- Fixed offline TV series details so seasons, episodes, and file sizes display without needing to start the server.
- Trimmed cached diagnostic JSON trees automatically on `TRIM_MEMORY_UI_HIDDEN` to reduce idle memory footprint without losing history.

### Diagnostics Accuracy & Third-Party Triage
- Fixed `Health Checks` rounding (`1011 / 1012` now reports `99.9%` instead of misleading rounding).
- Split low-memory exit tracking into `serverLmk`, `cachedEvictions`, and `webviewSandboxedExits` using official Android exit-reason constants, with synchronized monotonic lifetime counters shown when exceeding the rolling 500-event window.
- Corrected `"movies"` mislabel to `"sessions (N unique)"` and added build/runtime metadata, admission state, rolling cap info, and battery charge-counter vs `1%`-step caveats to `BENCH`.
- Emitted `completed_exit_0` instead of `completed_unconfirmed` when a graceful `q` stop correlates cleanly with FFmpeg exit code `0` (keeping client playback confirmation honest).
- Classified explicit software encoders (`libx264`, `libx265`, `libvpx`, `libsvtav1`) honestly as `SW` even when Jellyfin reports `mediacodec`.
- Gated raw Jellyfin stdout logging behind debug builds to cut release logcat overhead.
- Confirmed the `ArgumentOutOfRangeException` on playback stop when `User` is null originates inside the third-party `Jellyfin.Plugin.PlaybackReporting` plugin (left unmodified).
- Updated `THIRD_PARTY_LICENSES.md` and `SECURITY.md` with exact bundled versions and build flags.

### Removed & Deferred
- Removed companion `*arr` / extra automation services so Fishbowl stays lightweight and focused solely on standalone Jellyfin hosting.
- Removed Custom IP/URL mode, endpoint QR buttons, and `Settings -> Connection Addresses` after reachability issues on cellular/USB tether; deferred to a future update.
- Deferred Kotlin `2.4.21` and Robolectric `4.18.1` dependency bumps until after this beta.

---

## Verified Live Results (`SM6450`, Android 16 / API 36)

Tested on **iQOO Z9x (`I2219`, Qualcomm Snapdragon 6 Gen 1, `3.39 GiB` usable RAM)**:

- **CI & builds:** `52` test suites / `402` unit tests passed (`0` failures, `0` skipped), `0` app lint errors, `7/7` native `.so` libraries `16 KiB` aligned, GitHub `Release Bot` passed, and published APK SHA-256 + production signing certificate were independently verified.
- **Clean-break migration & restore:** Verified external backup ZIP (`538/538` entry SHA-256 checks, `BAD=0`), uninstalled legacy build, installed production-signed `v1.5.0-beta.1`, restored via 1-tap **RESTORE BACKUP** + offline runtime extract, and reached **4/4 `HTTP 200` in `18 s`** with identical server name (`suz`) and server ID (`634f726426af4d08b5f5d8b35ef03c30`).
- **Restored data & live playback:** Libraries (`Movies`, `TV Shows`) and `Continue Watching` restored intact; `Bang Bang (2014)` resumed at `01:19:10.292` and played cleanly at `1:19:43 / -1:14:06` via patched `fMP4 HLS` + AAC audio transcode, with clean FFmpeg exit on back and `0` orphan processes.
- **Performance & stability:** Warm restart **`9.11 s`** (`7.41 s` best prior R8 run), background hosting (`KEYCODE_HOME`) 4/4 `HTTP 200`, `/health` `5–28 ms`, settled idle `27.7 MiB` app PSS, `0` crashes, `0` ANRs, `0` Termux `resolv.conf` errors.
- **Transcoding matrix:** Direct Play (`1x`/`3x`), H.264 HW MPEG-TS (`2.53–2.78x`), H.264 HW fMP4 (`2.90x`), concurrent Direct Play + HW (`2.79x`), audio-only Direct Stream (`7.88x`), HEVC HW MPEG-TS (`2.45x`), SW decode + HW encode (`3.77x`), HW decode + SW encode (`2.13x`), and full SW (`2.81x`).

---

## Known Beta Limitations

- Physically verified only on Qualcomm `SM6450` (Android 16 / API 36, `3.39 GiB` usable RAM). MediaTek, Exynos, Tensor, Unisoc, Kirin, Android 7–15 physical devices, and real `16 KiB` kernel hardware are not yet verified.
- On 3–4 GiB RAM phones, heavy foreground apps filling zram, dual simultaneous 1080p HW transcodes, or 1080p Dolby Vision / HDR10 software `tonemapx` (`0.447x`) can trigger Android `lmkd` kills (`START_STICKY` auto-recovers in `9–11 s`).
- Multi-hour endurance soaks (30–60 min HW, 60 min hybrid/dual, 2h mixed, 8–72h idle), fresh airplane-mode wipe testing on primary hardware, live Wi-Fi-to-cellular switch, and repeating a 3-client concurrent transcode run on `v1.5.0-beta.1` remain pending.
- Third-party `Jellyfin.Plugin.PlaybackReporting` can log an `ArgumentOutOfRangeException` on stop when `User` is null.
- Jellyfin `/System/Info/Public` `LocalAddress` (`127.0.0.1`) under unmodified Jellyfin `NetworkManager` is unchanged.

---

## Checksum Verification

```bash
sha256sum -c release-checksums.sha256
```

```text
6861ae06d37bff0c5bbb32a7be01b4cd337f08ac2763ccc6cbddf9952f5c73b6  Fishbowl-v1.5.0-beta.1-release-arm64-v8a.apk
```

## Licenses & Credits

Original Fishbowl code is licensed under `GPL-3.0-only`. Bundled Jellyfin Server (`GPL-2.0`), FFmpeg (`GPL-3.0+` with `--enable-gpl --enable-version3`), `.NET` (`MIT`), SQLite (Public Domain), OpenSSL (`Apache-2.0`), and native `dotnethost.c` (`GPL-3.0`) comply with source attribution in [`THIRD_PARTY_LICENSES.md`](https://github.com/Suz41/Fishbowl/blob/main/THIRD_PARTY_LICENSES.md), [`COPYRIGHT.md`](https://github.com/Suz41/Fishbowl/blob/main/COPYRIGHT.md), `patches/`, and `scripts/`.

## Reporting Issues

Include your device model, Android version, `BENCH` `EXPORT` ZIP, and reproduction steps via **Settings -> Report Bug** or [GitHub Issues](https://github.com/Suz41/Fishbowl/issues).
