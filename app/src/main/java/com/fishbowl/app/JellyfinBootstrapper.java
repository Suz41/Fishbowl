package com.fishbowl.app;

import android.content.Context;
import android.system.Os;
import android.util.Log;

import com.termux.shared.termux.TermuxConstants;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.zip.GZIPInputStream;

import android.os.PowerManager;
import android.os.StatFs;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;

public class JellyfinBootstrapper {

    private static final String TAG = "JellyfinBootstrapper";
    private static final String INITIALIZED_MARKER_FILE = ".jellyfin_initialized_v12.4.0";
    private static final String LEGACY_V123_MARKER_FILE = ".jellyfin_initialized_v12.3.0";
    private static final String[] ASSET_PARTS = {
            "jellyfin-bootstrap.tar.gz.part_aa",
            "jellyfin-bootstrap.tar.gz.part_ab",
            "jellyfin-bootstrap.tar.gz.part_ac",
            "jellyfin-bootstrap.tar.gz.part_ad",
            "jellyfin-bootstrap.tar.gz.part_ae"
    };
    private static final long MIN_REQUIRED_BYTES = 1000L * 1024L * 1024L; // ~1.0 GB minimum required free space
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
        if (bytes < 1024) return bytes + " B";
        int z = (63 - Long.numberOfLeadingZeros(bytes)) / 10;
        return String.format(java.util.Locale.US, "%.1f %cB", (double) bytes / (1L << (z * 10)), " KMGTPE".charAt(z));
    }

    private static final Object EXTRACT_LOCK = new Object();
    private static volatile Boolean isInitializedCached = null;

    public static boolean isInitialized(Context context) {
        if (isInitializedCached != null && isInitializedCached) {
            return true;
        }
        File marker = new File(TermuxConstants.TERMUX_FILES_DIR, INITIALIZED_MARKER_FILE);
        File jellyfinDll = new File(TermuxConstants.TERMUX_PREFIX_DIR, "lib/jellyfin/jellyfin.dll");
        File dotnetBin = new File(TermuxConstants.TERMUX_PREFIX_DIR, "lib/dotnet/dotnet");
        File ffmpegBin = new File(TermuxConstants.TERMUX_PREFIX_DIR, "opt/jellyfin/bin/ffmpeg");
        boolean ready = marker.exists() && jellyfinDll.exists() && dotnetBin.exists() && ffmpegBin.exists();
        if (ready) {
            isInitializedCached = true;
        }
        return ready;
    }

    /**
     * Completely purges the replaceable runtime files and marker to allow a clean reinstall.
     * Note: Does NOT touch persistent user data in ~/.local/share/jellyfin or configs in ~/.config/jellyfin.
     */
    public static boolean reinstallRuntime(Context context, ProgressCallback callback) {
        synchronized (EXTRACT_LOCK) {
            isInitializedCached = false;
            lastError = null;
            if (callback != null) {
                callback.onProgress("Clearing previous runtime...", 0);
            }
            File marker = new File(TermuxConstants.TERMUX_FILES_DIR, INITIALIZED_MARKER_FILE);
            if (marker.exists()) {
                marker.delete();
            }
            File marker123 = new File(TermuxConstants.TERMUX_FILES_DIR, LEGACY_V123_MARKER_FILE);
            if (marker123.exists()) {
                marker123.delete();
            }
            File legacyMarker = new File(TermuxConstants.TERMUX_FILES_DIR, ".jellyfin_initialized_v10.11.11");
            if (legacyMarker.exists()) {
                legacyMarker.delete();
            }
            File v121Marker = new File(TermuxConstants.TERMUX_FILES_DIR, ".jellyfin_initialized_v12.1.0");
            if (v121Marker.exists()) {
                v121Marker.delete();
            }
            File prefixDir = TermuxConstants.TERMUX_PREFIX_DIR;
            if (prefixDir.exists()) {
                deleteRecursively(prefixDir);
            }
            File cacheTarGz = new File(context.getCacheDir(), "jellyfin-bootstrap.tar.gz");
            if (cacheTarGz.exists()) {
                cacheTarGz.delete();
            }
            return initializeInternal(context, callback);
        }
    }

    private static boolean deleteRecursively(File fileOrDir) {
        if (fileOrDir == null || !fileOrDir.exists()) {
            return true;
        }
        try {
            fileOrDir.setWritable(true, false);
        } catch (Exception ignored) {}
        if (fileOrDir.isDirectory()) {
            File[] children = fileOrDir.listFiles();
            if (children != null) {
                for (File child : children) {
                    deleteRecursively(child);
                }
            }
        }
        return fileOrDir.delete();
    }

    private static void ensureParentWritable(File file) {
        if (file == null) return;
        File parent = file.getParentFile();
        if (parent != null) {
            if (!parent.exists()) {
                parent.mkdirs();
            }
            try {
                parent.setWritable(true, false);
                parent.setExecutable(true, false);
            } catch (Exception ignored) {}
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
            File prefixDir = TermuxConstants.TERMUX_PREFIX_DIR;
            File tmpDir = new File(prefixDir, "tmp");
            if (!tmpDir.exists()) tmpDir.mkdirs();

            File etcDir = new File(prefixDir, "etc");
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
            File certPem = new File(TermuxConstants.TERMUX_PREFIX_DIR, "etc/tls/cert.pem");
            if (certPem.exists()) {
                File sslDir = new File(TermuxConstants.TERMUX_PREFIX_DIR, "etc/ssl");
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

                File pkiDir = new File(TermuxConstants.TERMUX_PREFIX_DIR, "etc/pki/tls/certs");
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
            File homeDir = TermuxConstants.TERMUX_HOME_DIR;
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
            File configDir = new File(TermuxConstants.TERMUX_HOME_DIR, ".config/jellyfin");
            if (!configDir.exists()) configDir.mkdirs();

            File networkXml = new File(configDir, "network.xml");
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
            Log.i(TAG, "Written network.xml enabling remote access and virtual interface binding.");
            JellyfinEncodingConfig.ensureDefaultEncodingXml(null);
        } catch (Exception e) {
            Log.e(TAG, "Failed to write network.xml: " + e.getMessage(), e);
        }
    }

    public static void ensureNativeLibrarySymlinks() {
        try {
            File libDir = new File(TermuxConstants.TERMUX_PREFIX_DIR, "lib");
            if (!libDir.exists() || !libDir.isDirectory()) return;

            // 1. Repair libexpat.so.1 soname symlink if missing or pointing to non-existent target
            File expatLink = new File(libDir, "libexpat.so.1");
            boolean repairExpat = false;
            try {
                if (!expatLink.exists()) {
                    repairExpat = true;
                } else {
                    File target = expatLink.getCanonicalFile();
                    if (!target.exists()) repairExpat = true;
                }
            } catch (Throwable t) {
                repairExpat = true;
            }

            if (repairExpat) {
                File[] expatCandidates = libDir.listFiles((dir, name) -> name.startsWith("libexpat.so.1.") && !name.endsWith(".tmp"));
                if (expatCandidates != null && expatCandidates.length > 0) {
                    File best = expatCandidates[0];
                    for (File f : expatCandidates) {
                        if (f.isFile() && f.length() > 0) {
                            best = f;
                            break;
                        }
                    }
                    try {
                        expatLink.delete();
                        Os.symlink(best.getName(), expatLink.getAbsolutePath());
                        Log.i(TAG, "Repaired native library symlink: libexpat.so.1 -> " + best.getName());
                    } catch (Throwable e) {
                        Log.w(TAG, "Failed to repair libexpat.so.1 symlink: " + e.getMessage());
                    }
                }
            }

            // 2. Also ensure libexpat.so points to a valid file
            File expatSo = new File(libDir, "libexpat.so");
            if (!expatSo.exists() && expatLink.exists()) {
                try {
                    Os.symlink("libexpat.so.1", expatSo.getAbsolutePath());
                } catch (Throwable ignored) {}
            }
        } catch (Throwable t) {
            Log.w(TAG, "ensureNativeLibrarySymlinks error: " + t.getMessage());
        }
    }

    /**
     * Atomically deploys Bionic libMonoPosixHelper.so from nativeLibraryDir (or APK assets fallback)
     * into prefix/lib and optionally into a service directory (including MonoPosixHelper.so alias)
     * using temp-file rename to avoid SIGBUS on already-mapped binaries.
     */
    public static void deployMonoPosixHelper(Context context, File prefixLibDir, File serviceDir) {
        if (context == null || prefixLibDir == null) return;
        if (!prefixLibDir.exists()) prefixLibDir.mkdirs();

        File nativeMono = new File(context.getApplicationInfo().nativeLibraryDir, "libMonoPosixHelper.so");
        File prefixMono = new File(prefixLibDir, "libMonoPosixHelper.so");

        if (!prefixMono.exists() || (nativeMono.exists() && prefixMono.length() != nativeMono.length())) {
            File tmpMono = new File(prefixLibDir, ".libMonoPosixHelper.so.tmp");
            boolean copied = false;
            if (nativeMono.exists()) {
                try (InputStream in = new java.io.FileInputStream(nativeMono)) {
                    copied = atomicWriteExecutable(in, tmpMono, prefixMono);
                } catch (Throwable ignored) {}
            }
            if (!copied) {
                try (InputStream in = context.getAssets().open("libMonoPosixHelper.so")) {
                    atomicWriteExecutable(in, tmpMono, prefixMono);
                } catch (Throwable ignored) {}
            }
        }
        ensureExecutablePermissions(prefixMono);

        if (serviceDir != null) {
            File monoSrc = nativeMono.exists() ? nativeMono : prefixMono;
            if (monoSrc.exists()) {
                for (String name : new String[] { "libMonoPosixHelper.so", "MonoPosixHelper.so" }) {
                    File dst = new File(serviceDir, name);
                    if (!dst.exists() || dst.length() != monoSrc.length()) {
                        File tmpDst = new File(serviceDir, "." + name + ".tmp");
                        try (InputStream in = new java.io.FileInputStream(monoSrc)) {
                            atomicWriteExecutable(in, tmpDst, dst);
                        } catch (Throwable ignored) {
                            if (tmpDst.exists()) tmpDst.delete();
                        }
                    }
                    ensureExecutablePermissions(dst);
                }
            }
        }
    }

    /**
     * Copies the Android build of libMono.Unix.so (used by Radarr) from nativeLibraryDir into a
     * service directory, replacing the glibc copy that ships with the download.
     */
    public static void deployMonoUnix(File nativeLibraryDir, File serviceDir) {
        File src = new File(nativeLibraryDir, "libMono.Unix.so");
        if (!src.exists() || serviceDir == null) return;

        File dst = new File(serviceDir, "libMono.Unix.so");
        if (!dst.exists() || dst.length() != src.length()) {
            dst.delete(); // not every filesystem renames over an existing file
            File tmp = new File(serviceDir, ".libMono.Unix.so.tmp");
            try (InputStream in = new java.io.FileInputStream(src)) {
                if (!atomicWriteExecutable(in, tmp, dst)) {
                    Log.w(TAG, "Could not deploy libMono.Unix.so into " + serviceDir);
                }
            } catch (Throwable t) {
                Log.w(TAG, "Could not deploy libMono.Unix.so into " + serviceDir + ": " + t.getMessage());
            }
        }
        ensureExecutablePermissions(dst);
    }

    private static boolean atomicWriteExecutable(InputStream in, File tmpFile, File targetFile) {
        try (OutputStream out = new FileOutputStream(tmpFile)) {
            byte[] buf = new byte[8192];
            int r;
            while ((r = in.read(buf)) != -1) {
                out.write(buf, 0, r);
            }
        } catch (Throwable t) {
            if (tmpFile.exists()) tmpFile.delete();
            return false;
        }
        if (!tmpFile.exists() || tmpFile.length() <= 0) {
            if (tmpFile.exists()) tmpFile.delete();
            return false;
        }
        ensureExecutablePermissions(tmpFile);
        if (!tmpFile.renameTo(targetFile)) {
            tmpFile.delete();
            return false;
        }
        return true;
    }

    private static void ensureExecutablePermissions(File file) {
        if (file == null || !file.exists()) return;
        file.setReadable(true, false);
        file.setExecutable(true, false);
        try {
            Os.chmod(file.getAbsolutePath(), 0755);
        } catch (Throwable ignored) {}
    }

    /**
     * Bundle files that are 4 KB aligned, so they would not load on 16 KB page devices.
     * Replacements live under assets/webp16k/ with the same paths as under $PREFIX.
     */
    static final String[] ALIGNED_WEBP_FILES = {
            "lib/libsharpyuv.so", "lib/libwebp.so", "lib/libwebpdecoder.so", "lib/libwebpdemux.so",
            "lib/libwebpmux.so", "bin/cwebp", "bin/dwebp", "bin/gif2webp", "bin/img2webp",
            "bin/webpinfo", "bin/webpmux"
    };

    interface AssetSource {
        InputStream open(String path) throws java.io.IOException;
    }

    /** Puts the 16 KB aligned WebP files over the bundled ones. Cheap when already done. */
    public static void deployAlignedWebp(Context context) {
        if (context == null) return;
        deployAlignedWebp(context.getAssets()::open, TermuxConstants.TERMUX_PREFIX_DIR);
    }

    static void deployAlignedWebp(AssetSource assets, File prefixDir) {
        for (String path : ALIGNED_WEBP_FILES) {
            File target = new File(prefixDir, path);
            if (!target.exists()) continue; // only replace what the bundle installed
            File tmp = new File(target.getParentFile(), "." + target.getName() + ".tmp");
            try {
                byte[] wanted;
                try (InputStream in = assets.open("webp16k/" + path)) {
                    wanted = readFully(in);
                }
                try (InputStream in = new java.io.FileInputStream(target)) {
                    if (java.util.Arrays.equals(wanted, readFully(in))) continue;
                }
                try (OutputStream out = new FileOutputStream(tmp)) {
                    out.write(wanted);
                }
                ensureExecutablePermissions(tmp);
                // Rename replaces the file in one step on Android; not every filesystem allows that
                if (!tmp.renameTo(target) && !(target.delete() && tmp.renameTo(target))) {
                    Log.w(TAG, "Could not replace " + target);
                }
            } catch (Throwable t) {
                Log.w(TAG, "Could not replace " + target + ": " + t.getMessage());
            } finally {
                if (tmp.exists()) tmp.delete();
            }
        }
    }

    private static byte[] readFully(InputStream in) throws java.io.IOException {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int r;
        while ((r = in.read(buf)) != -1) {
            out.write(buf, 0, r);
        }
        return out.toByteArray();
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
        ensureNetworkConfig(context);
        patchJellyfin124Version(context);
        if (isInitialized(context)) {
            Log.i(TAG, "Jellyfin environment already initialized.");
            if (callback != null) {
                callback.onProgress("Runtime verified and ready", 100);
            }
            return true;
        }

        PowerManager pm = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
        PowerManager.WakeLock wakeLock = null;
        if (pm != null) {
            try {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Fishbowl:BootstrapWakeLock");
                wakeLock.acquire(10 * 60 * 1000L);
            } catch (Exception e) {
                Log.w(TAG, "Failed to acquire bootstrap WakeLock: " + e.getMessage());
            }
        }

        File cacheTarGz = new File(context.getCacheDir(), "jellyfin-bootstrap.tar.gz");
        try {
            File filesDir = TermuxConstants.TERMUX_FILES_DIR;
            try {
                if (!filesDir.exists()) {
                    filesDir.mkdirs();
                }
                StatFs stat = new StatFs(filesDir.getAbsolutePath());
                long availableBytes = stat.getAvailableBytes();
                Log.i(TAG, "Available internal storage: " + formatSize(availableBytes));
                if (availableBytes < MIN_REQUIRED_BYTES) {
                    String err = "Insufficient internal storage: " + formatSize(availableBytes)
                            + " free, but at least " + formatSize(MIN_REQUIRED_BYTES) + " is required to unpack Jellyfin runtime.";
                    Log.e(TAG, err);
                    setLastError(err);
                    if (callback != null) {
                        callback.onProgress(err, 0);
                    }
                    return false;
                }
            } catch (Exception e) {
                Log.w(TAG, "Unable to inspect available storage: " + e.getMessage());
            }

            if (callback != null) {
                callback.onProgress("Recombining runtime packages...", 10);
            }
            Log.i(TAG, "Initializing Jellyfin self-contained environment...");
            File marker = new File(TermuxConstants.TERMUX_FILES_DIR, INITIALIZED_MARKER_FILE);
            if (marker.exists()) {
                marker.delete();
            }
            File marker123 = new File(TermuxConstants.TERMUX_FILES_DIR, LEGACY_V123_MARKER_FILE);
            if (marker123.exists()) {
                marker123.delete();
            }
            File legacyMarker = new File(TermuxConstants.TERMUX_FILES_DIR, ".jellyfin_initialized_v10.11.11");
            if (legacyMarker.exists()) {
                legacyMarker.delete();
            }
            File v121Marker = new File(TermuxConstants.TERMUX_FILES_DIR, ".jellyfin_initialized_v12.1.0");
            if (v121Marker.exists()) {
                v121Marker.delete();
            }

            File prefixDir = TermuxConstants.TERMUX_PREFIX_DIR;
            // Purge incomplete or uninitialized prefix directory to guarantee clean slate and avoid EACCES collisions
            if (prefixDir.exists()) {
                Log.i(TAG, "Purging uninitialized/incomplete prefix directory before extraction: " + prefixDir);
                deleteRecursively(prefixDir);
            }
            if (!prefixDir.exists()) {
                prefixDir.mkdirs();
            }
            try {
                prefixDir.setWritable(true, false);
                prefixDir.setExecutable(true, false);
            } catch (Exception ignored) {}

            Log.i(TAG, "Recombining split bootstrap assets into cache...");
            List<String> partFiles = new ArrayList<>();
            try {
                String[] allAssets = context.getAssets().list("");
                if (allAssets != null) {
                    for (String asset : allAssets) {
                        if (asset.startsWith("jellyfin-bootstrap.tar.gz.part_")) {
                            partFiles.add(asset);
                        }
                    }
                    Collections.sort(partFiles);
                }
            } catch (Exception ignored) {}
            if (partFiles.isEmpty()) {
                Collections.addAll(partFiles, ASSET_PARTS);
            }
            Log.i(TAG, "Found bootstrap asset parts: " + partFiles);

            int totalParts = partFiles.size();
            int partIndex = 0;
            try (OutputStream out = new BufferedOutputStream(new FileOutputStream(cacheTarGz))) {
                byte[] buffer = new byte[65536];
                for (String part : partFiles) {
                    partIndex++;
                    if (callback != null) {
                        int pct = 10 + (int) ((partIndex / (float) totalParts) * 25);
                        callback.onProgress("Recombining part " + partIndex + " of " + totalParts + "...", pct);
                    }
                    try (InputStream in = context.getAssets().open(part)) {
                        int read;
                        while ((read = in.read(buffer)) != -1) {
                            out.write(buffer, 0, read);
                        }
                    }
                }
            }

            if (callback != null) {
                callback.onProgress("Extracting Jellyfin runtime & FFmpeg...", 40);
            }
            Log.i(TAG, "Unpacking combined bootstrap archive via Java TarArchiveInputStream...");
            try (InputStream fileIn = new BufferedInputStream(new java.io.FileInputStream(cacheTarGz));
                 GZIPInputStream gzIn = new GZIPInputStream(fileIn);
                 TarArchiveInputStream tarIn = new TarArchiveInputStream(gzIn)) {

                TarArchiveEntry entry;
                byte[] buffer = new byte[65536];
                int extractedCount = 0;
                String canonicalDestPath = prefixDir.getCanonicalPath();
                while ((entry = tarIn.getNextTarEntry()) != null) {
                    String name = entry.getName();
                    while (name.startsWith("./") || name.startsWith("/")) {
                        name = name.startsWith("./") ? name.substring(2) : name.substring(1);
                    }
                    File targetFile = new File(prefixDir, name);
                    if (name.contains("..") || !targetFile.toPath().normalize().startsWith(prefixDir.toPath().normalize())) {
                        throw new SecurityException("Zip slip detected in archive entry: " + name);
                    }
                    String canonicalTargetPath = targetFile.getCanonicalPath();
                    if (!canonicalTargetPath.startsWith(canonicalDestPath + File.separator) && !canonicalTargetPath.equals(canonicalDestPath)) {
                        throw new SecurityException("Zip slip detected in archive entry: " + name);
                    }

                    if (entry.isDirectory()) {
                        targetFile.mkdirs();
                        try {
                            targetFile.setWritable(true, false);
                            targetFile.setReadable(true, false);
                            targetFile.setExecutable(true, false);
                        } catch (Exception ignored) {}
                    } else if (entry.isSymbolicLink()) {
                        ensureParentWritable(targetFile);
                        if (targetFile.exists()) {
                            deleteRecursively(targetFile);
                        }
                        try {
                            Os.symlink(entry.getLinkName(), targetFile.getAbsolutePath());
                        } catch (Exception e) {
                            Log.w(TAG, "Failed to create symlink " + targetFile + " -> " + entry.getLinkName() + ": " + e.getMessage());
                        }
                    } else {
                        ensureParentWritable(targetFile);
                        if (targetFile.exists()) {
                            if (!targetFile.delete()) {
                                try {
                                    targetFile.setWritable(true, false);
                                    targetFile.delete();
                                } catch (Exception ignored) {}
                            }
                        }
                        try (OutputStream out = new BufferedOutputStream(new FileOutputStream(targetFile))) {
                            int count;
                            while ((count = tarIn.read(buffer, 0, buffer.length)) != -1) {
                                out.write(buffer, 0, count);
                            }
                        }
                        int mode = entry.getMode();
                        if (mode != 0) {
                            try {
                                Os.chmod(targetFile.getAbsolutePath(), mode);
                            } catch (Exception ignored) {}
                        }
                    }
                    extractedCount++;
                    if (callback != null && extractedCount % 100 == 0) {
                        int pct = Math.min(88, 40 + (extractedCount / 50));
                        callback.onProgress("Extracting runtime files (" + extractedCount + ")...", pct);
                    }
                }
                Log.i(TAG, "Extracted " + extractedCount + " entries from tar.gz!");
            }

            cacheTarGz.delete();

            if (callback != null) {
                callback.onProgress("Configuring permissions & binaries...", 90);
            }
            File dotnetBin = new File(prefixDir, "lib/dotnet/dotnet");
            if (dotnetBin.exists()) {
                Os.chmod(dotnetBin.getAbsolutePath(), 0755);
            }
            File ffmpegBin = new File(prefixDir, "opt/jellyfin/bin/ffmpeg");
            if (ffmpegBin.exists()) {
                Os.chmod(ffmpegBin.getAbsolutePath(), 0755);
            }

            File libDir = new File(prefixDir, "lib");
            deployMonoPosixHelper(context, libDir, null);

            File jellyfinDll = new File(prefixDir, "lib/jellyfin/jellyfin.dll");
            Log.i(TAG, "Post-extraction check: dotnetBin=" + dotnetBin.getAbsolutePath() + " exists=" + dotnetBin.exists() + ", jellyfinDll=" + jellyfinDll.getAbsolutePath() + " exists=" + jellyfinDll.exists());

            ensureNativeLibrarySymlinks();
            patchJellyfin124Version(context);

            if (!marker.getParentFile().exists()) {
                marker.getParentFile().mkdirs();
            }
            marker.createNewFile();
            isInitializedCached = null;

            if (!isInitialized(context)) {
                StringBuilder missing = new StringBuilder();
                if (!marker.exists()) missing.append("marker file, ");
                if (!jellyfinDll.exists()) missing.append("jellyfin.dll, ");
                if (!dotnetBin.exists()) missing.append("dotnet binary, ");
                if (!ffmpegBin.exists()) missing.append("ffmpeg binary, ");
                String missingFiles = missing.length() > 2 ? missing.substring(0, missing.length() - 2) : "unknown components";
                String valErr = "Extraction finished but validation failed: missing " + missingFiles;
                Log.e(TAG, valErr);
                setLastError(valErr);
                if (callback != null) {
                    callback.onProgress(valErr, 0);
                }
                return false;
            }

            ensureNetworkConfig(context);
            BackupRestoreManager.autoRestoreJellyfinDatabaseIfNeeded(context);
            Log.i(TAG, "Jellyfin self-contained environment initialized successfully!");
            if (callback != null) {
                callback.onProgress("Runtime installation complete!", 100);
            }
            return true;

        } catch (Exception e) {
            Log.e(TAG, "Failed to initialize Jellyfin bootstrap environment", e);
            String errorMsg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            String fullErr = "Bootstrap extraction failed: " + errorMsg;
            setLastError(fullErr);
            if (callback != null) {
                callback.onProgress(fullErr, 0);
            }
            if (cacheTarGz.exists()) {
                cacheTarGz.delete();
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

    public static void patchJellyfin124Version(Context context) {
        try {
            File jfLibDir = new File(TermuxConstants.TERMUX_PREFIX_DIR, "lib/jellyfin");
            if (!jfLibDir.exists() || !jfLibDir.isDirectory()) return;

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
