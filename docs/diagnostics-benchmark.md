# Fishbowl diagnostics and benchmark (Phase 1)

## Automatic recording

While the foreground Jellyfin service is running, a sample is captured approximately once per minute. The three private, bounded JSON rings retain 250 lifecycle events, 720 samples (about 12 hours of continuous minute sampling), and 80 codec test results. No media names, client addresses, authentication tokens, or raw FFmpeg logs are included. The data survives process death and app upgrades; it is excluded from Android automatic backup.

- App and Jellyfin PSS / RSS / SwapPSS and interval CPU usage when procfs allows access. CPU normalized across available cores is distinct from one-core CPU percentage. The first sample and unavailable measurements have no numeric value.
- Visible matched FFmpeg processes when transcode activity is reported or playback information is stale. An empty list is not proof the device has no FFmpeg processes.
- RAM, swap, battery, thermal state, loopback health latency and the most recent successful playback-mode counts (not a new Sessions poll). The scan flag covers Fishbowl's known library-sync operation, not arbitrary server-side scan activity.
- Startup HTTP readiness and Jellyfin core-startup completion are separate events; library-scan durations are extracted from Jellyfin completion logs.
- Native Jellyfin exits, supervisor timeouts, recovery scheduling, normal stop requests and sticky service recreation. Android 11+ application process exit records retain the OS-reported reason and status. Exit 137/143 and a null service intent are not proof of low-memory kills. On older Android or when exit info is unavailable, the reason can remain unknown.

## Using the tester

1. Settings → Media & Playback → **Benchmarks & Diagnostics**.
2. Stop Jellyfin explicitly before starting the test. Test Encoders attempts 720p/30 fps three-second synthetic H.264 encoding via libx264, V4L2, and MediaCodec, in that order. It records the actual FFmpeg version, progress, wall time, peak RSS, and errors. Hardware entries are runtime attempts, not capability claims.
3. The suite cancels on server activation, severe thermal status, low memory or user cancellation. Each encode attempt has a 30-second timeout; the version probe has a five-second timeout. The benchmark doesn't modify your Jellyfin settings, start or stop Jellyfin, or write existing media files.
4. View History shows a compact recent summary. Export JSON + CSV creates a shareable ZIP with the full retained history, one CSV per ring, and device/build metadata. Terminal users can also run `diagnostics`.

Reports store app version, version code, and build type. Exact git SHA is not embedded; label results with the source commit manually when comparing builds that share a version code. Historical Android exit records are linked by PID and timestamp; the recorded build metadata is the importer version, not necessarily the old process version.

## Verification on hardware

- Run a Direct Play session for at least five minutes; verify samples appear and playback remains smooth. Scan the library and verify a scan completion event. Stop/restart Jellyfin and verify startup milestones appear separately.
- On Android 11+, compare captured exit information after a controlled app termination with system-reported info. Do not deliberately induce OOM, battery or thermal shutdown.
- After stopping playback and Jellyfin, run the suite and inspect the real encoder outcomes. Cancel a run and check that FFmpeg terminates. Export and inspect JSON/CSV.
- Compare only equivalent workloads across builds/devices. A synthetic encode is not a HEVC decode, HDR tone-map, subtitle burn-in, sustained real-file transcoding, or end-to-end Jellyfin playback test. MediaCodec decode/encode integration and thermal-aware transcode control remain future work. See [Phase 2 decoder validation](mediacodec-decoder-validation.md).
