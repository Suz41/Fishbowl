package com.fishbowl.app.core;

import android.os.Build;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.concurrent.TimeUnit;

/**
 * Lightweight API 21-25 compatibility helpers so Fishbowl compiles cleanly with
 * zero NewApi lint errors across minSdk=21..targetSdk=35 without relying on
 * java.lang.Process API 26 methods or java.nio.file on pre-Oreo Android.
 */
public final class AndroidCompat {

    private AndroidCompat() {}

    /** API-safe replacement for Process.isAlive() (API 26+). */
    public static boolean isAlive(Process process) {
        if (process == null) return false;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            return process.isAlive();
        }
        try {
            process.exitValue();
            return false;
        } catch (IllegalThreadStateException running) {
            return true;
        }
    }

    /** API-safe replacement for Process.destroyForcibly() (API 26+). */
    public static Process destroyForcibly(Process process) {
        if (process == null) return null;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            return process.destroyForcibly();
        }
        process.destroy();
        return process;
    }

    /** API-safe replacement for Process.waitFor(long, TimeUnit) (API 26+). */
    public static boolean waitFor(Process process, long timeout, TimeUnit unit) throws InterruptedException {
        if (process == null) return true;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            return process.waitFor(timeout, unit);
        }
        long waitMs = Math.max(0L, unit.toMillis(timeout));
        long deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(waitMs);
        while (true) {
            try {
                process.exitValue();
                return true;
            } catch (IllegalThreadStateException running) {
                long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNs - System.nanoTime());
                if (remainingMs <= 0L) return false;
                Thread.sleep(Math.min(50L, remainingMs));
            }
        }
    }

    /** API-safe replacement for Files.readAllBytes(file.toPath()) (API 26+). */
    public static byte[] readAllBytes(File file) throws IOException {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            return Files.readAllBytes(file.toPath());
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream((int) Math.min(Math.max(file.length(), 64L), 1024L * 1024L));
        byte[] buf = new byte[8192];
        try (FileInputStream in = new FileInputStream(file)) {
            int n;
            while ((n = in.read(buf)) >= 0) {
                out.write(buf, 0, n);
            }
        }
        return out.toByteArray();
    }

    /**
     * API-safe atomic-preferring move with REPLACE_EXISTING semantics.
     * Uses Files.move on API 26+ and stream copy + fsync + delete fallback on API 21-25.
     */
    public static void moveReplace(File source, File target) throws IOException {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Files.move(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
            return;
        }
        if (target.exists() && !target.delete()) {
            throw new IOException("Cannot replace existing destination: " + target.getAbsolutePath());
        }
        if (source.renameTo(target)) {
            return;
        }
        byte[] buf = new byte[64 * 1024];
        try (FileInputStream in = new FileInputStream(source);
             FileOutputStream out = new FileOutputStream(target)) {
            int n;
            while ((n = in.read(buf)) >= 0) {
                out.write(buf, 0, n);
            }
            out.flush();
            try {
                out.getFD().sync();
            } catch (IOException ignored) {}
        }
        if (!source.delete() && source.exists()) {
            throw new IOException("Copied file but could not remove source: " + source.getAbsolutePath());
        }
    }
}
