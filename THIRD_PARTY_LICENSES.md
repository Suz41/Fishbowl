# Third-Party Licenses & Open Source Attributions

## Project License

Original Fishbowl project code is licensed under the **GNU General Public License, version 3 only (`GPL-3.0-only`)**. The canonical license text is in [`LICENSE`](LICENSE), and project copyright attribution is in [`COPYRIGHT.md`](COPYRIGHT.md).

This license applies only to original Fishbowl contributions and does not relicense third-party software. Each dependency, runtime component, and bundled library remains subject to its own upstream license and notices.

---

## 1. Bundled Runtime & App Dependencies (`feature/adaptive-reliability-phase8` branch)

Component presence and versions reflect the current `feature/adaptive-reliability-phase8` build (`v1.4.11-beta.1`, `versionCode 101418`). See [`docs/runtime-compatibility-manifest.json`](docs/runtime-compatibility-manifest.json) and [`app/src/main/assets/runtime-bundle-manifest.json`](app/src/main/assets/runtime-bundle-manifest.json) for machine-readable archive checksums and component metadata.

### Bundled Server Runtime (ARM64 Bionic)

| Component | Version | Upstream Repository | License |
| :--- | :--- | :--- | :--- |
| **Jellyfin Media Server & Web** | `12.4.0` | [jellyfin/jellyfin](https://github.com/jellyfin/jellyfin) | GNU GPL-2.0 |
| **Microsoft .NET / ASP.NET Core Runtime** | `10.0.16-2` | [dotnet/runtime](https://github.com/dotnet/runtime) | MIT License |
| **Jellyfin FFmpeg** | `8.1.3-2` (`Jellyfin-Fishbowl-8.1.3-2`) | [jellyfin/jellyfin-ffmpeg](https://github.com/jellyfin/jellyfin-ffmpeg) | LGPL-2.1+ / GPL-2.0+ (optional GPL-3.0+ components) |
| **Native `.NET` Host Launcher (`dotnethost.c`)** | Adapted from Pocketfin | [waadarsh/Pocketfin](https://github.com/waadarsh/Pocketfin) | GNU GPL-3.0 |
| **Termux Bionic Dependency Packages** | ARM64 Bionic (pinned build inputs) | [termux/termux-packages](https://github.com/termux/termux-packages) | Package-specific open-source licenses (GPL/MIT/Apache/BSD) |
| **SQLite3 (`libe_sqlite3.so`)** | `3.55.0` | [sqlite/sqlite](https://sqlite.org) | Public Domain |
| **OpenSSL (`libssl.so.3`, `libcrypto.so.3`)** | `3.5.10` | [openssl/openssl](https://www.openssl.org) | Apache License 2.0 |
| **ICU** | Bundled | [unicode-org/icu](https://icu.unicode.org) | Unicode License |
| **FreeType** | Bundled | [freetype/freetype](https://freetype.org) | FreeType License (FTL) / GPL-2.0 |
| **Fontconfig** | Bundled | [fontconfig/fontconfig](https://gitlab.freedesktop.org/fontconfig/fontconfig) | MIT / Permissive |

### Android App Dependencies (`app/build.gradle`)

| Dependency | Version | Source / Provider | License |
| :--- | :--- | :--- | :--- |
| **Kotlin Standard Library** | `2.1.20` | [JetBrains/kotlin](https://github.com/JetBrains/kotlin) | Apache License 2.0 |
| **AndroidX Annotation** | `1.11.0` | [AndroidX](https://developer.android.com/jetpack/androidx) | Apache License 2.0 |
| **AndroidX AppCompat** | `1.6.1` | [AndroidX](https://developer.android.com/jetpack/androidx) | Apache License 2.0 |
| **AndroidX Core** | `1.13.1` | [AndroidX](https://developer.android.com/jetpack/androidx) | Apache License 2.0 |
| **AndroidX DocumentFile** | `1.1.0` | [AndroidX](https://developer.android.com/jetpack/androidx) | Apache License 2.0 |
| **Material Components** | `1.12.0` | [material-components-android](https://github.com/material-components/material-components-android) | Apache License 2.0 |
| **AndroidX CameraX** (`core`, `camera2`, `lifecycle`, `view`) | `1.4.2` | [CameraX](https://developer.android.com/training/camerax) | Apache License 2.0 |
| **Apache Commons Compress** | `1.28.0` | [apache/commons-compress](https://github.com/apache/commons-compress) | Apache License 2.0 |
| **XZ for Java** | `1.12` | [tukaani-project/xz-java](https://tukaani.org/xz/java.html) | 0BSD / Public Domain |
| **Android Desugar JDK Libs** | `1.1.5` | [google/desugar_jdk_libs](https://github.com/google/desugar_jdk_libs) | GPL-2.0 with Classpath Exception |
| **Google ML Kit Text Recognition** | `16.0.1` | [ML Kit](https://developers.google.com/ml-kit) | Google ML Kit / Google APIs Terms of Service (proprietary) |
| **Google ML Kit Barcode Scanning** | `17.3.0` | [ML Kit](https://developers.google.com/ml-kit) | Google ML Kit / Google APIs Terms of Service (proprietary) |

### Test-Only Dependencies (Not Shipped in APK)

| Dependency | Version | License |
| :--- | :--- | :--- |
| **JUnit** | `4.13.2` | Eclipse Public License 1.0 |
| **Robolectric** | `4.17` | MIT License |
| **org.json** | `20231013` | JSON License / Public Domain style |

> **Removed from `test/opt`:** Older Fishbowl releases bundled or integrated Radarr, Sonarr, Prowlarr, Jackett, Transmission, Bazarr, Seerr/Jellyseerr, Lidarr, Markwon, Guava, and Termux terminal Java modules. Those components are no longer shipped or built in `test/opt`.

---

## 2. Key License Notes

- **Jellyfin Media Server (`GPL-2.0`):** Copyright (c) 2018–2026 Jellyfin Contributors. Licensed under GNU GPL-2.0. Fishbowl is an independent community project not affiliated with or endorsed by Jellyfin.
- **Jellyfin FFmpeg (`GPL-3.0+` / `LGPL-2.1+`):** Copyright (c) FFmpeg Developers and Jellyfin Contributors. Bundled binary (`Jellyfin-Fishbowl-8.1.3-2`) is compiled with `--enable-gpl --enable-version3 --enable-jni --enable-mediacodec --enable-opencl` (including `libx264`, `libx265`, `libdav1d`, `libsvtav1`, `libvpx`, `libass`, `libzimg`) and without `--enable-nonfree`. Any public redistribution of a rebuilt FFmpeg binary must supply the exact corresponding source commit, patches (`patches/ffmpeg-mediacodec-hls.patch`), and build flags (see [`scripts/build-ffmpeg-mediacodec.sh`](scripts/build-ffmpeg-mediacodec.sh) and [`scripts/build-android-integration.sh`](scripts/build-android-integration.sh)).
- **Microsoft .NET Runtime (`MIT`):** Copyright (c) .NET Foundation and Contributors.
- **Google ML Kit (proprietary, on-device):** Text recognition and barcode scanning execute locally on the device. Under Google's ML Kit Terms of Service, ML Kit libraries are not open source, must not be reverse-engineered, and may send aggregated usage/diagnostic metrics to Google. See <https://developers.google.com/ml-kit/terms>.
- **GPLv3 Compatibility & Distribution:** When redistributing modified Fishbowl APKs containing GPL-licensed components, comply with the applicable GPLv2/GPLv3 terms, including providing Corresponding Source where required and preserving copyright and license notices.

---

## 3. Trademark Disclaimers

- **Jellyfin** is a trademark of the Jellyfin Project, used descriptively to indicate compatibility.
- **Termux** is a trademark of its respective authors.
- **Android**, **Google**, and **ML Kit** are trademarks of Google LLC.
- **.NET** is a trademark of Microsoft Corporation.
- All other trademarks belong to their respective owners.

---

## 4. Disclaimer of Warranty & Limitation of Liability

THERE IS NO WARRANTY FOR THE PROGRAM, TO THE EXTENT PERMITTED BY APPLICABLE LAW. EXCEPT WHEN OTHERWISE STATED IN WRITING, THE COPYRIGHT HOLDERS AND/OR OTHER PARTIES PROVIDE THE PROGRAM "AS IS" WITHOUT WARRANTY OF ANY KIND, EITHER EXPRESSED OR IMPLIED, INCLUDING, BUT NOT LIMITED TO, THE IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE. THE ENTIRE RISK AS TO THE QUALITY AND PERFORMANCE OF THE PROGRAM IS WITH YOU.

IN NO EVENT UNLESS REQUIRED BY APPLICABLE LAW OR AGREED TO IN WRITING WILL ANY COPYRIGHT HOLDER, OR ANY OTHER PARTY WHO MODIFIES AND/OR CONVEYS THE PROGRAM AS PERMITTED ABOVE, BE LIABLE TO YOU FOR DAMAGES, INCLUDING ANY GENERAL, SPECIAL, INCIDENTAL OR CONSEQUENTIAL DAMAGES ARISING OUT OF THE USE OR INABILITY TO USE THE PROGRAM.

---

## 5. Lawful Media & Anti-Piracy Policy

Fishbowl is a personal media-server hosting utility intended solely for lawful private use with self-owned, personal, Creative Commons, or public-domain media. Fishbowl does not host, stream, index, distribute, or endorse copyrighted media, torrents, or unauthorized streams. Users are solely responsible for ensuring compliance with all applicable copyright and intellectual property laws.

---

## 6. AI-Assisted Development Disclosure

Parts of Fishbowl's implementation, bug fixes, tests, CI workflows, and documentation are developed with the assistance of AI tools (including Google DeepMind Antigravity and Gemini CLI). All AI-assisted changes undergo maintainer review, automated unit testing, and physical ARM64 Android hardware testing prior to release.
