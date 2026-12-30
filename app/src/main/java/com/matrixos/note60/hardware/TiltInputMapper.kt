package com.matrixos.note60.hardware

import android.hardware.SensorManager
import com.matrixos.note60.data.MatrixPreferences
import kotlin.math.abs
import kotlin.math.roundToInt

data class TiltVector(
    val x: Float,
    val y: Float,
    val rawFilteredX: Float,
    val rawFilteredY: Float
)

/**
 * Normalizador centralizado de sensores mirando la pantalla trasera de LEDs:
 *
 * Antes (ArcadeController): dx = -ax, dy = +ay
 * Después (TiltInputMapper, con invertX=false, invertY=false):
 * - Suavizado low-pass + zona muerta (deadzone).
 * - Mirando la parte trasera del teléfono:
 *   - Inclinar izquierda (ax < 0) -> dx < 0 (col decrece).
 *   - Inclinar derecha (ax > 0) -> dx > 0 (col aumenta).
 *   - Inclinar arriba/adelante -> dy < 0 (row decrece).
 *   - Inclinar abajo/atrás -> dy > 0 (row aumenta).
 */
class TiltInputMapper(
    private val preferences: MatrixPreferences,
    private val alpha: Float = 0.28f,
    private val deadzone: Float = 0.35f
) {
    private var filteredX = 0f
    private var filteredY = 0f
    private var hasSample = false

    fun reset() {
        filteredX = 0f
        filteredY = 0f
        hasSample = false
    }

    fun mapAccelerometer(ax: Float, ay: Float): TiltVector {
        if (!hasSample) {
            filteredX = ax
            filteredY = ay
            hasSample = true
        } else {
            filteredX += alpha * (ax - filteredX)
            filteredY += alpha * (ay - filteredY)
        }

        val cleanX = applyDeadzone(filteredX, deadzone)
        val cleanY = applyDeadzone(filteredY, deadzone)

        val settings = preferences.settings.value
        // Invertido respecto al anterior (-ax, +ay): base dx = +ax, dy = -ay
        var dx = cleanX
        var dy = -cleanY
        if (settings.invertTiltX) dx = -dx
        if (settings.invertTiltY) dy = -dy

        return TiltVector(
            x = dx,
            y = dy,
            rawFilteredX = filteredX,
            rawFilteredY = filteredY
        )
    }

    private fun applyDeadzone(value: Float, zone: Float): Float {
        val a = abs(value)
        if (a <= zone) return 0f
        return if (value > 0f) (a - zone) else -(a - zone)
    }

    companion object {
        /**
         * Calcula acimut (0..359°) corrigiendo cuando el teléfono está boca abajo (R[8] < 0)
         * para que la flecha de la brújula apunte al Norte real al mirar los LEDs traseros.
         */
        fun computeCompassAzimuthDegrees(
            rotationVector: FloatArray,
            rotationMatrix: FloatArray,
            remappedMatrix: FloatArray,
            orientationAngles: FloatArray
        ): Int {
            SensorManager.getRotationMatrixFromVector(rotationMatrix, rotationVector)
            val matrixToUse = if (rotationMatrix[8] < 0f) {
                // Pantalla hacia abajo -> eje Z trasero apunta hacia el usuario (-X, +Y)
                SensorManager.remapCoordinateSystem(
                    rotationMatrix,
                    SensorManager.AXIS_MINUS_X,
                    SensorManager.AXIS_Y,
                    remappedMatrix
                )
                remappedMatrix
            } else {
                rotationMatrix
            }
            SensorManager.getOrientation(matrixToUse, orientationAngles)
            return ((Math.toDegrees(orientationAngles[0].toDouble()) + 360.0) % 360.0).roundToInt()
        }
    }
}
