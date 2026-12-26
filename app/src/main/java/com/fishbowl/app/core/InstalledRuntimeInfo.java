package com.fishbowl.app.core;

import android.content.Context;
import android.os.Build;
import android.os.SystemClock;
import com.fishbowl.app.BuildConfig;
import com.fishbowl.app.install.RuntimeManifest;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Dynamically inspects installed Fishbowl runtime binaries and libraries so About
 * reflects the actual on-device stack instead of stale hardcoded version strings.
 */
public final class InstalledRuntimeInfo {
    private static final Pattern SEMVER = Pattern.compile("^(\\d+)\\.(\\d+)\\.(\\d+)(?:[\\-.].*)?$");
    private static final Pattern SQLITE_SO = Pattern.compile("^libsqlite3\\.so\\.(\\d+\\.\\d+\\.\\d+)$");
    private static final Pattern FFMPEG_VER = Pattern.compile("ffmpeg\\s+version\\s+([^\\s]+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern LOG_FFMPEG_VER = Pattern.compile("Found\\s+ffmpeg\\s+version\\s+\"([^\"]+)\"");
    private static final Pattern OPENSSL_VER = Pattern.compile("OpenSSL\\s+(\\d+\\.\\d+\\.\\d+)", Pattern.CASE_INSENSITIVE);

    private static volatile String cachedFfmpegKey = "";
    private static volatile String cachedFfmpegVersion = "";
    private static volatile String cachedOpenSslKey = "";
    private static volatile String cachedOpenSslLabel = "";

    private InstalledRuntimeInfo() {}

    public static final class Snapshot {
        public final String appVersion;
        public final String jellyfinVersion;
        public final boolean mediaCodecBackendInstalled;
        public final String dotnetVersion;
        public final String ffmpegVersion;
        public final String sqliteVersion;
        public final String openSslLabel;
        public final String hwAccelLabel;
        public final String archLabel;
        public final String androidLabel;

        public Snapshot(String appVersion, String jellyfinVersion, boolean mediaCodecBackendInstalled,
                        String dotnetVersion, String ffmpegVersion, String sqliteVersion,
                        String openSslLabel, String hwAccelLabel, String archLabel, String androidLabel) {
            this.appVersion = appVersion;
            this.jellyfinVersion = jellyfinVersion;
            this.mediaCodecBackendInstalled = mediaCodecBackendInstalled;
            this.dotnetVersion = dotnetVersion;
            this.ffmpegVersion = ffmpegVersion;
            this.sqliteVersion = sqliteVersion;
            this.openSslLabel = openSslLabel;
            this.hwAccelLabel = hwAccelLabel;
            this.archLabel = archLabel;
            this.androidLabel = androidLabel;
        }
    }

    public static Snapshot detect(Context context) {
        File prefix = AppPaths.getPrefixDir();
        boolean mcBackend = NativeRuntimeCandidate.hasMediaCodecBackend(prefix);
        String dotnet = detectDotnetVersion(prefix);
        String ffmpeg = detectFfmpegVersion(prefix);
        String sqlite = detectSqliteVersion(prefix);
        String openssl = detectOpenSslLabel(prefix);
        String hwLabel = "Software only";
        try {
            hwLabel = HardwareAccelerationPolicy.gateSummary(
                    HardwareAccelerationPolicy.probeRuntimeCapabilities(context));
        } catch (Throwable ignored) {}
        String arch = (Build.SUPPORTED_ABIS != null && Build.SUPPORTED_ABIS.length > 0)
                ? Build.SUPPORTED_ABIS[0] : "arm64-v8a";
        String androidLabel = "Android " + (Build.VERSION.RELEASE != null ? Build.VERSION.RELEASE : "?")
                + " (API " + Build.VERSION.SDK_INT + ")";
        return new Snapshot(
                BuildConfig.VERSION_NAME,
                RuntimeManifest.CURRENT_RUNTIME_VERSION,
                mcBackend,
                dotnet,
                ffmpeg,
                sqlite,
                openssl,
                hwLabel,
                arch,
                androidLabel
        );
    }

    public static String detectDotnetVersion(File prefix) {
        if (prefix != null) {
            File dir = new File(prefix, "lib/dotnet/shared/Microsoft.NETCore.App");
            File[] children = dir.listFiles();
            if (children != null) {
                String best = null;
                for (File child : children) {
                    if (child.isDirectory() && SEMVER.matcher(child.getName()).matches()) {
                        if (best == null || compareNumericVersion(child.getName(), best) > 0) {
                            best = child.getName();
                        }
                    }
                }
                if (best != null) return best;
            }
        }
        return RuntimeManifest.CURRENT_DOTNET_VERSION;
    }

    public static String detectSqliteVersion(File prefix) {
        if (prefix != null) {
            File libDir = new File(prefix, "lib");
            File[] files = libDir.listFiles();
            if (files != null) {
                String best = null;
                for (File f : files) {
                    Matcher m = SQLITE_SO.matcher(f.getName());
                    if (m.matches()) {
                        String ver = m.group(1);
                        if (best == null || compareNumericVersion(ver, best) > 0) {
                            best = ver;
                        }
                    }
                }
                if (best != null) {
                    boolean marker = new File(libDir, ".fishbowl-sqlite-" + best).isFile();
                    return marker ? best + " (verified)" : best;
                }
                if (new File(libDir, "libe_sqlite3.so").isFile()) {
                    for (File f : files) {
                        if (f.getName().startsWith(".fishbowl-sqlite-")) {
                            String ver = f.getName().substring(".fishbowl-sqlite-".length());
                            if (SEMVER.matcher(ver).matches()) {
                                return ver + " (verified)";
                            }
                        }
                    }
                    return RuntimeManifest.CURRENT_SQLITE_VERSION;
                }
            }
        }
        return "SQLite3 (embedded)";
    }

    public static String detectFfmpegVersion(File prefix) {
        File ffmpeg = prefix != null
                ? NativeExecutables.resolveFfmpegExecutable(com.fishbowl.app.FishbowlApplication.getInstance(), prefix)
                : null;
        if (ffmpeg != null && ffmpeg.isFile()) {
            String key = ffmpeg.lastModified() + ":" + ffmpeg.length();
            if (key.equals(cachedFfmpegKey) && !cachedFfmpegVersion.isEmpty()) {
                return cachedFfmpegVersion;
            }
            if (ffmpeg.canExecute()) {
                String out = runShortCommand(new String[]{ffmpeg.getAbsolutePath(), "-version"}, prefix, 2500L);
                String parsed = parseFfmpegVersionLine(out);
                if (!parsed.isEmpty()) {
                    cachedFfmpegKey = key;
                    cachedFfmpegVersion = parsed;
                    return parsed;
                }
            }
        }
        String fromLog = detectFfmpegFromJellyfinLogs();
        if (!fromLog.isEmpty()) return fromLog;
        return RuntimeManifest.CURRENT_FFMPEG_VERSION;
    }

    private static String detectFfmpegFromJellyfinLogs() {
        try {
            File logDir = new File(AppPaths.getJellyfinDataDir(), "log");
            File[] logs = logDir.listFiles((d, name) -> name.startsWith("log_") && name.endsWith(".log"));
            if (logs == null || logs.length == 0) return "";
            java.util.Arrays.sort(logs, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
            File newest = logs[0];
            try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(newest, "r")) {
                long len = raf.length();
                long start = Math.max(0L, len - 256L * 1024L);
                raf.seek(start);
                byte[] buf = new byte[(int) (len - start)];
                raf.readFully(buf);
                String tail = new String(buf, StandardCharsets.UTF_8);
                return parseFfmpegVersionFromLog(tail);
            }
        } catch (Throwable ignored) {
            return "";
        }
    }

    public static String parseFfmpegVersionLine(String output) {
        if (output == null || output.isEmpty()) return "";
        Matcher m = FFMPEG_VER.matcher(output);
        if (!m.find()) return "";
        String raw = m.group(1).trim();
        // Keep strings readable: "8.1.3-Jellyfin-Fishbowl-8.1.3-2" -> "8.1.3-Jellyfin (Fishbowl 8.1.3-2)"
        int fbIdx = raw.indexOf("-Fishbowl-");
        if (fbIdx > 0) {
            return raw.substring(0, fbIdx) + " (Fishbowl " + raw.substring(fbIdx + 10) + ")";
        }
        return raw;
    }

    public static String parseFfmpegVersionFromLog(String logText) {
        if (logText == null || logText.isEmpty()) return "";
        Matcher m = LOG_FFMPEG_VER.matcher(logText);
        String latest = "";
        while (m.find()) latest = m.group(1).trim();
        return latest.isEmpty() ? "" : latest + "-Jellyfin";
    }

    public static String detectOpenSslLabel(File prefix) {
        if (prefix == null) return "OpenSSL 3 (native)";
        File libDir = new File(prefix, "lib");
        File bin = new File(prefix, "bin/openssl");
        if (bin.isFile() && bin.canExecute()) {
            String key = bin.lastModified() + ":" + bin.length();
            if (key.equals(cachedOpenSslKey) && !cachedOpenSslLabel.isEmpty()) {
                return cachedOpenSslLabel;
            }
            String out = runShortCommand(new String[]{bin.getAbsolutePath(), "version"}, prefix, 2000L);
            Matcher m = OPENSSL_VER.matcher(out);
            if (m.find()) {
                String label = "OpenSSL " + m.group(1);
                cachedOpenSslKey = key;
                cachedOpenSslLabel = label;
                return label;
            }
        }
        File[] sslMarkers = libDir.listFiles((d, name) -> name.startsWith(".fishbowl-openssl-"));
        if (sslMarkers != null && sslMarkers.length > 0) {
            String best = null;
            for (File marker : sslMarkers) {
                String ver = marker.getName().substring(".fishbowl-openssl-".length());
                if (SEMVER.matcher(ver).matches() && (best == null || compareNumericVersion(ver, best) > 0)) {
                    best = ver;
                }
            }
            if (best != null) return "OpenSSL " + best + " (verified)";
        }
        if (new File(libDir, "libssl.so.4").exists()) return "OpenSSL 3 (libssl.so.4)";
        if (new File(libDir, "libssl.so.3").exists()) return "OpenSSL 3 (libssl.so.3)";
        return "OpenSSL 3 (native)";
    }

    static int compareNumericVersion(String a, String b) {
        String[] pa = a.split("[^0-9]+");
        String[] pb = b.split("[^0-9]+");
        int max = Math.max(pa.length, pb.length);
        for (int i = 0; i < max; i++) {
            int va = (i < pa.length && !pa[i].isEmpty()) ? safeInt(pa[i]) : 0;
            int vb = (i < pb.length && !pb[i].isEmpty()) ? safeInt(pb[i]) : 0;
            if (va != vb) return Integer.compare(va, vb);
        }
        return 0;
    }

    private static int safeInt(String s) {
        try { return Integer.parseInt(s); } catch (NumberFormatException ignored) { return 0; }
    }

    private static String runShortCommand(String[] cmd, File prefix, long timeoutMs) {
        Process p = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd).redirectErrorStream(true);
            NativeRuntimeEnvironment.apply(pb.environment(), prefix, true);
            p = pb.start();
            StringBuilder sb = new StringBuilder();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line = r.readLine();
                if (line != null) sb.append(line);
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                p.waitFor(timeoutMs, TimeUnit.MILLISECONDS);
            } else {
                long deadline = SystemClock.elapsedRealtime() + timeoutMs;
                while (SystemClock.elapsedRealtime() < deadline) {
                    try { p.exitValue(); break; }
                    catch (IllegalThreadStateException running) { Thread.sleep(40L); }
                }
            }
            return sb.toString();
        } catch (Throwable ignored) {
            return "";
        } finally {
            if (p != null) {
                try { p.destroy(); } catch (Throwable ignored) {}
            }
        }
    }
}
