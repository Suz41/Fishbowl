package com.fishbowl.app.core

import android.content.Context
import android.system.Os
import android.util.Log
import com.fishbowl.app.install.RuntimeManifest
import java.io.File

/**
 * Resolves and links APK-packaged native executables inside `applicationInfo.nativeLibraryDir`
 * so Fishbowl can execute `.NET`, `FFmpeg`, and `FFprobe` cleanly under Android 10+ (API 29+)
 * W^X restrictions where execve() on writable `files/` storage is denied.
 *
 * Execution model:
 * - `libdotnethost.so`: tiny NDK PIE launcher calling `hostfxr_main_startupinfo()` from the
 *   extracted `files/usr/lib/dotnet/host/fxr/<ver>/libhostfxr.so`.
 * - `libffmpeg.so` and `libffprobe.so`: Fishbowl's patched ELF64 AArch64 PIE binaries packaged
 *   straight from `runtime-native.tar.xz` and symlinked from `opt/jellyfin/bin/{ffmpeg,ffprobe}`.
 *
 * On legacy targetSdk (< 29) when `nativeLibraryDir` executables are absent (e.g. local JVM unit
 * tests), callers fall back cleanly to the extracted `files/usr/` binaries.
 */
object NativeExecutables {
    private const val TAG = "NativeExecutables"

    const val LIB_DOTNET_HOST = "libdotnethost.so"
    const val LIB_FFMPEG = "libffmpeg.so"
    const val LIB_FFPROBE = "libffprobe.so"

    const val REL_FFMPEG_LINK = "opt/jellyfin/bin/ffmpeg"
    const val REL_FFPROBE_LINK = "opt/jellyfin/bin/ffprobe"
    const val REL_DOTNET_ROOT = "lib/dotnet"
    const val REL_HOSTFXR_DIR = "lib/dotnet/host/fxr"

    private val LINK_SPECS = arrayOf(
        REL_FFMPEG_LINK to LIB_FFMPEG,
        REL_FFPROBE_LINK to LIB_FFPROBE
    )

    interface SymlinkOps {
        fun readLink(path: String): String?
        fun createSymlink(target: String, linkPath: String)
        fun rename(fromPath: String, toPath: String)
        fun delete(path: String): Boolean
    }

    private val ANDROID_SYMLINK_OPS = object : SymlinkOps {
        override fun readLink(path: String): String? = try {
            Os.readlink(path)
        } catch (_: Throwable) {
            null
        }

        override fun createSymlink(target: String, linkPath: String) {
            Os.symlink(target, linkPath)
        }

        override fun rename(fromPath: String, toPath: String) {
            Os.rename(fromPath, toPath)
        }

        override fun delete(path: String): Boolean = File(path).delete()
    }

    data class LinkSyncResult(
        val linkedCount: Int,
        val unchangedCount: Int,
        val missingPackagedCount: Int,
        val errors: List<String>
    ) {
        val ok: Boolean get() = errors.isEmpty()
    }

    data class CompatibilityResult(
        val compatible: Boolean,
        val executionMode: String,
        val reason: String,
        val dotnetHostAvailable: Boolean,
        val hostfxrVersion: String?,
        val ffmpegAvailable: Boolean,
        val ffprobeAvailable: Boolean,
        val manifestDotnetVersion: String?
    )

    @JvmStatic
    fun nativeLibraryDir(context: Context?): File? {
        val raw = context?.applicationInfo?.nativeLibraryDir ?: return null
        if (raw.isBlank()) return null
        return File(raw)
    }

    @JvmStatic
    fun resolveDotnetHostBinary(nativeDir: File?): File? {
        if (nativeDir == null) return null
        val f = File(nativeDir, LIB_DOTNET_HOST)
        return if (f.isFile) f else null
    }

    @JvmStatic
    fun resolveFfmpegLibraryBinary(nativeDir: File?): File? {
        if (nativeDir == null) return null
        val f = File(nativeDir, LIB_FFMPEG)
        return if (f.isFile) f else null
    }

    @JvmStatic
    fun resolveFfprobeLibraryBinary(nativeDir: File?): File? {
        if (nativeDir == null) return null
        val f = File(nativeDir, LIB_FFPROBE)
        return if (f.isFile) f else null
    }

    @JvmStatic
    fun newestHostFxrDir(fxrDir: File): File? {
        val entries = fxrDir.listFiles() ?: return null
        var best: File? = null
        for (entry in entries) {
            if (!entry.isDirectory) continue
            val candidate = File(entry, "libhostfxr.so")
            if (!candidate.isFile || candidate.length() <= 0L) continue
            if (best == null || compareVersions(entry.name, best.name) > 0) {
                best = entry
            }
        }
        return best
    }

    @JvmStatic
    fun resolveHostFxrLibrary(prefixDir: File): File? {
        val bestDir = newestHostFxrDir(File(prefixDir, REL_HOSTFXR_DIR)) ?: return null
        val so = File(bestDir, "libhostfxr.so")
        return if (so.isFile) so else null
    }

    /**
     * Builds the command to run a managed `.NET` program (such as `jellyfin.dll`).
     * Prefers APK-packaged `libdotnethost.so` + extracted `libhostfxr.so` for Android 10+ W^X
     * compatibility; falls back to legacy `<prefix>/lib/dotnet/dotnet` only when the launcher
     * or `libhostfxr.so` is unavailable.
     */
    @JvmStatic
    fun buildDotnetCommand(
        nativeDir: File?,
        prefixDir: File,
        programDll: File,
        extraArgs: List<String> = emptyList()
    ): List<String> {
        val hostBin = resolveDotnetHostBinary(nativeDir)
        val dotnetRoot = File(prefixDir, REL_DOTNET_ROOT)
        val hostfxr = resolveHostFxrLibrary(prefixDir)
        val cmd = ArrayList<String>(4 + extraArgs.size)
        if (hostBin != null && hostfxr != null) {
            cmd.add(hostBin.absolutePath)
            cmd.add(dotnetRoot.absolutePath)
            cmd.add(hostfxr.absolutePath)
            cmd.add(programDll.absolutePath)
        } else {
            cmd.add(File(dotnetRoot, "dotnet").absolutePath)
            cmd.add(programDll.absolutePath)
        }
        cmd.addAll(extraArgs)
        return cmd
    }

    @JvmStatic
    fun isUsingNativeDotnetHost(nativeDir: File?, prefixDir: File): Boolean {
        return resolveDotnetHostBinary(nativeDir) != null && resolveHostFxrLibrary(prefixDir) != null
    }

    @JvmStatic
    fun isDotnetRuntimePresent(nativeDir: File?, prefixDir: File): Boolean {
        if (isUsingNativeDotnetHost(nativeDir, prefixDir)) return true
        val legacy = File(prefixDir, "lib/dotnet/dotnet")
        return legacy.exists() && legacy.length() > 0L
    }

    /**
     * Ensures `<prefix>/opt/jellyfin/bin/{ffmpeg,ffprobe}` point at the current APK's
     * `nativeLibraryDir/{libffmpeg.so,libffprobe.so}`. Runs in O(1) when unchanged and uses
     * temp-symlink + atomic rename so an upgrade never leaves the path missing.
     */
    @JvmStatic
    fun syncNativeExecutableLinks(context: Context?, prefixDir: File): LinkSyncResult {
        return syncNativeExecutableLinks(nativeLibraryDir(context), prefixDir, ANDROID_SYMLINK_OPS)
    }

    private val LINK_SYNC_LOCK = Any()

    @JvmStatic
    @JvmOverloads
    fun syncNativeExecutableLinks(
        nativeDir: File?,
        prefixDir: File,
        ops: SymlinkOps = ANDROID_SYMLINK_OPS
    ): LinkSyncResult = synchronized(LINK_SYNC_LOCK) {
        if (nativeDir == null || !nativeDir.isDirectory) {
            return LinkSyncResult(0, 0, LINK_SPECS.size, emptyList())
        }
        var linked = 0
        var unchanged = 0
        var missingPackaged = 0
        val errors = ArrayList<String>()

        for ((relLink, libName) in LINK_SPECS) {
            val packaged = File(nativeDir, libName)
            if (!packaged.isFile) {
                missingPackaged++
                continue
            }
            val linkFile = File(prefixDir, relLink)
            val parent = linkFile.parentFile ?: continue
            if (!parent.isDirectory && !parent.mkdirs()) {
                errors.add("mkdir_failed:${parent.absolutePath}")
                continue
            }
            val targetPath = packaged.absolutePath
            val currentTarget = ops.readLink(linkFile.absolutePath)
            if (targetPath == currentTarget) {
                unchanged++
                continue
            }
            val tmpLink = File(parent, "${linkFile.name}.natlink.tmp")
            try {
                ops.delete(tmpLink.absolutePath)
                ops.createSymlink(targetPath, tmpLink.absolutePath)
                ops.rename(tmpLink.absolutePath, linkFile.absolutePath)
                linked++
            } catch (t: Throwable) {
                ops.delete(tmpLink.absolutePath)
                try {
                    if (linkFile.exists() || ops.readLink(linkFile.absolutePath) != null) {
                        ops.delete(linkFile.absolutePath)
                    }
                    ops.createSymlink(targetPath, linkFile.absolutePath)
                    linked++
                } catch (fallbackErr: Throwable) {
                    val msg = "${linkFile.name}:${fallbackErr.message ?: t.message}"
                    Log.w(TAG, "Failed linking native executable $msg")
                    errors.add(msg)
                }
            }
        }
        return@synchronized LinkSyncResult(linked, unchanged, missingPackaged, errors)
    }

    /**
     * Resolves the best FFmpeg executable path: prefers the symlinked `<prefix>/opt/jellyfin/bin/ffmpeg`
     * (preserving cmdline compatibility for Jellyfin logs and orphan cleanup), falling back to
     * `nativeLibraryDir/libffmpeg.so` when the prefix symlink has not been linked yet.
     */
    @JvmStatic
    fun resolveFfmpegExecutable(context: Context?, prefixDir: File): File {
        return resolveFfmpegExecutable(nativeLibraryDir(context), prefixDir)
    }

    @JvmStatic
    fun resolveFfmpegExecutable(nativeDir: File?, prefixDir: File): File {
        val prefixed = File(prefixDir, REL_FFMPEG_LINK)
        if (prefixed.isFile && prefixed.canExecute()) return prefixed
        val packaged = resolveFfmpegLibraryBinary(nativeDir)
        if (packaged != null) return packaged
        return prefixed
    }

    @JvmStatic
    fun resolveFfprobeExecutable(context: Context?, prefixDir: File): File {
        return resolveFfprobeExecutable(nativeLibraryDir(context), prefixDir)
    }

    @JvmStatic
    fun resolveFfprobeExecutable(nativeDir: File?, prefixDir: File): File {
        val prefixed = File(prefixDir, REL_FFPROBE_LINK)
        if (prefixed.isFile && prefixed.canExecute()) return prefixed
        val packaged = resolveFfprobeLibraryBinary(nativeDir)
        if (packaged != null) return packaged
        return prefixed
    }

    /**
     * Checks compatibility between APK-packaged native executables and extracted runtime files.
     * Prevents silently combining a newer APK launcher with an incompatible or incomplete runtime.
     */
    @JvmStatic
    @JvmOverloads
    fun checkCompatibility(
        nativeDir: File?,
        prefixDir: File,
        manifest: RuntimeManifest? = null,
        requireNativeDirExecutables: Boolean = false
    ): CompatibilityResult {
        val hostBin = resolveDotnetHostBinary(nativeDir)
        val ffmpegLib = resolveFfmpegLibraryBinary(nativeDir)
        val ffprobeLib = resolveFfprobeLibraryBinary(nativeDir)
        val fxrDir = newestHostFxrDir(File(prefixDir, REL_HOSTFXR_DIR))
        val fxrVer = fxrDir?.name
        val manifestDotnet = manifest?.dotnetVersion?.takeIf { it.isNotBlank() }

        val dotnetMajorMismatch = if (!fxrVer.isNullOrBlank() && !manifestDotnet.isNullOrBlank()) {
            majorVersion(fxrVer) != majorVersion(manifestDotnet)
        } else {
            false
        }

        if (requireNativeDirExecutables) {
            if (hostBin == null) {
                return CompatibilityResult(false, "native_dir_required", "missing_libdotnethost", false, fxrVer, ffmpegLib != null, ffprobeLib != null, manifestDotnet)
            }
            if (fxrDir == null) {
                return CompatibilityResult(false, "native_dir_required", "missing_libhostfxr", true, null, ffmpegLib != null, ffprobeLib != null, manifestDotnet)
            }
            if (ffmpegLib == null || ffprobeLib == null) {
                return CompatibilityResult(false, "native_dir_required", "missing_ffmpeg_or_ffprobe_so", true, fxrVer, ffmpegLib != null, ffprobeLib != null, manifestDotnet)
            }
        }

        if (dotnetMajorMismatch) {
            return CompatibilityResult(
                false,
                if (hostBin != null) "native_dir" else "legacy_prefix",
                "dotnet_major_mismatch:$fxrVer!=$manifestDotnet",
                hostBin != null,
                fxrVer,
                ffmpegLib != null,
                ffprobeLib != null,
                manifestDotnet
            )
        }

        if (hostBin != null && fxrDir != null) {
            return CompatibilityResult(true, "native_dir", "ok", true, fxrVer, ffmpegLib != null, ffprobeLib != null, manifestDotnet)
        }
        val legacyDotnet = File(prefixDir, "lib/dotnet/dotnet")
        if (legacyDotnet.isFile && legacyDotnet.length() > 0L) {
            return CompatibilityResult(true, "legacy_prefix", "ok_legacy_fallback", false, fxrVer, ffmpegLib != null, ffprobeLib != null, manifestDotnet)
        }
        return CompatibilityResult(false, "unavailable", "no_dotnet_host_or_binary", false, fxrVer, ffmpegLib != null, ffprobeLib != null, manifestDotnet)
    }

    internal fun compareVersions(a: String, b: String): Int {
        val xa = a.split('.', '-', '_')
        val xb = b.split('.', '-', '_')
        val n = maxOf(xa.size, xb.size)
        for (i in 0 until n) {
            val pa = xa.getOrNull(i)?.toIntOrNull() ?: 0
            val pb = xb.getOrNull(i)?.toIntOrNull() ?: 0
            if (pa != pb) return pa - pb
        }
        return 0
    }

    private fun majorVersion(ver: String): Int =
        ver.substringBefore('.').toIntOrNull() ?: -1
}
