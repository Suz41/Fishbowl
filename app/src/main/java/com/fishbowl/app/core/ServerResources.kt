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

    @JvmStatic
    fun startupDotnetEnv(context: Context?, highMemoryPercent: Int): Map<String, String> {
        if (context == null) return buildDotnetEnv(highMemoryPercent)
        return try {
            val ram = DiagnosticsOptimizer.getRamHealth(context)
            buildDotnetEnv(highMemoryPercent, ram.totalBytes, ram.availBytes, ram.isLowMemory)
        } catch (_: RuntimeException) {
            buildDotnetEnv(highMemoryPercent)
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

    /** CoreCLR GCConserveMemory (hex 0..9). Releases freed segments back to OS on <=4 GiB hosts. */
    @JvmStatic
    fun conserveMemoryLevel(total: Long, available: Long, lowMemory: Boolean): Int = when {
        lowMemory -> 5
        total <= 0L -> 0
        total <= 4 * GIB || available < total / 5 -> 5
        else -> 0
    }

    /** Caps ThreadPool bursts (stack reservation) on memory-constrained single-client hosts. */
    @JvmStatic
    fun maxWorkerThreads(total: Long, available: Long, lowMemory: Boolean): Int = when {
        lowMemory -> 16
        total <= 0L -> 48
        total <= 3 * GIB || available < total / 10 -> 16
        total <= 4 * GIB || available < total / 5 -> 24
        else -> 48
    }

    @JvmStatic
    fun pollDelayMs(active: Boolean, severeHeat: Boolean): Long =
        pollDelayMs(active, severeHeat, true, 0L)

    /** Adaptive idle polling: stays 5s during active playback, halves wakeups when idle with screen off. */
    @JvmStatic
    fun pollDelayMs(active: Boolean, severeHeat: Boolean, screenInteractive: Boolean, idleMs: Long): Long = when {
        active -> 5_000L
        severeHeat -> 30_000L
        !screenInteractive && idleMs >= 60_000L -> 30_000L
        else -> 15_000L
    }

    @JvmStatic
    fun buildDotnetEnv(highMemoryPercent: Int): Map<String, String> =
        buildDotnetEnv(highMemoryPercent, 0L, 0L, false)

    @JvmStatic
    fun buildDotnetEnv(
        highMemoryPercent: Int,
        totalRamBytes: Long,
        availableRamBytes: Long,
        lowMemory: Boolean
    ): Map<String, String> {
        val conserve = conserveMemoryLevel(totalRamBytes, availableRamBytes, lowMemory)
        val maxWorkers = maxWorkerThreads(totalRamBytes, availableRamBytes, lowMemory)
        val env = linkedMapOf(
            "DOTNET_SYSTEM_NET_HTTP_USESOCKETSHTTPHANDLER" to "1",
            "DOTNET_gcServer" to "0",
            "DOTNET_gcConcurrent" to "1",
            // CoreCLR reads numeric GC and ThreadPool environment variables in hexadecimal.
            "DOTNET_GCHighMemPercent" to highMemoryPercent.toString(16),
            "DOTNET_ThreadPool_ForceMinWorkerThreads" to "4",
            "DOTNET_ThreadPool_ForceMaxWorkerThreads" to maxWorkers.toString(16),
            "DOTNET_DefaultStackSize" to "200000",
            "COMPlus_DefaultStackSize" to "200000",
            "DOTNET_EnableWriteXorExecute" to "0",
            "DOTNET_TieredCompilation" to "1",
            "DOTNET_TieredCompilation_QuickJit" to "1",
            "DOTNET_TieredCompilation_QuickJitForLoops" to "1",
            "DOTNET_TieredPGO" to "0"
        )
        if (conserve > 0) {
            env["DOTNET_GCConserveMemory"] = conserve.toString(16)
        }
        return env
    }
}
