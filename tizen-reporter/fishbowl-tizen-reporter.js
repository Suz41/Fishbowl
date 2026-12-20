/*
 * Fishbowl Tizen 5.5 Native Capability Reporter (drop-in module for jellyfin-tizen).
 *
 * Uses ONLY verified Samsung Tizen 5.5 Web / Product APIs:
 *   - tizen.systeminfo.getCapability("http://tizen.org/feature/platform.version")
 *   - tizen.systeminfo.getPropertyValue("DISPLAY", cb)
 *   - webapis.productinfo.getRealModel(), getModel(), getModelCode(), getFirmware()
 *   - webapis.productinfo.isUdPanelSupported(), is8KPanelSupported(), isOledPanelSupported()
 *   - webapis.avinfo.isHdrTvSupport()
 *
 * Does NOT invent unsupported Tizen 5.5 APIs (no isHdr10Plus, no isDolbyVision, no isHlg,
 * no panel refresh-rate inventory, no panel bit-depth API, no MediaCodecList equivalent).
 * All unexposed properties are sent explicitly as null so Fishbowl renders
 * "Not exposed by device API". Raw Samsung DUID is intentionally never transmitted.
 */
(function (global) {
    'use strict';

    function safeCall(fn) {
        try {
            var val = fn();
            return (val === undefined) ? null : val;
        } catch (_err) {
            return null;
        }
    }

    function readDisplayResolution(callback) {
        try {
            if (global.tizen && global.tizen.systeminfo && global.tizen.systeminfo.getPropertyValue) {
                global.tizen.systeminfo.getPropertyValue(
                    'DISPLAY',
                    function (display) {
                        if (display && display.resolutionWidth > 0 && display.resolutionHeight > 0) {
                            callback(display.resolutionWidth + 'x' + display.resolutionHeight + ' (Tizen UI canvas)');
                        } else {
                            callback(null);
                        }
                    },
                    function () {
                        callback(null);
                    }
                );
                return;
            }
        } catch (_err) {}
        callback(null);
    }

    function collectTizen55Capabilities(options, callback) {
        var opts = options || {};
        var productInfo = (global.webapis && global.webapis.productinfo) ? global.webapis.productinfo : null;
        var avInfo = (global.webapis && global.webapis.avinfo) ? global.webapis.avinfo : null;
        var sysInfo = (global.tizen && global.tizen.systeminfo) ? global.tizen.systeminfo : null;

        var platformVersion = sysInfo
            ? safeCall(function () { return sysInfo.getCapability('http://tizen.org/feature/platform.version'); })
            : null;
        var realModel = productInfo ? safeCall(function () { return productInfo.getRealModel(); }) : null;
        var model = productInfo ? safeCall(function () { return productInfo.getModel(); }) : null;
        var modelCode = productInfo ? safeCall(function () { return productInfo.getModelCode(); }) : null;
        var firmware = productInfo ? safeCall(function () { return productInfo.getFirmware(); }) : null;

        var isUhd = productInfo ? safeCall(function () { return productInfo.isUdPanelSupported(); }) : null;
        var is8k = productInfo ? safeCall(function () { return productInfo.is8KPanelSupported(); }) : null;
        var isOled = productInfo ? safeCall(function () { return productInfo.isOledPanelSupported(); }) : null;
        var hdrSupported = avInfo ? safeCall(function () { return avInfo.isHdrTvSupport(); }) : null;

        var physicalPanelLabel = null;
        if (is8k === true) {
            physicalPanelLabel = '8K panel (is8KPanelSupported=true)';
        } else if (isUhd === true) {
            physicalPanelLabel = 'UHD / 4K panel (isUdPanelSupported=true)';
        } else if (isUhd === false && is8k === false) {
            physicalPanelLabel = 'Non-UHD panel (isUdPanelSupported=false)';
        }

        var panelType = null;
        if (isOled === true) {
            panelType = 'OLED';
        } else if (isOled === false) {
            panelType = 'Non-OLED';
        }

        readDisplayResolution(function (uiRes) {
            var payload = {
                schemaVersion: 1,
                deviceId: opts.deviceId || '',
                sessionId: opts.sessionId || null,
                clientPlatform: 'Samsung Tizen TV',
                manufacturer: 'Samsung',
                model: realModel || model || null,
                modelCode: modelCode || null,
                osName: 'Tizen',
                osVersion: platformVersion ? String(platformVersion) : null,
                firmwareVersion: firmware || null,
                // Boolean ProductInfo APIs do not return raw pixel dimensions; report panel tier honestly.
                physicalDisplayResolution: physicalPanelLabel,
                currentDisplayResolution: uiRes,
                panelTypeLabel: panelType,
                // Explicitly null because Tizen 5.5 public JS APIs do not expose these properties.
                supportedRefreshRatesHz: [],
                hdrSupported: (typeof hdrSupported === 'boolean') ? hdrSupported : null,
                hdr10: null,
                hdr10Plus: null,
                dolbyVision: null,
                hlg: null,
                displayColourModes: [],
                colourDepth: null,
                wideColorGamut: null,
                hardwareVideoDecoders: [],
                hardwareAudioDecoders: [],
                notes: 'Collected via Tizen 5.5 SystemInfo, ProductInfo, and AvInfo APIs. Per-format HDR flags (HDR10/HDR10+/HLG), refresh rate, colour depth, colour modes, wide colour gamut, and hardware decoder inventory are not exposed by Tizen 5.5 public JS APIs.'
            };
            callback(payload);
        });
    }

    function sendReportToFishbowl(options, onDone) {
        var opts = options || {};
        if (!opts.endpointUrl || !opts.pairingToken || !opts.deviceId) {
            if (onDone) onDone(new Error('endpointUrl, pairingToken, and deviceId are required'));
            return;
        }
        collectTizen55Capabilities(opts, function (payload) {
            try {
                var xhr = new XMLHttpRequest();
                xhr.open('POST', opts.endpointUrl, true);
                xhr.setRequestHeader('Content-Type', 'application/json');
                xhr.setRequestHeader('Authorization', 'Bearer ' + opts.pairingToken);
                xhr.timeout = opts.timeoutMs || 5000;
                xhr.onload = function () {
                    if (xhr.status >= 200 && xhr.status < 300) {
                        if (onDone) onDone(null, payload);
                    } else {
                        if (onDone) onDone(new Error('HTTP ' + xhr.status + ': ' + (xhr.responseText || 'rejected')));
                    }
                };
                xhr.onerror = function () {
                    if (onDone) onDone(new Error('Network error sending Tizen capability report'));
                };
                xhr.ontimeout = function () {
                    if (onDone) onDone(new Error('Timed out sending Tizen capability report'));
                };
                xhr.send(JSON.stringify(payload));
            } catch (err) {
                if (onDone) onDone(err);
            }
        });
    }

    global.FishbowlTizenReporter = {
        collect: collectTizen55Capabilities,
        send: sendReportToFishbowl
    };
})(typeof window !== 'undefined' ? window : this);
