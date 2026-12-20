# Fishbowl Universal Client Capability Reporting SDK

One common Schema v1 contract (`schema/capability-report-v1.json`) shared by all platform adapters reporting verified OS-level hardware and display capabilities to Fishbowl's authenticated receiver (`POST /api/v1/device-capabilities` on port `8097`).

## Built-in JS Adapters (`fishbowl-capability-sdk.js`)

| Adapter | Platform APIs Used | Unexposed Fields (`null` / `[]`) |
| --- | --- | --- |
| Samsung Tizen TV | `tizen.systeminfo`, `webapis.productinfo`, `webapis.avinfo` | Per-format HDR flags (HDR10/HDR10+/Dolby Vision/HLG), refresh rates, colour depth, colour modes, wide colour gamut, HW decoder inventory |
| LG webOS TV | `webOS.deviceInfo` (`modelName`, `sdkVersion`, `uhd`, `hdr10`, `dolbyVision`, `dolbyAtmos`) | Refresh rates, colour depth, colour modes, wide colour gamut, HDR10+, HLG, HW decoder inventory |
| Web Browser | `screen`, `devicePixelRatio`, `matchMedia('(dynamic-range: high)')`, `matchMedia('(color-gamut: p3)')` | Physical panel resolution, refresh rates, HDR10/HDR10+/Dolby Vision/HLG, colour depth, HW decoder inventory |

## Native Adapters Implementing Schema v1

External client applications outside the Fishbowl Android repository implement the same JSON payload (`schema/capability-report-v1.json`) and POST with `Authorization: Bearer <pairingToken>`:

- **Android / Android TV:** `DisplayManager`, `Display.getMode()`, `Display.getSupportedModes()`, `Display.getHdrCapabilities()`, `Display.isWideColorGamut()`, `MediaCodecList`, `AudioManager.getDevices(GET_DEVICES_OUTPUTS)` (built directly into Fishbowl via `NativeDeviceDetector.kt`).
- **Windows:** DXGI (`IDXGIOutput6`), Direct3D / Media Foundation hardware decoders, WASAPI audio endpoints.
- **Linux:** DRM/KMS / EDID (`libdrm`), VA-API / NVDEC decoders, PipeWire / ALSA sinks.
- **macOS / iOS / tvOS:** `AVDisplayManager` / `NSScreen` / `UIScreen`, VideoToolbox hardware decoders, `AVAudioSession` / CoreAudio.

Every adapter leaves any property not exposed by its platform API as `null` or `[]` so Fishbowl renders `Not exposed by this platform API`. Raw hardware identifiers (such as Samsung DUID) and Jellyfin credentials are never transmitted.
