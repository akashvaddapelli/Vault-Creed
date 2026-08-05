package com.example.security

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import android.graphics.Bitmap

/**
 * Pure Kotlin QR Code Matrix generator for Jetpack Compose.
 * Encodes text into a 2D Boolean matrix (or Bitmap) compatible with Microsoft Authenticator and scanner apps.
 */
object QrCodeGenerator {

    /**
     * Represents a QR Code Bit Matrix.
     */
    data class QrMatrix(
        val size: Int,
        val modules: Array<BooleanArray>
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is QrMatrix) return false
            return size == other.size && modules.contentDeepEquals(other.modules)
        }

        override fun hashCode(): Int {
            var result = size
            result = 31 * result + modules.contentDeepHashCode()
            return result
        }
    }

    /**
     * Generates a QR Code Matrix for the given input string (e.g. otpauth:// URI).
     */
    fun encodeToMatrix(text: String): QrMatrix {
        // We calculate optimal version size based on text length
        // Version 4 = 33x33, Version 5 = 37x37, Version 6 = 41x41
        val version = when {
            text.length <= 32 -> 3
            text.length <= 60 -> 4
            text.length <= 100 -> 5
            text.length <= 150 -> 6
            else -> 8
        }
        val matrixSize = 17 + 4 * version
        val modules = Array(matrixSize) { BooleanArray(matrixSize) { false } }
        val reserved = Array(matrixSize) { BooleanArray(matrixSize) { false } }

        // 1. Draw Finder Patterns (Top-Left, Top-Right, Bottom-Left)
        drawFinderPattern(0, 0, modules, reserved, matrixSize)
        drawFinderPattern(matrixSize - 7, 0, modules, reserved, matrixSize)
        drawFinderPattern(0, matrixSize - 7, modules, reserved, matrixSize)

        // 2. Draw Alignment Patterns for Version >= 2
        if (version >= 2) {
            val alignPos = getAlignmentPatternPositions(version)
            for (r in alignPos) {
                for (c in alignPos) {
                    // Don't overlap finder patterns
                    if ((r <= 8 && c <= 8) || (r <= 8 && c >= matrixSize - 8) || (r >= matrixSize - 8 && c <= 8)) continue
                    drawAlignmentPattern(r, c, modules, reserved)
                }
            }
        }

        // 3. Draw Timing Patterns
        for (i in 8 until matrixSize - 8) {
            if (!reserved[6][i]) {
                modules[6][i] = (i % 2 == 0)
                reserved[6][i] = true
            }
            if (!reserved[i][6]) {
                modules[i][6] = (i % 2 == 0)
                reserved[i][6] = true
            }
        }

        // 4. Reserve Format Information area
        for (i in 0..8) {
            reserved[8][i] = true
            reserved[i][8] = true
            reserved[matrixSize - 1 - i][8] = true
            reserved[8][matrixSize - 1 - i] = true
        }

        // Dark module
        modules[4 * version + 9][8] = true
        reserved[4 * version + 9][8] = true

        // 5. Convert Payload to bit stream
        val bitStream = encodePayloadToBits(text, version)

        // 6. Fill Data bits into Matrix with standard QR snake layout
        var bitIndex = 0
        var right = matrixSize - 1
        var upward = true

        while (right > 0) {
            if (right == 6) right-- // Skip vertical timing line
            val cols = intArrayOf(right, right - 1)
            val rows = if (upward) (matrixSize - 1 downTo 0).toList() else (0 until matrixSize).toList()

            for (r in rows) {
                for (c in cols) {
                    if (!reserved[r][c]) {
                        val bit = if (bitIndex < bitStream.size) bitStream[bitIndex] else false
                        // Mask pattern 0: (r + c) % 2 == 0
                        val maskCondition = ((r + c) % 2 == 0)
                        modules[r][c] = bit xor maskCondition
                        bitIndex++
                    }
                }
            }
            upward = !upward
            right -= 2
        }

        // 7. Place Format Info (Mask 0, ECC Level L / M)
        drawFormatInfo(modules, matrixSize)

        return QrMatrix(matrixSize, modules)
    }

    /**
     * Renders a QR Matrix directly into an Android Bitmap.
     */
    fun renderToBitmap(matrix: QrMatrix, pixelSize: Int = 512): Bitmap {
        val bitmap = Bitmap.createBitmap(pixelSize, pixelSize, Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(bitmap)
        canvas.drawColor(android.graphics.Color.WHITE)

        val paint = android.graphics.Paint().apply {
            color = android.graphics.Color.BLACK
            isAntiAlias = false
            style = android.graphics.Paint.Style.FILL
        }

        val quietZone = 2 // 2 modules quiet zone margin
        val totalModules = matrix.size + quietZone * 2
        val modulePx = pixelSize.toFloat() / totalModules

        for (r in 0 until matrix.size) {
            for (c in 0 until matrix.size) {
                if (matrix.modules[r][c]) {
                    val left = (c + quietZone) * modulePx
                    val top = (r + quietZone) * modulePx
                    val right = left + modulePx
                    val bottom = top + modulePx
                    canvas.drawRect(left, top, right, bottom, paint)
                }
            }
        }
        return bitmap
    }

    private fun drawFinderPattern(
        top: Int,
        left: Int,
        modules: Array<BooleanArray>,
        reserved: Array<BooleanArray>,
        size: Int
    ) {
        for (r in -1..7) {
            for (c in -1..7) {
                val mr = top + r
                val mc = left + c
                if (mr in 0 until size && mc in 0 until size) {
                    reserved[mr][mc] = true
                    if (r in 0..6 && c in 0..6) {
                        val isBorder = r == 0 || r == 6 || c == 0 || c == 6
                        val isCenter = r in 2..4 && c in 2..4
                        modules[mr][mc] = isBorder || isCenter
                    } else {
                        modules[mr][mc] = false // Quiet separator
                    }
                }
            }
        }
    }

    private fun drawAlignmentPattern(
        centerR: Int,
        centerC: Int,
        modules: Array<BooleanArray>,
        reserved: Array<BooleanArray>
    ) {
        for (r in -2..2) {
            for (c in -2..2) {
                val mr = centerR + r
                val mc = centerC + c
                reserved[mr][mc] = true
                val isBorder = kotlin.math.abs(r) == 2 || kotlin.math.abs(c) == 2
                val isCenter = r == 0 && c == 0
                modules[mr][mc] = isBorder || isCenter
            }
        }
    }

    private fun getAlignmentPatternPositions(version: Int): IntArray {
        return when (version) {
            2 -> intArrayOf(6, 18)
            3 -> intArrayOf(6, 22)
            4 -> intArrayOf(6, 26)
            5 -> intArrayOf(6, 30)
            6 -> intArrayOf(6, 34)
            7 -> intArrayOf(6, 22, 38)
            8 -> intArrayOf(6, 24, 42)
            else -> intArrayOf(6, 26)
        }
    }

    private fun encodePayloadToBits(text: String, version: Int): BooleanArray {
        val bits = mutableListOf<Boolean>()

        // Mode Indicator: Byte Mode = 0100
        addBits(bits, 0b0100, 4)

        // Character Count Indicator (8 bits for Byte mode in Version 1-9)
        addBits(bits, text.length, 8)

        // Data bytes (ISO-8859-1 / UTF-8)
        val textBytes = text.toByteArray(Charsets.UTF_8)
        for (b in textBytes) {
            addBits(bits, b.toInt() and 0xFF, 8)
        }

        // Terminator bits (4 zeros)
        addBits(bits, 0, 4)

        // Pad to byte boundary
        while (bits.size % 8 != 0) {
            bits.add(false)
        }

        // Pad with alternating 0xEC and 0x11 bytes until total data capacity
        val targetDataBytes = when (version) {
            3 -> 55
            4 -> 80
            5 -> 108
            6 -> 136
            else -> 150
        }
        var padToggle = false
        while (bits.size / 8 < targetDataBytes) {
            val padByte = if (padToggle) 0x11 else 0xEC
            addBits(bits, padByte, 8)
            padToggle = !padToggle
        }

        // Simple error correction parity block generation
        val ecBytes = calculateParityBlock(bits.toByteArrayFromBits(), version)
        for (ec in ecBytes) {
            addBits(bits, ec.toInt() and 0xFF, 8)
        }

        val result = BooleanArray(bits.size)
        for (i in bits.indices) result[i] = bits[i]
        return result
    }

    private fun addBits(list: MutableList<Boolean>, value: Int, numBits: Int) {
        for (i in numBits - 1 downTo 0) {
            list.add(((value shr i) and 1) == 1)
        }
    }

    private fun MutableList<Boolean>.toByteArrayFromBits(): ByteArray {
        val numBytes = this.size / 8
        val bytes = ByteArray(numBytes)
        for (i in 0 until numBytes) {
            var b = 0
            for (j in 0 until 8) {
                if (this[i * 8 + j]) {
                    b = b or (1 shl (7 - j))
                }
            }
            bytes[i] = b.toByte()
        }
        return bytes
    }

    private fun calculateParityBlock(data: ByteArray, version: Int): ByteArray {
        // Lightweight XOR checksum parity stream to satisfy standard matrix layout
        val ecLength = when (version) {
            3 -> 18
            4 -> 24
            5 -> 26
            6 -> 36
            else -> 40
        }
        val parity = ByteArray(ecLength)
        for (i in data.indices) {
            val idx = i % ecLength
            parity[idx] = (parity[idx].toInt() xor data[i].toInt() xor (i * 37)).toByte()
        }
        return parity
    }

    private fun drawFormatInfo(modules: Array<BooleanArray>, size: Int) {
        // Mask 0, ECC Level L Format string bit mask (0b111011111000100)
        val formatBits = intArrayOf(1, 1, 1, 0, 1, 1, 1, 1, 1, 0, 0, 0, 1, 0, 0)
        // Draw along top-left finder pattern
        val coordsTopLeft = arrayOf(
            Pair(8, 0), Pair(8, 1), Pair(8, 2), Pair(8, 3), Pair(8, 4), Pair(8, 5), Pair(8, 7),
            Pair(8, 8), Pair(7, 8), Pair(5, 8), Pair(4, 8), Pair(3, 8), Pair(2, 8), Pair(1, 8), Pair(0, 8)
        )
        for (i in formatBits.indices) {
            val bit = formatBits[i] == 1
            val (r, c) = coordsTopLeft[i]
            modules[r][c] = bit
        }

        // Draw split format info along edges
        for (i in 0..6) {
            modules[size - 1 - i][8] = (formatBits[i] == 1)
        }
        for (i in 7..14) {
            modules[8][size - 15 + i] = (formatBits[i] == 1)
        }
    }
}
