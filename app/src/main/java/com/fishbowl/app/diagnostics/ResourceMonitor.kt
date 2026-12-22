package com.fishbowl.app.diagnostics

import android.content.Context
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.os.StatFs
import com.fishbowl.app.JellyfinController
import com.fishbowl.app.core.ResourceProfile

/**
 * Lightweight on-demand diagnostics monitor for storage thresholds, RAM headroom,
 * thermal state, and effective resource profile resolution.
 * Uses zero background polling loops or WakeLocks.
 */
class ResourceMonitor(private val context: Context) {

    /**
     * Captures a point-in-time diagnostics snapshot of storage, RAM, thermal state, and active profile.
     */
    fun captureSnapshot(): SystemResourceSnapshot {
        var internalStorageFree = 0L
        var internalStorageTotal = 0L
        try {
            val dataDir = context.filesDir ?: Environment.getDataDirectory()
            val stat = StatFs(dataDir.path)
            internalStorageFree = stat.availableBytes
            internalStorageTotal = stat.totalBytes
        } catch (_: Exception) {}

        val ram = DiagnosticsOptimizer.getRamHealth(context)
        val thermal = getThermalStatus()
        val selected = ResourceProfile.getSelectedProfile(context)
        val effective = ResourceProfile.resolveEffectiveProfile(
            selected = selected,
            thermalStatus = thermal,
            thermalCapEnabled = ResourceProfile.isThermalCapEnabled(context)
        )

        val activeServices = try {
            if (JellyfinController.getInstance()?.isRunning == true) 1 else 0
        } catch (_: Exception) {
            0
        }

        return SystemResourceSnapshot(
            internalStorageFreeBytes = internalStorageFree,
            internalStorageTotalBytes = internalStorageTotal,
            activeServicesCount = activeServices,
            thermalStatus = thermal,
            timestampMs = System.currentTimeMillis(),
            totalRamBytes = ram.totalBytes,
            availRamBytes = ram.availBytes,
            activeProfileName = effective.displayName
        )
    }

    fun getRecommendedProfile(): ResourceProfile {
        val ram = DiagnosticsOptimizer.getRamHealth(context)
        return ResourceProfile.recommendForDevice(ram.totalBytes)
    }

    fun getEffectiveProfile(): ResourceProfile {
        return ResourceProfile.resolveEffectiveProfile(
            selected = ResourceProfile.getSelectedProfile(context),
            thermalStatus = getThermalStatus(),
            thermalCapEnabled = ResourceProfile.isThermalCapEnabled(context)
        )
    }

    fun isThermalThrottling(): Boolean {
        val status = getThermalStatus()
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            status >= PowerManager.THERMAL_STATUS_SEVERE
    }

    /**
     * Human-readable thermal state label suitable for compact diagnostics rows.
     */
    fun getThermalLabel(status: Int = getThermalStatus()): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || status < 0) return "Unknown"
        return when (status) {
            PowerManager.THERMAL_STATUS_NONE -> "Normal"
            PowerManager.THERMAL_STATUS_LIGHT -> "Light"
            PowerManager.THERMAL_STATUS_MODERATE -> "Moderate"
            PowerManager.THERMAL_STATUS_SEVERE -> "Severe"
            PowerManager.THERMAL_STATUS_CRITICAL -> "Critical"
            PowerManager.THERMAL_STATUS_EMERGENCY -> "Emergency"
            PowerManager.THERMAL_STATUS_SHUTDOWN -> "Shutdown"
            else -> "Status $status"
        }
    }

    /**
     * Checks if available storage is below critical threshold (< 200MB).
     */
    @JvmOverloads
    fun isStorageCriticallyLow(thresholdBytes: Long = 200L * 1024L * 1024L): Boolean {
        return try {
            val dataDir = context.filesDir ?: Environment.getDataDirectory()
            val stat = StatFs(dataDir.path)
            stat.availableBytes < thresholdBytes
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Returns thermal status integer if supported (Android 10+ / API 29+), or -1 if unsupported.
     */
    fun getThermalStatus(): Int {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            return powerManager?.currentThermalStatus ?: -1
        }
        return -1
    }
}
