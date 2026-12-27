package com.fishbowl.app.core

import android.graphics.Bitmap
import android.graphics.Color
import java.nio.charset.StandardCharsets

/**
 * Pure-Kotlin offline QR Code encoder (Byte mode, Error Correction Level M, Versions 1-8,
 * up to 152 UTF-8 bytes) with zero external library dependencies.
 */
object QrCodeEncoder {

    class Matrix(val size: Int, val modules: BooleanArray) {
        fun get(x: Int, y: Int): Boolean = modules[y * size + x]
    }

    private data class VersionSpec(
        val version: Int,
        val totalCodewords: Int,
        val ecPerBlock: Int,
        val g1Blocks: Int,
        val g1Data: Int,
        val g2Blocks: Int,
        val g2Data: Int,
        val alignCenters: IntArray
    ) {
        val dataCodewords: Int get() = g1Blocks * g1Data + g2Blocks * g2Data
    }

    // ISO/IEC 18004 Table 9 for Error Correction Level M (Versions 1-8).
    private val SPECS = arrayOf(
        VersionSpec(1, 26, 10, 1, 16, 0, 0, intArrayOf()),
        VersionSpec(2, 44, 16, 1, 28, 0, 0, intArrayOf(6, 18)),
        VersionSpec(3, 70, 26, 1, 44, 0, 0, intArrayOf(6, 22)),
        VersionSpec(4, 100, 18, 2, 32, 0, 0, intArrayOf(6, 26)),
        VersionSpec(5, 134, 24, 2, 43, 0, 0, intArrayOf(6, 30)),
        VersionSpec(6, 172, 16, 4, 27, 0, 0, intArrayOf(6, 34)),
        VersionSpec(7, 196, 18, 4, 31, 0, 0, intArrayOf(6, 22, 38)),
        VersionSpec(8, 242, 22, 2, 38, 2, 39, intArrayOf(6, 24, 42))
    )

    private val GF_EXP = IntArray(512)
    private val GF_LOG = IntArray(256)

    init {
        var x = 1
        for (i in 0 until 255) {
            GF_EXP[i] = x
            GF_LOG[x] = i
            x = x shl 1
            if (x and 0x100 != 0) x = x xor 0x11D
        }
        for (i in 255 until 512) GF_EXP[i] = GF_EXP[i - 255]
    }

    @JvmStatic
    fun encode(text: String): Matrix? {
        val bytes = text.toByteArray(StandardCharsets.UTF_8)
        if (bytes.isEmpty()) return null
        val spec = SPECS.firstOrNull { bytes.size <= it.dataCodewords - 2 } ?: return null
        val data = buildDataCodewords(bytes, spec)
        val interleaved = interleaveWithEc(data, spec)
        return buildBestMaskedMatrix(spec, interleaved)
    }

    @JvmStatic
    fun toBitmap(text: String, pixelSize: Int = 512, quietZone: Int = 4): Bitmap? {
        val m = encode(text) ?: return null
        val totalModules = m.size + quietZone * 2
        val scale = maxOf(1, pixelSize / totalModules)
        val dim = totalModules * scale
        val pixels = IntArray(dim * dim) { Color.WHITE }
        for (y in 0 until m.size) {
            for (x in 0 until m.size) {
                if (!m.get(x, y)) continue
                val startX = (x + quietZone) * scale
                val startY = (y + quietZone) * scale
                for (dy in 0 until scale) {
                    val row = (startY + dy) * dim
                    for (dx in 0 until scale) pixels[row + startX + dx] = Color.BLACK
                }
            }
        }
        return Bitmap.createBitmap(pixels, dim, dim, Bitmap.Config.ARGB_8888)
    }

    private fun buildDataCodewords(bytes: ByteArray, spec: VersionSpec): IntArray {
        val bits = ArrayList<Int>(spec.dataCodewords * 8)
        fun pushBits(value: Int, count: Int) {
            for (i in count - 1 downTo 0) bits.add((value ushr i) and 1)
        }
        pushBits(0b0100, 4) // Byte mode
        pushBits(bytes.size, 8) // Versions 1-9 use 8-bit char count
        for (b in bytes) pushBits(b.toInt() and 0xFF, 8)
        val maxBits = spec.dataCodewords * 8
        pushBits(0, minOf(4, maxBits - bits.size))
        while (bits.size % 8 != 0) bits.add(0)
        val pad = intArrayOf(0xEC, 0x11)
        var p = 0
        while (bits.size < maxBits) {
            pushBits(pad[p and 1], 8)
            p++
        }
        return IntArray(spec.dataCodewords) { i ->
            var v = 0
            for (b in 0 until 8) v = (v shl 1) or bits[i * 8 + b]
            v
        }
    }

    private fun gfMul(a: Int, b: Int): Int = if (a == 0 || b == 0) 0 else GF_EXP[GF_LOG[a] + GF_LOG[b]]

    private fun rsGenerator(degree: Int): IntArray {
        var g = intArrayOf(1)
        for (i in 0 until degree) {
            val next = IntArray(g.size + 1)
            val root = GF_EXP[i]
            for (j in g.indices) {
                next[j] = next[j] xor g[j]
                next[j + 1] = next[j + 1] xor gfMul(g[j], root)
            }
            g = next
        }
        return g
    }

    private fun rsCompute(data: IntArray, ecLen: Int): IntArray {
        val gen = rsGenerator(ecLen)
        val rem = IntArray(ecLen)
        for (d in data) {
            val factor = d xor rem[0]
            System.arraycopy(rem, 1, rem, 0, ecLen - 1)
            rem[ecLen - 1] = 0
            if (factor != 0) {
                for (j in 0 until ecLen) rem[j] = rem[j] xor gfMul(gen[j + 1], factor)
            }
        }
        return rem
    }

    private fun interleaveWithEc(data: IntArray, spec: VersionSpec): IntArray {
        val blocks = ArrayList<IntArray>()
        val ecs = ArrayList<IntArray>()
        var offset = 0
        repeat(spec.g1Blocks) {
            val blk = data.copyOfRange(offset, offset + spec.g1Data)
            offset += spec.g1Data
            blocks.add(blk)
            ecs.add(rsCompute(blk, spec.ecPerBlock))
        }
        repeat(spec.g2Blocks) {
            val blk = data.copyOfRange(offset, offset + spec.g2Data)
            offset += spec.g2Data
            blocks.add(blk)
            ecs.add(rsCompute(blk, spec.ecPerBlock))
        }
        val out = IntArray(spec.totalCodewords)
        var idx = 0
        val maxData = blocks.maxOf { it.size }
        for (i in 0 until maxData) {
            for (b in blocks) if (i < b.size) out[idx++] = b[i]
        }
        for (i in 0 until spec.ecPerBlock) {
            for (e in ecs) out[idx++] = e[i]
        }
        return out
    }

    private fun buildBestMaskedMatrix(spec: VersionSpec, codewords: IntArray): Matrix {
        val size = spec.version * 4 + 17
        val base = BooleanArray(size * size)
        val func = BooleanArray(size * size)
        fun setFunc(x: Int, y: Int, dark: Boolean) {
            base[y * size + x] = dark
            func[y * size + x] = true
        }
        fun placeFinder(cx: Int, cy: Int) {
            for (dy in -4..4) for (dx in -4..4) {
                val x = cx + dx; val y = cy + dy
                if (x !in 0 until size || y !in 0 until size) continue
                val d = maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy))
                setFunc(x, y, d != 2 && d != 4)
            }
        }
        placeFinder(3, 3)
        placeFinder(size - 4, 3)
        placeFinder(3, size - 4)
        for (i in 8 until size - 8) {
            setFunc(i, 6, i % 2 == 0)
            setFunc(6, i, i % 2 == 0)
        }
        val centers = spec.alignCenters
        for (cy in centers) for (cx in centers) {
            if ((cx <= 8 && cy <= 8) || (cx >= size - 9 && cy <= 8) || (cx <= 8 && cy >= size - 9)) continue
            for (dy in -2..2) for (dx in -2..2) {
                val d = maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy))
                setFunc(cx + dx, cy + dy, d != 1)
            }
        }
        // Reserve format info bits and dark module.
        for (i in 0..8) {
            if (i != 6) {
                func[8 * size + i] = true
                func[i * size + 8] = true
            }
        }
        for (i in 0 until 8) func[8 * size + (size - 1 - i)] = true
        for (i in 0 until 7) func[(size - 1 - i) * size + 8] = true
        setFunc(8, size - 8, true)
        if (spec.version >= 7) {
            placeVersionBits(size, spec.version, ::setFunc)
        }

        // Place data bits (right-to-left zig-zag).
        val totalBits = codewords.size * 8
        var bitIdx = 0
        var upward = true
        var col = size - 1
        while (col > 0) {
            if (col == 6) col--
            for (step in 0 until size) {
                val y = if (upward) size - 1 - step else step
                for (dx in 0..1) {
                    val x = col - dx
                    if (func[y * size + x]) continue
                    val dark = if (bitIdx < totalBits) ((codewords[bitIdx ushr 3] ushr (7 - (bitIdx and 7))) and 1) != 0 else false
                    base[y * size + x] = dark
                    bitIdx++
                }
            }
            upward = !upward
            col -= 2
        }

        var bestPenalty = Int.MAX_VALUE
        var best = base
        for (mask in 0 until 8) {
            val cand = base.clone()
            for (y in 0 until size) for (x in 0 until size) {
                if (func[y * size + x]) continue
                val invert = when (mask) {
                    0 -> (x + y) % 2 == 0
                    1 -> y % 2 == 0
                    2 -> x % 3 == 0
                    3 -> (x + y) % 3 == 0
                    4 -> ((y / 2) + (x / 3)) % 2 == 0
                    5 -> ((x * y) % 2) + ((x * y) % 3) == 0
                    6 -> (((x * y) % 2) + ((x * y) % 3)) % 2 == 0
                    else -> (((x + y) % 2) + ((x * y) % 3)) % 2 == 0
                }
                if (invert) cand[y * size + x] = !cand[y * size + x]
            }
            placeFormatBits(size, mask, cand)
            val p = penaltyScore(size, cand)
            if (p < bestPenalty) {
                bestPenalty = p
                best = cand
            }
        }
        return Matrix(size, best)
    }

    private fun bchFormatBits(mask: Int): Int {
        // EC Level M = 00
        val data = mask
        var rem = data shl 10
        for (i in 4 downTo 0) {
            if ((rem and (1 shl (i + 10))) != 0) rem = rem xor (0x537 shl i)
        }
        return ((data shl 10) or rem) xor 0x5412
    }

    private fun placeFormatBits(size: Int, mask: Int, grid: BooleanArray) {
        val bits = bchFormatBits(mask)
        for (i in 0..5) grid[8 * size + i] = ((bits ushr (14 - i)) and 1) != 0
        grid[8 * size + 7] = ((bits ushr 8) and 1) != 0
        grid[8 * size + 8] = ((bits ushr 7) and 1) != 0
        grid[7 * size + 8] = ((bits ushr 6) and 1) != 0
        for (i in 0..5) grid[(5 - i) * size + 8] = ((bits ushr (5 - i)) and 1) != 0
        for (i in 0..6) grid[(size - 1 - i) * size + 8] = ((bits ushr (14 - i)) and 1) != 0
        for (i in 0..7) grid[8 * size + (size - 8 + i)] = ((bits ushr (7 - i)) and 1) != 0
    }

    private fun placeVersionBits(size: Int, version: Int, setFunc: (Int, Int, Boolean) -> Unit) {
        var rem = version shl 12
        for (i in 5 downTo 0) {
            if ((rem and (1 shl (i + 12))) != 0) rem = rem xor (0x1F25 shl i)
        }
        val bits = (version shl 12) or rem
        for (i in 0 until 18) {
            val dark = ((bits ushr i) and 1) != 0
            val a = size - 11 + (i % 3)
            val b = i / 3
            setFunc(a, b, dark)
            setFunc(b, a, dark)
        }
    }

    private fun penaltyScore(size: Int, grid: BooleanArray): Int {
        var score = 0
        for (y in 0 until size) {
            var run = 1
            for (x in 1 until size) {
                if (grid[y * size + x] == grid[y * size + x - 1]) run++
                else {
                    if (run >= 5) score += run - 2
                    run = 1
                }
            }
            if (run >= 5) score += run - 2
        }
        for (x in 0 until size) {
            var run = 1
            for (y in 1 until size) {
                if (grid[y * size + x] == grid[(y - 1) * size + x]) run++
                else {
                    if (run >= 5) score += run - 2
                    run = 1
                }
            }
            if (run >= 5) score += run - 2
        }
        for (y in 0 until size - 1) for (x in 0 until size - 1) {
            val v = grid[y * size + x]
            if (v == grid[y * size + x + 1] && v == grid[(y + 1) * size + x] && v == grid[(y + 1) * size + x + 1]) {
                score += 3
            }
        }
        var dark = 0
        for (v in grid) if (v) dark++
        val pct = (dark * 100) / grid.size
        score += (kotlin.math.abs(pct - 50) / 5) * 10
        return score
    }
}
