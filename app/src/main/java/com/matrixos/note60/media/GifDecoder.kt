package com.matrixos.note60.media

import android.graphics.Bitmap
import android.util.Log
import java.io.InputStream
import kotlin.math.max
import kotlin.math.roundToInt

data class GifFrame(
    val bitmap: Bitmap,
    val delayMs: Int
)

/**
 * Decodificador GIF87a/89a cuadro por cuadro en Kotlin puro:
 * - Extrae cada frame con su delayMs real.
 * - Compone transparencia, tablas locales, entrelazado y disposal methods (keep / bg / previous).
 */
object GifDecoder {
    private const val TAG = "GifDecoder"
    private const val MAX_GIF_FRAMES = 180
    private const val MAX_WORK_SIDE = 140

    fun decode(input: InputStream): List<GifFrame> {
        val data = input.readBytes()
        if (data.size < 14) return emptyList()
        val header = String(data, 0, 6, Charsets.US_ASCII)
        if (header != "GIF87a" && header != "GIF89a") return emptyList()

        var pos = 6
        val screenW = readU16(data, pos); pos += 2
        val screenH = readU16(data, pos); pos += 2
        if (screenW <= 0 || screenH <= 0) return emptyList()

        val packed = data[pos++].toInt() and 0xFF
        val hasGct = (packed and 0x80) != 0
        val gctSize = 1 shl ((packed and 0x07) + 1)
        pos += 2 // bgIndex, aspectRatio

        val gct = if (hasGct && pos + gctSize * 3 <= data.size) {
            readColorTable(data, pos, gctSize).also { pos += gctSize * 3 }
        } else {
            IntArray(0)
        }

        val scale = minOf(1f, MAX_WORK_SIDE.toFloat() / max(screenW, screenH).toFloat())
        val outW = (screenW * scale).roundToInt().coerceAtLeast(1)
        val outH = (screenH * scale).roundToInt().coerceAtLeast(1)

        val canvas = IntArray(screenW * screenH)
        var previousSnapshot: IntArray? = null
        var lastDisposal = 0
        var lastLeft = 0
        var lastTop = 0
        var lastW = 0
        var lastH = 0

        var gceDelayMs = 100
        var gceDisposal = 0
        var gceTransparentFlag = false
        var gceTransparentIdx = -1

        val result = ArrayList<GifFrame>()

        while (pos < data.size && result.size < MAX_GIF_FRAMES) {
            when (val block = data[pos++].toInt() and 0xFF) {
                0x3B -> break // Trailer

                0x21 -> { // Extension
                    if (pos >= data.size) break
                    val label = data[pos++].toInt() and 0xFF
                    if (label == 0xF9 && pos + 5 < data.size) {
                        val blockSize = data[pos++].toInt() and 0xFF
                        if (blockSize == 4 && pos + 4 < data.size) {
                            val gcePacked = data[pos++].toInt() and 0xFF
                            gceDisposal = (gcePacked ushr 2) and 0x07
                            gceTransparentFlag = (gcePacked and 0x01) != 0
                            val delayCs = readU16(data, pos); pos += 2
                            gceDelayMs = if (delayCs <= 1) 100 else delayCs * 10
                            gceTransparentIdx = data[pos++].toInt() and 0xFF
                            pos = skipSubBlocks(data, pos)
                        } else {
                            pos += blockSize
                            pos = skipSubBlocks(data, pos)
                        }
                    } else {
                        pos = skipSubBlocks(data, pos)
                    }
                }

                0x2C -> { // Image Descriptor
                    if (pos + 9 > data.size) break
                    val left = readU16(data, pos); pos += 2
                    val top = readU16(data, pos); pos += 2
                    val iw = readU16(data, pos); pos += 2
                    val ih = readU16(data, pos); pos += 2
                    val imgPacked = data[pos++].toInt() and 0xFF
                    val hasLct = (imgPacked and 0x80) != 0
                    val interlaced = (imgPacked and 0x40) != 0
                    val lctSize = 1 shl ((imgPacked and 0x07) + 1)

                    val activeTable = if (hasLct && pos + lctSize * 3 <= data.size) {
                        readColorTable(data, pos, lctSize).also { pos += lctSize * 3 }
                    } else {
                        gct
                    }

                    if (pos >= data.size) break
                    val minCodeSize = data[pos++].toInt() and 0xFF
                    val compressed = readSubBlocksBytes(data, pos) { nextPos -> pos = nextPos }

                    // Aplicar disposal del frame anterior
                    when (lastDisposal) {
                        2 -> { // Restore to transparent/background
                            for (ry in lastTop until (lastTop + lastH).coerceAtMost(screenH)) {
                                for (rx in lastLeft until (lastLeft + lastW).coerceAtMost(screenW)) {
                                    canvas[ry * screenW + rx] = 0
                                }
                            }
                        }
                        3 -> { // Restore previous
                            previousSnapshot?.copyInto(canvas)
                        }
                    }

                    val snapshotBeforeDraw = if (gceDisposal == 3) canvas.copyOf() else null

                    if (iw > 0 && ih > 0 && activeTable.isNotEmpty() && minCodeSize in 2..11) {
                        val indices = decodeLzw(compressed, minCodeSize, iw * ih)
                        var srcIdx = 0
                        val passStarts = if (interlaced) intArrayOf(0, 4, 2, 1) else intArrayOf(0)
                        val passSteps = if (interlaced) intArrayOf(8, 8, 4, 2) else intArrayOf(1)
                        for (p in passStarts.indices) {
                            var rowY = passStarts[p]
                            while (rowY < ih) {
                                val destY = top + rowY
                                for (colX in 0 until iw) {
                                    if (srcIdx >= indices.size) break
                                    val colorIdx = indices[srcIdx++]
                                    val destX = left + colX
                                    if (destX in 0 until screenW && destY in 0 until screenH) {
                                        if (!gceTransparentFlag || colorIdx != gceTransparentIdx) {
                                            if (colorIdx in activeTable.indices) {
                                                canvas[destY * screenW + destX] = activeTable[colorIdx]
                                            }
                                        }
                                    }
                                }
                                rowY += passSteps[p]
                            }
                        }
                    }

                    val fullBmp = Bitmap.createBitmap(canvas, screenW, screenH, Bitmap.Config.ARGB_8888)
                    val workBmp = if (outW != screenW || outH != screenH) {
                        Bitmap.createScaledBitmap(fullBmp, outW, outH, true).also { fullBmp.recycle() }
                    } else {
                        fullBmp
                    }
                    result.add(GifFrame(bitmap = workBmp, delayMs = gceDelayMs.coerceIn(25, 4000)))

                    lastDisposal = gceDisposal
                    lastLeft = left
                    lastTop = top
                    lastW = iw
                    lastH = ih
                    previousSnapshot = snapshotBeforeDraw

                    // Reset GCE for next image
                    gceDelayMs = 100
                    gceDisposal = 0
                    gceTransparentFlag = false
                    gceTransparentIdx = -1
                }

                else -> {
                    Log.w(TAG, "Unexpected GIF block 0x${block.toString(16)} at pos=${pos - 1}")
                    break
                }
            }
        }
        return result
    }

    private fun readU16(data: ByteArray, pos: Int): Int {
        if (pos + 1 >= data.size) return 0
        return (data[pos].toInt() and 0xFF) or ((data[pos + 1].toInt() and 0xFF) shl 8)
    }

    private fun readColorTable(data: ByteArray, pos: Int, count: Int): IntArray {
        val table = IntArray(count)
        for (i in 0 until count) {
            val base = pos + i * 3
            val r = data[base].toInt() and 0xFF
            val g = data[base + 1].toInt() and 0xFF
            val b = data[base + 2].toInt() and 0xFF
            table[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
        return table
    }

    private fun skipSubBlocks(data: ByteArray, start: Int): Int {
        var p = start
        while (p < data.size) {
            val len = data[p++].toInt() and 0xFF
            if (len == 0) break
            p = (p + len).coerceAtMost(data.size)
        }
        return p
    }

    private inline fun readSubBlocksBytes(data: ByteArray, start: Int, onEnd: (Int) -> Unit): ByteArray {
        var p = start
        val chunks = ArrayList<ByteArray>()
        var total = 0
        while (p < data.size) {
            val len = data[p++].toInt() and 0xFF
            if (len == 0) break
            val safeLen = len.coerceAtMost(data.size - p)
            chunks.add(data.copyOfRange(p, p + safeLen))
            total += safeLen
            p += safeLen
        }
        onEnd(p)
        val out = ByteArray(total)
        var off = 0
        for (c in chunks) {
            c.copyInto(out, off)
            off += c.size
        }
        return out
    }

    private fun decodeLzw(data: ByteArray, minCodeSize: Int, pixelCount: Int): IntArray {
        val out = IntArray(pixelCount)
        val clearCode = 1 shl minCodeSize
        val eoiCode = clearCode + 1

        val prefix = IntArray(4096)
        val suffix = IntArray(4096)
        val stack = IntArray(4097)

        for (i in 0 until clearCode) {
            prefix[i] = -1
            suffix[i] = i
        }

        var codeSize = minCodeSize + 1
        var codeMask = (1 shl codeSize) - 1
        var available = clearCode + 2
        var oldCode = -1
        var firstChar = 0

        var bytePos = 0
        var bits = 0
        var bitBuf = 0
        var outPos = 0

        while (outPos < pixelCount) {
            while (bits < codeSize) {
                if (bytePos >= data.size) return out
                bitBuf = bitBuf or ((data[bytePos++].toInt() and 0xFF) shl bits)
                bits += 8
            }
            val code = bitBuf and codeMask
            bitBuf = bitBuf ushr codeSize
            bits -= codeSize

            if (code == eoiCode) break
            if (code == clearCode) {
                codeSize = minCodeSize + 1
                codeMask = (1 shl codeSize) - 1
                available = clearCode + 2
                oldCode = -1
                continue
            }

            if (oldCode == -1) {
                if (code < clearCode) {
                    out[outPos++] = suffix[code]
                    oldCode = code
                    firstChar = code
                }
                continue
            }

            var inCode = code
            var top = 0
            if (code >= available) {
                if (code > available) break
                stack[top++] = firstChar
                inCode = oldCode
            }

            var walk = inCode
            var guard = 0
            while (walk >= clearCode && guard++ < 4096) {
                stack[top++] = suffix[walk]
                walk = prefix[walk]
            }
            firstChar = suffix[walk]
            stack[top++] = firstChar

            if (available < 4096) {
                prefix[available] = oldCode
                suffix[available] = firstChar
                available++
                if ((available and codeMask) == 0 && available < 4096) {
                    codeSize++
                    codeMask = (1 shl codeSize) - 1
                }
            }
            oldCode = code

            while (top > 0 && outPos < pixelCount) {
                out[outPos++] = stack[--top]
            }
        }
        return out
    }
}
