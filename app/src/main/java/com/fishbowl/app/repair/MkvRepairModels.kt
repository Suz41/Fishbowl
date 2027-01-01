package com.fishbowl.app.repair

import java.io.File

data class MkvStreamSummary(
    val index: Int,
    val type: String, // video, audio, subtitle, attachment, data
    val codec: String,
    val codecLongName: String? = null,
    val profile: String? = null,
    val language: String? = null,
    val title: String? = null,
    val width: Int? = null,
    val height: Int? = null,
    val bitDepth: Int? = null,
    val channels: Int? = null,
    val channelLayout: String? = null,
    val sampleRate: Int? = null,
    val isDefault: Boolean = false,
    val isForced: Boolean = false,
    val attachmentFileName: String? = null,
    val attachmentMimeType: String? = null,
    val colorSpace: String? = null,
    val colorTransfer: String? = null,
    val colorPrimaries: String? = null,
    val hdrFormat: String? = null
)

data class MkvInspectionReport(
    val displayName: String,
    val sourcePath: String,
    val sizeBytes: Long,
    val durationSeconds: Double?,
    val formatName: String?,
    val bitRate: Long?,
    val metadata: Map<String, String> = emptyMap(),
    val videoStreams: List<MkvStreamSummary> = emptyList(),
    val audioStreams: List<MkvStreamSummary> = emptyList(),
    val subtitleStreams: List<MkvStreamSummary> = emptyList(),
    val attachmentStreams: List<MkvStreamSummary> = emptyList(),
    val otherStreams: List<MkvStreamSummary> = emptyList(),
    val chapterCount: Int = 0,
    val seekHeadReport: MatroskaSeekHeadInspector.SeekHeadReport,
    val warnings: List<String> = emptyList(),
    val errorMessage: String? = null
) {
    val isValid: Boolean
        get() = errorMessage.isNullOrBlank() && seekHeadReport.isMatroska

    val hasSeekHeadIssue: Boolean
        get() = seekHeadReport.isMatroska && !seekHeadReport.isHealthy ||
            warnings.any { it.contains("seekhead", ignoreCase = true) || it.contains("matroskakeyframeextractor", ignoreCase = true) }

    val hasTimestampWarning: Boolean
        get() = warnings.any {
            val l = it.lowercase()
            l.contains("non-monotonic") || l.contains("dts") || l.contains("pts") || l.contains("timestamp") || l.contains("duration")
        }
}

data class MkvRepairVerification(
    val passed: Boolean,
    val seekHeadHealthy: Boolean,
    val streamsPreserved: Boolean,
    val originalVideoCount: Int,
    val repairedVideoCount: Int,
    val originalAudioCount: Int,
    val repairedAudioCount: Int,
    val originalSubtitleCount: Int,
    val repairedSubtitleCount: Int,
    val originalAttachmentCount: Int,
    val repairedAttachmentCount: Int,
    val originalSizeBytes: Long,
    val repairedSizeBytes: Long,
    val durationDeltaSeconds: Double?,
    val discrepancies: List<String> = emptyList(),
    val warnings: List<String> = emptyList(),
    val failureReason: String? = null
)

enum class RemuxMode {
    BASELINE,
    CUES_TO_FRONT,
    SAFE_GENPTS_SKIP_DATA
}

/**
 * Optional lossless editing instructions for MKV container repair.
 * Defaults preserve every stream, flag, HDR property, chapter, and metadata tag unchanged.
 */
data class MkvRepairOptions(
    val rebuildIndex: Boolean = true,
    val repairTimestamps: Boolean = false,
    val cuesToFront: Boolean = false,
    val audioDelayMs: Int = 0,
    val selectedStreamIndices: Set<Int>? = null, // null = keep all streams
    val defaultAudioStreamIndex: Int? = null, // null = preserve existing
    val defaultSubtitleStreamIndex: Int? = null, // null = preserve existing, -1 = clear all
    val containerTitle: String? = null, // null = preserve existing
    val streamTitles: Map<Int, String> = emptyMap(),
    val streamLanguages: Map<Int, String> = emptyMap()
) {
    val hasCustomEdits: Boolean
        get() = repairTimestamps || cuesToFront || audioDelayMs != 0 ||
            selectedStreamIndices != null || defaultAudioStreamIndex != null ||
            defaultSubtitleStreamIndex != null || containerTitle != null ||
            streamTitles.isNotEmpty() || streamLanguages.isNotEmpty()
}

data class BatchRepairItemResult(
    val displayName: String,
    val sourcePath: String,
    val success: Boolean,
    val savedCopyPath: String? = null,
    val message: String
)

data class BatchRepairSummary(
    val total: Int,
    val succeeded: Int,
    val failed: Int,
    val cancelled: Boolean,
    val items: List<BatchRepairItemResult>
)

data class MkvRepairResult(
    val success: Boolean,
    val tempOutputFile: File? = null,
    val inspectionBefore: MkvInspectionReport? = null,
    val inspectionAfter: MkvInspectionReport? = null,
    val verification: MkvRepairVerification? = null,
    val usedMode: RemuxMode = RemuxMode.BASELINE,
    val appliedOptions: MkvRepairOptions = MkvRepairOptions(),
    val skippedStreamsNote: String? = null,
    val errorMessage: String? = null
)

data class StorageCheckResult(
    val enoughSpace: Boolean,
    val availableBytes: Long,
    val requiredBytes: Long,
    val message: String
)

enum class LibraryHealthStatus {
    HEALTHY,
    WARNING,
    BROKEN
}

data class LibraryFileHealthItem(
    val file: File,
    val displayName: String,
    val relativePath: String,
    val category: String,
    val sizeBytes: Long,
    val extension: String,
    val status: LibraryHealthStatus,
    val issueSummary: String,
    val seekHeadHealthy: Boolean? = null,
    val canRepairContainer: Boolean = false,
    val inspectionReport: MkvInspectionReport? = null
)

data class LibraryHealthReport(
    val scannedAtMs: Long,
    val totalFiles: Int,
    val healthyCount: Int,
    val warningCount: Int,
    val brokenCount: Int,
    val items: List<LibraryFileHealthItem>,
    val scannedRoots: List<String> = emptyList(),
    val cancelled: Boolean = false
)
