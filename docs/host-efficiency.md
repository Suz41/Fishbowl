# Host efficiency and resource-aware maintenance

These changes operate in the Fishbowl Android host. They do not patch the bundled Jellyfin server DLLs or FFmpeg.

## Changes

- Live logs retain at most 1,000 entries and 128 Ki characters; the error tail retains 500 entries and 128 Ki characters. A single entry is capped at 8,192 characters. UI and terminal request just the recent lines. Automatic eviction leaves disk logs untouched.
- Artwork accounts for actual bitmap allocation, uses power-of-two downsampling with a 2 Mi-pixel decoded budget and a longest-edge cap, and avoids retaining both the raw square-notification source and its processed thumbnail. Under pressure, decoded cache insertions and optional notification artwork are curtailed.
- Optional maintenance and one-second playback notification ticks are suppressed when Android reports low memory, available RAM is under 256 MiB, or thermal status is moderate or higher. Suppression lasts for 60 seconds after the last pressure observation. Existing five-second sessions polling continues, and already-running playback and FFmpeg jobs are not reconfigured. Deferred maintenance rechecks the policy before starting; active sessions, a 60-second post-playback grace period, and low storage still defer background scans.
- Automatic app-open scans can use the existing targeted quick scan only for 30 minutes following a successful full scan with no reported errors and no pending library changes. Explicit full scans, the server-start scan, storage remounts and pending configuration changes retain full-scan behavior. A failed scan invalidates the reuse window. Quick scans compare tracked-media size/timestamp snapshots; sidecar-only metadata may wait until a full scan. Jellyfin's own scheduled tasks are unchanged.
- Startup health probes still run at the existing cadence, while disk-log enumeration and UI status notifications are reduced. The DB fast path requires a clean DB with no WAL/SHM/rollback journal and a matching runtime/DB signature. Consume the persisted clean marker before launching; a stale marker must not survive a crash. Invalidate old markers on upgrade. Request-to-launch and individual startup stage measurements are recorded separately rather than adding overlapping durations.
- Diagnostics history records `automatic_scan`, `splashscreen_post_scan`, `host_optional_work` and startup phase measurements. The splash event measures the existing Jellyfin task; it does not cache or bypass the task internally.

## Device regression checklist

1. Repeatedly open and close Fishbowl during high-bitrate direct play. Confirm no playback interruptions and observe app/.NET PSS and SwapPSS for 30–60 minutes. Check the manual disk log view still works.
2. Run a full scan on a small test library. Reopen the idle app after the existing cooldown: expect a quick automatic scan within 30 minutes. Add/change/remove media, add sidecar metadata, disconnect/remount storage, and start a manual full scan. Verify library consistency and no removals due to offline storage. Confirm a failed scan does not grant quick-scan eligibility.
3. Run the Phase 1/2 benchmarks before and after heat or memory pressure. Verify optional-work transitions in diagnostic history, unchanged active playback, and recovery after the cooldown. No active transcode adaptation is implemented here.
4. Compare startup timings in at least five cold and five warm starts, including clean stop/restart, force termination, and runtime replacement. Verify full integrity checks after an unclean exit. Check startup/readiness after invalid or absent marker.
5. Compare prior 9–12 second library scan baseline (about 8 seconds in SplashscreenPostScanTask) against new diagnostic events. Do not claim an upstream splash cache or measured time saving until device testing.

Full APK build and hardware performance testing require the Android build environment and target devices.
