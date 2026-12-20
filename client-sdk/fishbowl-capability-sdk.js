/*
 * Fishbowl Universal Client Capability Reporting SDK (Schema v1).
 *
 * Provides one common adapter contract across client platforms:
 *   adapter = {
 *     platformName: string,
 *     canRun: function() -> boolean,
 *     collect: function(context, doneCallback) -> void
 *   }
 *
 * Built-in verified adapters:
 *   1. Samsung Tizen 5.5 adapter (systeminfo, productinfo, avinfo)
 *   2. LG webOS adapter          (webOS.deviceInfo)
 *   3. Web Browser adapter       (screen, devicePixelRatio, matchMedia)
 *
 * Unexposed platform fields MUST remain null / [] so Fishbowl displays
 * "Not exposed by this platform API". Never transmits credentials or raw DUIDs.
 */
(function (global) {
    'use strict';

    var adapters = [];

    function safeCall(fn) {
        try {
            var val = fn();
            return (val === undefined) ? null : val;
        } catch (_err) {
            return null;
        }
    }

    function normalizeBool(v) {
        return (typeof v === 'boolean') ? v : null;
    }

    function normalizeStr(v) {
        if (typeof v !== 'string') return null;
        var t = v.trim();
        return t.length > 0 ? t.slice(0, 128) : null;
    }

    function normalizeList(arr) {
        if (!Array.isArray(arr)) return [];
        return arr.filter(function (x) { return typeof x === 'string' && x.trim().length > 0; })
            .slice(0, 24)
            .map(function (x) { return x.trim().slice(0, 128); });
    }

    function normalizeReport(raw, context) {
        var r = raw || {};
        var ctx = context || {};
        var hdrSupport = normalizeBool(r.hdrSupported);
        var hdr10 = normalizeBool(r.hdr10);
        var hdr10Plus = normalizeBool(r.hdr10Plus);
        var dolbyVision = normalizeBool(r.dolbyVision);
        var hlg = normalizeBool(r.hlg);
        if (hdrSupport === null && (hdr10 === true || hdr10Plus === true || dolbyVision === true || hlg === true)) {
            hdrSupport = true;
        }
        return {
            schemaVersion: 1,
            deviceId: normalizeStr(ctx.deviceId || r.deviceId) || '',
            sessionId: normalizeStr(ctx.sessionId || r.sessionId),
            clientPlatform: normalizeStr(r.clientPlatform) || 'Unknown Client',
            manufacturer: normalizeStr(r.manufacturer),
            model: normalizeStr(r.model),
            modelCode: normalizeStr(r.modelCode),
            osName: normalizeStr(r.osName),
            osVersion: normalizeStr(r.osVersion),
            firmwareVersion: normalizeStr(r.firmwareVersion),
            physicalDisplayResolution: normalizeStr(r.physicalDisplayResolution),
            currentDisplayResolution: normalizeStr(r.currentDisplayResolution),
            panelTypeLabel: normalizeStr(r.panelTypeLabel),
            supportedRefreshRatesHz: Array.isArray(r.supportedRefreshRatesHz)
                ? r.supportedRefreshRatesHz.filter(function (n) { return typeof n === 'number' && n > 1 && n <= 480; }).slice(0, 24)
                : [],
            hdrSupported: hdrSupport,
            hdr10: hdr10,
            hdr10Plus: hdr10Plus,
            dolbyVision: dolbyVision,
            hlg: hlg,
            displayColourModes: normalizeList(r.displayColourModes),
            colourDepth: normalizeStr(r.colourDepth),
            wideColorGamut: normalizeBool(r.wideColorGamut),
            hardwareVideoDecoders: normalizeList(r.hardwareVideoDecoders),
            hardwareAudioDecoders: normalizeList(r.hardwareAudioDecoders),
            audioOutputCapabilities: (typeof r.audioOutputCapabilities === 'string' && r.audioOutputCapabilities.trim().length > 0)
                ? r.audioOutputCapabilities.trim().slice(0, 240)
                : null,
            notes: (typeof r.notes === 'string' && r.notes.trim().length > 0)
                ? r.notes.trim().slice(0, 300)
                : null
        };
    }

    function registerAdapter(adapter) {
        if (!adapter || typeof adapter.canRun !== 'function' || typeof adapter.collect !== 'function') {
            throw new Error('Adapter must implement canRun() and collect(context, done)');
        }
        adapters.push(adapter);
    }

    // 1. Samsung Tizen 5.5 Adapter (verified APIs only)
    registerAdapter({
        platformName: 'Samsung Tizen TV',
        canRun: function () {
            return Boolean(global.webapis && (global.webapis.productinfo || global.webapis.avinfo));
        },
        collect: function (context, done) {
            var pInfo = global.webapis.productinfo || null;
            var aInfo = global.webapis.avinfo || null;
            var sInfo = (global.tizen && global.tizen.systeminfo) ? global.tizen.systeminfo : null;
            var isUhd = pInfo ? safeCall(function () { return pInfo.isUdPanelSupported(); }) : null;
            var is8k = pInfo ? safeCall(function () { return pInfo.is8KPanelSupported(); }) : null;
            var isOled = pInfo ? safeCall(function () { return pInfo.isOledPanelSupported(); }) : null;
            var panelLabel = is8k === true
                ? '8K panel (is8KPanelSupported=true)'
                : (isUhd === true ? 'UHD / 4K panel (isUdPanelSupported=true)' : (isUhd === false ? 'Non-UHD panel' : null));
            var finish = function (uiRes) {
                done({
                    clientPlatform: 'Samsung Tizen TV',
                    manufacturer: 'Samsung',
                    model: pInfo ? (safeCall(function () { return pInfo.getRealModel(); }) || safeCall(function () { return pInfo.getModel(); })) : null,
                    modelCode: pInfo ? safeCall(function () { return pInfo.getModelCode(); }) : null,
                    osName: 'Tizen',
                    osVersion: sInfo ? safeCall(function () { return sInfo.getCapability('http://tizen.org/feature/platform.version'); }) : null,
                    firmwareVersion: pInfo ? safeCall(function () { return pInfo.getFirmware(); }) : null,
                    physicalDisplayResolution: panelLabel,
                    currentDisplayResolution: uiRes,
                    panelTypeLabel: isOled === true ? 'OLED' : (isOled === false ? 'Non-OLED' : null),
                    hdrSupported: aInfo ? normalizeBool(safeCall(function () { return aInfo.isHdrTvSupport(); })) : null,
                    notes: 'Collected via Tizen SystemInfo, ProductInfo, and AvInfo APIs. Per-format HDR flags, refresh rate, colour depth, colour modes, wide colour gamut, and HW decoder inventory are not exposed by Tizen 5.5 public JS APIs.'
                });
            };
            if (sInfo && sInfo.getPropertyValue) {
                try {
                    sInfo.getPropertyValue('DISPLAY', function (d) {
                        finish((d && d.resolutionWidth > 0 && d.resolutionHeight > 0)
                            ? (d.resolutionWidth + 'x' + d.resolutionHeight + ' (Tizen UI canvas)')
                            : null);
                    }, function () { finish(null); });
                    return;
                } catch (_err) {}
            }
            finish(null);
        }
    });

    // 2. LG webOS TV Adapter (documented webOS.deviceInfo API)
    registerAdapter({
        platformName: 'LG webOS TV',
        canRun: function () {
            return Boolean(global.webOS && typeof global.webOS.deviceInfo === 'function');
        },
        collect: function (_context, done) {
            try {
                global.webOS.deviceInfo(function (d) {
                    var info = d || {};
                    done({
                        clientPlatform: 'LG webOS TV',
                        manufacturer: 'LG',
                        model: normalizeStr(info.modelName),
                        osName: 'webOS',
                        osVersion: normalizeStr(info.sdkVersion),
                        physicalDisplayResolution: (info.uhd === true) ? 'UHD / 4K panel (uhd=true)' : null,
                        hdr10: normalizeBool(info.hdr10),
                        dolbyVision: normalizeBool(info.dolbyVision),
                        audioOutputCapabilities: (typeof info.dolbyAtmos === 'boolean')
                            ? ('Dolby Atmos: ' + (info.dolbyAtmos ? 'Yes' : 'No'))
                            : null,
                        notes: 'Collected via webOS.deviceInfo. Refresh rates, colour depth, wide colour gamut, HDR10+, HLG, and HW decoder inventory are not exposed by webOS.deviceInfo.'
                    });
                });
            } catch (_err) {
                done({ clientPlatform: 'LG webOS TV', manufacturer: 'LG', osName: 'webOS' });
            }
        }
    });

    // 3. Web Browser Adapter (strictly bounded to verified browser APIs)
    registerAdapter({
        platformName: 'Web Browser',
        canRun: function () {
            return Boolean(global.screen && global.navigator);
        },
        collect: function (_context, done) {
            var w = safeCall(function () { return global.screen.width; });
            var h = safeCall(function () { return global.screen.height; });
            var dpr = safeCall(function () { return global.devicePixelRatio; }) || 1;
            var currentRes = (w && h) ? (Math.round(w * dpr) + 'x' + Math.round(h * dpr) + ' (browser viewport estimate)') : null;
            var hdrMq = safeCall(function () {
                return global.matchMedia ? global.matchMedia('(dynamic-range: high)').matches : null;
            });
            var p3Mq = safeCall(function () {
                return global.matchMedia ? global.matchMedia('(color-gamut: p3)').matches : null;
            });
            var modes = [];
            if (p3Mq === true) modes.push('Display-P3 (CSS media query)');
            done({
                clientPlatform: 'Web Browser',
                physicalDisplayResolution: null,
                currentDisplayResolution: currentRes,
                hdrSupported: (hdrMq === true) ? true : null,
                wideColorGamut: (p3Mq === true) ? true : null,
                displayColourModes: modes,
                notes: 'Browser APIs do not expose physical panel resolution, refresh rates, HDR10/HDR10+/Dolby Vision/HLG, colour depth, or hardware decoder inventory.'
            });
        }
    });

    function selectAdapter() {
        for (var i = 0; i < adapters.length; i++) {
            if (safeCall(function () { return adapters[i].canRun(); }) === true) {
                return adapters[i];
            }
        }
        return null;
    }

    function collect(context, callback) {
        var adapter = selectAdapter();
        if (!adapter) {
            callback(normalizeReport({ clientPlatform: 'Unknown Client' }, context));
            return;
        }
        adapter.collect(context || {}, function (raw) {
            callback(normalizeReport(raw, context));
        });
    }

    function send(options, onDone) {
        var opts = options || {};
        if (!opts.endpointUrl || !opts.pairingToken || !opts.deviceId) {
            if (onDone) onDone(new Error('endpointUrl, pairingToken, and deviceId are required'));
            return;
        }
        collect({ deviceId: opts.deviceId, sessionId: opts.sessionId || null }, function (payload) {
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
                        if (onDone) onDone(new Error('HTTP ' + xhr.status));
                    }
                };
                xhr.onerror = function () { if (onDone) onDone(new Error('Network error')); };
                xhr.ontimeout = function () { if (onDone) onDone(new Error('Request timed out')); };
                xhr.send(JSON.stringify(payload));
            } catch (err) {
                if (onDone) onDone(err);
            }
        });
    }

    global.FishbowlCapabilitySDK = {
        registerAdapter: registerAdapter,
        selectAdapter: selectAdapter,
        collect: collect,
        send: send,
        normalizeReport: normalizeReport
    };
})(typeof window !== 'undefined' ? window : this);
