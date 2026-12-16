package com.fishbowl.app.core

import android.content.Context
import java.io.File

/**
 * Authoritative internal filesystem layout provider for Fishbowl.
 *
 * Replaces TermuxConstants while preserving the exact files/, usr/, and home/
 * directory hierarchy inside app-private storage so existing Jellyfin
 * databases, configs, and runtime binaries remain seamlessly intact across upgrades.
 */
object AppPaths {
    const val PACKAGE_NAME: String = "com.fishbowl.app"
    const val APP_NAME: String = "Fishbowl"

    @Volatile
    private var overrideFilesDir: File? = null

    /**
     * Binds [filesDir] from the active Android [Context] (supporting secondary user
     * profiles and Robolectric test sandboxes). Safe to invoke repeatedly.
     */
    @JvmStatic
    fun init(context: Context?) {
        if (context == null) return
        val dir = context.filesDir
        if (dir != null) {
            overrideFilesDir = dir
        }
    }

    /** Overrides [filesDir] explicitly for deterministic unit tests. */
    @JvmStatic
    fun setFilesDirForTesting(dir: File?) {
        overrideFilesDir = dir
    }

    /** Clears the context-bound directory override (intended for unit tests). */
    @JvmStatic
    fun resetForTesting() {
        overrideFilesDir = null
    }

    @JvmStatic
    val filesDir: File
        get() = overrideFilesDir ?: File("/data/data/$PACKAGE_NAME/files")

    @JvmStatic
    val prefixDir: File
        get() = File(filesDir, "usr")

    @JvmStatic
    val homeDir: File
        get() = File(filesDir, "home")

    @JvmStatic
    val binDir: File
        get() = File(prefixDir, "bin")

    @JvmStatic
    val libDir: File
        get() = File(prefixDir, "lib")

    @JvmStatic
    val etcDir: File
        get() = File(prefixDir, "etc")

    @JvmStatic
    val jellyfinLibDir: File
        get() = File(prefixDir, "lib/jellyfin")

    @JvmStatic
    val dotnetBinary: File
        get() = File(prefixDir, "lib/dotnet/dotnet")

    @JvmStatic
    val ffmpegBinary: File
        get() = File(prefixDir, "opt/jellyfin/bin/ffmpeg")

    @JvmStatic
    val jellyfinConfigDir: File
        get() = File(homeDir, ".config/jellyfin")

    @JvmStatic
    val jellyfinDataDir: File
        get() = File(homeDir, ".local/share/jellyfin")

    @JvmStatic
    val jellyfinDbFile: File
        get() = File(jellyfinDataDir, "data/jellyfin.db")

    @JvmStatic
    val jellyfinTranscodesDir: File
        get() = File(homeDir, ".cache/jellyfin/transcodes")
}
