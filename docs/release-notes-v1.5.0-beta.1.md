# Fishbowl v1.5.0-beta.1 — Native Runtime & Performance Overhaul

Pre-release beta of Fishbowl (`versionName 1.5.0-beta.1`, `versionCode 101500`, target asset `Fishbowl-v1.5.0-beta.1-release-arm64-v8a.apk`).
Previous published pre-release: `v1.4.10-beta.2` (`versionCode 101418`).

## Important Upgrade & Signing Notice

Official public release artifacts are built and signed exclusively by GitHub Actions `release.yml` using the new private production keystore (`CN=Fishbowl, OU=Release, O=Suz41`, `4096`-bit RSA, `SHA256withRSA`).

- **Pinned Production Certificate SHA-256:** `a5fafa824fb53276b71644129a6cdd76b56345b45493a0ad25d8327735ff350b`
- **Certificate SHA-1:** `5c2e8fc7ef01ed1521c29e7689a55cfaf449bd9b`
- **Rejected Legacy Key:** `release.yml` and `app/build.gradle` explicitly block the public Termux `testkey_untrusted.jks` (`b6da01480eefd5fbf2cd3771b8d1021ec791304bdd6c4bf41d3faabad48ee5e1`).
- **One-Time Clean-Break Migration (`<= v1.4.10-beta.2`):** Prior releases were signed with the legacy public Termux testkey (`targetSdk 28`, universal ABIs). Upgrading to `v1.5.0-beta.1` (`targetSdk 35`, `arm64-v8a` only) cannot install in place:
  1. Export a manual backup in **Settings -> Backup & Restore** to `/storage/emulated/0/FishbowlMedia/Backups`, `Downloads/FishBowl_Backups`, or a user-chosen SAF folder (do not rely on `files/auto_backups/`).
  2. Uninstall the old Fishbowl app (external backups and media libraries stay intact).
  3. Verify the downloaded APK SHA-256 and signing certificate fingerprint above, then install `v1.5.0-beta.1` (`arm64-v8a`).
  4. Restore your backup ZIP via the recovery dialog or **Settings -> Backup & Restore**, then sign back into the Fishbowl UI once if prompted (Jellyfin accounts, hashed passwords, libraries, history, and plugins restore intact).

## Highlights

### 1. Modern Android Native Runtime (`targetSdk 35`, `16 KiB` Aligned)
- Bundled fully offline `split-components` `xz -7` runtime (`109,002,352` bytes compressed, `343,412,072` bytes uncompressed, `3,087` entries; zero mandatory download on first setup).
- APK-packaged `16 KiB`-aligned native executables (`libdotnethost.so`, `libffmpeg.so`, `libffprobe.so`) with `useLegacyPackaging=true`, atomic symlink sync, and `specialUse` foreground service.
- Preserved runtime stack:
  - Jellyfin Server & Web `12.4.0` (EF Core compiled model, plugin discovery cache, splashscreen cache, MediaCodec async backend)
  - .NET / ASP.NET Core `10.0.16-2` (`linux-bionic-arm64`, reproducibly rebuilt portable `System.Net.NetworkInformation.dll` with `0` Termux `resolv.conf` references)
  - Jellyfin FFmpeg `8.1.3-2` (`Jellyfin-Fishbowl-8.1.3-2`, MediaCodec HLS patches, `--enable-gpl --enable-version3 --enable-jni --enable-mediacodec --enable-opencl`)
  - SQLite `3.55.0`
  - OpenSSL `3.5.10` (`libssl.so.3`/`libcrypto.so.3` plus `libssl.so.4`/`libcrypto.so.4` retained for binary compatibility)
- Zero `NewApi` / `MissingSuperCall` / `WrongConstant` lint errors via `AndroidCompat.java` and API guards (declared `minSdkVersion 21`; runtime requires Android 7.0+ / API 24+).

### 2. Startup, Reliability & Adaptive Playback
- Fixed P0 `.NET` smoke verification exit-1 banner (`Jellyfin.Server 12.4.0.0`), canonical manifest-aware `RuntimeUpdater` identity comparisons, pre-swap journal preservation, and atomic rollback recovery.
- Live `TranscodeAdmissionController`, cached `/proc/pressure/memory` PSI probing (graceful fallback on Android 16 `Permission denied`), adaptive live throttling, error taxonomy (`FILTER_INIT_FAILURE`, `TONEMAP_FAILURE`, `CORRUPT_MEDIA`), and `SW_DECODE_HW_ENCODE` fallback wiring.
- Phase 8B security hardening: app-private `files/auto_backups/`, Keystore AES-256-GCM cached `api_token` encryption, HTTPS-only remote domain configs, atomic `network.xml` writes, zip-bomb extraction limits, and unlocked `monitorExit` disk I/O.
- Phase 8.5B/8.5E fixes: `DiagnosticHistory.trimMemoryCaches()` on `TRIM_MEMORY_UI_HIDDEN`, combined `RAM + swap` reporting on `BENCH` Summary, deduplicated `Recent Plays` on Summary, monotonic lifetime counters exposed on `DETAILS`, battery charge-counter caveat, `completed_exit_0` FFmpeg correlation status, and honest `SW` classification for explicit `libx264`/`libx265`/`libvpx`/`libsvtav1` outputs.

### 3. Minimal OLED UI & Multi-Client Controls
- Single selected client `NOW PLAYING` card with compact horizontal client selector chips when multiple clients play simultaneously (hidden for single-client playback), preserving chosen client across reordered polls.
- Removed the global blue header progress bar and replaced the boxy startup card with a minimal unboxed inline row (`1/4`–`4/4`) over a `2dp` white bar.
- Simplified `BENCH` Summary (2x3 stat grid, plain-English stability line, compact `Recent Plays`, `DETAILS` tab retaining full technical history and `EXPORT`/`COPY`).
- Green granted/exempt permission indicators in Settings, upgraded `Accounts & Passwords` cards with circular initial avatar and masked password `SHOW`/`HIDE` toggle, and unified `About Fishbowl` `RUNTIME & SPECS` card (monochrome `OPEN SOURCE`, fixed `Pack`/`age` wrap).

## Known Limitations (Public Beta)
- **Hardware testing scope:** Physically validated on `I2219` (Qualcomm `SM6450`, Android 16 / API 36, `3.39 GiB` usable RAM). Non-Qualcomm ARM64 SoCs (MediaTek, Exynos, Tensor, Unisoc, Kirin), Android API 24–35 physical devices, and real `16 KiB` kernel hardware are not yet physically verified.
- **3–4 GiB RAM devices:** Heavy foreground social apps filling zram, dual simultaneous 1080p HW transcodes, or 1080p Dolby Vision / HDR10 software `tonemapx` can still trigger Android `lmkd` kills (`START_STICKY` auto-recovers automatically; Fishbowl does not claim LMK immunity).
- **Pending endurance matrix:** Multi-hour continuous soaks (30–60m HW, 60m hybrid/dual, 2h mixed, 8h/24h/72h idle), fresh airplane-mode wipe/rollback test on primary device, live Wi-Fi to cellular switch, and repeating the user-reported 3-client multi-stream transcode test on `1.5.0-beta.1` remain unverified.
- **Third-party plugin observation:** `Jellyfin.Plugin.PlaybackReporting` can log an `ArgumentOutOfRangeException` on `SessionManager_PlaybackStop` when `User` is null; Fishbowl does not modify third-party plugins.
- **Excluded / deferred items:** Custom IP/URL configuration and endpoint QR buttons were removed and deferred. Jellyfin `/System/Info/Public` `LocalAddress` (`127.0.0.1`) under unmodified `NetworkManager.cs` is intentionally unchanged.

## Third-Party Licenses & GPL Compliance
Original Fishbowl code is licensed under `GPL-3.0-only`. Bundled Jellyfin Server (`GPL-2.0`), FFmpeg (`GPL-3.0+` with `--enable-gpl --enable-version3`), `.NET` (`MIT`), SQLite (Public Domain), OpenSSL (`Apache-2.0`), and native `dotnethost.c` (`GPL-3.0`) comply with source attribution in `THIRD_PARTY_LICENSES.md`, `COPYRIGHT.md`, `patches/`, and `scripts/`.

## Reporting Issues
Include device model, Android version, `BENCH` `EXPORT` ZIP, and exact steps via Settings -> Report Bug or https://github.com/Suz41/Fishbowl/issues.
