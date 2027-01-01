package com.fishbowl.app;

import android.app.Application;
import android.content.Context;
import android.util.Log;

import com.fishbowl.app.core.AppPaths;

/**
 * Native Android Application class for Fishbowl Media Server.
 *
 * Keeps cold process startup non-blocking while initializing canonical app paths
 * and delegating runtime/storage setup off the main thread.
 */
public class FishbowlApplication extends Application {

    private static final String TAG = "FishbowlApplication";
    private static FishbowlApplication sInstance;

    public static FishbowlApplication getInstance() {
        return sInstance;
    }

    @Override
    public void onCreate() {
        sInstance = this;
        super.onCreate();
        Context context = getApplicationContext();
        AppPaths.init(context);
        // Only spawn native-link sync when the APK/nativeLibraryDir changed so idle
        // QS tile or widget cold starts stay lightweight (Jellyfin start also syncs links).
        String nativeDir = context.getApplicationInfo() != null ? context.getApplicationInfo().nativeLibraryDir : "";
        String linkSig = BuildConfig.VERSION_CODE + ":" + (nativeDir != null ? nativeDir : "");
        android.content.SharedPreferences startupPrefs =
                context.getSharedPreferences("fishbowl_startup_cache", Context.MODE_PRIVATE);
        if (!linkSig.equals(startupPrefs.getString("last_synced_native_sig", ""))) {
            Thread linkThread = new Thread(() -> {
                try {
                    com.fishbowl.app.core.NativeExecutables.syncNativeExecutableLinks(
                            context, AppPaths.getPrefixDir());
                    startupPrefs.edit().putString("last_synced_native_sig", linkSig).apply();
                } catch (Throwable t) {
                    Log.w(TAG, "Deferred native link sync failed: " + t.getMessage());
                }
            }, "fishbowl-native-links");
            linkThread.setDaemon(true);
            linkThread.start();
        }
        com.fishbowl.app.diagnostics.DiagnosticHistory.recordProcessStart(context);
        Log.i(TAG, "Fishbowl standalone application ready");
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (level >= TRIM_MEMORY_RUNNING_MODERATE) {
            com.fishbowl.app.ui.HomeImageCache.clearMemory();
        }
        if (level >= TRIM_MEMORY_UI_HIDDEN) {
            com.fishbowl.app.diagnostics.DiagnosticHistory.trimMemoryCaches();
        }
    }
}
