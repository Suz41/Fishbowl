package com.fishbowl.app.diagnostics

/**
 * Lightweight point-in-time snapshot of device storage, RAM headroom, thermal state,
 * and active resource profile.
 */
data class SystemResourceSnapshot @JvmOverloads constructor(
    val internalStorageFreeBytes: Long,
    val internalStorageTotalBytes: Long,
    val activeServicesCount: Int,
    val thermalStatus: Int = -1,
    val timestampMs: Long = System.currentTimeMillis(),
    val totalRamBytes: Long = 0L,
    val availRamBytes: Long = 0L,
    val activeProfileName: String = "Balanced"
) {
    val isStorageLow: Boolean
        get() = internalStorageFreeBytes < (200L * 1024L * 1024L)

    val storageFreeMb: Long
        get() = internalStorageFreeBytes / (1024L * 1024L)

    val storageTotalMb: Long
        get() = internalStorageTotalBytes / (1024L * 1024L)

    val totalRamMb: Long
        get() = totalRamBytes / (1024L * 1024L)

    val availRamMb: Long
        get() = availRamBytes / (1024L * 1024L)

    val ramUsedPercent: Int
        get() = if (totalRamBytes > 0L) {
            (((totalRamBytes - availRamBytes).coerceAtLeast(0L) * 100L) / totalRamBytes).toInt()
        } else 0
}
