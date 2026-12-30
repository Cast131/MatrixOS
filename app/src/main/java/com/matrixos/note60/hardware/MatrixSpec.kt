package com.matrixos.note60.hardware

/**
 * Especificación física del Active Matrix Display del Infinix NOTE 60 Pro.
 */
object MatrixSpec {
    const val WIDTH = 20
    const val HEIGHT = 15
    const val LOGICAL_PIXELS = WIDTH * HEIGHT // 300
    const val LED_COUNT = 288
    const val FRAME_PACKET_SIZE = 290

    const val HEADER_CMD_MATRIX_REALTIME = 3
    const val HEADER_HW_NOTE60 = 2
    const val MAX_BRIGHTNESS = 255

    val OFF_COMMAND: IntArray = intArrayOf(0, 2, 0, 0, 0, 0, 0, 0)

    fun brightnessCommand(brightness: Int): IntArray =
        intArrayOf(2, 1, 14, 0, brightness.coerceIn(0, MAX_BRIGHTNESS), 0, 0, 0)

    /**
     * Devuelve true si la coordenada (x, y) corresponde a un LED físico existente.
     * Excluye las 12 esquinas recortadas:
     * - Filas 0 y 14: columnas 2..17
     * - Filas 1 y 13: columnas 1..18
     * - Filas 2..12: columnas 0..19
     */
    fun isPhysicalLed(x: Int, y: Int): Boolean {
        if (x !in 0 until WIDTH || y !in 0 until HEIGHT) return false
        return when (y) {
            0, 14 -> x in 2..17
            1, 13 -> x in 1..18
            else -> true
        }
    }

    /** Mapeo precalculado: índice lógico (y * 20 + x) -> índice LED físico (0..287) o -1. */
    val GRID_TO_LED_INDEX: IntArray = IntArray(LOGICAL_PIXELS) { -1 }.also { map ->
        var ledIdx = 0
        for (y in 0 until HEIGHT) {
            for (x in 0 until WIDTH) {
                if (isPhysicalLed(x, y)) {
                    map[y * WIDTH + x] = ledIdx++
                }
            }
        }
        check(ledIdx == LED_COUNT) { "Expected $LED_COUNT LEDs, got $ledIdx" }
    }

    /**
     * Convierte una grilla lógica 20x15 (300 enteros) al paquete de hardware IntArray(290):
     * out[0] = 3, out[1] = 2, out[2..289] = 288 valores 0..255 fila por fila.
     */
    fun IntArray.toHardwareFrame(): IntArray {
        if (size == FRAME_PACKET_SIZE && this[0] == HEADER_CMD_MATRIX_REALTIME && this[1] == HEADER_HW_NOTE60) {
            return IntArray(FRAME_PACKET_SIZE) { i ->
                if (i < 2) this[i] else this[i].coerceIn(0, MAX_BRIGHTNESS)
            }
        }
        val out = IntArray(FRAME_PACKET_SIZE)
        out[0] = HEADER_CMD_MATRIX_REALTIME
        out[1] = HEADER_HW_NOTE60
        for (y in 0 until HEIGHT) {
            for (x in 0 until WIDTH) {
                val logicalIdx = y * WIDTH + x
                val ledIdx = GRID_TO_LED_INDEX[logicalIdx]
                if (ledIdx >= 0) {
                    val value = if (logicalIdx < size) this[logicalIdx] else 0
                    out[2 + ledIdx] = value.coerceIn(0, MAX_BRIGHTNESS)
                }
            }
        }
        return out
    }

    /** Convierte un arreglo de 288 LEDs físicos (orden hardware) a la grilla lógica 20x15 (300). */
    fun leds288ToLogicalGrid(pixels288: IntArray): IntArray {
        val grid = IntArray(LOGICAL_PIXELS)
        for (i in 0 until LOGICAL_PIXELS) {
            val ledIdx = GRID_TO_LED_INDEX[i]
            if (ledIdx >= 0 && ledIdx < pixels288.size) {
                grid[i] = pixels288[ledIdx].coerceIn(0, MAX_BRIGHTNESS)
            }
        }
        return grid
    }

    /** Convierte un paquete de hardware IntArray(290), 288 LEDs o grilla 20x15 a una grilla lógica de 300 enteros. */
    fun toLogicalGrid(input: IntArray): IntArray {
        if (input.size == LED_COUNT) {
            return leds288ToLogicalGrid(input)
        }
        if (input.size == LOGICAL_PIXELS) {
            return IntArray(LOGICAL_PIXELS) { idx ->
                if (GRID_TO_LED_INDEX[idx] >= 0) input[idx].coerceIn(0, MAX_BRIGHTNESS) else 0
            }
        }
        val grid = IntArray(LOGICAL_PIXELS)
        if (input.size >= FRAME_PACKET_SIZE) {
            for (i in 0 until LOGICAL_PIXELS) {
                val ledIdx = GRID_TO_LED_INDEX[i]
                if (ledIdx >= 0) {
                    grid[i] = input[2 + ledIdx].coerceIn(0, MAX_BRIGHTNESS)
                }
            }
        }
        return grid
    }
}
