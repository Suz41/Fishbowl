package com.fishbowl.app.core

import android.content.Context
import android.os.PowerManager
import java.util.LinkedHashMap

/**
 * User-configurable resource profiles tuning .NET 10 GC/thread/stack behavior and optional
 * FFmpeg encoding hints for Android ARM64 devices of varying RAM and thermal headroom.
 *
 * BALANCED intentionally preserves Fishbowl's proven reliable encoding defaults
 * (threads=-1, mux=2048, throttling=false, segmentKeep=720, subtitleExtraction=true)
 * so existing media playback behavior is never altered silently.
 */
enum class ResourceProfile(
    val id: String,
    val displayName: String,
    val shortLabel: String,
    val description: String,
    val gcHighMemPercent: Int,
    val gcHeapHardLimitPercent: Int?,
    val threadPoolMinThreads: Int,
    val threadPoolMaxThreads: Int,
    val defaultStackSizeHex: String,
    val quickJitForLoops: Boolean,
    val ffmpegThreads: Int,
    val ffmpegMaxMuxQueue: Int,
    val ffmpegEnableThrottling: Boolean,
    val ffmpegThrottleDelaySec: Int,
    val ffmpegSegmentKeepSec: Int,
    val updatesEncodingXmlOnSelect: Boolean
) {
    ULTRA_LOW(
        id = "ultra_low",
        displayName = "Ultra-low memory",
        shortLabel = "ULTRA-LOW",
        description = "Tightest .NET heap (35% cap, 1 MB stacks) and 2 FFmpeg threads for <= 3 GB RAM devices.",
        gcHighMemPercent = 60,
        gcHeapHardLimitPercent = 35,
        threadPoolMinThreads = 2,
        threadPoolMaxThreads = 16,
        defaultStackSizeHex = "100000",
        quickJitForLoops = true,
        ffmpegThreads = 2,
        ffmpegMaxMuxQueue = 1024,
        ffmpegEnableThrottling = true,
        ffmpegThrottleDelaySec = 90,
        ffmpegSegmentKeepSec = 240,
        updatesEncodingXmlOnSelect = true
    ),
    LOW(
        id = "low",
        displayName = "Low memory",
        shortLabel = "LOW",
        description = "Conserves RAM (45% heap cap, 1.5 MB stacks) with 2 FFmpeg threads and 120s throttling.",
        gcHighMemPercent = 70,
        gcHeapHardLimitPercent = 45,
        threadPoolMinThreads = 2,
        threadPoolMaxThreads = 24,
        defaultStackSizeHex = "180000",
        quickJitForLoops = true,
        ffmpegThreads = 2,
        ffmpegMaxMuxQueue = 1536,
        ffmpegEnableThrottling = true,
        ffmpegThrottleDelaySec = 120,
        ffmpegSegmentKeepSec = 360,
        updatesEncodingXmlOnSelect = true
    ),
    BALANCED(
        id = "balanced",
        displayName = "Balanced",
        shortLabel = "BALANCED",
        description = "Recommended default preserving full codec/subtitle compatibility and reliable playback.",
        gcHighMemPercent = 80,
        gcHeapHardLimitPercent = null,
        threadPoolMinThreads = 4,
        threadPoolMaxThreads = 48,
        defaultStackSizeHex = "200000",
        quickJitForLoops = true,
        ffmpegThreads = -1,
        ffmpegMaxMuxQueue = 2048,
        ffmpegEnableThrottling = false,
        ffmpegThrottleDelaySec = 180,
        ffmpegSegmentKeepSec = 720,
        updatesEncodingXmlOnSelect = false
    ),
    PERFORMANCE(
        id = "performance",
        displayName = "Performance",
        shortLabel = "PERF",
        description = "Higher thread pool headroom (64 max) and unconstrained FFmpeg threads for >= 6 GB RAM devices.",
        gcHighMemPercent = 85,
        gcHeapHardLimitPercent = null,
        threadPoolMinThreads = 4,
        threadPoolMaxThreads = 64,
        defaultStackSizeHex = "200000",
        quickJitForLoops = true,
        ffmpegThreads = -1,
        ffmpegMaxMuxQueue = 2048,
        ffmpegEnableThrottling = false,
        ffmpegThrottleDelaySec = 180,
        ffmpegSegmentKeepSec = 720,
        updatesEncodingXmlOnSelect = true
    );

    companion object {
        const val PREF_NAME = "fishbowl_resource_profile"
        const val KEY_PROFILE = "profile_mode"
        const val KEY_THERMAL_CAP = "thermal_cap_enabled"

        @JvmStatic
        fun fromId(id: String?): ResourceProfile {
            val clean = id?.trim()?.lowercase() ?: return BALANCED
            return values().firstOrNull { it.id == clean } ?: BALANCED
        }

        @JvmStatic
        fun recommendForDevice(totalRamBytes: Long): ResourceProfile {
            if (totalRamBytes <= 0L) return BALANCED
            val ramGb = totalRamBytes / (1024.0 * 1024.0 * 1024.0)
            return when {
                ramGb <= 3.1 -> ULTRA_LOW
                ramGb <= 4.3 -> LOW
                ramGb >= 6.5 -> PERFORMANCE
                else -> BALANCED
            }
        }

        @JvmStatic
        fun getSelectedProfile(context: Context?): ResourceProfile {
            if (context == null) return BALANCED
            val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            return fromId(prefs.getString(KEY_PROFILE, BALANCED.id))
        }

        @JvmStatic
        fun setSelectedProfile(context: Context?, profile: ResourceProfile) {
            if (context == null) return
            context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_PROFILE, profile.id)
                .apply()
        }

        @JvmStatic
        fun isThermalCapEnabled(context: Context?): Boolean {
            if (context == null) return true
            return context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .getBoolean(KEY_THERMAL_CAP, true)
        }

        @JvmStatic
        fun setThermalCapEnabled(context: Context?, enabled: Boolean) {
            if (context == null) return
            context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_THERMAL_CAP, enabled)
                .apply()
        }

        /**
         * Resolves the effective profile after optional thermal protection without ever killing
         * Jellyfin or disabling media playback features.
         */
        @JvmStatic
        fun resolveEffectiveProfile(
            selected: ResourceProfile,
            thermalStatus: Int,
            thermalCapEnabled: Boolean
        ): ResourceProfile {
            if (!thermalCapEnabled || thermalStatus < 0) return selected
            return when {
                thermalStatus >= PowerManager.THERMAL_STATUS_SEVERE -> {
                    when (selected) {
                        PERFORMANCE -> BALANCED
                        BALANCED -> LOW
                        else -> selected
                    }
                }
                thermalStatus >= PowerManager.THERMAL_STATUS_MODERATE -> {
                    if (selected == PERFORMANCE) BALANCED else selected
                }
                else -> selected
            }
        }

        /**
         * Produces deterministic CoreCLR environment variables for the resolved profile.
         * Never logs or reads user secrets.
         */
        @JvmStatic
        fun buildDotnetEnv(profile: ResourceProfile): Map<String, String> {
            val env = LinkedHashMap<String, String>()
            env["DOTNET_SYSTEM_NET_HTTP_USESOCKETSHTTPHANDLER"] = "1"
            env["DOTNET_gcServer"] = "0"
            env["DOTNET_gcConcurrent"] = "1"
            // CoreCLR parses GC environment values as hexadecimal.
            env["DOTNET_GCHighMemPercent"] = profile.gcHighMemPercent.toString(16)
            profile.gcHeapHardLimitPercent?.let {
                env["DOTNET_GCHeapHardLimitPercent"] = it.toString(16)
            }
            env["DOTNET_ThreadPool_ForceMinWorkerThreads"] = profile.threadPoolMinThreads.toString(16)
            env["DOTNET_ThreadPool_ForceMaxWorkerThreads"] = profile.threadPoolMaxThreads.toString(16)
            env["DOTNET_DefaultStackSize"] = profile.defaultStackSizeHex
            env["COMPlus_DefaultStackSize"] = profile.defaultStackSizeHex
            env["DOTNET_EnableWriteXorExecute"] = "0"
            env["DOTNET_TieredCompilation"] = "1"
            env["DOTNET_TieredCompilation_QuickJit"] = "1"
            env["DOTNET_TieredCompilation_QuickJitForLoops"] = if (profile.quickJitForLoops) "1" else "0"
            env["DOTNET_TieredPGO"] = "0"
            return env
        }
    }
}
