package com.fishbowl.app.repair

import java.io.File
import java.io.RandomAccessFile
import java.util.Locale

/**
 * Pure EBML / Matroska SeekHead structural inspector.
 * Detects the exact header defects flagged by Android's MatroskaKeyframeExtractor:
 * missing SeekHead, missing Info/Tracks/Cues references, nested SeekHead->SeekHead
 * references, and invalid target offsets. Runs in bounded O(header) reads so huge
 * files inspect in milliseconds without loading media data into memory.
 */
object MatroskaSeekHeadInspector {

    const val ID_EBML = 0x1A45DFA3L
    const val ID_SEGMENT = 0x18538067L
    const val ID_SEEK_HEAD = 0x114D9B74L
    const val ID_SEEK = 0x4DBBL
    const val ID_SEEK_ID = 0x53ABL
    const val ID_SEEK_POSITION = 0x53ACL
    const val ID_INFO = 0x1549A966L
    const val ID_TRACKS = 0x1654AE6BL
    const val ID_CUES = 0x1C53BB6BL
    const val ID_ATTACHMENTS = 0x1941A469L
    const val ID_CHAPTERS = 0x1043A770L
    const val ID_CLUSTER = 0x1F43B675L
    const val ID_VOID = 0xECL
    const val ID_CRC32 = 0xBFL

    private const val MAX_HEADER_SCAN_BYTES = 16L * 1024L * 1024L
    private const val MAX_SEEK_HEAD_BYTES = 1024L * 1024L
    private const val MAX_TOP_LEVEL_ELEMENTS = 256

    data class SeekHeadReport(
        val isMatroska: Boolean,
        val hasSeekHead: Boolean = false,
        val seekHeadCount: Int = 0,
        val hasInfoRef: Boolean = false,
        val hasTracksRef: Boolean = false,
        val hasCuesRef: Boolean = false,
        val hasNestedSeekHead: Boolean = false,
        val infoOffsetValid: Boolean = false,
        val tracksOffsetValid: Boolean = false,
        val cuesOffsetValid: Boolean = false,
        val segmentDataOffset: Long = -1L,
        val infoPosition: Long? = null,
        val tracksPosition: Long? = null,
        val cuesPosition: Long? = null,
        val issues: List<String> = emptyList()
    ) {
        val isHealthy: Boolean
            get() = isMatroska &&
                hasSeekHead &&
                hasInfoRef &&
                hasTracksRef &&
                hasCuesRef &&
                !hasNestedSeekHead &&
                infoOffsetValid &&
                tracksOffsetValid &&
                cuesOffsetValid &&
                issues.isEmpty()
    }

    private data class VintResult(val value: Long, val length: Int, val isUnknownSize: Boolean)

    @JvmStatic
    fun inspect(file: File?): SeekHeadReport {
        if (file == null || !file.exists() || !file.isFile || file.length() < 16L) {
            return SeekHeadReport(
                isMatroska = false,
                issues = listOf("File is missing, unreadable, or too small to be a valid MKV container.")
            )
        }
        return try {
            RandomAccessFile(file, "r").use { raf ->
                inspectRaf(raf, file.length())
            }
        } catch (t: Throwable) {
            SeekHeadReport(
                isMatroska = false,
                issues = listOf("Unable to read MKV header: ${t.message ?: t.javaClass.simpleName}")
            )
        }
    }

    private fun inspectRaf(raf: RandomAccessFile, fileLength: Long): SeekHeadReport {
        val ebmlId = readElementId(raf, 0L, fileLength)
        if (ebmlId == null || ebmlId.value != ID_EBML) {
            return SeekHeadReport(
                isMatroska = false,
                issues = listOf("Missing EBML header (not a valid Matroska/MKV file).")
            )
        }
        val ebmlSize = readElementSize(raf, ebmlId.length.toLong(), fileLength)
            ?: return SeekHeadReport(
                isMatroska = false,
                issues = listOf("Corrupt EBML header size.")
            )
        if (ebmlSize.isUnknownSize) {
            return SeekHeadReport(
                isMatroska = false,
                issues = listOf("Invalid unknown EBML header size.")
            )
        }
        val segOffset = ebmlId.length.toLong() + ebmlSize.length.toLong() + ebmlSize.value
        if (segOffset < 0L || segOffset >= fileLength) {
            return SeekHeadReport(
                isMatroska = false,
                issues = listOf("Truncated MKV header before Segment element.")
            )
        }

        val segId = readElementId(raf, segOffset, fileLength)
        if (segId == null || segId.value != ID_SEGMENT) {
            return SeekHeadReport(
                isMatroska = false,
                issues = listOf("Missing Matroska Segment element.")
            )
        }
        val segSize = readElementSize(raf, segOffset + segId.length, fileLength)
            ?: return SeekHeadReport(
                isMatroska = true,
                issues = listOf("Corrupt Matroska Segment size.")
            )
        val segDataStart = segOffset + segId.length + segSize.length
        val segDataEnd = if (segSize.isUnknownSize) {
            fileLength
        } else {
            val computed = segDataStart + segSize.value
            if (computed in segDataStart..fileLength) computed else fileLength
        }

        val issues = ArrayList<String>()
        var pos = segDataStart
        var seekHeadCount = 0
        var hasNestedSeekHead = false
        var infoPos: Long? = null
        var tracksPos: Long? = null
        var cuesPos: Long? = null
        var scannedElements = 0
        val scanLimit = minOf(segDataEnd, segDataStart + MAX_HEADER_SCAN_BYTES)

        while (pos < scanLimit && scannedElements < MAX_TOP_LEVEL_ELEMENTS) {
            scannedElements++
            val elemId = readElementId(raf, pos, fileLength) ?: break
            val sizeOffset = pos + elemId.length
            val elemSize = readElementSize(raf, sizeOffset, fileLength) ?: break
            val dataStart = sizeOffset + elemSize.length
            if (elemId.value == ID_CLUSTER) {
                // Stop once Cluster payload starts; SeekHead must appear before Clusters.
                break
            }

            if (elemId.value == ID_SEEK_HEAD) {
                seekHeadCount++
                if (!elemSize.isUnknownSize && elemSize.value in 1L..MAX_SEEK_HEAD_BYTES && dataStart + elemSize.value <= fileLength) {
                    val isPrimary = seekHeadCount == 1
                    val entries = parseSeekHeadEntries(raf, dataStart, dataStart + elemSize.value, fileLength)
                    for (entry in entries) {
                        if (isPrimary) {
                            when (entry.first) {
                                ID_INFO -> if (infoPos == null) infoPos = entry.second
                                ID_TRACKS -> if (tracksPos == null) tracksPos = entry.second
                                ID_CUES -> if (cuesPos == null) cuesPos = entry.second
                                ID_SEEK_HEAD -> hasNestedSeekHead = true
                            }
                        } else if (entry.first == ID_SEEK_HEAD) {
                            hasNestedSeekHead = true
                        }
                    }
                } else {
                    issues.add("SeekHead element has an invalid or truncated size.")
                }
            }

            if (elemSize.isUnknownSize) break
            val next = dataStart + elemSize.value
            if (next <= pos || next > segDataEnd) break
            pos = next
        }

        val hasSeekHead = seekHeadCount > 0
        val hasInfoRef = infoPos != null
        val hasTracksRef = tracksPos != null
        val hasCuesRef = cuesPos != null

        val infoOffsetValid = hasInfoRef && verifyTargetElementId(raf, segDataStart, infoPos!!, ID_INFO, fileLength)
        val tracksOffsetValid = hasTracksRef && verifyTargetElementId(raf, segDataStart, tracksPos!!, ID_TRACKS, fileLength)
        val cuesOffsetValid = hasCuesRef && verifyTargetElementId(raf, segDataStart, cuesPos!!, ID_CUES, fileLength)

        if (!hasSeekHead) {
            issues.add("SeekHead is missing from the start of the Matroska Segment.")
        } else {
            val missing = ArrayList<String>(3)
            if (!hasInfoRef) missing.add("Info")
            if (!hasTracksRef) missing.add("Tracks")
            if (!hasCuesRef) missing.add("Cues")
            if (missing.isNotEmpty()) {
                issues.add("Primary SeekHead is missing positions for: ${missing.joinToString(", ")}.")
            }
            if (hasNestedSeekHead) {
                issues.add("SeekHead references another SeekHead (unsupported by MatroskaKeyframeExtractor).")
            }
            if (hasInfoRef && !infoOffsetValid) {
                issues.add("SeekHead Info position does not point to a valid Info element.")
            }
            if (hasTracksRef && !tracksOffsetValid) {
                issues.add("SeekHead Tracks position does not point to a valid Tracks element.")
            }
            if (hasCuesRef && !cuesOffsetValid) {
                issues.add("SeekHead Cues position does not point to a valid Cues element.")
            }
        }

        return SeekHeadReport(
            isMatroska = true,
            hasSeekHead = hasSeekHead,
            seekHeadCount = seekHeadCount,
            hasInfoRef = hasInfoRef,
            hasTracksRef = hasTracksRef,
            hasCuesRef = hasCuesRef,
            hasNestedSeekHead = hasNestedSeekHead,
            infoOffsetValid = infoOffsetValid,
            tracksOffsetValid = tracksOffsetValid,
            cuesOffsetValid = cuesOffsetValid,
            segmentDataOffset = segDataStart,
            infoPosition = infoPos,
            tracksPosition = tracksPos,
            cuesPosition = cuesPos,
            issues = issues
        )
    }

    private fun parseSeekHeadEntries(
        raf: RandomAccessFile,
        start: Long,
        end: Long,
        fileLength: Long
    ): List<Pair<Long, Long>> {
        val out = ArrayList<Pair<Long, Long>>()
        var pos = start
        var safety = 0
        while (pos < end && safety++ < 128) {
            val id = readElementId(raf, pos, minOf(end, fileLength)) ?: break
            val size = readElementSize(raf, pos + id.length, minOf(end, fileLength)) ?: break
            val dataStart = pos + id.length + size.length
            if (size.isUnknownSize) break
            val dataEnd = dataStart + size.value
            if (dataEnd <= pos || dataEnd > end) break

            if (id.value == ID_SEEK) {
                var innerPos = dataStart
                var seekTargetId: Long? = null
                var seekTargetPos: Long? = null
                var innerSafety = 0
                while (innerPos < dataEnd && innerSafety++ < 16) {
                    val subId = readElementId(raf, innerPos, dataEnd) ?: break
                    val subSize = readElementSize(raf, innerPos + subId.length, dataEnd) ?: break
                    val subDataStart = innerPos + subId.length + subSize.length
                    if (subSize.isUnknownSize) break
                    val subDataEnd = subDataStart + subSize.value
                    if (subDataEnd <= innerPos || subDataEnd > dataEnd) break
                    if (subId.value == ID_SEEK_ID && subSize.value in 1L..4L) {
                        seekTargetId = readUnsignedBigEndian(raf, subDataStart, subSize.value.toInt())
                    } else if (subId.value == ID_SEEK_POSITION && subSize.value in 1L..8L) {
                        seekTargetPos = readUnsignedBigEndian(raf, subDataStart, subSize.value.toInt())
                    }
                    innerPos = subDataEnd
                }
                if (seekTargetId != null && seekTargetPos != null) {
                    out.add(seekTargetId to seekTargetPos)
                }
            }
            pos = dataEnd
        }
        return out
    }

    private fun verifyTargetElementId(
        raf: RandomAccessFile,
        segmentDataStart: Long,
        relativePos: Long,
        expectedId: Long,
        fileLength: Long
    ): Boolean {
        if (relativePos < 0L) return false
        val absPos = segmentDataStart + relativePos
        if (absPos < segmentDataStart || absPos >= fileLength) return false
        val actual = readElementId(raf, absPos, fileLength) ?: return false
        return actual.value == expectedId
    }

    private fun readElementId(raf: RandomAccessFile, offset: Long, limit: Long): VintResult? {
        if (offset < 0L || offset >= limit) return null
        raf.seek(offset)
        val first = raf.read()
        if (first < 0) return null
        val width = vintWidth(first)
        if (width !in 1..4 || offset + width > limit) return null
        var value = first.toLong()
        for (i in 1 until width) {
            val b = raf.read()
            if (b < 0) return null
            value = (value shl 8) or (b.toLong() and 0xFFL)
        }
        return VintResult(value, width, isUnknownSize = false)
    }

    private fun readElementSize(raf: RandomAccessFile, offset: Long, limit: Long): VintResult? {
        if (offset < 0L || offset >= limit) return null
        raf.seek(offset)
        val first = raf.read()
        if (first < 0) return null
        val width = vintWidth(first)
        if (width !in 1..8 || offset + width > limit) return null
        val mask = (1 shl (8 - width)) - 1
        var value = (first and mask).toLong()
        var allOnes = value == mask.toLong()
        for (i in 1 until width) {
            val b = raf.read()
            if (b < 0) return null
            value = (value shl 8) or (b.toLong() and 0xFFL)
            if (b != 0xFF) allOnes = false
        }
        return VintResult(value, width, isUnknownSize = allOnes)
    }

    private fun readUnsignedBigEndian(raf: RandomAccessFile, offset: Long, count: Int): Long {
        raf.seek(offset)
        var value = 0L
        for (i in 0 until count) {
            val b = raf.read()
            if (b < 0) return -1L
            value = (value shl 8) or (b.toLong() and 0xFFL)
        }
        return value
    }

    private fun vintWidth(firstByte: Int): Int {
        var mask = 0x80
        for (w in 1..8) {
            if ((firstByte and mask) != 0) return w
            mask = mask shr 1
        }
        return -1
    }

    @JvmStatic
    fun formatHexId(id: Long): String = "0x" + id.toString(16).uppercase(Locale.ROOT)
}
