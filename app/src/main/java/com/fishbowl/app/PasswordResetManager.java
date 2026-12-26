package com.fishbowl.app;

import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.FileObserver;
import android.util.Log;

import androidx.core.app.NotificationCompat;
import androidx.core.app.NotificationManagerCompat;
import androidx.core.content.ContextCompat;

import com.fishbowl.app.core.AppPaths;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Monitors Jellyfin data directory for password reset PIN tokens generated when a user
 * triggers "Forgot Password" on the Jellyfin web client.
 *
 * Writes temporary reset PIN files to app-private storage (filesDir/password_resets/) with 5-minute auto-deletion,
 * and posts a dedicated high-priority system notification with a direct 'COPY PIN' action button.
 */
public final class PasswordResetManager {

    private static final String TAG = "PasswordResetManager";
    public static final String CHANNEL_ID = "fishbowl_password_reset_channel";
    public static final int NOTIFICATION_ID = 2048;
    public static final long EXPIRATION_DURATION_MS = 5 * 60 * 1000L; // 5 minutes
    public static final String ACTION_PASSWORD_RESET_UPDATED = "com.fishbowl.app.ACTION_PASSWORD_RESET_UPDATED";

    public static class ActiveResetInfo {
        public final String pin;
        public final String userName;
        public final String expirationIso;
        public final long timestampMs;
        public final long expiresMs;

        public ActiveResetInfo(String pin, String userName, String expirationIso, long timestampMs, long expiresMs) {
            this.pin = pin;
            this.userName = userName;
            this.expirationIso = expirationIso;
            this.timestampMs = timestampMs;
            this.expiresMs = expiresMs;
        }

        public boolean isExpired() {
            return System.currentTimeMillis() >= expiresMs;
        }

        public long getRemainingSeconds() {
            long rem = (expiresMs - System.currentTimeMillis()) / 1000L;
            return Math.max(0, rem);
        }
    }

    public interface ResetStateListener {
        void onResetStateChanged(ActiveResetInfo info);
    }

    private static volatile ActiveResetInfo sActiveResetInfo = null;
    private static final Set<ResetStateListener> sListeners = new java.util.concurrent.CopyOnWriteArraySet<>();

    public static ActiveResetInfo getActiveResetInfo() {
        if (sActiveResetInfo != null && sActiveResetInfo.isExpired()) {
            sActiveResetInfo = null;
            notifyResetListeners(null);
        }
        return sActiveResetInfo;
    }

    public static void clearActiveResetInfo() {
        sActiveResetInfo = null;
        notifyResetListeners(null);
    }

    public static void registerListener(ResetStateListener listener) {
        if (listener != null) {
            sListeners.add(listener);
            listener.onResetStateChanged(getActiveResetInfo());
        }
    }

    public static void unregisterListener(ResetStateListener listener) {
        if (listener != null) {
            sListeners.remove(listener);
        }
    }

    private static void notifyResetListeners(ActiveResetInfo info) {
        for (ResetStateListener l : sListeners) {
            try {
                l.onResetStateChanged(info);
            } catch (Throwable ignored) {}
        }
    }

    private static volatile PasswordResetManager instance;

    private final Context appContext;
    private final ScheduledExecutorService scheduler;
    private final Set<String> processedPins = new HashSet<>();
    private final AtomicBoolean fileObserverHealthy = new AtomicBoolean(false);
    private ScheduledFuture<?> fallbackPollFuture;
    private FileObserver fileObserver;
    private boolean isMonitoring = false;

    private PasswordResetManager(Context context) {
        this.appContext = context.getApplicationContext();
        this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "FishbowlPasswordResetWatcher");
            t.setDaemon(true);
            return t;
        });
        createNotificationChannel();
    }

    public static PasswordResetManager getInstance(Context context) {
        if (instance == null) {
            synchronized (PasswordResetManager.class) {
                if (instance == null) {
                    instance = new PasswordResetManager(context);
                }
            }
        }
        return instance;
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager nm = (NotificationManager) appContext.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) {
                NotificationChannel channel = new NotificationChannel(
                        CHANNEL_ID,
                        "Fishbowl Password Reset",
                        NotificationManager.IMPORTANCE_HIGH
                );
                channel.setDescription("Jellyfin Password Reset PIN notifications");
                channel.enableVibration(true);
                channel.setShowBadge(true);
                nm.createNotificationChannel(channel);
            }
        }
    }

    /**
     * Starts event-driven FileObserver monitoring for Jellyfin password reset token files.
     * Falls back to low-frequency polling only until the share directory exists and inotify attaches.
     */
    public synchronized void startMonitoring() {
        if (isMonitoring) return;
        isMonitoring = true;

        scheduler.execute(() -> {
            cleanupExpiredPasswordFiles();
            checkAndProcessTokens();
        });

        attachFileObserverLocked();
        if (!fileObserverHealthy.get() && (fallbackPollFuture == null || fallbackPollFuture.isDone())) {
            fallbackPollFuture = scheduler.scheduleWithFixedDelay(
                    this::pollUntilObserverHealthy,
                    10,
                    10,
                    TimeUnit.SECONDS
            );
        }
    }

    private void pollUntilObserverHealthy() {
        checkAndProcessTokens();
        synchronized (this) {
            if (isMonitoring && !fileObserverHealthy.get()) {
                attachFileObserverLocked();
            }
        }
    }

    private synchronized void attachFileObserverLocked() {
        if (fileObserverHealthy.get() && fileObserver != null) {
            cancelFallbackPollingLocked();
            return;
        }
        try {
            File jfShareDir = getJellyfinShareDir();
            if (!jfShareDir.exists() || !jfShareDir.isDirectory()) {
                fileObserverHealthy.set(false);
                return;
            }
            int mask = FileObserver.CREATE | FileObserver.MOVED_TO | FileObserver.CLOSE_WRITE
                    | FileObserver.DELETE | FileObserver.MOVED_FROM;
            FileObserver observer = createFileObserver(jfShareDir, mask);
            observer.startWatching();
            this.fileObserver = observer;
            this.fileObserverHealthy.set(true);
            cancelFallbackPollingLocked();
            Log.i(TAG, "FileObserver attached to " + jfShareDir.getAbsolutePath() + " (polling disabled)");
        } catch (Throwable t) {
            fileObserverHealthy.set(false);
            Log.w(TAG, "FileObserver initialization failed, keeping fallback watcher: " + t.getMessage());
        }
    }

    private FileObserver createFileObserver(File dir, int mask) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return new FileObserver(dir, mask) {
                @Override
                public void onEvent(int event, String path) {
                    handleObservedFileEvent(event, path);
                }
            };
        }
        return createLegacyFileObserver(dir.getAbsolutePath(), mask);
    }

    @SuppressWarnings("deprecation")
    private FileObserver createLegacyFileObserver(String path, int mask) {
        return new FileObserver(path, mask) {
            @Override
            public void onEvent(int event, String file) {
                handleObservedFileEvent(event, file);
            }
        };
    }

    private void handleObservedFileEvent(int event, String path) {
        if (path != null && path.startsWith("passwordreset") && path.endsWith(".json")) {
            if ((event & (FileObserver.DELETE | FileObserver.MOVED_FROM)) != 0) {
                ActiveResetInfo current = sActiveResetInfo;
                if (current != null && current.userName != null) {
                    JellyfinAccountManager.removeKnownPassword(appContext, current.userName);
                }
                clearActiveResetInfo();
                notifyResetListeners(null);
            } else {
                scheduler.execute(PasswordResetManager.this::checkAndProcessTokens);
            }
        }
    }

    private synchronized void cancelFallbackPollingLocked() {
        if (fallbackPollFuture != null) {
            fallbackPollFuture.cancel(false);
            fallbackPollFuture = null;
        }
    }

    boolean isFileObserverActiveForTest() {
        return fileObserverHealthy.get();
    }

    boolean hasFallbackPollingScheduledForTest() {
        synchronized (this) {
            return fallbackPollFuture != null && !fallbackPollFuture.isDone() && !fallbackPollFuture.isCancelled();
        }
    }

    /**
     * Stops monitoring.
     */
    public synchronized void stopMonitoring() {
        if (!isMonitoring) return;
        isMonitoring = false;
        fileObserverHealthy.set(false);
        cancelFallbackPollingLocked();
        if (fileObserver != null) {
            try {
                fileObserver.stopWatching();
            } catch (Throwable ignored) {}
            fileObserver = null;
        }
    }

    /**
     * Checks immediately for pending password reset tokens.
     */
    public void checkOnce() {
        scheduler.execute(this::checkAndProcessTokens);
    }

    private File getJellyfinShareDir() {
        return new File(AppPaths.getHomeDir(), ".local/share/jellyfin");
    }

    public File getPasswordDirectory() {
        File passDir = new File(appContext.getFilesDir(), "password_resets");
        if (!passDir.exists()) {
            passDir.mkdirs();
        }
        return passDir;
    }

    /**
     * Legacy compatibility accessor; redirects to app-private storage.
     */
    public static File getPasswordDirectory(Context context) {
        File baseDir = (context != null) ? context.getFilesDir() : new File(AppPaths.getHomeDir(), ".fishbowl");
        File passDir = new File(baseDir, "password_resets");
        if (!passDir.exists()) {
            passDir.mkdirs();
        }
        return passDir;
    }

    private void checkAndProcessTokens() {
        try {
            cleanupExpiredPasswordFiles();

            File jfDir = getJellyfinShareDir();
            if (!jfDir.exists() || !jfDir.isDirectory()) return;

            File[] resetFiles = jfDir.listFiles((d, name) -> name != null && name.startsWith("passwordreset") && name.endsWith(".json"));
            if (resetFiles == null || resetFiles.length == 0) return;

            for (File rf : resetFiles) {
                processResetJsonFile(rf);
            }
        } catch (Throwable t) {
            Log.e(TAG, "Error checking password reset tokens", t);
        }
    }

    private void processResetJsonFile(File rf) {
        try {
            StringBuilder sb = new StringBuilder();
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(new FileInputStream(rf), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    sb.append(line);
                }
            }

            JSONObject json = new JSONObject(sb.toString());
            String pin = json.optString("Pin", "").trim();
            String userName = json.optString("UserName", "").trim();
            String expiration = json.optString("ExpirationDate", "").trim();

            if (pin.isEmpty()) return;

            synchronized (processedPins) {
                if (processedPins.contains(pin)) {
                    return;
                }
                if (processedPins.size() >= 64) {
                    processedPins.clear();
                }
                processedPins.add(pin);
            }

            Log.i(TAG, "Active Jellyfin Password Reset PIN detected for user: " + userName);

            // 1. Write PIN to app-private filesDir/password_resets/jellyfin_password_reset_pin.txt
            String safeUserFilePart = userName.replaceAll("[^A-Za-z0-9._-]", "_");
            if (safeUserFilePart.isEmpty()) safeUserFilePart = "user";
            File passwordDir = getPasswordDirectory();
            File pinTextFile = new File(passwordDir, "jellyfin_password_reset_pin.txt");
            File userPinTextFile = new File(passwordDir, "jellyfin_password_reset_" + safeUserFilePart + ".txt");

            String content = "==================================================\n"
                    + "Fishbowl Jellyfin Password Reset PIN\n"
                    + "==================================================\n"
                    + "Username:   " + userName + "\n"
                    + "Reset PIN:  " + pin + "\n"
                    + "Expires:    " + expiration + "\n"
                    + "Generated:  " + new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date()) + "\n"
                    + "\n"
                    + "NOTE: This file will be automatically deleted in 5 minutes\n"
                    + "to protect account security and prevent storage buildup.\n"
                    + "==================================================\n";

            writeTextFile(pinTextFile, content);
            writeTextFile(userPinTextFile, content);

            // 2. Schedule deletion within 5 minutes
            scheduleFileDeletion(pinTextFile, EXPIRATION_DURATION_MS);
            scheduleFileDeletion(userPinTextFile, EXPIRATION_DURATION_MS);

            // 3. Update active in-app reset state
            long nowMs = System.currentTimeMillis();
            ActiveResetInfo resetInfo = new ActiveResetInfo(pin, userName, expiration, nowMs, nowMs + EXPIRATION_DURATION_MS);
            sActiveResetInfo = resetInfo;
            notifyResetListeners(resetInfo);

            try {
                Intent updateIntent = new Intent(ACTION_PASSWORD_RESET_UPDATED);
                updateIntent.setPackage(appContext.getPackageName());
                appContext.sendBroadcast(updateIntent);
            } catch (Throwable ignored) {}

            // 4. Schedule automatic clearing of active in-app reset after 5 minutes
            scheduler.schedule(() -> {
                if (sActiveResetInfo != null && sActiveResetInfo.pin.equals(pin)) {
                    sActiveResetInfo = null;
                    notifyResetListeners(null);
                    try {
                        Intent updateIntent = new Intent(ACTION_PASSWORD_RESET_UPDATED);
                        updateIntent.setPackage(appContext.getPackageName());
                        appContext.sendBroadcast(updateIntent);
                    } catch (Throwable ignored) {}
                }
            }, EXPIRATION_DURATION_MS, TimeUnit.MILLISECONDS);

            // 5. Post Dedicated System Notification with 'COPY PIN' Action
            postSystemNotification(pin, userName);

        } catch (Throwable t) {
            Log.e(TAG, "Failed to process password reset file: " + rf.getName(), t);
        }
    }

    private void writeTextFile(File file, String content) {
        if (file == null || content == null) return;
        boolean ok = MediaStorageManager.safeAtomicWrite(file, content.getBytes(StandardCharsets.UTF_8));
        if (!ok) {
            Log.e(TAG, "Failed safe atomic write of reset PIN file: " + file.getAbsolutePath());
        }
    }

    private void scheduleFileDeletion(File file, long delayMs) {
        scheduler.schedule(() -> {
            try {
                if (file.exists()) {
                    boolean deleted = file.delete();
                    Log.i(TAG, "Auto-deleted temporary PIN file: " + file.getName() + " (success=" + deleted + ")");
                }
            } catch (Throwable ignored) {}
        }, delayMs, TimeUnit.MILLISECONDS);
    }

    /**
     * Purges temporary password reset files older than 5 minutes to prevent storage accumulation.
     */
    public void cleanupExpiredPasswordFiles() {
        try {
            File passwordDir = getPasswordDirectory();
            if (passwordDir.exists() && passwordDir.isDirectory()) {
                File[] files = passwordDir.listFiles();
                if (files != null) {
                    long now = System.currentTimeMillis();
                    for (File f : files) {
                        if (now - f.lastModified() > EXPIRATION_DURATION_MS) {
                            f.delete();
                        }
                    }
                }
            }

            // Also clean up any legacy plaintext PIN files that may have been written to public external storage
            try {
                File legacyExternalPasswordDir = new File(MediaStorageManager.DEFAULT_MEDIA_ROOT, "password");
                if (legacyExternalPasswordDir.exists() && legacyExternalPasswordDir.isDirectory()) {
                    File[] legacyFiles = legacyExternalPasswordDir.listFiles((dir, name) -> name != null && name.startsWith("jellyfin_password_reset"));
                    if (legacyFiles != null) {
                        for (File lf : legacyFiles) {
                            lf.delete();
                        }
                    }
                }
            } catch (Throwable ignored) {}

            // Also check internal Jellyfin share directory for expired reset json files
            File jfDir = getJellyfinShareDir();
            if (jfDir.exists() && jfDir.isDirectory()) {
                File[] resetFiles = jfDir.listFiles((d, name) -> name != null && name.startsWith("passwordreset") && name.endsWith(".json"));
                if (resetFiles != null) {
                    long now = System.currentTimeMillis();
                    for (File rf : resetFiles) {
                        if (now - rf.lastModified() > EXPIRATION_DURATION_MS + 60_000L) {
                            rf.delete();
                        }
                    }
                }
            }

            if (sActiveResetInfo != null && sActiveResetInfo.isExpired()) {
                sActiveResetInfo = null;
                notifyResetListeners(null);
            }
        } catch (Throwable ignored) {}
    }

    private void postSystemNotification(String pin, String userName) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                if (ContextCompat.checkSelfPermission(appContext, android.Manifest.permission.POST_NOTIFICATIONS)
                        != PackageManager.PERMISSION_GRANTED) {
                    Log.w(TAG, "POST_NOTIFICATIONS permission not granted. PIN written to file only.");
                    return;
                }
            }

            // Intent to Copy PIN directly to clipboard
            Intent copyIntent = new Intent(appContext, CopyPinReceiver.class);
            copyIntent.setAction(CopyPinReceiver.ACTION_COPY_PIN);
            copyIntent.putExtra(CopyPinReceiver.EXTRA_PIN, pin);
            copyIntent.putExtra(CopyPinReceiver.EXTRA_NOTIFICATION_ID, NOTIFICATION_ID);

            int pFlags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                pFlags |= PendingIntent.FLAG_IMMUTABLE;
            }

            PendingIntent copyPendingIntent = PendingIntent.getBroadcast(
                    appContext,
                    101,
                    copyIntent,
                    pFlags
            );

            // Intent to open Fishbowl Activity if user taps notification body
            Intent activityIntent = new Intent(appContext, FishbowlActivity.class);
            activityIntent.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            activityIntent.putExtra("focus_password_pin", pin);

            PendingIntent activityPendingIntent = PendingIntent.getActivity(
                    appContext,
                    102,
                    activityIntent,
                    pFlags
            );

            File passwordDir = getPasswordDirectory();
            String title = "Jellyfin Password Reset PIN: " + pin;
            String shortText = "User: " + userName + " | PIN: " + pin + " (Expires in 5 min)";
            String detailedText = "Username: " + userName + "\n"
                    + "Reset PIN: " + pin + "\n"
                    + "Saved in: " + passwordDir.getAbsolutePath() + "\n"
                    + "Expires in 5 minutes. Tap 'COPY PIN' below.";

            NotificationCompat.Builder builder = new NotificationCompat.Builder(appContext, CHANNEL_ID)
                    .setSmallIcon(R.drawable.ic_fishbowl_logo)
                    .setContentTitle(title)
                    .setContentText(shortText)
                    .setStyle(new NotificationCompat.BigTextStyle().bigText(detailedText))
                    .setPriority(NotificationCompat.PRIORITY_HIGH)
                    .setCategory(NotificationCompat.CATEGORY_ALARM)
                    .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                    .setAutoCancel(true)
                    .setTimeoutAfter(EXPIRATION_DURATION_MS)
                    .setContentIntent(activityPendingIntent)
                    .addAction(android.R.drawable.ic_menu_save, "COPY PIN", copyPendingIntent);

            NotificationManagerCompat.from(appContext).notify(NOTIFICATION_ID, builder.build());
            Log.i(TAG, "Dedicated Password Reset PIN system notification posted successfully!");

        } catch (Throwable t) {
            Log.e(TAG, "Failed posting password reset notification", t);
        }
    }
}
