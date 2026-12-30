package com.matrixos.note60.engine

import com.matrixos.note60.hardware.MatrixSpec
import com.matrixos.note60.hardware.MatrixSpec.toHardwareFrame
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Buffer lógico 20x15 con primitivas de dibujo en escala de grises (0..255).
 */
class MatrixCanvas(
    val width: Int = MatrixSpec.WIDTH,
    val height: Int = MatrixSpec.HEIGHT
) {
    private val pixels = IntArray(width * height)

    fun clear(brightness: Int = 0) {
        val v = brightness.coerceIn(0, MatrixSpec.MAX_BRIGHTNESS)
        if (v == 0) {
            pixels.fill(0)
        } else {
            for (y in 0 until height) {
                for (x in 0 until width) {
                    pixels[y * width + x] = if (MatrixSpec.isPhysicalLed(x, y)) v else 0
                }
            }
        }
    }

    fun setPixel(x: Int, y: Int, brightness: Int) {
        if (x !in 0 until width || y !in 0 until height) return
        if (!MatrixSpec.isPhysicalLed(x, y)) return
        pixels[y * width + x] = brightness.coerceIn(0, MatrixSpec.MAX_BRIGHTNESS)
    }

    fun getPixel(x: Int, y: Int): Int {
        if (x !in 0 until width || y !in 0 until height) return 0
        return pixels[y * width + x]
    }

    fun drawRect(
        x: Int,
        y: Int,
        w: Int,
        h: Int,
        brightness: Int,
        filled: Boolean = true
    ) {
        if (w <= 0 || h <= 0) return
        val xEnd = x + w - 1
        val yEnd = y + h - 1
        for (py in y..yEnd) {
            for (px in x..xEnd) {
                if (filled || px == x || px == xEnd || py == y || py == yEnd) {
                    setPixel(px, py, brightness)
                }
            }
        }
    }

    fun drawLine(x0: Int, y0: Int, x1: Int, y1: Int, brightness: Int) {
        var cx = x0
        var cy = y0
        val dx = abs(x1 - x0)
        val dy = -abs(y1 - y0)
        val sx = if (x0 < x1) 1 else -1
        val sy = if (y0 < y1) 1 else -1
        var err = dx + dy
        while (true) {
            setPixel(cx, cy, brightness)
            if (cx == x1 && cy == y1) break
            val e2 = 2 * err
            if (e2 >= dy) {
                err += dy
                cx += sx
            }
            if (e2 <= dx) {
                err += dx
                cy += sy
            }
        }
    }

    fun drawProgressBar(
        x: Int,
        y: Int,
        w: Int,
        h: Int,
        progress: Float,
        brightness: Int = MatrixSpec.MAX_BRIGHTNESS
    ) {
        if (w <= 0 || h <= 0) return
        val clamped = progress.coerceIn(0f, 1f)
        drawRect(x, y, w, h, (brightness / 5).coerceAtLeast(16), filled = false)
        val innerW = (w - 2).coerceAtLeast(1)
        val fillW = (innerW * clamped).roundToInt()
        if (fillW > 0 && h >= 2) {
            val innerH = (h - 2).coerceAtLeast(1)
            val fy = if (h > 2) y + 1 else y
            val fx = if (w > 2) x + 1 else x
            drawRect(fx, fy, fillW, innerH, brightness, filled = true)
        }
    }

    fun drawBitmap20x15(bitmapPixels: IntArray) {
        val count = minOf(bitmapPixels.size, pixels.size)
        for (i in 0 until count) {
            val x = i % width
            val y = i / width
            setPixel(x, y, bitmapPixels[i])
        }
    }

    fun drawText(
        text: String,
        x: Int,
        y: Int,
        brightness: Int = MatrixSpec.MAX_BRIGHTNESS,
        font: FontSize = FontSize.SMALL_3X5
    ): Int {
        if (text.isEmpty()) return 0
        var cursorX = x
        val gw = font.glyphWidth
        val gh = font.glyphHeight
        for (ch in text) {
            val glyph = PixelFont.getGlyph(ch, font)
            for (row in 0 until gh) {
                val rowBits = glyph[row]
                for (col in 0 until gw) {
                    val mask = 1 shl (gw - 1 - col)
                    if ((rowBits and mask) != 0) {
                        setPixel(cursorX + col, y + row, brightness)
                    }
                }
            }
            cursorX += gw + font.spacing
        }
        return (cursorX - x - font.spacing).coerceAtLeast(0)
    }

    fun toHardwareFrame(): IntArray = pixels.toHardwareFrame()

    fun toLogicalGridCopy(): IntArray = pixels.copyOf()
}

/**
 * Desplazamiento horizontal suave (marquee) para texto sobre la matriz 20x15.
 */
class MarqueeScroller(
    private val text: String,
    private val font: FontSize = FontSize.SMALL_3X5,
    private val pixelsPerSecond: Float = 10f,
    private val gapPixels: Int = 8
) {
    private var offsetPx: Float = 0f

    val textWidthPx: Int = if (text.isEmpty()) {
        0
    } else {
        text.length * (font.glyphWidth + font.spacing) - font.spacing
    }

    fun reset() {
        offsetPx = 0f
    }

    fun advance(deltaMs: Long) {
        if (textWidthPx <= 0) return
        val cycle = textWidthPx + gapPixels
        offsetPx = (offsetPx + (pixelsPerSecond * deltaMs / 1000f)) % cycle.toFloat()
    }

    fun draw(
        canvas: MatrixCanvas,
        y: Int,
        brightness: Int = MatrixSpec.MAX_BRIGHTNESS
    ) {
        if (text.isEmpty()) return
        if (textWidthPx <= canvas.width) {
            val centeredX = (canvas.width - textWidthPx) / 2
            canvas.drawText(text, centeredX, y, brightness, font)
            return
        }
        val cycle = textWidthPx + gapPixels
        val startX = -offsetPx.roundToInt()
        canvas.drawText(text, startX, y, brightness, font)
        canvas.drawText(text, startX + cycle, y, brightness, font)
    }
}
