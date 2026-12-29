package com.fishbowl.app;

import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.system.Os;
import android.util.Log;

import com.fishbowl.app.core.AppPaths;
import com.fishbowl.app.install.ArchiveFormat;
import com.fishbowl.app.install.Archives;
import com.fishbowl.app.install.BundledArchivePart;
import com.fishbowl.app.install.BundledComponentArchive;
import com.fishbowl.app.install.BundledRuntimeBundle;
import com.fishbowl.app.install.InstallJournal;
import com.fishbowl.app.install.RemoteRuntimePackage;
import com.fishbowl.app.install.RuntimeManifest;
import com.fishbowl.app.install.RuntimePackageStore;
import com.fishbowl.app.install.RuntimeUpdater;
import com.fishbowl.app.install.StagedInstall;

import java.util.ArrayList;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;

import android.app.ActivityManager;
import android.os.Build;
import android.os.PowerManager;
import kotlin.Pair;

public class JellyfinBootstrapper {

    private static final String TAG = "JellyfinBootstrapper";
    private static final String INITIALIZED_MARKER_FILE = ".jellyfin_initialized_v12.4.0";
    private static final String LEGACY_V123_MARKER_FILE = ".jellyfin_initialized_v12.3.0";
    private static final String BUNDLED_XZ_SHA256_ASSET = "jellyfin-bootstrap.tar.xz.sha256";
    // Extraction parallelism for disjoint split-component offline archives; tuned by benchmark.
    private static final int DEFAULT_COMPONENT_EXTRACT_WORKERS = 3;
    private static volatile String lastError = null;
    private static volatile String lastSmokeDiagnostics = null;

    public interface ProgressCallback {
        void onProgress(String statusMessage, int percent);
    }

    public static String getLastError() {
        return lastError;
    }

    public static String getLastSmokeDiagnostics() {
        return lastSmokeDiagnostics;
    }

    private static void setLastError(String error) {
        lastError = error;
    }

    private static void setLastSmokeDiagnostics(String diagnostics) {
        lastSmokeDiagnostics = diagnostics;
    }

    private static String formatSize(long bytes) {
        return StagedInstall.formatSize(bytes);
    }

    private static final Object EXTRACT_LOCK = new Object();
    private static final Object NETWORK_XML_LOCK = new Object();
    private static volatile Boolean isInitializedCached = null;
    private static volatile boolean symlinksVerified = false;
    private static volatile boolean installInProgress = false;
    private static final AtomicBoolean installCancelled = new AtomicBoolean(false);
    private static volatile RuntimeUpdater activeUpdater = null;

    static void resetCachedStateForTesting() {
        isInitializedCached = null;
        symlinksVerified = false;
        installInProgress = false;
        installCancelled.set(false);
        activeUpdater = null;
        lastError = null;
        lastSmokeDiagnostics = null;
    }

    public static void invalidateSymlinkCache() {
        symlinksVerified = false;
    }

    public static boolean isInstallInProgress() {
        return installInProgress;
    }

    public static void cancelOngoingInstall() {
        installCancelled.set(true);
        RuntimeUpdater updater = activeUpdater;
        if (updater != null) {
            updater.cancelDownload();
        }
    }

    public static boolean isInitialized(Context context) {
        if (context != null) {
            AppPaths.init(context);
        }
        if (installInProgress) {
            return false;
        }
        if (isInitializedCached != null && isInitializedCached) {
            return true;
        }
        File filesDir = AppPaths.getFilesDir();
        if (InstallJournal.getJournalFile(filesDir).exists()) {
            InstallJournal.recoverIfNeeded(filesDir);
        }
        File marker = new File(filesDir, INITIALIZED_MARKER_FILE);
        File prefixDir = AppPaths.getPrefixDir();
        File nativeDir = com.fishbowl.app.core.NativeExecutables.nativeLibraryDir(context);
        File jellyfinDll = new File(prefixDir, "lib/jellyfin/jellyfin.dll");
        boolean dotnetOk = com.fishbowl.app.core.NativeExecutables.isDotnetRuntimePresent(nativeDir, prefixDir);
        File ffmpegBin = com.fishbowl.app.core.NativeExecutables.resolveFfmpegExecutable(context, prefixDir);
        boolean ready = marker.exists() && jellyfinDll.exists() && dotnetOk && ffmpegBin.exists();
        if (ready) {
            isInitializedCached = true;
        }
        return ready;
    }

    public static RuntimeManifest getInstalledRuntimeManifest() {
        return RuntimePackageStore.readInstalledManifest();
    }

    /**
     * Full repair reinstall: extracts all bundled runtime components freshly with SHA-256
     * verification, atomic swap, and rollback protection. Preserves user media, DB, and configs.
     */
    public static boolean reinstallRuntime(Context context, ProgressCallback callback) {
        synchronized (EXTRACT_LOCK) {
            AppPaths.init(context);
            isInitializedCached = null;
            lastError = null;
            lastSmokeDiagnostics = null;
            if (callback != null) {
                callback.onProgress("Preparing full staged runtime reinstallation...", 0);
            }
            return performStagedInstallFromBundledAssets(context, callback, true, false);
        }
    }

    /**
     * Incremental runtime update: reuses unchanged components whose SHA-256 matches the installed
     * manifest (hardlink with copy fallback) and extracts only changed components. Falls back
     * safely to full extraction when digests are missing or anchor checks fail.
     */
    public static boolean updateChangedRuntimeComponents(Context context, ProgressCallback callback) {
        synchronized (EXTRACT_LOCK) {
            AppPaths.init(context);
            isInitializedCached = null;
            lastError = null;
            lastSmokeDiagnostics = null;
            if (callback != null) {
                callback.onProgress("Checking changed runtime components...", 0);
            }
            return performStagedInstallFromBundledAssets(context, callback, false, true);
        }
    }

    /**
     * Returns true when the APK bundles a split-component runtime whose combined SHA-256 differs
     * from the installed manifest (e.g., an updated Jellyfin managed archive).
     */
    public static boolean hasBundledComponentUpdates(Context context) {
        if (context == null) return false;
        try {
            RuntimeManifest installed = getInstalledRuntimeManifest();
            if (installed == null || !"split-components".equals(installed.getLayout())) return false;
            BundledRuntimeBundle bundle = Archives.readBundledRuntimeBundle(context);
            if (bundle == null || !"split-components".equals(bundle.getLayout())) return false;
            String installedDigest = installed.getArchiveSha256();
            return installedDigest != null && !installedDigest.isEmpty()
                    && !installedDigest.equalsIgnoreCase(bundle.combinedDigest());
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Phase 14: Cross-package migration is NOT possible due to Android UID sandbox isolation.
     * /data/data/com.termux/ (UID u0_a1598) cannot be read by com.fishbowl.app (UID u0_a1599).
     * FishBowl starts with a fresh independent server instance under its own sandbox.
     * Users must reconfigure their Jellyfin server (add libraries, create accounts, etc.).
     */

    private static volatile String lastResolvConfKey = "";

    /**
     * Atomically refreshes `$PREFIX/etc/resolv.conf` strictly from Android LinkProperties DNS
     * servers (never hardcoded public DNS). Skips disk writes when path and content are unchanged.
     */
    public static boolean refreshResolvConf(Context context) {
        try {
            File prefixDir = AppPaths.getPrefixDir();
            File etcDir = new File(prefixDir, "etc");
            if (!etcDir.exists()) etcDir.mkdirs();
            File resolvFile = new File(etcDir, "resolv.conf");
            List<String> dnsServers = NetworkUtils.getAndroidDnsServers(context);
            StringBuilder resolvSb = new StringBuilder("# Generated from Android LinkProperties\n");
            for (String dns : dnsServers) {
                if (dns != null && dns.matches("[0-9a-fA-F.:]+")) {
                    resolvSb.append("nameserver ").append(dns).append('\n');
                }
            }
            String content = resolvSb.toString();
            String cacheKey = resolvFile.getAbsolutePath() + "\n" + content;
            if (cacheKey.equals(lastResolvConfKey) && resolvFile.isFile()) {
                return false;
            }
            InstallJournal.writeAtomically(resolvFile, content);
            lastResolvConfKey = cacheKey;
            return true;
        } catch (Exception e) {
            Log.w(TAG, "Failed to refresh resolv.conf: " + e.getMessage());
            return false;
        }
    }

    public static void ensureNetworkConfig(Context context) {
        try {
            File prefixDir = AppPaths.getPrefixDir();
            File tmpDir = new File(prefixDir, "tmp");
            if (!tmpDir.exists()) tmpDir.mkdirs();

            File etcDir = new File(prefixDir, "etc");
            if (!etcDir.exists()) etcDir.mkdirs();

            File hostsFile = new File(etcDir, "hosts");
            String hostsContent = "127.0.0.1 localhost\n::1 ip6-localhost\n";
            InstallJournal.writeAtomically(hostsFile, hostsContent);

            // Populate resolv.conf strictly from Android ConnectivityManager LinkProperties DNS servers
            // (never hardcoded public DNS). Empty comment-only file when offline.
            refreshResolvConf(context);

            // Ensure CA Root certificate symlinks for OpenSSL and .NET SslStream
            File certPem = new File(AppPaths.getPrefixDir(), "etc/tls/cert.pem");
            if (certPem.exists()) {
                File sslDir = new File(AppPaths.getPrefixDir(), "etc/ssl");
                if (!sslDir.exists()) sslDir.mkdirs();
                File sslCertsDir = new File(sslDir, "certs");
                if (!sslCertsDir.exists()) sslCertsDir.mkdirs();

                File sslCertPem = new File(sslDir, "cert.pem");
                if (!sslCertPem.exists()) {
                    try {
                        Os.symlink(certPem.getAbsolutePath(), sslCertPem.getAbsolutePath());
                    } catch (Exception ignored) {}
                }

                File caCertsCrt = new File(sslCertsDir, "ca-certificates.crt");
                if (!caCertsCrt.exists()) {
                    try {
                        Os.symlink(certPem.getAbsolutePath(), caCertsCrt.getAbsolutePath());
                    } catch (Exception ignored) {}
                }

                File pkiDir = new File(AppPaths.getPrefixDir(), "etc/pki/tls/certs");
                if (!pkiDir.exists()) pkiDir.mkdirs();
                File pkiBundle = new File(pkiDir, "ca-bundle.crt");
                if (!pkiBundle.exists()) {
                    try {
                        Os.symlink(certPem.getAbsolutePath(), pkiBundle.getAbsolutePath());
                    } catch (Exception ignored) {}
                }
            }

            // Ensure Jellyfin network configuration defaults remote access (WAN) to disabled while allowing LAN
            ensureJellyfinNetworkXml();
            ensureStorageSymlinks();
            ensureNativeLibrarySymlinks();
        } catch (Exception e) {
            Log.e(TAG, "Failed to write network config: " + e.getMessage(), e);
        }
    }

    public static boolean isRemoteAccessEnabled() {
        synchronized (NETWORK_XML_LOCK) {
            try {
                File networkXml = new File(AppPaths.getJellyfinConfigDir(), "network.xml");
                if (!networkXml.exists() || networkXml.length() == 0) return false;
                String xml = new String(readAllBytesCompat(networkXml), StandardCharsets.UTF_8);
                int start = xml.indexOf("<EnableRemoteAccess>");
                if (start == -1) return false;
                int end = xml.indexOf("</EnableRemoteAccess>", start);
                if (end == -1) return false;
                String val = xml.substring(start + "<EnableRemoteAccess>".length(), end).trim();
                return "true".equalsIgnoreCase(val);
            } catch (Throwable ignored) {
                return false;
            }
        }
    }

    public static boolean setRemoteAccessEnabled(boolean enabled) {
        synchronized (NETWORK_XML_LOCK) {
            try {
                ensureJellyfinNetworkXml();
                File networkXml = new File(AppPaths.getJellyfinConfigDir(), "network.xml");
                String xml = new String(readAllBytesCompat(networkXml), StandardCharsets.UTF_8);
                String updated = patchRemoteAccessXml(xml, enabled);
                if (updated.equals(xml)) return true;
                return InstallJournal.writeAtomically(networkXml, updated);
            } catch (Throwable t) {
                Log.w(TAG, "Failed to update EnableRemoteAccess: " + t.getMessage());
                return false;
            }
        }
    }

    static String patchRemoteAccessXml(String xml, boolean enabled) {
        String val = enabled ? "true" : "false";
        String open = "<EnableRemoteAccess>";
        String close = "</EnableRemoteAccess>";
        int start = xml.indexOf(open);
        if (start != -1) {
            int end = xml.indexOf(close, start + open.length());
            if (end != -1) {
                return xml.substring(0, start + open.length()) + val + xml.substring(end);
            }
        }
        int rootClose = xml.indexOf("</NetworkConfiguration>");
        if (rootClose != -1) {
            return xml.substring(0, rootClose)
                    + "  <EnableRemoteAccess>" + val + "</EnableRemoteAccess>\n"
                    + xml.substring(rootClose);
        }
        return xml;
    }

    public static void ensureNativeLibrarySymlinksIfNeeded() {
        if (symlinksVerified) return;
        ensureNativeLibrarySymlinks();
    }

    public static void ensureStorageSymlinks() {
        try {
            File homeDir = AppPaths.getHomeDir();
            if (!homeDir.exists()) homeDir.mkdirs();

            // 1. Symlink /storage/emulated/0 to ~/storage/shared
            File storageDir = new File(homeDir, "storage");
            if (!storageDir.exists()) storageDir.mkdirs();

            File sharedLink = new File(storageDir, "shared");
            if (!sharedLink.exists()) {
                try {
                    Os.symlink("/storage/emulated/0", sharedLink.getAbsolutePath());
                    Log.i(TAG, "Created storage symlink ~/storage/shared -> /storage/emulated/0");
                } catch (Exception e) {
                    Log.w(TAG, "Failed to create ~/storage/shared symlink: " + e.getMessage());
                }
            }

            // 2. Symlink /storage to ~/storage/external (for SD cards / USB OTG)
            File extLink = new File(storageDir, "external");
            if (!extLink.exists()) {
                try {
                    Os.symlink("/storage", extLink.getAbsolutePath());
                    Log.i(TAG, "Created storage symlink ~/storage/external -> /storage");
                } catch (Exception e) {
                    Log.w(TAG, "Failed to create ~/storage/external symlink: " + e.getMessage());
                }
            }
        } catch (Exception e) {
            Log.e(TAG, "Failed to create storage symlinks: " + e.getMessage(), e);
        }
    }

    public static void ensureJellyfinNetworkXml() {
        synchronized (NETWORK_XML_LOCK) {
            try {
                File configDir = AppPaths.getJellyfinConfigDir();
                if (!configDir.exists()) configDir.mkdirs();

                File networkXml = new File(configDir, "network.xml");
                if (!networkXml.exists() || networkXml.length() == 0) {
                    String xmlContent = "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n"
                            + "<NetworkConfiguration xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\" xmlns:xsd=\"http://www.w3.org/2001/XMLSchema\">\n"
                            + "  <RequireHttps>false</RequireHttps>\n"
                            + "  <InternalHttpPort>8096</InternalHttpPort>\n"
                            + "  <InternalHttpsPort>8920</InternalHttpsPort>\n"
                            + "  <PublicHttpPort>8096</PublicHttpPort>\n"
                            + "  <PublicHttpsPort>8920</PublicHttpsPort>\n"
                            + "  <AutoRunWebApp>false</AutoRunWebApp>\n"
                            + "  <EnableRemoteAccess>false</EnableRemoteAccess>\n"
                            + "  <LocalNetworkAddresses />\n"
                            + "  <LocalNetworkSubnets />\n"
                            + "  <KnownProxies />\n"
                            + "  <IgnoreVirtualInterfaces>false</IgnoreVirtualInterfaces>\n"
                            + "  <VirtualInterfaceNames />\n"
                            + "  <EnablePublishedServerUriByRequest>true</EnablePublishedServerUriByRequest>\n"
                            + "</NetworkConfiguration>";
                    InstallJournal.writeAtomically(networkXml, xmlContent);
                    Log.i(TAG, "Written default network.xml with LAN enabled and remote access (WAN) disabled by default.");
                } else {
                    Log.i(TAG, "Preserving existing custom network.xml.");
                }
                JellyfinEncodingConfig.ensureDefaultEncodingXml(null);
            } catch (Exception e) {
                Log.e(TAG, "Failed to write network.xml: " + e.getMessage(), e);
            }
        }
    }

    public static void ensureNativeLibrarySymlinks() {
        ensureNativeLibrarySymlinks(new File(AppPaths.getPrefixDir(), "lib"));
    }

    public static void ensureNativeLibrarySymlinks(File libDir) {
        try {
            StagedInstall.repairExpatSymlinks(libDir);
            symlinksVerified = (libDir != null && libDir.exists());
        } catch (Throwable t) {
            Log.w(TAG, "ensureNativeLibrarySymlinks error: " + t.getMessage());
        }
    }

    public static boolean initializeIfNeeded(Context context) {
        return initializeIfNeeded(context, null);
    }

    public static boolean initializeIfNeeded(Context context, ProgressCallback callback) {
        synchronized (EXTRACT_LOCK) {
            return initializeInternal(context, callback);
        }
    }

    private static boolean initializeInternal(Context context, ProgressCallback callback) {
        lastError = null;
        lastSmokeDiagnostics = null;
        if (isInitialized(context)) {
            File networkXml = new File(AppPaths.getJellyfinConfigDir(), "network.xml");
            if (!networkXml.exists() || networkXml.length() == 0) {
                ensureNetworkConfig(context);
            }
            Log.i(TAG, "Jellyfin environment already initialized.");
            if (callback != null) {
                callback.onProgress("Runtime verified and ready", 100);
            }
            return true;
        }
        return performStagedInstallFromBundledAssets(context, callback, false);
    }

    public static boolean confirmPendingRuntimeVerified(Context context) {
        if (context != null) AppPaths.init(context);
        File filesDir = AppPaths.getFilesDir();
        if (!InstallJournal.hasPendingVerification(filesDir)) return false;
        return InstallJournal.confirmPendingCommit(filesDir);
    }

    public static boolean rollbackPendingRuntimeIfAvailable(Context context) {
        if (context != null) AppPaths.init(context);
        File filesDir = AppPaths.getFilesDir();
        if (!InstallJournal.hasPendingVerification(filesDir)) return false;
        synchronized (EXTRACT_LOCK) {
            boolean restored = InstallJournal.rollbackPending(filesDir);
            if (restored) {
                isInitializedCached = null;
                symlinksVerified = false;
                com.fishbowl.app.core.NativeExecutables.syncNativeExecutableLinks(context, AppPaths.getPrefixDir());
                ensureNativeLibrarySymlinks();
                Log.w(TAG, "Rolled back pending runtime upgrade to previous working runtime.");
            }
            return restored;
        }
    }

    private static int resolveAdaptiveWorkers(Context context, int componentCount) {
        int cpuCores = Math.max(1, Runtime.getRuntime().availableProcessors());
        long availRamBytes = -1L;
        int thermalStatus = 0;
        if (context != null) {
            try {
                ActivityManager am = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
                if (am != null) {
                    ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
                    am.getMemoryInfo(mi);
                    availRamBytes = mi.availMem;
                }
            } catch (Throwable ignored) {}
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                try {
                    PowerManager pm = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
                    if (pm != null) {
                        thermalStatus = pm.getCurrentThermalStatus();
                    }
                } catch (Throwable ignored) {}
            }
        }
        int workers = StagedInstall.selectExtractionWorkers(
                componentCount, cpuCores, availRamBytes, thermalStatus, DEFAULT_COMPONENT_EXTRACT_WORKERS);
        Log.i(TAG, "Adaptive extraction workers=" + workers + " (cores=" + cpuCores
                + ", availRamMB=" + (availRamBytes >= 0 ? (availRamBytes / (1024L * 1024L)) : -1)
                + ", thermal=" + thermalStatus + ")");
        return workers;
    }

    private static int readThermalStatus(Context context) {
        if (context != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                PowerManager pm = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
                if (pm != null) return pm.getCurrentThermalStatus();
            } catch (Throwable ignored) {}
        }
        return -1;
    }

    private static long readAvailableRamBytes(Context context) {
        if (context != null) {
            try {
                ActivityManager am = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
                if (am != null) {
                    ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
                    am.getMemoryInfo(mi);
                    return mi.availMem;
                }
            } catch (Throwable ignored) {}
        }
        return -1L;
    }

    private static boolean performStagedInstallFromBundledAssets(Context context, ProgressCallback callback, boolean forceReplace) {
        return performStagedInstallFromBundledAssets(context, callback, forceReplace, false);
    }

    private static boolean performStagedInstallFromBundledAssets(
            Context context, ProgressCallback callback, boolean forceReplace, boolean allowIncremental) {
        PowerManager pm = context != null ? (PowerManager) context.getSystemService(Context.POWER_SERVICE) : null;
        PowerManager.WakeLock wakeLock = null;
        installCancelled.set(false);
        installInProgress = true;
        if (pm != null) {
            try {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Fishbowl:BootstrapWakeLock");
                wakeLock.acquire(10 * 60 * 1000L);
            } catch (Exception e) {
                Log.w(TAG, "Failed to acquire bootstrap WakeLock: " + e.getMessage());
            }
        }

        // Defer emitting 100% until installInProgress clears and isInitializedCached is updated,
        // preventing SetupScreen from reopening in a false uninitialized state.
        final ProgressCallback stagedCallback = (callback == null) ? null : (msg, pct) -> {
            if (pct >= 100) return;
            callback.onProgress(msg, pct);
        };
        try {
            if (context == null) {
                setLastError("Missing Android context for runtime installation");
                return false;
            }
            File legacyCacheTar = new File(context.getCacheDir(), "jellyfin-bootstrap.tar.gz");
            if (legacyCacheTar.exists()) {
                legacyCacheTar.delete();
            }

            BundledRuntimeBundle bundle = Archives.readBundledRuntimeBundle(context);
            StagedInstall.InstallOutcome outcome;
            String installedLayoutLabel;
            if (bundle != null && "split-components".equals(bundle.getLayout())) {
                List<StagedInstall.ComponentSource> sources = new ArrayList<>(bundle.getArchives().size());
                for (BundledComponentArchive arch : bundle.getArchives()) {
                    List<String> names = new ArrayList<>(arch.getParts().size());
                    for (BundledArchivePart part : arch.getParts()) {
                        names.add(part.getName());
                    }
                    sources.add(new StagedInstall.ComponentSource(
                            arch.getId(),
                            arch.getArchiveSha256(),
                            arch.getCompressedBytes(),
                            () -> {
                                try {
                                    return Archives.openAssetPartsStream(context, names);
                                } catch (Exception e) {
                                    throw new RuntimeException(e);
                                }
                            }
                    ));
                }
                int workers = resolveAdaptiveWorkers(context, bundle.getArchives().size());
                int thermalNow = readThermalStatus(context);
                long availRamNow = readAvailableRamBytes(context);
                installedLayoutLabel = "split-components/" + (allowIncremental ? "inc/" : "full/") + workers + "w";
                if (callback != null) {
                    callback.onProgress(allowIncremental
                            ? "Updating changed runtime components..."
                            : "Unpacking offline runtime (" + bundle.getArchives().size() + " components)...", 8);
                }
                Log.i(TAG, "Streaming bundled split-component offline runtime (" + bundle.getArchives().size()
                        + " components, " + bundle.getTotalCompressedBytes() + " B, workers=" + workers
                        + ", incremental=" + allowIncremental + ")");
                outcome = StagedInstall.installFromComponents(
                        context,
                        sources,
                        "bundled-xz-split",
                        bundle.getVersion(),
                        bundle.getRuntimeTag(),
                        bundle.combinedDigest(),
                        bundle.getTotalCompressedBytes(),
                        workers,
                        null,
                        true,
                        true,
                        Archives.DefaultPosixOps.INSTANCE,
                        stagePrefix -> patchJellyfin124VersionInDir(new File(stagePrefix, "lib/jellyfin")),
                        stagedCallback != null ? stagedCallback::onProgress : null,
                        () -> installCancelled.get(),
                        true,
                        allowIncremental,
                        thermalNow,
                        availRamNow
                );
            } else {
                Pair<ArchiveFormat, List<String>> bundled = Archives.findBundledRuntimeParts(context);
                if (bundled == null || bundled.getSecond().isEmpty()) {
                    String err = "Bundled runtime archive chunks not found in assets.";
                    setLastError(err);
                    if (callback != null) callback.onProgress(err, 0);
                    return false;
                }
                final ArchiveFormat format = bundled.getFirst();
                final List<String> partFiles = bundled.getSecond();
                final String expectedSha = (bundle != null && bundle.getArchives().size() == 1)
                        ? bundle.getArchives().get(0).getArchiveSha256()
                        : ((format == ArchiveFormat.XZ) ? readBundledAssetSha256(context) : null);
                final long compressedBytes = computeBundledPartsLength(context, partFiles);
                final String runtimeVer = bundle != null ? bundle.getVersion() : RuntimeManifest.CURRENT_RUNTIME_VERSION;
                final String runtimeTag = bundle != null ? bundle.getRuntimeTag() : RuntimeManifest.CURRENT_RUNTIME_TAG;
                final boolean fullLayoutCheck = bundle != null;
                installedLayoutLabel = format.name();
                Log.i(TAG, "Streaming bundled " + format.name() + " runtime parts: " + partFiles + " (" + compressedBytes + " B)");

                if (callback != null) {
                    callback.onProgress("Streaming bundled " + format.name() + " runtime...", 8);
                }

                outcome = StagedInstall.installFromStream(
                        context,
                        () -> {
                            try {
                                return Archives.openAssetPartsStream(context, partFiles);
                            } catch (Exception e) {
                                throw new RuntimeException(e);
                            }
                        },
                        "bundled-" + format.getExtension(),
                        runtimeVer,
                        runtimeTag,
                        expectedSha,
                        null,
                        null,
                        true,
                        Archives.DefaultPosixOps.INSTANCE,
                        stagePrefix -> patchJellyfin124VersionInDir(new File(stagePrefix, "lib/jellyfin")),
                        stagedCallback != null ? stagedCallback::onProgress : null,
                        compressedBytes,
                        null,
                        () -> installCancelled.get(),
                        fullLayoutCheck,
                        true
                );
            }

            if (!outcome.getSuccess()) {
                if (outcome.getSmokeResult() != null) {
                    setLastSmokeDiagnostics(outcome.getSmokeResult().getDiagnostics());
                }
                String err = outcome.getErrorMessage() != null ? outcome.getErrorMessage() : "Staged runtime installation failed.";
                setLastError(err);
                installInProgress = false;
                isInitializedCached = null;
                if (isInitialized(context)) {
                    com.fishbowl.app.core.NativeExecutables.syncNativeExecutableLinks(context, AppPaths.getPrefixDir());
                    ensureNativeLibrarySymlinks();
                }
                return false;
            }

            cleanupLegacyMarkers();
            isInitializedCached = true;
            symlinksVerified = false;
            installInProgress = false;
            ensureNetworkConfig(context);
            if (callback != null) {
                callback.onProgress(
                        outcome.getPendingVerification()
                                ? "Runtime staged; awaiting server readiness verification..."
                                : "Runtime installation complete!",
                        100
                );
            }
            Log.i(TAG, "Jellyfin staged environment committed successfully (" + installedLayoutLabel + ", "
                    + (outcome.getManifest() != null ? outcome.getManifest().getEntryCount() : 0) + " entries)!");
            return true;
        } catch (Exception e) {
            Log.e(TAG, "Failed to initialize Jellyfin bootstrap environment", e);
            String errorMsg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            String fullErr = "Bootstrap extraction failed: " + errorMsg;
            setLastError(fullErr);
            if (callback != null) {
                callback.onProgress(fullErr, 0);
            }
            return false;
        } finally {
            installInProgress = false;
            if (wakeLock != null && wakeLock.isHeld()) {
                try {
                    wakeLock.release();
                } catch (Exception ignored) {}
            }
        }
    }

    private static long computeBundledPartsLength(Context context, List<String> partFiles) {
        long sum = 0L;
        for (String name : partFiles) {
            try (AssetFileDescriptor afd = context.getAssets().openFd(name)) {
                if (afd.getLength() > 0L) {
                    sum += afd.getLength();
                    continue;
                }
            } catch (Throwable ignored) {}
            return -1L;
        }
        return sum > 0L ? sum : -1L;
    }

    public static RuntimeUpdater.UpdateCheckResult checkForRuntimeUpdate(Context context) {
        return new RuntimeUpdater().checkForRuntimeUpdate(context);
    }

    public static boolean updateRuntimeFromRemote(Context context, RemoteRuntimePackage pkg, ProgressCallback callback) {
        synchronized (EXTRACT_LOCK) {
            installCancelled.set(false);
            installInProgress = true;
            isInitializedCached = null;
            lastError = null;
            lastSmokeDiagnostics = null;
            RuntimeUpdater updater = new RuntimeUpdater();
            activeUpdater = updater;
            final ProgressCallback stagedCallback = (callback == null) ? null : (msg, pct) -> {
                if (pct >= 100) return;
                callback.onProgress(msg, pct);
            };
            try {
                StagedInstall.InstallOutcome outcome = updater.downloadAndInstall(
                        context,
                        pkg,
                        stagePrefix -> patchJellyfin124VersionInDir(new File(stagePrefix, "lib/jellyfin")),
                        stagedCallback != null ? stagedCallback::onProgress : null
                );
                if (!outcome.getSuccess()) {
                    if (outcome.getSmokeResult() != null) {
                        setLastSmokeDiagnostics(outcome.getSmokeResult().getDiagnostics());
                    }
                    setLastError(outcome.getErrorMessage() != null ? outcome.getErrorMessage() : "Remote runtime update failed");
                    installInProgress = false;
                    isInitializedCached = null;
                    if (isInitialized(context)) {
                        com.fishbowl.app.core.NativeExecutables.syncNativeExecutableLinks(context, AppPaths.getPrefixDir());
                        ensureNativeLibrarySymlinks();
                    }
                    return false;
                }
                cleanupLegacyMarkers();
                isInitializedCached = true;
                symlinksVerified = false;
                installInProgress = false;
                ensureNetworkConfig(context);
                if (callback != null) {
                    callback.onProgress(
                            outcome.getPendingVerification()
                                    ? "Runtime update staged; awaiting server readiness verification..."
                                    : "Runtime update complete!",
                            100
                    );
                }
                return true;
            } finally {
                installInProgress = false;
                activeUpdater = null;
            }
        }
    }

    private static String readBundledAssetSha256(Context context) {
        try (InputStream in = context.getAssets().open(BUNDLED_XZ_SHA256_ASSET)) {
            byte[] buf = new byte[256];
            int r = in.read(buf);
            if (r > 0) {
                String clean = Archives.normalizeHexDigest(new String(buf, 0, r, StandardCharsets.UTF_8));
                if (clean.length() == 64) {
                    return clean;
                }
            }
        } catch (Exception ignored) {}
        return null;
    }

    private static void cleanupLegacyMarkers() {
        File filesDir = AppPaths.getFilesDir();
        for (String oldName : new String[] { LEGACY_V123_MARKER_FILE, ".jellyfin_initialized_v10.11.11", ".jellyfin_initialized_v12.1.0" }) {
            File oldMarker = new File(filesDir, oldName);
            if (oldMarker.exists()) {
                oldMarker.delete();
            }
        }
    }

    public static void patchJellyfin124Version(Context context) {
        patchJellyfin124VersionInDir(new File(AppPaths.getPrefixDir(), "lib/jellyfin"));
    }

    public static void patchJellyfin124VersionInDir(File jfLibDir) {
        try {
            if (jfLibDir == null || !jfLibDir.exists() || !jfLibDir.isDirectory()) return;

            File patchMarker = new File(jfLibDir, ".version_12_4_0_patched");
            if (patchMarker.exists()) return;

            Log.i(TAG, "Applying single-pass Jellyfin 12.4.0 version patcher...");

            final byte[][] dllTargets = new byte[][] {
                    new byte[] { 0x0c, 0x00, 0x03, 0x00, 0x00, 0x00, 0x00, 0x00 },
                    "12.3.0".getBytes(StandardCharsets.UTF_16LE),
                    "12.3".getBytes(StandardCharsets.UTF_16LE),
                    "12.3.0".getBytes(StandardCharsets.UTF_8)
            };
            final byte[][] dllReplacements = new byte[][] {
                    new byte[] { 0x0c, 0x00, 0x04, 0x00, 0x00, 0x00, 0x00, 0x00 },
                    "12.4.0".getBytes(StandardCharsets.UTF_16LE),
                    "12.4".getBytes(StandardCharsets.UTF_16LE),
                    "12.4.0".getBytes(StandardCharsets.UTF_8)
            };
            final byte[][] jsonTargets = new byte[][] { dllTargets[3] };
            final byte[][] jsonReplacements = new byte[][] { dllReplacements[3] };

            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                Future<?> dllTask = pool.submit(() ->
                        patchDirectorySinglePass(jfLibDir, dllTargets, dllReplacements, jsonTargets, jsonReplacements));
                File webDir = new File(jfLibDir, "jellyfin-web");
                Future<?> webTask = pool.submit(() -> {
                    if (webDir.exists() && webDir.isDirectory()) {
                        patchWebDirectorySinglePass(webDir);
                    }
                });
                dllTask.get();
                webTask.get();
            } finally {
                pool.shutdownNow();
            }

            patchMarker.createNewFile();
            Log.i(TAG, "Jellyfin 12.4.0 single-pass version patcher completed!");
        } catch (Throwable t) {
            Log.w(TAG, "Notice during Jellyfin 12.4.0 version patching: " + t.getMessage());
        }
    }

    private static void patchDirectorySinglePass(
            File dir,
            byte[][] dllTargets,
            byte[][] dllReplacements,
            byte[][] jsonTargets,
            byte[][] jsonReplacements
    ) {
        File[] files = dir.listFiles();
        if (files == null) return;
        for (File f : files) {
            if (installCancelled.get()) return;
            if (f.isDirectory()) {
                if (!"jellyfin-web".equals(f.getName())) {
                    patchDirectorySinglePass(f, dllTargets, dllReplacements, jsonTargets, jsonReplacements);
                }
            } else if (f.isFile()) {
                String name = f.getName();
                if (name.endsWith(".dll")) {
                    // System.*, Microsoft.*, SkiaSharp.*, etc. contain zero Jellyfin 12.3 tokens
                    if (name.startsWith("System.") || name.startsWith("Microsoft.")) {
                        continue;
                    }
                    replaceAllInFileSinglePass(f, dllTargets, dllReplacements);
                } else if (name.endsWith(".json")) {
                    replaceAllInFileSinglePass(f, jsonTargets, jsonReplacements);
                }
            }
        }
    }

    private static void patchWebDirectorySinglePass(File webDir) {
        File[] files = webDir.listFiles();
        if (files == null) return;
        byte[][] webTargets = new byte[][] {
                "children:\"12.3\"".getBytes(StandardCharsets.UTF_8),
                "buster:\"12.3\"".getBytes(StandardCharsets.UTF_8),
                "concat(\"12.3\")".getBytes(StandardCharsets.UTF_8),
                "\"12.3.0\"".getBytes(StandardCharsets.UTF_8)
        };
        byte[][] webReplacements = new byte[][] {
                "children:\"12.4\"".getBytes(StandardCharsets.UTF_8),
                "buster:\"12.4\"".getBytes(StandardCharsets.UTF_8),
                "concat(\"12.4\")".getBytes(StandardCharsets.UTF_8),
                "\"12.4.0\"".getBytes(StandardCharsets.UTF_8)
        };

        for (File f : files) {
            if (installCancelled.get()) return;
            if (f.isFile() && f.getName().endsWith(".js")) {
                replaceAllInFileSinglePass(f, webTargets, webReplacements);
            }
        }
    }

    private static byte[] readAllBytesCompat(File file) throws IOException {
        long lenLong = file.length();
        if (lenLong > 0 && lenLong <= 64L * 1024L * 1024L) {
            int len = (int) lenLong;
            byte[] buf = new byte[len];
            int offset = 0;
            try (FileInputStream fis = new FileInputStream(file)) {
                while (offset < len) {
                    int r = fis.read(buf, offset, len - offset);
                    if (r < 0) break;
                    offset += r;
                }
            }
            if (offset == len) {
                return buf;
            }
            byte[] exact = new byte[offset];
            System.arraycopy(buf, 0, exact, 0, offset);
            return exact;
        }
        try (FileInputStream fis = new FileInputStream(file);
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] chunk = new byte[16384];
            int r;
            while ((r = fis.read(chunk)) != -1) {
                out.write(chunk, 0, r);
            }
            return out.toByteArray();
        }
    }

    private static void replaceAllInFileSinglePass(File file, byte[][] targets, byte[][] replacements) {
        if (!file.exists() || !file.canRead() || !file.canWrite()) return;
        try {
            byte[] data = readAllBytesCompat(file);
            int n = data.length;
            boolean modified = false;

            boolean[] firstByteTable = new boolean[256];
            int minLen = Integer.MAX_VALUE;
            for (byte[] t : targets) {
                firstByteTable[t[0] & 0xFF] = true;
                if (t.length < minLen) minLen = t.length;
            }

            int i = 0;
            int limit = n - minLen;
            while (i <= limit) {
                if (!firstByteTable[data[i] & 0xFF]) {
                    i++;
                    continue;
                }
                boolean matchedHere = false;
                for (int k = 0; k < targets.length; k++) {
                    byte[] target = targets[k];
                    int m = target.length;
                    if (i + m <= n && matchesAt(data, i, target)) {
                        System.arraycopy(replacements[k], 0, data, i, m);
                        modified = true;
                        i += m;
                        matchedHere = true;
                        break;
                    }
                }
                if (!matchedHere) i++;
            }

            if (modified) {
                try (FileOutputStream fos = new FileOutputStream(file)) {
                    fos.write(data);
                }
            }
        } catch (Throwable ignored) {}
    }

    private static boolean matchesAt(byte[] data, int offset, byte[] pattern) {
        for (int j = 1; j < pattern.length; j++) {
            if (data[offset + j] != pattern[j]) return false;
        }
        return true;
    }
}
