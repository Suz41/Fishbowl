# Fishbowl v1.5.0-beta.1 — APK Signing Security Audit

Audit date: 2026-12-27  
Baseline commit: `8f18eb04` (`feature/adaptive-reliability-phase8`)  
Target version: `1.5.0-beta.1` (`versionCode 101500`)  
Scope: Read-only forensic audit of repository keystores, Git history, GitHub Actions release workflows, all 13 published GitHub releases (14 APKs), APK Signature Scheme v3/v3.1 key rotation, API 24–36 compatibility, and backup/restore migration safety.

No private keys, passwords, or GitHub secrets are included in this document. No signing key was generated, replaced, revoked, or rotated. No merge, tag, or release has been published.

---

## 1. Provenance of `app/testkey_untrusted.jks`

`app/testkey_untrusted.jks` (`2,097` bytes, file SHA-256 `A2BA19F2417DE94DD3BDFB6CEECE070CDC5F9B492AF09CD5900058E860B18C7D`) is **both** a publicly distributed Termux community development keystore **and** committed directly in `Suz41/Fishbowl`, with hardcoded keystore credentials in `app/build.gradle` lines 76–77 (`debug`) and 103–104 (`release` fallback) — redacted.

| Property | Verified Value |
| :--- | :--- |
| Upstream origin (`2ff2b38d`, 2019-10-06) | Added in Termux as `app/dev_keystore.jks` (*"CI: development builds are now signed with publically-shared key... builds signed with such keystore cannot be proven as official"*) |
| Rename (`005a90c3`, 2022-09-21) | Renamed from `app/dev_keystore.jks` to `app/testkey_untrusted.jks` to clarify it is untrusted |
| Fishbowl repo tracking (`893d8013`, 2026-08-24) | Committed at `app/testkey_untrusted.jks` and referenced by `app/build.gradle` |
| Format / alias / creation date | `JKS`, alias `alias`, created `04-Oct-2019` |
| Certificate DN / issuer / serial | `CN=APK Signer, OU=Earth, O=Earth`, serial `29be297b`, valid `2019-09-04` to `2049-10-26` |
| Key algorithm & self-signature | `2048`-bit RSA, self-signed with **`SHA1withRSA` (weak)** |
| Certificate SHA-256 | `b6da01480eefd5fbf2cd3771b8d1021ec791304bdd6c4bf41d3faabad48ee5e1` |
| Certificate SHA-1 | `517955eabf69fc057c41c7d379dbbcef20ad85f2` |

---

## 2. Git History & Release Workflow Audit

- Keystore binaries in Git history: `travis.keystore` (added `8d87c4ab` 2015-10-25, removed `96f5ed98` 2015-12-28 — upstream Termux temporary CI key), `app/dev_keystore.jks` (`2ff2b38d`, renamed `005a90c3`), and `app/testkey_untrusted.jks` (`893d8013`, currently tracked).
- No `.pem`, `.key`, `.p12`, `.pfx`, `.pk8`, `.bks`, `.der`, `.gpg`, `.asc`, `id_rsa`, or `id_ed25519` files were ever committed.
- Pattern scans across HEAD and full history found zero `-----BEGIN ... PRIVATE KEY-----` blocks and zero `ghp_`, `github_pat_`, `AKIA`, or `AIza` token patterns.

Workflow gaps identified (not yet modified pending signing strategy decision):

1. `.github/workflows/release.yml` (lines 162–184) fails when `FISHBOWL_RELEASE_KEYSTORE_BASE64` is empty, but never verifies the output APK certificate SHA-256 via `apksigner`, never rejects `b6da0148...`, and writes store/key passwords into `$GITHUB_ENV` across subsequent steps rather than scoping them solely to the Gradle build step (`shred -u` on ephemeral runner SSDs is best-effort).
2. `.github/workflows/build.yml` (line 133) passes `-PvalidateReleaseCompilation=true`, intentionally signing its compile-validation artifact with `testkey_untrusted.jks` (must never be published).
3. `.github/workflows/nightly.yml` (line 60) invokes `./gradlew assembleRelease` without `FISHBOWL_RELEASE_KEYSTORE_PATH` or `-PvalidateReleaseCompilation=true` (fails closed at `app/build.gradle:96`).
4. `app/build.gradle` (lines 81–106) treats `GITHUB_WORKFLOW == "Build Bot"` as sufficient to bypass release-keystore enforcement and retains hardcoded fallback credentials for `testkey_untrusted.jks` inside `signingConfigs.release`.

---

## 3. Published Releases Verification (13 Releases / 14 APKs)

Verified with `apksigner verify --verbose --print-certs` (Android SDK build-tools `36.0.0`). Every published APK and the local `v1.5.0-beta.1` release APK share certificate DN `CN=APK Signer, OU=Earth, O=Earth`, SHA-256 `b6da01480eefd5fbf2cd3771b8d1021ec791304bdd6c4bf41d3faabad48ee5e1`, SHA-1 `517955eabf69fc057c41c7d379dbbcef20ad85f2`, `2048`-bit RSA, `v1=true`, `v2=true`, `v3=false`, `v3.1=false`, `v4=false`.

| Tag | Published (UTC) | APK Asset | Size (B) | APK SHA-256 | Schemes |
| :--- | :--- | :--- | ---: | :--- | :--- |
| `v1.4.10-beta.2` | 2026-11-12 | `Fishbowl-v1.4.10-beta.2-release-universal.apk` | 222,979,625 | `69BD9DC263EEC8A0FB31B08F0DB77DBCB10B6ECAC0C3C38D4B360DF0C066A2C2` | v1, v2 |
| `v1.4.10-beta.1` | 2026-11-04 | `Fishbowl-v1.4.10-beta.1-release-universal.apk` | 338,722,175 | `FD79F0ED93E0A413EBD2F84FCF10FFF1A1F7C749DD10D1AC28CE703BCBB03AB9` | v1, v2 |
| `v1.4.9-beta.1` | 2026-10-28 | `Fishbowl-v1.4.9-beta.1-release-universal.apk` | 338,537,924 | `61B85A62497168ACF0C42321C47E3BFB663CD6F3AECF2384ADA25661F2A733D9` | v1, v2 |
| `v1.4.8` | 2026-10-18 | `Fishbowl-v1.4.8-release-universal.apk` | 338,869,921 | `91A424E63C6AC400C1C85134470CF96EE13F46996AB05668F70DC9447ED76F6F` | v1, v2 |
| `v1.4.8-beta.2` | 2026-10-16 | `Fishbowl-v1.4.8-beta.2-release-universal.apk` | 338,901,437 | `8AC58D02E84BD53D2FF2F53E2CE39139BB42FEE7ED0AB9B5F66070B78E65AC4C` | v1, v2 |
| `v1.4.7-beta.3` | 2026-10-04 | `Fishbowl-v1.4.7-beta.3-release-arm64-v8a.apk` | 251,737,535 | `27CB34EFB3D0714F02FA7931542A5AE856D245C28A1A7E2A4AB78AB2D16EB1B9` | v1, v2 |
| `v1.4.7-beta.3` | 2026-10-04 | `Fishbowl-v1.4.7-beta.3-debug-arm64-v8a.apk` | 257,661,021 | `70B29589CB0E472CAFAFBD55BBDDB064E7923F443248F255473D8F98780078BC` | v1, v2 |
| `v1.4.7-beta.1` | 2026-09-25 | `Fishbowl-v1.4.7-beta.1-release-universal.apk` | 338,122,725 | `D41DB73414ACD345174C6706D1EA3635592F5A2F760E9D512F7CBC60A7D11479` | v1, v2 |
| `v1.4.6` | 2026-09-23 | `Fishbowl-v1.4.6-release-universal.apk` | 338,122,159 | `D9F9AF398D988AFBF6483E8196F0226B8B90CF0C7557B566537BF20D05E8A930` | v1, v2 |
| `v1.4.5` | 2026-09-18 | `Fishbowl-v1.4.5-release-universal.apk` | 338,066,274 | `65C2409F2F47204CE6D42969C0DAEB2A135ED6BEBE9E4BC69F1D2A687C840A14` | v1, v2 |
| `v1.4.3` | 2026-09-01 | `Fishbowl-v1.4.3-release-universal.apk` | 271,632,707 | `61F6F6F772421D781EE248D1C6A6C84EBD68E01FF90DD7D947B46FBB998F058F` | v1, v2 |
| `v1.4.2` | 2026-08-30 | `Fishbowl-v1.4.2-universal.apk` | 271,629,158 | `36C6885DB004F4A039AE99B7702DB7A460C899A4B485FA1EF221782536063E7E` | v1, v2 |
| `v1.4.1` | 2026-08-30 | `Fishbowl-v1.4.1-universal.apk` | 271,629,102 | `9D00C58BEC2EBFE0319293B0412D77DC7206F42A3C602D8FD141E1785C5335C0` | v1, v2 |
| `v1.4.0` | 2026-08-27 | `Fishbowl-v1.4.0-release-universal.apk` | 271,618,431 | `995C0F5617AC1476A87299566C857DD66284941044BC3B864DAF0796516102BE` | v1, v2 |
| `v1.5.0-beta.1` (local) | unreleased | `Fishbowl-v1.5.0-beta.1-release-arm64-v8a.apk` | 122,228,173 | `B081443EBA4653E8D9A8AFF7F262405EFFCC58DFEACC82F1E82EB28B533517B0` | v1, v2 |

Packaging delta verified with `aapt2`: `v1.4.10-beta.2` used `targetSdkVersion 28` and universal ABIs (`arm64-v8a`, `armeabi-v7a`, `x86`, `x86_64`), whereas `v1.5.0-beta.1` uses `targetSdkVersion 35` and `arm64-v8a` only.

---

## 4. GitHub Actions Production Signing Secrets

Confirmed without reading any secret values:

- Secret metadata shows `FISHBOWL_RELEASE_KEYSTORE_BASE64`, `FISHBOWL_RELEASE_KEY_ALIAS`, `FISHBOWL_RELEASE_STORE_PASSWORD`, and `FISHBOWL_RELEASE_KEY_PASSWORD` were configured on `2026-11-04T12:06:26Z–29Z`.
- Release Bot runs `41825413734` (`v1.4.10-beta.1`, `2026-11-04T12:10:11Z`) and `43182146918` (`v1.4.10-beta.2`, `2026-11-12T08:24:00Z`) both logged `Configuring protected production release keystore from GitHub Secrets...`, loaded `$RUNNER_TEMP/fishbowl_release.keystore`, emitted no `[SECURITY NOTICE]` fallback warning, and yet both published APKs carry certificate SHA-256 `b6da01480eefd5fbf2cd3771b8d1021ec791304bdd6c4bf41d3faabad48ee5e1`.
- Releases `v1.4.0`–`v1.4.9-beta.1` (before `2026-11-04`) carry the exact same certificate.

---

## 5. Key Rotation Options & API 24–36 Compatibility Matrix

Because `app/testkey_untrusted.jks` is publicly committed, the original root key is permanently compromised.

- `android:sharedUserId="com.fishbowl.app"` is declared at `app/src/main/AndroidManifest.xml:5` (deprecated since API 29); no companion APKs share it in this repository.
- `gradle.properties` declares `minSdkVersion=21`, though runtime support begins at API 24.

| Option | API 24–27 (7.0–8.1) | API 28–32 (9–12L) | API 33–36 (13–16) | In-Place Upgrade | Security Posture |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **A: Keep `b6da0148...` (current)** | Public Termux key | Public Termux key | Public Termux key | Yes | **Unsafe**: anyone can sign spoofed updates over existing installs. |
| **B: v3 lineage (`--rotation-min-sdk-version 28 --set-rollback false`)** | Remains on v1/v2 with public Termux key | Pins new key only after user installs authentic rotated APK | Pins new key only after user installs authentic rotated APK | Yes (requires real API 28–36 test with `sharedUserId`) | **Partial**: API 24–27 and un-updated/fresh installs remain exposed to competing APKs or lineages signed with `testkey_untrusted.jks`. |
| **C: Clean break to new private keystore (recommended)** | New private key only (v1/v2/v3) | New private key only (v2/v3) | New private key only (v2/v3/v3.1) | No (`INSTALL_FAILED_UPDATE_INCOMPATIBLE`; one-time reinstall) | **Strongest**: complete cryptographic separation from `testkey_untrusted.jks` across all API levels immediately. |

---

## 6. Backup/Restore Compatibility & Clean-Break Migration Guide

Verified in `BackupRestoreManager.java`, `BackupModels.kt`, `BackupDiscovery.kt`, `BackupScreen.kt`, `FishbowlKeystoreCrypto.java`, `JellyfinAccountManager.java`, `JellyfinApiClient.kt`, and `AndroidManifest.xml` (`android:allowBackup="false"`).

- **Survives uninstall:** Manual backup ZIPs in `/storage/emulated/0/FishbowlMedia/Backups`, `Downloads/FishBowl_Backups`, removable drives, or user-chosen SAF folders (format v4 accepts v1–v4, verifies per-entry SHA-256 and SQLite integrity, enforces zip-slip/zip-bomb bounds, rewrites legacy `com.termux` paths, uses rollback snapshot journal). Media files are untouched.
- **Deleted on uninstall:** `files/auto_backups/`, `getExternalFilesDir(null)/Backups`, persisted SAF URI grants (re-select ZIP manually), bundled `files/usr` runtime (re-extracted offline on first launch), and Android Keystore key `fishbowl_credential_master_key_v1`.
- **Keystore impact:** `jellyfin.db`, `.config/jellyfin`, `root/`, plugins, and Jellyfin user password hashes are independent of Android Keystore and restore intact. `fishbowl_jellyfin_api.xml` is already excluded from external exports. `fishbowl_jellyfin_secure_credentials.xml` safely returns `null` from `decrypt()` until the user signs back into Fishbowl UI once.

Migration steps (Option C clean break):

1. Open `Settings` -> `Backup & Restore` and export a manual backup snapshot to `/storage/emulated/0/FishbowlMedia/Backups`, `Downloads/FishBowl_Backups`, or a user-chosen SAF folder.
2. Verify the backup finishes cleanly and record the official release APK SHA-256 checksum.
3. Uninstall the previous Fishbowl build (external backups and media files remain untouched).
4. Verify the downloaded `v1.5.0-beta.1` APK SHA-256 and new signing certificate fingerprint, then install (`arm64-v8a` required).
5. Launch Fishbowl and allow offline runtime extraction and startup verification to complete.
6. Grant All Files Access when prompted, or tap `CHOOSE SAF BACKUP ARCHIVE...` in the `EXISTING BACKUP DETECTED` dialog (or `Settings` -> `Backup & Restore` -> `CHOOSE FROM FILES... (SAF)`) and select the saved ZIP.
7. Tap `RESTORE NEWEST BACKUP` or `RESTORE NOW`, wait for SQLite integrity verification and startup, and re-enter the Fishbowl UI admin login password once if prompted.

---

## 7. Release-Readiness & Pending SM6450 Verification

- **Verdict:** Option C signing implementation is complete on `feature/v1.5.0-beta.1-signing-audit`. Hold merge, tag, and publication of `v1.5.0-beta.1` pending maintainer approval and live uninstall/reinstall/restore validation.
- **SM6450 (`v1.5.0-beta.1` R8 Release, installed in place at `2026-12-27 20:52:16`):**
  - **PASS:** Cold server start (`15.701s` wall, `BENCH` `13.49s` ready / `13.08s` core), 4/4 endpoints `HTTP 200` (`/health` x5 `14.96 ms` avg), 20s screen-off hosting (PID `16554` continuous, 4/4 `HTTP 200`), process hygiene (`1` app, `1` `libdotnethost.so`, `0` orphan FFmpeg), `0` crashes/ANRs/Termux hits, settled 5s idle CPU `0` ticks app / `0` ticks Jellyfin, combined `228.7 MiB` total PSS (`~116.6 MiB` RAM + `117.6 MiB` swap), Home/Permissions/Accounts/About/`BENCH DETAILS` screenshots.
  - **BLOCKED / NOT TESTED:** Clean `BENCH SUMMARY` screenshot, warm server startup timing, real-client Direct Play, hardware transcoding and seeking (`run-as` restricted on Release APK), background playback, live memory-pressure recovery, and live destructive uninstall/reinstall/restore migration test.

---

## 8. Option C Implementation Record (2026-12-28)

- **New private production keystore:** Generated `PKCS12`, `4096`-bit RSA, `SHA256withRSA`, alias `fishbowl-release`, DN `CN=Fishbowl, OU=Release, O=Suz41`, serial `b65f039ceb667f17`, valid `2026-12-28` to `2054-05-15`. Keystore file (`4,332` B, file SHA-256 `4F2C69EA00B4A2F81A25E766E66660BD0447D7EBDC8DA9EDF6BFE6646A88A094`) and credentials stored exclusively outside Git with owner/SYSTEM-only NTFS ACLs (`%USERPROFILE%\.fishbowl-signing\` and `%USERPROFILE%\Documents\Fishbowl_Signing_Backup\`, verified identical byte-for-byte; copy to offline removable storage/password manager recommended).
- **Public production certificate fingerprint:**
  - SHA-256: `a5fafa824fb53276b71644129a6cdd76b56345b45493a0ad25d8327735ff350b`
  - SHA-1: `5c2e8fc7ef01ed1521c29e7689a55cfaf449bd9b`
- **GitHub Actions secrets updated (`2026-12-28T07:16:25Z–28Z`):** `FISHBOWL_RELEASE_KEYSTORE_BASE64`, `FISHBOWL_RELEASE_KEY_ALIAS`, `FISHBOWL_RELEASE_STORE_PASSWORD`, `FISHBOWL_RELEASE_KEY_PASSWORD` (piped via stdin; zero stdout exposure).
- **Hardened files:**
  - `app/build.gradle`: enabled `enableV1Signing`, `enableV2Signing`, `enableV3Signing`; removed `GITHUB_WORKFLOW == "Build Bot"` bypass; blocked `testkey_untrusted.jks` even if supplied explicitly via `FISHBOWL_RELEASE_KEYSTORE_PATH`; required non-empty alias/store/key passwords when a release keystore path is set.
  - `.github/workflows/release.yml`: stopped exporting passwords to `$GITHUB_ENV` (scoped strictly to Gradle build step `env:`); wrote `$RUNNER_TEMP/fishbowl_release.p12` with `chmod 600`; added mandatory `apksigner` step rejecting `b6da0148...`, pinning `a5fafa82...`, and asserting `v2` + `v3` schemes; included clean-break migration notice and cert SHA-256 in release body.
  - `.github/workflows/nightly.yml`: added `-PvalidateReleaseCompilation=true` so scheduled compile checks do not fail on missing release secrets.
  - `docs/release-notes-v1.5.0-beta.1.md`: updated signing section with pinned SHA-256/SHA-1 and one-time migration steps.
- **Verification:**
  - Signed Release APK (`Fishbowl-v1.5.0-beta.1-release-arm64-v8a.apk`): `122,233,123` B, SHA-256 `700CF2D94EDA3429F3F188ADCA17E568A5167F835236385FAD4AB166AC557C92`, `apksigner` `Verifies` (`v1=true`, `v2=true`, `v3=true`, `RSA 4096`, `a5fafa82...`), `zipalign -c -P 16 4` exit `0`.
  - Negative testkey guard: passing `app/testkey_untrusted.jks` in `FISHBOWL_RELEASE_KEYSTORE_PATH` exited `1` with `Refusing to sign release build with public testkey_untrusted.jks!`.
  - Backup/restore unit tests: `26/26` passed (`BackupRecoveryHardeningTest` `4/4`, `BackupRestoreSecurityTest` `13/13`, `Phase5StorageAndBackupTest` `9/9`).
  - SM6450 non-destructive clean-break check: `adb install -r` failed with `INSTALL_FAILED_UPDATE_INCOMPATIBLE` (exit `1`), leaving installed `v1.5.0-beta.1` (`2026-12-27 20:52:16`) intact. Existing external backup confirmed at `/storage/emulated/0/FishbowlMedia/Backups/FishBowl_Backup_20261228_120151.zip` (`115M`).
- **Blockers before publish:** Local offline copy of backup folder to external USB/password manager, live uninstall/reinstall/restore test with user confirmation, and remaining unlocked SM6450 UI/playback checks.
