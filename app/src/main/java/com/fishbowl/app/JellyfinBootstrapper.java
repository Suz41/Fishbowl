package com.fishbowl.app;

import android.content.Context;
import android.system.Os;
import android.util.Log;

import com.fishbowl.app.core.AppPaths;
import com.fishbowl.app.install.ArchiveFormat;
import com.fishbowl.app.install.Archives;
import com.fishbowl.app.install.InstallJournal;
import com.fishbowl.app.install.RemoteRuntimePackage;
import com.fishbowl.app.install.RuntimeManifest;
import com.fishbowl.app.install.RuntimePackageStore;
import com.fishbowl.app.install.RuntimeUpdater;
import com.fishbowl.app.install.StagedInstall;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

import android.os.PowerManager;
import kotlin.Pair;

public class JellyfinBootstrapper {

    private static final String TAG = "JellyfinBootstrapper";
    private static final String INITIALIZED_MARKER_FILE = ".jellyfin_initialized_v12.4.0";
    private static final String LEGACY_V123_MARKER_FILE = ".jellyfin_initialized_v12.3.0";
    private static final String BUNDLED_XZ_SHA256_ASSET = "jellyfin-bootstrap.tar.xz.sha256";
    private static volatile String lastError = null;

    public interface ProgressCallback {
        void onProgress(String statusMessage, int percent);
    }

    public static String getLastError() {
        return lastError;
    }

    private static void setLastError(String error) {
        lastError = error;
    }

    private static String formatSize(long bytes) {
        return StagedInstall.formatSize(bytes);
    }

    private static final Object EXTRACT_LOCK = new Object();
    private static volatile Boolean isInitializedCached = null;

    static void resetCachedStateForTesting() {
        isInitializedCached = null;
        lastError = null;
    }

    public static boolean isInitialized(Context context) {
        if (context != null) {
            AppPaths.init(context);
        }
        if (isInitializedCached != null && isInitializedCached) {
            return true;
        }
        File filesDir = AppPaths.getFilesDir();
        if (InstallJournal.getJournalFile(filesDir).exists()) {
            InstallJournal.recoverIfNeeded(filesDir);
        }
        File marker = new File(filesDir, INITIALIZED_MARKER_FILE);
        File jellyfinDll = new File(AppPaths.getPrefixDir(), "lib/jellyfin/jellyfin.dll");
        File dotnetBin = new File(AppPaths.getPrefixDir(), "lib/dotnet/dotnet");
        File ffmpegBin = new File(AppPaths.getPrefixDir(), "opt/jellyfin/bin/ffmpeg");
        boolean ready = marker.exists() && jellyfinDll.exists() && dotnetBin.exists() && ffmpegBin.exists();
        if (ready) {
            isInitializedCached = true;
        }
        return ready;
    }

    public static RuntimeManifest getInstalledRuntimeManifest() {
        return RuntimePackageStore.readInstalledManifest();
    }

    /**
     * Reinstalls the replaceable runtime via atomic staged extraction with rollback protection.
     * Existing user media, databases (~/.local/share/jellyfin), and configs (~/.config/jellyfin) remain untouched.
     */
    public static boolean reinstallRuntime(Context context, ProgressCallback callback) {
        synchronized (EXTRACT_LOCK) {
            AppPaths.init(context);
            isInitializedCached = false;
            lastError = null;
            if (callback != null) {
                callback.onProgress("Preparing staged runtime reinstallation...", 0);
            }
            return performStagedInstallFromBundledAssets(context, callback, true);
        }
    }

    /**
     * Phase 14: Cross-package migration is NOT possible due to Android UID sandbox isolation.
     * /data/data/com.termux/ (UID u0_a1598) cannot be read by com.fishbowl.app (UID u0_a1599).
     * FishBowl starts with a fresh independent server instance under its own sandbox.
     * Users must reconfigure their Jellyfin server (add libraries, create accounts, etc.).
     */

    public static void ensureNetworkConfig(Context context) {
        try {
            File etcDir = new File(AppPaths.getPrefixDir(), "etc");
            if (!etcDir.exists()) etcDir.mkdirs();

            File hostsFile = new File(etcDir, "hosts");
            String hostsContent = "127.0.0.1 localhost\n::1 ip6-localhost\n";
            try (FileOutputStream out = new FileOutputStream(hostsFile)) {
                out.write(hostsContent.getBytes());
            }

            File resolvFile = new File(etcDir, "resolv.conf");
            String resolvContent = "nameserver 8.8.8.8\nnameserver 1.1.1.1\n";
            try (FileOutputStream out = new FileOutputStream(resolvFile)) {
                out.write(resolvContent.getBytes());
            }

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

            // Ensure Jellyfin network configuration explicitly enables binding across all interfaces (0.0.0.0)
            ensureJellyfinNetworkXml();
            ensureStorageSymlinks();
            ensureNativeLibrarySymlinks();
        } catch (Exception e) {
            Log.e(TAG, "Failed to write network config: " + e.getMessage(), e);
        }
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
                        + "  <EnableRemoteAccess>true</EnableRemoteAccess>\n"
                        + "  <LocalNetworkAddresses />\n"
                        + "  <LocalNetworkSubnets />\n"
                        + "  <KnownProxies />\n"
                        + "  <IgnoreVirtualInterfaces>false</IgnoreVirtualInterfaces>\n"
                        + "  <VirtualInterfaceNames />\n"
                        + "  <EnablePublishedServerUriByRequest>true</EnablePublishedServerUriByRequest>\n"
                        + "</NetworkConfiguration>";
                try (FileOutputStream out = new FileOutputStream(networkXml)) {
                    out.write(xmlContent.getBytes());
                }
                Log.i(TAG, "Written default network.xml enabling remote access and virtual interface binding.");
            } else {
                Log.i(TAG, "Preserving existing custom network.xml.");
            }
            JellyfinEncodingConfig.ensureDefaultEncodingXml(null);
        } catch (Exception e) {
            Log.e(TAG, "Failed to write network.xml: " + e.getMessage(), e);
        }
    }

    public static void ensureNativeLibrarySymlinks() {
        ensureNativeLibrarySymlinks(new File(AppPaths.getPrefixDir(), "lib"));
    }

    public static void ensureNativeLibrarySymlinks(File libDir) {
        try {
            StagedInstall.repairExpatSymlinks(libDir);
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

    private static boolean performStagedInstallFromBundledAssets(Context context, ProgressCallback callback, boolean forceReplace) {
        PowerManager pm = context != null ? (PowerManager) context.getSystemService(Context.POWER_SERVICE) : null;
        PowerManager.WakeLock wakeLock = null;
        if (pm != null) {
            try {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Fishbowl:BootstrapWakeLock");
                wakeLock.acquire(10 * 60 * 1000L);
            } catch (Exception e) {
                Log.w(TAG, "Failed to acquire bootstrap WakeLock: " + e.getMessage());
            }
        }

        try {
            if (context == null) {
                setLastError("Missing Android context for runtime installation");
                return false;
            }
            Pair<ArchiveFormat, List<String>> bundled = Archives.findBundledRuntimeParts(context);
            if (bundled == null || bundled.getSecond().isEmpty()) {
                String err = "Bundled runtime archive chunks not found in assets.";
                setLastError(err);
                if (callback != null) callback.onProgress(err, 0);
                return false;
            }
            final ArchiveFormat format = bundled.getFirst();
            final List<String> partFiles = bundled.getSecond();
            final String expectedSha = (format == ArchiveFormat.XZ) ? readBundledAssetSha256(context) : null;
            Log.i(TAG, "Streaming bundled " + format.name() + " runtime parts: " + partFiles);

            // Clean any stale cache tar.gz leftover from older versions
            File legacyCacheTar = new File(context.getCacheDir(), "jellyfin-bootstrap.tar.gz");
            if (legacyCacheTar.exists()) {
                legacyCacheTar.delete();
            }

            if (callback != null) {
                callback.onProgress("Streaming bundled " + format.name() + " runtime...", 8);
            }

            StagedInstall.InstallOutcome outcome = StagedInstall.installFromStream(
                    context,
                    () -> {
                        try {
                            return Archives.openAssetPartsStream(context, partFiles);
                        } catch (Exception e) {
                            throw new RuntimeException(e);
                        }
                    },
                    "bundled-" + format.getExtension(),
                    RuntimeManifest.CURRENT_RUNTIME_VERSION,
                    RuntimeManifest.CURRENT_RUNTIME_TAG,
                    expectedSha,
                    null,
                    null,
                    true,
                    Archives.DefaultPosixOps.INSTANCE,
                    stagePrefix -> patchJellyfin124VersionInDir(new File(stagePrefix, "lib/jellyfin")),
                    callback != null ? callback::onProgress : null
            );

            if (!outcome.getSuccess()) {
                String err = outcome.getErrorMessage() != null ? outcome.getErrorMessage() : "Staged runtime installation failed.";
                setLastError(err);
                return false;
            }

            cleanupLegacyMarkers();
            isInitializedCached = true;
            ensureNetworkConfig(context);
            BackupRestoreManager.autoRestoreJellyfinDatabaseIfNeeded(context);
            Log.i(TAG, "Jellyfin staged environment committed successfully (" + format.name() + ", "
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
            if (wakeLock != null && wakeLock.isHeld()) {
                try {
                    wakeLock.release();
                } catch (Exception ignored) {}
            }
        }
    }

    public static RuntimeUpdater.UpdateCheckResult checkForRuntimeUpdate(Context context) {
        return new RuntimeUpdater().checkForRuntimeUpdate(context);
    }

    public static boolean updateRuntimeFromRemote(Context context, RemoteRuntimePackage pkg, ProgressCallback callback) {
        synchronized (EXTRACT_LOCK) {
            isInitializedCached = false;
            lastError = null;
            StagedInstall.InstallOutcome outcome = new RuntimeUpdater().downloadAndInstall(
                    context,
                    pkg,
                    stagePrefix -> patchJellyfin124VersionInDir(new File(stagePrefix, "lib/jellyfin")),
                    callback != null ? callback::onProgress : null
            );
            if (!outcome.getSuccess()) {
                setLastError(outcome.getErrorMessage() != null ? outcome.getErrorMessage() : "Remote runtime update failed");
                return false;
            }
            cleanupLegacyMarkers();
            isInitializedCached = true;
            ensureNetworkConfig(context);
            return true;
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

            Log.i(TAG, "Applying Jellyfin 12.4.0 in-place version patcher...");

            // ECMA-335 CLI Assembly & AssemblyRef table binary row pattern:
            // Major=12 (0x000c), Minor=3 (0x0003), Build=0 (0x0000), Revision=0 (0x0000)
            byte[] oldAsmBytes = new byte[] { 0x0c, 0x00, 0x03, 0x00, 0x00, 0x00, 0x00, 0x00 };
            byte[] newAsmBytes = new byte[] { 0x0c, 0x00, 0x04, 0x00, 0x00, 0x00, 0x00, 0x00 };

            byte[] u16OldFull = "12.3.0".getBytes(java.nio.charset.StandardCharsets.UTF_16LE);
            byte[] u16NewFull = "12.4.0".getBytes(java.nio.charset.StandardCharsets.UTF_16LE);
            byte[] u16OldShort = "12.3".getBytes(java.nio.charset.StandardCharsets.UTF_16LE);
            byte[] u16NewShort = "12.4".getBytes(java.nio.charset.StandardCharsets.UTF_16LE);

            byte[] u8OldFull = "12.3.0".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            byte[] u8NewFull = "12.4.0".getBytes(java.nio.charset.StandardCharsets.UTF_8);

            patchDirectory(jfLibDir, oldAsmBytes, newAsmBytes, u16OldFull, u16NewFull, u16OldShort, u16NewShort, u8OldFull, u8NewFull);

            File webDir = new File(jfLibDir, "jellyfin-web");
            if (webDir.exists() && webDir.isDirectory()) {
                patchWebDirectory(webDir);
            }

            patchMarker.createNewFile();
            Log.i(TAG, "Jellyfin 12.4.0 in-place version patcher completed successfully!");
        } catch (Throwable t) {
            Log.w(TAG, "Notice during Jellyfin 12.4.0 version patching: " + t.getMessage());
        }
    }

    private static void patchDirectory(File dir, byte[] oldAsm, byte[] newAsm,
                                       byte[] u16OldFull, byte[] u16NewFull,
                                       byte[] u16OldShort, byte[] u16NewShort,
                                       byte[] u8OldFull, byte[] u8NewFull) {
        File[] files = dir.listFiles();
        if (files == null) return;
        for (File f : files) {
            if (f.isDirectory()) {
                if (!"jellyfin-web".equals(f.getName())) {
                    patchDirectory(f, oldAsm, newAsm, u16OldFull, u16NewFull, u16OldShort, u16NewShort, u8OldFull, u8NewFull);
                }
            } else if (f.isFile()) {
                String name = f.getName();
                if (name.endsWith(".dll")) {
                    replaceInFile(f, oldAsm, newAsm);
                    replaceInFile(f, u16OldFull, u16NewFull);
                    replaceInFile(f, u16OldShort, u16NewShort);
                    replaceInFile(f, u8OldFull, u8NewFull);
                } else if (name.endsWith(".json")) {
                    replaceInFile(f, u8OldFull, u8NewFull);
                }
            }
        }
    }

    private static void patchWebDirectory(File webDir) {
        File[] files = webDir.listFiles();
        if (files == null) return;
        byte[] oldChild = "children:\"12.3\"".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] newChild = "children:\"12.4\"".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] oldBuster = "buster:\"12.3\"".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] newBuster = "buster:\"12.4\"".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] oldConcat = "concat(\"12.3\")".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] newConcat = "concat(\"12.4\")".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] oldQuote = "\"12.3.0\"".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] newQuote = "\"12.4.0\"".getBytes(java.nio.charset.StandardCharsets.UTF_8);

        for (File f : files) {
            if (f.isFile() && f.getName().endsWith(".js")) {
                replaceInFile(f, oldChild, newChild);
                replaceInFile(f, oldBuster, newBuster);
                replaceInFile(f, oldConcat, newConcat);
                replaceInFile(f, oldQuote, newQuote);
            }
        }
    }

    private static void replaceInFile(File file, byte[] target, byte[] replacement) {
        if (target.length != replacement.length || !file.exists() || !file.canRead() || !file.canWrite()) return;
        try {
            byte[] data = java.nio.file.Files.readAllBytes(file.toPath());
            int n = data.length;
            int m = target.length;
            boolean modified = false;
            for (int i = 0; i <= n - m; i++) {
                boolean match = true;
                for (int j = 0; j < m; j++) {
                    if (data[i + j] != target[j]) {
                        match = false;
                        break;
                    }
                }
                if (match) {
                    System.arraycopy(replacement, 0, data, i, m);
                    modified = true;
                    i += m - 1;
                }
            }
            if (modified) {
                java.nio.file.Files.write(file.toPath(), data);
            }
        } catch (Throwable ignored) {}
    }
}
