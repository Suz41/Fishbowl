# Fishbowl Tizen 5.5 Capability Reporter

This standalone module is designed to be dropped into a Samsung Tizen 5.5 Jellyfin client (`jellyfin-tizen`) because the Fishbowl Android host repository does not contain a Tizen client codebase and Android APIs cannot inspect remote TV hardware.

## Verified Tizen 5.5 APIs Used

| Field | Tizen 5.5 API | Notes |
| --- | --- | --- |
| Tizen version | `tizen.systeminfo.getCapability("http://tizen.org/feature/platform.version")` | Returns platform version string |
| Logical / UI display resolution | `tizen.systeminfo.getPropertyValue("DISPLAY", cb)` | Usually `1920x1080` web UI canvas even on 4K TVs |
| Model / model code / firmware | `webapis.productinfo.getRealModel()`, `getModel()`, `getModelCode()`, `getFirmware()` | Commercial and platform identifiers |
| Physical panel tier | `webapis.productinfo.isUdPanelSupported()`, `is8KPanelSupported()`, `isOledPanelSupported()` | Boolean flags only; raw pixel dimensions are not exposed |
| Generic HDR support | `webapis.avinfo.isHdrTvSupport()` | Boolean flag; does not distinguish HDR10 vs HDR10+ vs HLG |

## Not Exposed by Tizen 5.5 Public JS APIs

The following fields are sent explicitly as `null` or `[]` so Fishbowl displays `Not exposed by device API` instead of guessing:

- `hdr10`, `hdr10Plus`, `dolbyVision`, `hlg` (no `isHdr10Plus` / `isDolbyVision` / `isHlg` methods exist on `webapis.avinfo` or `webapis.productinfo`)
- `supportedRefreshRatesHz`
- `displayColourModes`
- `colourDepth`
- `wideColorGamut`
- `hardwareVideoDecoders` / `hardwareAudioDecoders`

## Required `config.xml` Entries in `jellyfin-tizen`

```xml
<tizen:privilege name="http://developer.samsung.com/privilege/productinfo"/>
<tizen:privilege name="http://tizen.org/privilege/system"/>
<access origin="http://<FISHBOWL_LAN_IP>:8097" subdomains="false"/>
```

Include Samsung Web APIs in `index.html`:

```html
<script type="text/javascript" src="$WEBAPIS/webapis/webapis.js"></script>
<script type="text/javascript" src="fishbowl-tizen-reporter.js"></script>
```

## Pairing and Usage

1. On the Fishbowl Android phone, open the Connected Device screen for the Samsung TV and tap **Enable Tizen / Remote Receiver** to start the LAN-only receiver on port `8097` and view the pairing token.
2. Call from `jellyfin-tizen` after authentication once you have Jellyfin's `deviceId` (and optional `sessionId`):

```javascript
window.FishbowlTizenReporter.send({
    endpointUrl: 'http://<FISHBOWL_LAN_IP>:8097/api/v1/device-capabilities',
    pairingToken: '<32_HEX_PAIRING_TOKEN>',
    deviceId: jellyfinDeviceId,
    sessionId: currentSessionId || null
}, function (err) {
    if (err) console.warn('Fishbowl capability report failed:', err.message);
});
```

Raw Samsung DUID is intentionally never read or transmitted.
