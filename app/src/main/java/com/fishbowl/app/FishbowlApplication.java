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
        com.fishbowl.app.diagnostics.DiagnosticHistory.recordProcessStart(context);
        Log.i(TAG, "Fishbowl standalone application ready");
    }
}
