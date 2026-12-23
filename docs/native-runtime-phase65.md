# Phase 6.5 — Native runtime candidate lab

Base: `feature/production-readiness` at `4a3ac0ec178e3c5b4fff20ffe405b509f6853012`.

This branch deliberately does **not** change the deployed Jellyfin server, runtime
archive, manifest defaults, targetSdkVersion, hardware acceleration gate, or release signing.
It adds source-pinned, isolated ARM64 build candidates, not an installable runtime update.

| Component | Pinned source | Current work |
| --- | --- | --- |
| Jellyfin FFmpeg baseline | [v7.1.4-3](https://github.com/jellyfin/jellyfin-ffmpeg/tree/d4590e12452f94d40e413caecb34b08de608353b) | standalone MediaCodec candidate |
| Jellyfin FFmpeg upgrade | [v8.1.3-2](https://github.com/jellyfin/jellyfin-ffmpeg/tree/7250de8375a4959ac1c25c139ce9789fdac199fb) | standalone MediaCodec candidate |
| x264 | [stable commit](https://github.com/mirror/x264/tree/31e19f92f00c7003fa115047ce50978bc98c3a0d) | static PIC software H.264 fallback |
| OpenSSL 3.5.10 | [openssl-3.5.10](https://github.com/openssl/openssl/tree/938b2b47eb2a7c2d12fd0f23aa14b560249883ca) | statically linked to FFmpeg candidate; not a global libssl replacement |
| SQLite 3.55.0 | [official SQLite source](https://sqlite.org/releaselog/3_55_0.html) | separate CLI and libsqlite3.so candidate, not Jellyfin provider |
| .NET 10.0.16 | [v10.0.16](https://github.com/dotnet/runtime/tree/e90aefe1c96f1632dd6892fb72fc179ef60d64a6) | source pin only; Android CLI/ASP.NET packaging still required |
| Jellyfin 12.4.0 | [upstream v12.4](https://github.com/jellyfin/jellyfin/tree/83d0d0e7f76e23e2e085c8ff67d28b772d35967d) | source pin only; backend changes not yet implemented |

The candidate matrix uses NDK r29 (29.0.14206865) and targets API 24 (Android 7).
It is intentionally smaller than the production FFmpeg configuration: it does
not yet include all production codecs (x265, dav1d, SVT-AV1, VPX), filters
(zimg, libass, OpenCL), or fonts. Native FFmpeg software decoders, x264 and
MediaCodec are the initial integration target. Never substitute these binaries
for the working Jellyfin runtime. The Android documentation's API 21 declaration
does not establish that all API 24-targeted dependencies can run on Android 5/6.

## Why the previously proposed configuration would fail

Both pinned upstream FFmpeg configure scripts explicitly require
`--enable-jni` for `--enable-mediacodec`. A compiled JNI interface does not mean a
standalone FFmpeg process has a JVM; the NDK MediaCodec path can run without one.
NDK wrappers load libmediandk.so dynamically; a DT_NEEDED entry alone neither
proves nor disproves that MediaCodec will work. The corrected full-dependency
recipe now checks generated codec configuration and uses 16 KiB ELF alignment.

The candidate validation script checks AArch64 ELF64, position independence,
Android's linker64 for executables, and 16 KiB PT_LOAD alignment/congruence.
These checks do **not** prove API compatibility or actual codec operation.

## CI and local use

The `Native runtime candidate (experimental)` workflow runs on candidate build
changes pushed to this branch. It creates three independent jobs: `ffmpeg7`,
`ffmpeg8`, and `sqlite`. Each artifact includes the exact upstream source
snapshots (or digest-verified SQLite amalgamation), build scripts, checksums,
and configuration evidence. The archive preserves executable modes.

On a Linux x86_64 system with NDK r29, git, pkg-config, Perl and make:

```bash
export ANDROID_NDK_HOME=/path/to/android/ndk/29.0.14206865
export CANDIDATE_DIR="$PWD/out/ffmpeg8" # must be empty
bash scripts/build-native-candidate.sh ffmpeg8
```

The results are experimental CI artifacts, not a GitHub Release, an APK, or
an installer-compatible runtime archive. A successful build proves only
compilation and static ELF/config checks.

## Device and server acceptance criteria

1. Verify the artifact's SHA256SUMS and unpack into an isolated app-owned
   directory on the device, not the existing runtime prefix.
2. From Fishbowl's UID, run candidate ffmpeg/ffprobe version/codec listing and
   real H.264/HEVC/VP9 samples. Check frame counts, decode errors, and both
   H.264/HEVC encoder output validity. Hardware available in Android's inventory
   is not equivalent to hardware used by FFmpeg. Test explicit NDK codec mode
   when supported; newer Android binder services can fail outside a JVM.
3. Identify the existing runtime's **actual** OpenSSL and SQLite native provider:
   inspect current dotnet process loaded mappings for libssl/libcrypto/libsqlite3/
   libe_sqlite3; inspect Jellyfin's deps.json and provider build flags. Do not
   infer the managed provider version from the sqlite3 executable.
4. Build full FFmpeg using the existing runtime's ARM64 dependency toolchain
   and preserve every required codec, filter, license, CA bundle/config path,
   and runtime library dependency. Upgrade all cooperating libav libraries
   together; never swap only ffmpeg or one libav*.so.
5. Build the matching Android CoreCLR CLI host and ASP.NET shared framework
   from compatible 10.0.16 source; validate against Jellyfin 12.4.0 before
   changing the installed manifest.
6. Implement the Jellyfin MediaCodec backend and source-level splash caching
   against pinned v12.4 source. Verify real HLS seek, audio-only transcode,
   subtitle rendering, HDR/SDR color and software fallback. Keep the existing
   four-part gate closed until this and on-device validation pass.
7. Test SQLite with the actual managed provider and a disposable copy of the
   real schema; check its ABI and compile options, transactions, FTS, WAL,
   backup/restore and migration integrity. The candidate libsqlite3.so is not
   a replacement for libe_sqlite3.so without provider validation.
8. Do not enable hardware acceleration by default, update the bundled runtime,
   publish an APK, or release until installation/rollback and physical devices
   (including SM6450 and a 16 KiB-page ARM64 device) pass.

Status at introduction: source pins verified, shell syntax and ELF parser
unit tests passed locally. Cross-compilation and physical playback must be
confirmed from CI results and on-device tests; the initial commits do not
claim either. The production runtime remains unchanged and hardware acceleration
remains disabled.
