package com.fishbowl.app.devices

import android.os.Build
import oshi.hardware.CentralProcessor
import oshi.hardware.GlobalMemory
import oshi.hardware.GraphicsCard
import oshi.hardware.HWDiskStore
import oshi.hardware.NetworkIF
import oshi.hardware.UsbDevice
import oshi.hardware.common.platform.linux.nativefree.LinuxHardwareAbstractionLayerNF
import oshi.software.common.os.linux.nativefree.LinuxOperatingSystemNF
import oshi.software.os.OSFileStore
import java.io.IOException
import java.nio.file.AccessDeniedException
import java.util.Locale

/**
 * OSHI Linux native-free hardware detection provider for the local Android Fishbowl host.
 *
 * Important platform notes:
 * - Uses `com.github.oshi:oshi-common:7.9.0` directly via [LinuxOperatingSystemNF] and
 *   [LinuxHardwareAbstractionLayerNF] because `oshi.nativefree.SystemInfo` classifies Dalvik/ART
 *   as `PlatformEnum.ANDROID` and throws `UnsupportedOperationException`.
 * - Contains zero JNA / FFM / native binaries and requires zero root or shell commands.
 * - Requires Android 8.0 (API 26+) because OSHI's Linux file readers reference `java.nio.file.*`.
 *   On API 21-25, safely reports [HardwareFieldStatus.UNSUPPORTED].
 * - Must never be executed for remote clients (Tizen, webOS, browsers, PCs, etc.).
 */
object OshiHardwareInspector {

    const val PROVIDER_LABEL = "OSHI 7.9.0 (Linux /proc & /sys)"
    private const val MIN_OSHI_NIO_API = 26
    private const val CACHE_TTL_MS = 30_000L

    @Volatile
    private var cachedSnapshot: OshiHardwareSnapshot? = null

    /**
     * Injectable collector boundary so unit tests can simulate missing `/proc`/`/sys` data,
     * restricted SELinux permissions, and partial provider failures deterministically.
     */
    interface CollectorBackend {
        fun readCpu(): CpuRaw
        fun readMemory(): MemoryRaw
        fun readOs(): OsRaw
        fun readDisks(): List<DiskRaw>
        fun readFileStores(): List<FileStoreRaw>
        fun readNetworkIfs(): List<NetIfRaw>
        fun readUsbDevices(): List<UsbRaw>
        fun readGraphicsCards(): List<GraphicsRaw>
    }

    data class CpuRaw(
        val vendor: String?,
        val name: String?,
        val microarchitectureOrArch: String?,
        val identifier: String?,
        val physicalCores: Int,
        val logicalCores: Int,
        val maxFreqHz: Long,
        val currentFreqsHz: LongArray
    )

    data class MemoryRaw(val totalBytes: Long, val availableBytes: Long)

    data class OsRaw(
        val family: String?,
        val manufacturer: String?,
        val version: String?,
        val kernelVersion: String?,
        val architecture: String?,
        val uptimeSeconds: Long
    )

    data class DiskRaw(val name: String?, val model: String?, val sizeBytes: Long)

    data class FileStoreRaw(
        val name: String?,
        val mount: String?,
        val type: String?,
        val totalBytes: Long,
        val usableBytes: Long
    )

    data class NetIfRaw(
        val name: String?,
        val macAddress: String?,
        val speedBps: Long,
        val ipv4Addrs: List<String>
    )

    data class UsbRaw(val name: String?, val vendor: String?, val vendorId: String?, val productId: String?)

    data class GraphicsRaw(val name: String?, val vendor: String?, val versionInfo: String?)

    @JvmStatic
    @JvmOverloads
    fun inspectLocal(
        forceRefresh: Boolean = false,
        nowMs: Long = System.currentTimeMillis(),
        sdkInt: Int = Build.VERSION.SDK_INT
    ): OshiHardwareSnapshot {
        if (!forceRefresh) {
            cachedSnapshot?.let { existing ->
                if (nowMs - existing.detectedAtMs in 0..CACHE_TTL_MS) {
                    return existing
                }
            }
        }
        synchronized(this) {
            if (!forceRefresh) {
                cachedSnapshot?.let { existing ->
                    if (nowMs - existing.detectedAtMs in 0..CACHE_TTL_MS) {
                        return existing
                    }
                }
            }
            val result = if (sdkInt < MIN_OSHI_NIO_API) {
                unsupportedSnapshot(
                    nowMs = nowMs,
                    reason = "OSHI Linux NIO collectors require Android 8.0+ (API 26); running API $sdkInt."
                )
            } else {
                collectWithBackend(RealOshiBackend(), nowMs, ::isSystemPathDenied)
            }
            if (result.available || cachedSnapshot == null) {
                cachedSnapshot = result
            }
            return result
        }
    }

    @JvmStatic
    @JvmOverloads
    fun collectWithBackend(
        backend: CollectorBackend,
        nowMs: Long = System.currentTimeMillis(),
        pathDeniedChecker: (String) -> Boolean = { false }
    ): OshiHardwareSnapshot {
        val errors = ArrayList<String>()

        fun <T> safeCollect(section: String, block: () -> T): Pair<T?, HardwareFieldStatus> {
            return try {
                block() to HardwareFieldStatus.DETECTED
            } catch (t: Throwable) {
                val st = classifyError(t)
                val msg = t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
                errors.add("$section: ${st.label} ($msg)")
                null to st
            }
        }

        // Processor
        val (cpu, cpuStatus) = safeCollect("Processor") { backend.readCpu() }
        val cpuVendor = fieldOrMissing("cpu_vendor", "CPU Manufacturer", cpu?.vendor, cpuStatus)
        val cpuModel = fieldOrMissing("cpu_model", "Processor Model", cpu?.name, cpuStatus)
        val cpuArch = fieldOrMissing("cpu_arch", "CPU Architecture", cpu?.microarchitectureOrArch, cpuStatus)
        val cpuId = fieldOrMissing("cpu_id", "CPU Identifier", cpu?.identifier, cpuStatus)
        val cpuCores = when {
            cpu == null -> missingEntry("cpu_cores", "CPU Cores", cpuStatus)
            cpu.physicalCores > 0 || cpu.logicalCores > 0 -> {
                val p = if (cpu.physicalCores > 0) "${cpu.physicalCores} physical" else "physical N/A"
                val l = if (cpu.logicalCores > 0) "${cpu.logicalCores} logical" else "logical N/A"
                detected("cpu_cores", "CPU Cores", "$p / $l")
            }
            else -> missingEntry("cpu_cores", "CPU Cores", HardwareFieldStatus.NOT_EXPOSED)
        }
        val cpuFreq = when {
            cpu == null -> missingEntry("cpu_freq", "CPU Frequency", cpuStatus)
            else -> {
                val maxG = cpu.maxFreqHz.takeIf { it > 0L }?.let { formatFreqHz(it) }
                val curList = cpu.currentFreqsHz.filter { it > 0L }
                val curMax = curList.maxOrNull()?.let { formatFreqHz(it) }
                val text = listOfNotNull(
                    curMax?.let { "Current up to $it" },
                    maxG?.let { "Max $it" }
                ).joinToString(" · ")
                if (text.isNotEmpty()) detected("cpu_freq", "CPU Frequency", text)
                else missingEntry("cpu_freq", "CPU Frequency", HardwareFieldStatus.NOT_EXPOSED)
            }
        }

        // Memory
        val (mem, memStatus) = safeCollect("Memory") { backend.readMemory() }
        val memTotal = when {
            mem == null -> missingEntry("mem_total", "Total Physical Memory", memStatus)
            mem.totalBytes > 0L -> detected("mem_total", "Total Physical Memory", formatBytes(mem.totalBytes))
            else -> missingEntry("mem_total", "Total Physical Memory", HardwareFieldStatus.NOT_EXPOSED)
        }
        val memAvail = when {
            mem == null -> missingEntry("mem_avail", "Available Memory", memStatus)
            mem.availableBytes >= 0L && mem.totalBytes > 0L -> detected("mem_avail", "Available Memory", formatBytes(mem.availableBytes))
            else -> missingEntry("mem_avail", "Available Memory", HardwareFieldStatus.NOT_EXPOSED)
        }
        val memUsage = when {
            mem == null -> missingEntry("mem_usage", "Memory Usage", memStatus)
            mem.totalBytes > 0L && mem.availableBytes >= 0L && mem.availableBytes <= mem.totalBytes -> {
                val used = mem.totalBytes - mem.availableBytes
                val pct = (used * 100.0) / mem.totalBytes
                detected("mem_usage", "Memory Usage", String.format(Locale.US, "%s (%.1f%%)", formatBytes(used), pct))
            }
            else -> missingEntry("mem_usage", "Memory Usage", HardwareFieldStatus.NOT_EXPOSED)
        }

        // Operating System
        val (os, osStatus) = safeCollect("Operating System") { backend.readOs() }
        val kernelEntry = fieldOrMissing("os_kernel", "Linux Kernel Version", os?.kernelVersion, osStatus)
        val cleanFamily = cleanUnknown(os?.family)
        val cleanVersion = cleanUnknown(os?.version)
        val osNameVerStr = listOfNotNull(cleanFamily, cleanVersion).joinToString(" ").ifBlank { null }
        val osNameEntry = fieldOrMissing("os_name", "OS Name & Version", osNameVerStr, osStatus)
        val osArchEntry = fieldOrMissing("os_arch", "OS Architecture", os?.architecture, osStatus)
        val uptimeEntry = when {
            os == null -> missingEntry("os_uptime", "System Uptime", osStatus)
            os.uptimeSeconds > 0L -> detected("os_uptime", "System Uptime", formatUptime(os.uptimeSeconds))
            else -> missingEntry("os_uptime", "System Uptime", HardwareFieldStatus.NOT_EXPOSED)
        }

        // Storage
        val (disks, diskStatus) = safeCollect("Disks") { backend.readDisks() }
        val disksEntry = when {
            disks == null -> missingEntry("storage_disks", "Physical Disks", diskStatus)
            disks.isNotEmpty() -> {
                val summary = disks.take(6).joinToString("; ") { d ->
                    val name = d.name?.takeIf { it.isNotBlank() } ?: "disk"
                    val model = d.model?.takeIf { it.isNotBlank() && !it.equals("unknown", true) }
                    val sz = d.sizeBytes.takeIf { it > 0L }?.let { formatBytes(it) }
                    listOfNotNull(name, model, sz).joinToString(" ")
                }
                detected("storage_disks", "Physical Disks", summary)
            }
            else -> {
                val st = if (pathDeniedChecker("/sys/block")) {
                    errors.add("Disks: Permission denied (/sys/block)")
                    HardwareFieldStatus.PERMISSION_DENIED
                } else HardwareFieldStatus.NOT_EXPOSED
                missingEntry("storage_disks", "Physical Disks", st)
            }
        }

        val (stores, fsStatus) = safeCollect("Filesystems") { backend.readFileStores() }
        val validStores = stores?.filter { it.totalBytes > 0L }.orEmpty()
        val fsEntry = when {
            stores == null -> missingEntry("storage_fs", "Filesystems", fsStatus)
            validStores.isNotEmpty() -> {
                val summary = validStores.take(6).joinToString("; ") { fs ->
                    val m = fs.mount?.takeIf { it.isNotBlank() } ?: fs.name ?: "fs"
                    val t = fs.type?.takeIf { it.isNotBlank() } ?: "unknown"
                    "$m ($t)"
                }
                detected("storage_fs", "Filesystems", summary)
            }
            else -> missingEntry("storage_fs", "Filesystems", HardwareFieldStatus.NOT_EXPOSED)
        }
        val storageTotalsEntry = when {
            stores == null -> missingEntry("storage_totals", "Total / Available Storage", fsStatus)
            validStores.isNotEmpty() -> {
                val primary = validStores.firstOrNull { it.mount == "/data" }
                    ?: validStores.firstOrNull { it.mount == "/storage/emulated" }
                    ?: validStores.maxByOrNull { it.totalBytes }!!
                val label = primary.mount?.takeIf { it.isNotBlank() } ?: "Primary"
                detected(
                    "storage_totals",
                    "Total / Available Storage",
                    "$label: ${formatBytes(primary.totalBytes)} total, ${formatBytes(primary.usableBytes)} available"
                )
            }
            else -> missingEntry("storage_totals", "Total / Available Storage", HardwareFieldStatus.NOT_EXPOSED)
        }

        // Network
        val (nets, netStatus) = safeCollect("Network") { backend.readNetworkIfs() }
        val activeNets = nets?.filter { !it.name.isNullOrBlank() && it.name != "lo" }.orEmpty()
        val netDenied = nets != null && activeNets.isEmpty() && pathDeniedChecker("/sys/class/net")
        if (netDenied) errors.add("Network: Permission denied (/sys/class/net)")
        val netEmptyStatus = if (netDenied) HardwareFieldStatus.PERMISSION_DENIED else HardwareFieldStatus.NOT_EXPOSED
        val netIfEntry = when {
            nets == null -> missingEntry("net_ifaces", "Network Interfaces", netStatus)
            activeNets.isNotEmpty() -> {
                val names = activeNets.take(8).joinToString(", ") { it.name!! }
                detected("net_ifaces", "Network Interfaces", names)
            }
            else -> missingEntry("net_ifaces", "Network Interfaces", netEmptyStatus)
        }
        val macList = activeNets.mapNotNull { n ->
            val mac = n.macAddress?.trim()?.takeIf { it.isNotEmpty() && !it.equals("unknown", true) && it != "00:00:00:00:00:00" && it != "02:00:00:00:00:00" }
            mac?.let { "${n.name}: $it" }
        }
        val macEntry = when {
            nets == null -> missingEntry("net_mac", "MAC Addresses", netStatus)
            macList.isNotEmpty() -> detected("net_mac", "MAC Addresses", macList.take(4).joinToString(", "))
            else -> missingEntry("net_mac", "MAC Addresses", netEmptyStatus)
        }
        val speedList = activeNets.mapNotNull { n ->
            n.speedBps.takeIf { it > 0L }?.let { "${n.name}: ${formatLinkSpeed(it)}" }
        }
        val speedEntry = when {
            nets == null -> missingEntry("net_speed", "Link Speeds", netStatus)
            speedList.isNotEmpty() -> detected("net_speed", "Link Speeds", speedList.take(4).joinToString(", "))
            else -> missingEntry("net_speed", "Link Speeds", netEmptyStatus)
        }

        // USB & Graphics
        val (usbs, usbStatus) = safeCollect("USB") { backend.readUsbDevices() }
        val usbEntry = when {
            usbs == null -> missingEntry("hw_usb", "USB Devices", usbStatus)
            usbs.isNotEmpty() -> {
                val summary = usbs.take(6).joinToString("; ") { u ->
                    listOfNotNull(
                        u.name?.takeIf { it.isNotBlank() },
                        u.vendor?.takeIf { it.isNotBlank() }?.let { "($it)" }
                    ).joinToString(" ").ifBlank { "${u.vendorId ?: "?"}:${u.productId ?: "?"}" }
                }
                detected("hw_usb", "USB Devices", summary)
            }
            else -> {
                val st = if (pathDeniedChecker("/sys/bus/usb/devices")) {
                    errors.add("USB: Permission denied (/sys/bus/usb/devices)")
                    HardwareFieldStatus.PERMISSION_DENIED
                } else HardwareFieldStatus.NOT_EXPOSED
                missingEntry("hw_usb", "USB Devices", st)
            }
        }

        val (gpus, gpuStatus) = safeCollect("Graphics") { backend.readGraphicsCards() }
        val gpuEntry = when {
            gpus == null -> missingEntry("hw_gpu", "Graphics / Display Devices", gpuStatus)
            gpus.isNotEmpty() -> {
                val summary = gpus.take(4).joinToString("; ") { g ->
                    listOfNotNull(
                        g.name?.takeIf { it.isNotBlank() },
                        g.vendor?.takeIf { it.isNotBlank() }?.let { "($it)" }
                    ).joinToString(" ")
                }
                detected("hw_gpu", "Graphics / Display Devices", summary)
            }
            else -> {
                val st = if (pathDeniedChecker("/sys/class/drm")) {
                    errors.add("Graphics: Permission denied (/sys/class/drm)")
                    HardwareFieldStatus.PERMISSION_DENIED
                } else HardwareFieldStatus.NOT_EXPOSED
                missingEntry("hw_gpu", "Graphics / Display Devices", st)
            }
        }

        val snapshot = OshiHardwareSnapshot(
            detectedAtMs = nowMs,
            available = false,
            status = HardwareFieldStatus.DETECTED,
            errors = errors,
            cpuManufacturer = cpuVendor,
            cpuModel = cpuModel,
            cpuArchitecture = cpuArch,
            cpuCoreCounts = cpuCores,
            cpuFrequency = cpuFreq,
            cpuIdentifier = cpuId,
            memoryTotal = memTotal,
            memoryAvailable = memAvail,
            memoryUsage = memUsage,
            kernelVersion = kernelEntry,
            osNameAndVersion = osNameEntry,
            osArchitecture = osArchEntry,
            systemUptime = uptimeEntry,
            physicalDisks = disksEntry,
            filesystems = fsEntry,
            totalAndAvailableStorage = storageTotalsEntry,
            networkInterfaces = netIfEntry,
            macAddresses = macEntry,
            linkSpeeds = speedEntry,
            usbDevices = usbEntry,
            graphicsAndDisplay = gpuEntry
        )
        val anyDetected = snapshot.allEntries().any { it.status == HardwareFieldStatus.DETECTED }
        val overallStatus = when {
            anyDetected -> HardwareFieldStatus.DETECTED
            errors.any { it.contains(HardwareFieldStatus.PERMISSION_DENIED.label) } -> HardwareFieldStatus.PERMISSION_DENIED
            errors.isNotEmpty() -> HardwareFieldStatus.DETECTION_FAILED
            else -> HardwareFieldStatus.NOT_EXPOSED
        }
        return snapshot.copy(available = anyDetected, status = overallStatus)
    }

    @JvmStatic
    fun unsupportedSnapshot(
        nowMs: Long = System.currentTimeMillis(),
        reason: String
    ): OshiHardwareSnapshot {
        fun u(k: String, l: String) = HardwareFieldEntry(k, l, reason, HardwareFieldStatus.UNSUPPORTED, PROVIDER_LABEL)
        return OshiHardwareSnapshot(
            detectedAtMs = nowMs,
            available = false,
            status = HardwareFieldStatus.UNSUPPORTED,
            errors = listOf(reason),
            cpuManufacturer = u("cpu_vendor", "CPU Manufacturer"),
            cpuModel = u("cpu_model", "Processor Model"),
            cpuArchitecture = u("cpu_arch", "CPU Architecture"),
            cpuCoreCounts = u("cpu_cores", "CPU Cores"),
            cpuFrequency = u("cpu_freq", "CPU Frequency"),
            cpuIdentifier = u("cpu_id", "CPU Identifier"),
            memoryTotal = u("mem_total", "Total Physical Memory"),
            memoryAvailable = u("mem_avail", "Available Memory"),
            memoryUsage = u("mem_usage", "Memory Usage"),
            kernelVersion = u("os_kernel", "Linux Kernel Version"),
            osNameAndVersion = u("os_name", "OS Name & Version"),
            osArchitecture = u("os_arch", "OS Architecture"),
            systemUptime = u("os_uptime", "System Uptime"),
            physicalDisks = u("storage_disks", "Physical Disks"),
            filesystems = u("storage_fs", "Filesystems"),
            totalAndAvailableStorage = u("storage_totals", "Total / Available Storage"),
            networkInterfaces = u("net_ifaces", "Network Interfaces"),
            macAddresses = u("net_mac", "MAC Addresses"),
            linkSpeeds = u("net_speed", "Link Speeds"),
            usbDevices = u("hw_usb", "USB Devices"),
            graphicsAndDisplay = u("hw_gpu", "Graphics / Display Devices")
        )
    }

    @JvmStatic
    fun clearCache() {
        synchronized(this) {
            cachedSnapshot = null
        }
    }

    @JvmStatic
    fun release() {
        clearCache()
    }

    private fun detected(key: String, label: String, value: String) =
        HardwareFieldEntry(key, label, value, HardwareFieldStatus.DETECTED, PROVIDER_LABEL)

    private fun missingEntry(key: String, label: String, status: HardwareFieldStatus) =
        HardwareFieldEntry(key, label, status.label, status, PROVIDER_LABEL)

    private fun cleanUnknown(raw: String?): String? {
        return raw?.trim()?.takeIf { it.isNotEmpty() && !it.equals("unknown", ignoreCase = true) }
    }

    private fun isSystemPathDenied(path: String): Boolean {
        return try {
            val f = java.io.File(path)
            f.exists() && (!f.canRead() || (f.isDirectory && f.list() == null))
        } catch (_: Throwable) {
            true
        }
    }

    private fun fieldOrMissing(
        key: String,
        label: String,
        value: String?,
        sectionStatus: HardwareFieldStatus
    ): HardwareFieldEntry {
        val clean = cleanUnknown(value)
        return if (clean != null) {
            detected(key, label, clean)
        } else {
            val st = if (sectionStatus == HardwareFieldStatus.DETECTED) HardwareFieldStatus.NOT_EXPOSED else sectionStatus
            missingEntry(key, label, st)
        }
    }

    private fun classifyError(t: Throwable): HardwareFieldStatus {
        val msg = t.message.orEmpty().lowercase(Locale.ROOT)
        return when {
            t is SecurityException -> HardwareFieldStatus.PERMISSION_DENIED
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && t is AccessDeniedException -> HardwareFieldStatus.PERMISSION_DENIED
            msg.contains("permission denied") || msg.contains("eacces") || msg.contains("not permitted") -> HardwareFieldStatus.PERMISSION_DENIED
            t is UnsupportedOperationException || t is NoClassDefFoundError -> HardwareFieldStatus.UNSUPPORTED
            t is IOException && (msg.contains("no such file") || msg.contains("enoent")) -> HardwareFieldStatus.NOT_EXPOSED
            else -> HardwareFieldStatus.DETECTION_FAILED
        }
    }

    private fun formatFreqHz(hz: Long): String {
        return when {
            hz >= 1_000_000_000L -> String.format(Locale.US, "%.2f GHz", hz / 1_000_000_000.0)
            hz >= 1_000_000L -> String.format(Locale.US, "%.0f MHz", hz / 1_000_000.0)
            else -> "$hz Hz"
        }
    }

    private fun formatBytes(bytes: Long): String {
        return when {
            bytes >= 1_073_741_824L -> String.format(Locale.US, "%.2f GiB", bytes / 1_073_741_824.0)
            bytes >= 1_048_576L -> String.format(Locale.US, "%.1f MiB", bytes / 1_048_576.0)
            bytes >= 1024L -> String.format(Locale.US, "%.1f KiB", bytes / 1024.0)
            else -> "$bytes B"
        }
    }

    private fun formatLinkSpeed(bps: Long): String {
        return when {
            bps >= 1_000_000_000L -> String.format(Locale.US, "%.1f Gbps", bps / 1_000_000_000.0)
            bps >= 1_000_000L -> "${bps / 1_000_000L} Mbps"
            bps >= 1_000L -> "${bps / 1_000L} kbps"
            else -> "$bps bps"
        }
    }

    private fun formatUptime(sec: Long): String {
        val d = sec / 86_400L
        val h = (sec % 86_400L) / 3_600L
        val m = (sec % 3_600L) / 60L
        return when {
            d > 0L -> "${d}d ${h}h ${m}m"
            h > 0L -> "${h}h ${m}m"
            else -> "${m}m"
        }
    }

    /**
     * Real OSHI Linux native-free collector backend instantiating [LinuxHardwareAbstractionLayerNF]
     * and [LinuxOperatingSystemNF] directly (zero JNA, zero root, zero shell commands).
     */
    private class RealOshiBackend : CollectorBackend {
        private val hal by lazy { LinuxHardwareAbstractionLayerNF() }
        private val os by lazy { LinuxOperatingSystemNF() }

        override fun readCpu(): CpuRaw {
            val p: CentralProcessor = hal.processor
            val id = p.processorIdentifier
            val isa = cleanUnknown(System.getProperty("os.arch"))
            val micro = cleanUnknown(id.microarchitecture)?.takeIf { !it.equals(id.name, ignoreCase = true) }
            val archLabel = when {
                isa != null && micro != null && !isa.equals(micro, ignoreCase = true) -> "$isa ($micro)"
                isa != null -> isa
                else -> micro
            }
            return CpuRaw(
                vendor = id.vendor,
                name = id.name,
                microarchitectureOrArch = archLabel,
                identifier = id.identifier,
                physicalCores = p.physicalProcessorCount,
                logicalCores = p.logicalProcessorCount,
                maxFreqHz = p.maxFreq,
                currentFreqsHz = p.currentFreq
            )
        }

        override fun readMemory(): MemoryRaw {
            val m: GlobalMemory = hal.memory
            return MemoryRaw(totalBytes = m.total, availableBytes = m.available)
        }

        override fun readOs(): OsRaw {
            val v = os.versionInfo
            val verStr = listOfNotNull(cleanUnknown(v?.version), cleanUnknown(v?.buildNumber))
                .joinToString(" ")
                .ifBlank { null }
            return OsRaw(
                family = os.family,
                manufacturer = os.manufacturer,
                version = verStr,
                kernelVersion = System.getProperty("os.version"),
                architecture = System.getProperty("os.arch"),
                uptimeSeconds = os.systemUptime
            )
        }

        override fun readDisks(): List<DiskRaw> {
            return hal.diskStores.map { d: HWDiskStore ->
                DiskRaw(name = d.name, model = d.model, sizeBytes = d.size)
            }
        }

        override fun readFileStores(): List<FileStoreRaw> {
            return os.fileSystem.getFileStores(true).map { fs: OSFileStore ->
                FileStoreRaw(
                    name = fs.name,
                    mount = fs.mount,
                    type = fs.type,
                    totalBytes = fs.totalSpace,
                    usableBytes = fs.usableSpace
                )
            }
        }

        override fun readNetworkIfs(): List<NetIfRaw> {
            return hal.getNetworkIFs(false).map { n: NetworkIF ->
                NetIfRaw(
                    name = n.name,
                    macAddress = n.macaddr,
                    speedBps = n.speed,
                    ipv4Addrs = n.iPv4addr?.toList().orEmpty()
                )
            }
        }

        override fun readUsbDevices(): List<UsbRaw> {
            return hal.getUsbDevices(true).map { u: UsbDevice ->
                UsbRaw(name = u.name, vendor = u.vendor, vendorId = u.vendorId, productId = u.productId)
            }
        }

        override fun readGraphicsCards(): List<GraphicsRaw> {
            return hal.graphicsCards.map { g: GraphicsCard ->
                GraphicsRaw(name = g.name, vendor = g.vendor, versionInfo = g.versionInfo)
            }
        }
    }
}
