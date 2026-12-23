# Phase 2: decoder validation and runtime integration gate

## Why validation comes first

The bundled Android ARM64 FFmpeg 7.1.4-Jellyfin reported only OpenCL in its hardware-acceleration list on the tested device. Its V4L2 H.264 encode and HEVC decode attempts failed with permission errors; no MediaCodec decoder was listed. OpenCL compute support is not evidence of a working video decode/encode path. The Android framework may nevertheless expose usable hardware codecs to an app.

The runtime in this repository is delivered as prebuilt compressed archive parts; the FFmpeg build sources/recipe and Jellyfin server sources are not present. This change does **not** replace the native runtime, set an unsupported hardware acceleration enum in encoding.xml, or change playback/transcoding policy.

## Run the decoder benchmark

1. Stop Jellyfin (and playback). In Settings → Media & Playback → Benchmarks & Diagnostics, choose **Test Decoders**.
2. Each generated MP4 fixture contains 48 video frames, 1280×720 at 24 fps. H.264 uses 8-bit yuv420p; HEVC uses Main 10 yuv420p10le. These are synthetic SDR patterns, not a real HDR movie or tone-mapping workload.
3. The same fixture is used to test:
   - Native FFmpeg software decoder (`h264` or `hevc`, two requested decode threads).
   - Explicit FFmpeg MediaCodec decoder (`h264_mediacodec` or `hevc_mediacodec`).
   - Explicit FFmpeg V4L2 decoder (`h264_v4l2m2m` or `hevc_v4l2m2m`).
   - Android MediaCodec via a specifically named, OS-classified hardware decoder (Android 10/API 29+). Older Android versions report that hardware classification is unavailable instead of guessing from a codec name.
4. View History or export the JSON/CSV ZIP to compare results. Each result identifies the backend, source codec/bit depth, input and output frame counts, elapsed time and device state. FFmpeg entries include version, exit code, speed and peak RSS when reported. Native MediaCodec entries include the selected decoder name, EOS and elapsed-time-derived FPS/speed, not FFmpeg RSS. Native attempts also leave start/finish events to aid restart diagnosis. A completed result means all 48 frames were produced (and for Android, EOS was seen); no silent software fallback is requested.

The benchmark shares the encoder benchmark's single-run lock, memory/thermal checks, and cancellation. The generated files are private temporary cache fixtures; original media is never accessed. Temporary files are deleted after each fixture; abandoned files are removed when a later decoder suite starts. Each FFmpeg child has a 30-second timeout. The native decoder loop checks cancellation, device safety and a 30-second deadline; Android framework/vendor calls such as configure/start/release can block independently of the loop. No hard wall-clock guarantee is made for a vendor codec. ByteBuffer decoding (without a display surface) is tested; a vendor codec limited to surface output may not pass even if it supports ordinary playback. The first matching Android hardware decoder is tested, not every installed codec. None of these tests establishes sustained speed, HDR correctness, power efficiency or Jellyfin playback compatibility.

## What counts as evidence for the next integration stage

| Result | Interpretation |
|---|---|
| Android codec completed, FFmpeg MediaCodec missing/failed | Android app has a usable tested hardware decoder; standalone FFmpeg does not yet have a proven route. |
| FFmpeg MediaCodec completed | The standalone process can produce frames from the tested fixture. Jellyfin command generation and end-to-end playback still need validation. |
| V4L2 permission denied | This tested app/runtime route is not usable; do not weaken Android isolation to force it. |
| Software completed | Working baseline for this fixture only. |
| Fixture generation failed | No decoder conclusion for that fixture; inspect the generation result. |

### Runtime/server work still required

- Obtain the exact source revisions and reproducible Android build recipe for the bundled FFmpeg, Jellyfin patches, NDK/API target, dependent shared libraries and runtime packaging.
- Build a candidate with FFmpeg's MediaCodec decoder support and the appropriate NDK or JNI initialization for a standalone Android process. Confirm codec listings, initialization and real frame output on the target APIs and SoCs; listing a decoder alone is insufficient.
- Inspect the matching Jellyfin source's hardware acceleration enum, FFmpeg argument generator and filter graph. If needed, implement an Android backend that explicitly selects the tested decoder and compatible frame-transfer/format/scale/tone-map path. Do not assume the standard Jellyfin server accepts `mediacodec`.
- Preserve the current runtime as rollback, use the existing staged runtime installer's integrity verification, and validate the candidate against the software baseline. Require sustained real-file HEVC Main10 decode, conversion, actual audio/subtitle handling, HDR→SDR testing when requested, seeking, and Jellyfin session playback. Test unexpected restart, thermal and low-memory cases without deliberately inducing a device failure.
- Enable hardware decoding only after the actual bundled binary and Jellyfin path are verified; retain software/Direct Play fallback. Hardware encoding is an independent follow-up.

References:
- Android MediaCodec: https://developer.android.com/reference/android/media/MediaCodec
- Android MediaCodecInfo: https://developer.android.com/reference/android/media/MediaCodecInfo
- Jellyfin hardware acceleration: https://jellyfin.org/docs/general/post-install/transcoding/hardware-acceleration/
- FFmpeg codec documentation: https://ffmpeg.org/ffmpeg-codecs.html

## Validation status

Host FFmpeg 7.1.6 generated both fixtures with the intended formats and 48 frames, and software-decoded all 48 for each. Java sources were syntax-parsed. Android SDK/Gradle build, unit-test execution and on-device MediaCodec validation are pending.
