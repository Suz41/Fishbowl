package com.fishbowl.app.core

import android.content.Context
import com.fishbowl.app.diagnostics.DiagnosticsOptimizer

/** Server-only tuning. Never restart Jellyfin or change client transcoding settings. */
object ServerResources {
    private const val GIB = 1024L * 1024L * 1024L

    @JvmStatic
    fun startupThreshold(context: Context?): Int {
        if (context == null) return 80
        return try {
            val ram = DiagnosticsOptimizer.getRamHealth(context)
            threshold(ram.totalBytes, ram.availBytes, ram.isLowMemory)
        } catch (_: RuntimeException) {
            80
        }
    }

    // Ask CoreCLR to collect sooner on constrained hosts without imposing a hard heap limit.
    @JvmStatic
    fun threshold(total: Long, available: Long, lowMemory: Boolean): Int = when {
        lowMemory -> 65
        total <= 0L -> 80
        total <= 3 * GIB || available < total / 10 -> 65
        total <= 4 * GIB || available < total / 5 -> 70
        else -> 80
    }

    @JvmStatic
    fun pollDelayMs(active: Boolean, severeHeat: Boolean): Long = when {
        active -> 5_000L
        severeHeat -> 30_000L
        else -> 15_000L
    }

    @JvmStatic
    fun buildDotnetEnv(highMemoryPercent: Int): Map<String, String> = mapOf(
        "DOTNET_SYSTEM_NET_HTTP_USESOCKETSHTTPHANDLER" to "1",
        "DOTNET_gcServer" to "0",
        "DOTNET_gcConcurrent" to "1",
        // CoreCLR reads numeric GC environment variables in hexadecimal.
        "DOTNET_GCHighMemPercent" to highMemoryPercent.toString(16),
        "DOTNET_ThreadPool_ForceMinWorkerThreads" to "4",
        "DOTNET_ThreadPool_ForceMaxWorkerThreads" to 48.toString(16),
        "DOTNET_DefaultStackSize" to "200000",
        "COMPlus_DefaultStackSize" to "200000",
        "DOTNET_EnableWriteXorExecute" to "0",
        "DOTNET_TieredCompilation" to "1",
        "DOTNET_TieredCompilation_QuickJit" to "1",
        "DOTNET_TieredCompilation_QuickJitForLoops" to "1",
        "DOTNET_TieredPGO" to "0"
    )
}
