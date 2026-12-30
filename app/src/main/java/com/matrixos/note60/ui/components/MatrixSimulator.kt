package com.matrixos.note60.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import com.matrixos.note60.hardware.MatrixSpec
import com.matrixos.note60.ui.theme.BorderSubtle
import kotlin.math.min

/**
 * Simulador y lienzo táctil LED 20x15 fiel al recorte físico de 288 LEDs del NOTE 60 Pro.
 */
@Composable
fun MatrixSimulator20x15(
    logicalGrid: IntArray,
    modifier: Modifier = Modifier,
    interactive: Boolean = false,
    showCutoutGuides: Boolean = interactive,
    onCellInteract: ((x: Int, y: Int) -> Unit)? = null
) {
    val latestCallback by rememberUpdatedState(onCellInteract)

    fun mapOffsetToCell(pos: Offset, widthPx: Float, heightPx: Float): Pair<Int, Int>? {
        if (widthPx <= 0f || heightPx <= 0f) return null
        val cellW = widthPx / MatrixSpec.WIDTH
        val cellH = heightPx / MatrixSpec.HEIGHT
        val x = (pos.x / cellW).toInt().coerceIn(0, MatrixSpec.WIDTH - 1)
        val y = (pos.y / cellH).toInt().coerceIn(0, MatrixSpec.HEIGHT - 1)
        return if (MatrixSpec.isPhysicalLed(x, y)) x to y else null
    }

    val touchModifier = if (interactive && onCellInteract != null) {
        Modifier
            .pointerInput(Unit) {
                detectTapGestures { offset ->
                    mapOffsetToCell(offset, size.width.toFloat(), size.height.toFloat())
                        ?.let { (x, y) -> latestCallback?.invoke(x, y) }
                }
            }
            .pointerInput(Unit) {
                var lastCell: Pair<Int, Int>? = null
                detectDragGestures(
                    onDragStart = { offset ->
                        val cell = mapOffsetToCell(offset, size.width.toFloat(), size.height.toFloat())
                        lastCell = cell
                        cell?.let { (x, y) -> latestCallback?.invoke(x, y) }
                    },
                    onDragEnd = { lastCell = null },
                    onDragCancel = { lastCell = null },
                    onDrag = { change, _ ->
                        change.consume()
                        val cell = mapOffsetToCell(change.position, size.width.toFloat(), size.height.toFloat())
                        if (cell != null && cell != lastCell) {
                            lastCell = cell
                            latestCallback?.invoke(cell.first, cell.second)
                        }
                    }
                )
            }
    } else {
        Modifier
    }

    Canvas(
        modifier = modifier
            .fillMaxWidth()
            .aspectRatio(MatrixSpec.WIDTH.toFloat() / MatrixSpec.HEIGHT.toFloat())
            .clip(RoundedCornerShape(16.dp))
            .background(Color(0xFF05070A))
            .border(1.dp, BorderSubtle, RoundedCornerShape(16.dp))
            .padding(8.dp)
            .then(touchModifier)
    ) {
        val cellW = size.width / MatrixSpec.WIDTH
        val cellH = size.height / MatrixSpec.HEIGHT
        val baseRadius = min(cellW, cellH) * 0.34f

        for (y in 0 until MatrixSpec.HEIGHT) {
            for (x in 0 until MatrixSpec.WIDTH) {
                val center = Offset((x + 0.5f) * cellW, (y + 0.5f) * cellH)
                if (!MatrixSpec.isPhysicalLed(x, y)) {
                    if (showCutoutGuides) {
                        drawLine(
                            color = Color(0xFF1E2430),
                            start = Offset(center.x - baseRadius * 0.5f, center.y - baseRadius * 0.5f),
                            end = Offset(center.x + baseRadius * 0.5f, center.y + baseRadius * 0.5f),
                            strokeWidth = 1.2f
                        )
                        drawLine(
                            color = Color(0xFF1E2430),
                            start = Offset(center.x + baseRadius * 0.5f, center.y - baseRadius * 0.5f),
                            end = Offset(center.x - baseRadius * 0.5f, center.y + baseRadius * 0.5f),
                            strokeWidth = 1.2f
                        )
                    }
                    continue
                }

                val idx = y * MatrixSpec.WIDTH + x
                val raw = if (idx < logicalGrid.size) logicalGrid[idx].coerceIn(0, 255) else 0
                val norm = raw / 255f

                // Carcasa del LED apagado
                drawCircle(
                    color = Color(0xFF171C24),
                    radius = baseRadius,
                    center = center
                )

                if (raw > 0) {
                    // Halo exterior suave
                    drawCircle(
                        color = Color(0xFFF8FAFC).copy(alpha = (norm * 0.25f).coerceIn(0.04f, 0.28f)),
                        radius = baseRadius * 1.45f,
                        center = center
                    )
                    // Núcleo LED iluminado
                    drawCircle(
                        color = Color.White.copy(alpha = (0.18f + norm * 0.82f).coerceIn(0f, 1f)),
                        radius = baseRadius * 0.92f,
                        center = center
                    )
                } else if (interactive) {
                    drawCircle(
                        color = Color(0xFF283140),
                        radius = baseRadius,
                        center = center,
                        style = Stroke(width = 1f)
                    )
                }
            }
        }
    }
}
