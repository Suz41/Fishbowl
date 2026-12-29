# Fishbowl v1.5.0-beta.2

**Pre-release stabilization update** — standalone, fully offline Jellyfin Server `12.4.0` for Android ARM64.

| Field | Value |
| :--- | :--- |
| Version | `1.5.0-beta.2` (`versionCode 101501`) |
| APK Asset | `Fishbowl-v1.5.0-beta.2-release-arm64-v8a.apk` |
| File Size | `122,228,472` bytes (`116.57 MiB`) |
| APK SHA-256 | `0a0ac3063a4915df12adc1d8129cfad1f2ad5d033d834e79dbcd8fce32e92c18` |
| Commit SHA | `7ddbdbce91b7c84a7d228d7224dc1a8788bce0ab` |
| Release Workflow | [`Release Bot` `52484177099`](https://github.com/Suz41/Fishbowl/actions/runs/52484177099) |
| Previous Pre-Release | `v1.5.0-beta.1` (`versionCode 101500`, `122,233,365` B, SHA-256 `6861ae06d37bff0c5bbb32a7be01b4cd337f08ac2763ccc6cbddf9952f5c73b6`) |
| Signing Certificate | `CN=Fishbowl, OU=Release, O=Suz41` (4096-bit RSA, `SHA256withRSA`, schemes `v1`/`v2`/`v3`) |
| Cert SHA-256 | `a5fafa824fb53276b71644129a6cdd76b56345b45493a0ad25d8327735ff350b` |
| Cert SHA-1 | `5c2e8fc7ef01ed1521c29e7689a55cfaf449bd9b` |

---

## Upgrade Notes

- **From `v1.5.0-beta.1`:** Upgrade directly in place (same production signing certificate). User data, libraries, settings, and permissions are preserved.
- **From `<= v1.4.10-beta.2`:** Legacy releases used the shared public Termux development key (`testkey_untrusted.jks`). Export a manual backup ZIP to `/storage/emulated/0/FishbowlMedia/Backups`, `Downloads/FishBowl_Backups`, or a SAF folder, uninstall the old app, verify this release's APK SHA-256 and certificate fingerprint, install `Fishbowl-v1.5.0-beta.2-release-arm64-v8a.apk`, and restore your backup.

---

## What Changed Since `v1.5.0-beta.1`

### Runtime Updates & Install Diagnostics
- **Incremental SHA-256 component updates:** Added `UPDATE BUNDLE` delta planning across disjoint `native` (`258`), `dotnet` (`340`), `jellyfin` (`126`), and `web` (`2,363`) archives in `StagedInstall.kt`, `JellyfinBootstrapper.java`, `JellyfinController.java`, and `AboutScreen.kt`. Unchanged healthy components are reused (verified hardlink with safe byte-copy fallback); full `REINSTALL`, atomic swaps, smoke checks, `PENDING_VERIFICATION`, rollback, and `Archives.PosixOps` remain intact.
- **Persistent `INSTALL_BENCH` outside logcat:** Writes structured JSONL timing records to `files/install_bench_history.jsonl` (atomic 20-entry ring buffer) and emits `DiagnosticHistory` `install_bench` events with `mode`, `workers`, `thermalStatus`, `availRamBytes`, reused/extracted component lists, and per-stage milliseconds.

### Security & Signing
- **Fail-closed production signing:** Explicit production signing requests (`FISHBOWL_REQUIRE_PRODUCTION_SIGNING` / `-PrequireProductionSigning`) strip wrapping quotes and throw `GradleException` on missing, relative, non-file, incomplete, or `testkey_untrusted.jks` configurations — never silently falling back to the public testkey.

### Memory-Pressure & WebView Hardening
- **`onTrimMemory()` hardening (`FishbowlApplication.java`, `JellyfinServerService.java`):** Releases cached notification poster bitmaps at `TRIM_MEMORY_RUNNING_CRITICAL` even during playback (vector fallback) and trims `DiagnosticHistory` + signals `HostMaintenance.memoryPressure()` at `TRIM_MEMORY_BACKGROUND`.
- **WebView teardown cleanup (`JellyfinWebActivity.java`):** Full `onDestroy()` cleanup (`onPause`, `stopLoading`, `about:blank`, `clearHistory`, `clearCache(false)`, `freeMemory`, `removeJavascriptInterface`, view detach, `destroy`, field nulling) plus a `static final` JS bridge using `WeakReference`. Foreground-to-destroyed PSS dropped `128.5 -> 111.0 MiB` with clean renderer exit; `+43.2 MiB` Chromium shared library remains process-lifetime (`:web` process deferred).

### HDR Patch (Opt-In, OFF by Default), Codec Allowlist & Networking
- **Capability-gated HDR `tonemapx + h264_mediacodec` patch:** Rebuilt **only** `runtime-jellyfin.tar.xz` (`13,382,084` B, SHA-256 `2e9c06ae889b155c48239d8fb4ccf04a1fe8014a95afc43e7d0fe1f1980a26de`, `MediaBrowser.Controller.dll` SHA-256 `babbdc6a726bb6c54b28508585dc9b6a120eb4e84a987e623a698815fe281bc1`; other 3 runtime archives byte-identical) with `patches/jellyfin-12.4-hdr-tonemap-mediacodec.patch`:
  - Explicitly allowlists `HDR10`, `HDR10Plus`, `HLG`, `DOVIWithHDR10`, `DOVIWithHDR10Plus`, `DOVIWithHLG`, `DOVIWithEL`, and `DOVIWithELHDR10Plus`.
  - **Excludes** Dolby Vision Profile 5 (`VideoRangeType.DOVI`), `DOVIInvalid`, and `Unknown`.
  - Enforces SW HEVC decode, honors `HardwareDecodingCodecs`, uses **zero OpenCL**.
  - **Experimental HDR mode stays fail-closed OFF by default** (`exp_hdr_tonemap_enc_enabled = false`, no UI toggle yet, env flag stripped on disable/fallback).
- **Updated bundle manifests:** Total `split-components` runtime is `108,990,580` bytes compressed / `343,419,648` bytes uncompressed (`3,087` entries).
- **`HardwareDecodingCodecs` backfill & live sync:** Auto-populates empty `<HardwareDecodingCodecs>` allowlists, enforces exact normalized codec-set readback, persists adaptive throttling, and guards cooldown restoration.
- **Networking, subtitle & diagnostic accuracy:** Atomic `resolv.conf` refresh on DNS transitions, improved subtitle burn-in/tonemap/filter-failure telemetry, NDK MediaCodec benchmark flags, `hLatN`/lifetime-LMK tracking, and `mAh/hr` fallback in `LogsScreen`.
- **Audio/volume policy compliance:** Verified zero `setStreamVolume`, `adjustStreamVolume`, `STREAM_MUSIC`, `media_session`, or `KEYCODE_VOLUME` calls in `app/src/main` or `scripts/`. Android audio behavior and user volume settings are untouched.

---

## Verified Functionality (`SM6450`, Android 16 / API 36, `3.39 GiB` usable RAM)

- **Automated tests:**
  - Jellyfin `EncodingHelperTests` (`30/30` pass, isolated `.NET 10.0.116 SDK`) — verified opt-in off, HDR10, `DOVIWithHDR10`, DV Profile 5 & `DOVIInvalid` exclusion, 4K exclusion, SW decode enforcement, and `HardwareDecodingCodecs` allowlist honoring.
  - Full Phase 4 Fishbowl regression suite (`54` suites / `410` tests pass, `0` failures/errors/skipped).
  - Targeted post-incremental-update suite (`54/54` pass, incl. `Beta2StabilizationTest` incremental reuse + `install_bench_history.jsonl` and Robolectric `Os.link` stub fallback fix).
  - Fail-closed signing negative test (`exit 1`).
- **Live SM6450 installation & server health:**
  - Production-signed in-place upgrade (`adb install -r`) preserving user data, battery exemption, and notification permissions.
  - Cold launch `1158 ms`, cold start `19.08s` (`Thermal Status: 3`, `40.0°C`), background idle (`HOME`) `41.3 MiB` PSS + `7.4 MiB` swap, `MemAvailable: 831.8 MB`, `0` orphan FFmpeg, settled endpoints `/health` `12.0 ms`, `/System/Ping` `19.0 ms`, `/System/Info/Public` `24.3 ms`, `/web/index.html` `31.6 ms` (all `200`).
  - Concurrent HTTP burst across all 4 endpoints: **`16/16` OK in `184 ms`**.
  - Live `encoding.xml` backfill verified in `TERM` (`h264`, `hevc`, `vp9`, `av1`).
- **Transactional `REINSTALL` & incremental update integrity:**
  - Phase 5 `REINSTALL` verified `MediaBrowser.Controller.dll` SHA-256 `babbdc6a726bb6c54b28508585dc9b6a120eb4e84a987e623a698815fe281bc1`.
  - Final-APK `REINSTALL` ready in **`58.2s`** (`Thermal Status: 4`, `workers=1`, `availRamBytes=1018601472`), persisting `files/install_bench_history.jsonl` (`totalMs=30958`, `extractMs=30444`, `smokeMs=415`, `swapMs=63`, `elfMs=9`, `prepMs=5`).
  - Live `files/.fishbowl_runtime_manifest.json` matched `runtime-bundle-manifest.json` on **4/4** `componentDigests` (`native`, `dotnet`, `jellyfin`, `web`), with `4/4` post-swap HTTP `200` (`89–216 ms`) and `0` orphan FFmpeg.
- **Bundled FFmpeg `8.1.3-2` HDR, Direct Play & audio probes (no OpenCL, no BT/speaker playback):**
  - Direct Play copy (`-c copy`): `hevc Main 10 yuv420p10le tv bt2020nc/smpte2084/bt2020` + `eac3` Atmos `48 kHz` `6ch 5.1(side)` preserved verbatim.
  - 30s (`720f`) `Cliff Booth` HDR-DV -> SDR: `tonemapx + h264_mediacodec` **`28.04s` (`1.07x`, `26 fps`, `67.68s` CPU `-64.1%`, `247.6 MiB` `-51.0%`, Thermal `4 -> 4`)** vs SW `libx264` `87.40s` (`0.342x`, `8.2 fps`, `188.52s` CPU, `505.4 MiB`, Thermal `2 -> 4`); `SSIM 0.9921`, `PSNR 49.45 dB`, `YAVG 33.28 vs 33.36`, HLS `SEG_002_DECODE_OK`, seeks `5.57–6.10s`, `subrip` burn-in `1.04x`.
  - Synthetic HDR10 (`2s`): `2.28s`, `214.5 MiB`, `tv bt709`, `SSIM 0.9957`, `PSNR 45.51 dB`, `YAVG 95.47 vs 95.48`.
  - Synthetic HLG (`2s`): `1.99s`, `209.8 MiB`, `tv bt709`, `SSIM 0.9963`, `PSNR 47.67 dB`, `YAVG 110.50 vs 110.51`.
  - Audio: `eac3 5.1` copy verbatim (`48 kHz 6ch`), `eac3 -> aac 5.1` (`4.3x`, `61.1 MiB`), `eac3 -> aac 2.0` (`9.5x`, `60.5 MiB`), synthetic `ac3 5.1` encode+decode OK.

---

## Untested Paths & Known Limitations

- **On-device delta single-component swap:** All 4 live component digests already match the current bundle (unit-tested **PASS** in `Beta2StabilizationTest`).
- **Real-client end-to-end Jellyfin Web UI HDR playback (opt-in OFF vs ON):** Untested interactively during freeze (`bt_a2dp` connected with audio controls left untouched); `exp_hdr_tonemap_enc_enabled` defaults **OFF** with no UI toggle yet.
- **Dolby Vision Profile 5 & HDR10+ real media samples:** No samples exist on device; DV Profile 5 / `DOVIInvalid` exclusion is unit-tested **PASS** in `EncodingHelperTests`.
- **Automatic `HW -> SW` fallback & cooldown restoration during live playback:** Unit-tested **PASS**; no live MediaCodec failure reproducer was triggered without altering media or code.
- **Concurrent multi-client video transcoding:** HTTP concurrency (`16/16` in `184 ms`) verified; multi-client video transcoding untested.
- **Screen-off (`KEYCODE_SLEEP`) hosting & Wi-Fi/cellular DNS switch on `v1.5.0-beta.2`:** No Wi-Fi AP connected during validation (`wlan0: NO-CARRIER`); device was not locked.
- **Low-RAM Android `lmkd` limit:** On `3.39 GiB` Vivo Android 16, severe foreground-app memory pressure can still terminate even a `36 MB` PSS `specialUse` FGS (`START_STICKY` + `CrashLoopGuard` auto-recovers).
- **Platform coverage & deferred items:** Physically verified only on Qualcomm `SM6450` (Android 16 / API 36). OpenCL (`untrusted_app` linker namespace isolation on Android 16), separate `:web` process, non-Qualcomm SoCs, Android 7–15 physical hardware, `16 KiB` kernel hardware, and multi-hour endurance soaks remain deferred. Third-party `Jellyfin.Plugin.PlaybackReporting` stop-event `ArgumentOutOfRangeException` (`User` null) and Jellyfin `LocalAddress` (`127.0.0.1`) remain unchanged.

---

## Checksum Verification

```bash
sha256sum -c release-checksums.sha256
```

```text
0a0ac3063a4915df12adc1d8129cfad1f2ad5d033d834e79dbcd8fce32e92c18  Fishbowl-v1.5.0-beta.2-release-arm64-v8a.apk
```

Signing certificate SHA-256 must match `a5fafa824fb53276b71644129a6cdd76b56345b45493a0ad25d8327735ff350b` (never `b6da01480eefd5fbf2cd3771b8d1021ec791304bdd6c4bf41d3faabad48ee5e1`).

**Published Verification:** `apksigner verify` (Build Tools `36.0.0`) passed (`v1=true`, `v2=true`, `v3=true`, `RSA 4096-bit`, cert SHA-1 `5c2e8fc7ef01ed1521c29e7689a55cfaf449bd9b`), `zipalign -c -P 16 4` exit `0`, `aapt2 dump badging` confirmed `com.fishbowl.app` `versionCode='101501'` `versionName='1.5.0-beta.2'` `targetSdkVersion='35'` `arm64-v8a`.

**Full Changelog:** https://github.com/Suz41/Fishbowl/compare/v1.5.0-beta.1...v1.5.0-beta.2
