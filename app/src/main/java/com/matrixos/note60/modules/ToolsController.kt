package com.matrixos.note60.modules

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.VibrationEffect
import android.os.VibratorManager
import android.util.Log
import com.matrixos.note60.data.MatrixPreferences
import com.matrixos.note60.engine.FontSize
import com.matrixos.note60.engine.MatrixCanvas
import com.matrixos.note60.engine.MatrixEngine
import com.matrixos.note60.engine.MatrixLayer
import com.matrixos.note60.hardware.MatrixSpec
import com.matrixos.note60.hardware.TiltInputMapper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

enum class ActiveTool(val label: String) {
    NONE("Ninguna"),
    POMODORO("Pomodoro"),
    COMPASS("Brújula"),
    BUBBLE_LEVEL("Nivel burbuja"),
    DICE_COIN("Dado / Moneda"),
    TALLY("Contador"),
    BREATHING("Respiración")
}

enum class BreathingPreset(val label: String, val inSec: Int, val hold1Sec: Int, val outSec: Int, val hold2Sec: Int) {
    BOX_4444("Box 4-4-4-4", 4, 4, 4, 4),
    RELAX_478("4-7-8", 4, 7, 8, 0)
}

data class ToolsUiState(
    val activeTool: ActiveTool = ActiveTool.NONE,
    val pomodoroFocusMin: Int = 25,
    val pomodoroBreakMin: Int = 5,
    val pomodoroRemainingSec: Int = 25 * 60,
    val pomodoroIsFocus: Boolean = true,
    val pomodoroRunning: Boolean = false,
    val compassDegrees: Int = 0,
    val levelTiltX: Float = 0f,
    val levelTiltY: Float = 0f,
    val isLevelCentered: Boolean = false,
    val isCoinMode: Boolean = false,
    val diceResult: String = "6",
    val isRolling: Boolean = false,
    val tallyCount: Int = 0,
    val tallyTiltEnabled: Boolean = true,
    val breathingPreset: BreathingPreset = BreathingPreset.BOX_4444,
    val breathingPhaseLabel: String = "IN"
)

/**
 * Herramientas Interactivas con sensores y LEDs (Prioridad 90):
 * Pomodoro, Brújula, Nivel de burbuja, Dado/Cara o Cruz, Contador Tally y Guía de respiración.
 */
class ToolsController(
    context: Context,
    preferences: MatrixPreferences,
    private val matrixEngine: MatrixEngine
) : SensorEventListener {

    companion object {
        private const val TAG = "ToolsController"
        private const val LAYER_ID = "extras_tool"
    }

    private val appContext = context.applicationContext
    private val sensorManager = appContext.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val vibrator = (appContext.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val rotationSensor: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
    private val accelSensor: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

    var onWillStart: (() -> Unit)? = null

    private val _state = MutableStateFlow(ToolsUiState())
    val state: StateFlow<ToolsUiState> = _state.asStateFlow()

    val isTallyActive: Boolean
        get() = _state.value.activeTool == ActiveTool.TALLY

    private var pomodoroJob: Job? = null
    private var rollJob: Job? = null
    private var pomodoroAlertUntilMs: Long = 0L

    private var lastAccelMag: Float = 9.81f
    private var hasLastMag = false
    private var lastShakeAtMs = 0L
    private var lastTiltStepAtMs = 0L

    private val rotationMatrix = FloatArray(9)
    private val remappedRotationMatrix = FloatArray(9)
    private val orientationAngles = FloatArray(3)
    private val tiltMapper = TiltInputMapper(preferences, alpha = 0.25f, deadzone = 0.12f)

    init {
        matrixEngine.registerManualStopHandler(LAYER_ID) {
            stopToolInternalOnly()
        }
    }

    fun startTool(tool: ActiveTool) {
        if (tool == ActiveTool.NONE) {
            stopTool()
            return
        }
        onWillStart?.invoke()
        unregisterSensors()
        _state.update { it.copy(activeTool = tool) }
        registerSensorsFor(tool)
        pushLayerFor(tool)
    }

    fun stopTool() {
        stopToolInternalOnly()
        matrixEngine.stopManualMode(LAYER_ID)
    }

    private fun stopToolInternalOnly() {
        pomodoroJob?.cancel()
        pomodoroJob = null
        rollJob?.cancel()
        rollJob = null
        unregisterSensors()
        _state.update {
            it.copy(
                activeTool = ActiveTool.NONE,
                pomodoroRunning = false,
                isRolling = false
            )
        }
    }

    // --- 1. Pomodoro ---
    fun setPomodoroConfig(focusMin: Int, breakMin: Int) {
        val f = focusMin.coerceIn(1, 90)
        val b = breakMin.coerceIn(1, 45)
        _state.update { s ->
            val nextRem = if (!s.pomodoroRunning) {
                (if (s.pomodoroIsFocus) f else b) * 60
            } else s.pomodoroRemainingSec
            s.copy(pomodoroFocusMin = f, pomodoroBreakMin = b, pomodoroRemainingSec = nextRem)
        }
    }

    fun startOrPausePomodoro() {
        val cur = _state.value
        if (cur.activeTool != ActiveTool.POMODORO) {
            startTool(ActiveTool.POMODORO)
        }
        if (cur.pomodoroRunning && cur.activeTool == ActiveTool.POMODORO) {
            pomodoroJob?.cancel()
            _state.update { it.copy(pomodoroRunning = false) }
            return
        }
        _state.update { it.copy(pomodoroRunning = true) }
        pomodoroJob?.cancel()
        pomodoroJob = scope.launch {
            while (isActive && _state.value.activeTool == ActiveTool.POMODORO && _state.value.pomodoroRunning) {
                delay(1000L)
                val s = _state.value
                if (s.pomodoroRemainingSec > 1) {
                    _state.update { it.copy(pomodoroRemainingSec = s.pomodoroRemainingSec - 1) }
                } else {
                    vibrateShort()
                    pomodoroAlertUntilMs = System.currentTimeMillis() + 3000L
                    val nextFocus = !s.pomodoroIsFocus
                    val nextSec = (if (nextFocus) s.pomodoroFocusMin else s.pomodoroBreakMin) * 60
                    _state.update {
                        it.copy(pomodoroIsFocus = nextFocus, pomodoroRemainingSec = nextSec)
                    }
                }
            }
        }
    }

    fun resetPomodoro() {
        pomodoroJob?.cancel()
        _state.update { s ->
            s.copy(
                pomodoroRunning = false,
                pomodoroIsFocus = true,
                pomodoroRemainingSec = s.pomodoroFocusMin * 60
            )
        }
        pomodoroAlertUntilMs = 0L
    }

    // --- 4. Dado / Moneda ---
    fun setCoinMode(isCoin: Boolean) {
        _state.update {
            it.copy(
                isCoinMode = isCoin,
                diceResult = if (isCoin) "C" else "6"
            )
        }
    }

    fun rollDiceOrCoin() {
        if (_state.value.activeTool != ActiveTool.DICE_COIN) {
            startTool(ActiveTool.DICE_COIN)
        }
        rollJob?.cancel()
        _state.update { it.copy(isRolling = true) }
        rollJob = scope.launch {
            val isCoin = _state.value.isCoinMode
            val steps = 10
            repeat(steps) {
                val tmp = if (isCoin) {
                    if (Random.nextBoolean()) "C" else "X"
                } else {
                    Random.nextInt(1, 7).toString()
                }
                _state.update { it.copy(diceResult = tmp) }
                delay(95L)
            }
            val finalVal = if (isCoin) {
                if (Random.nextBoolean()) "C" else "X"
            } else {
                Random.nextInt(1, 7).toString()
            }
            _state.update { it.copy(diceResult = finalVal, isRolling = false) }
            vibrateShort()
        }
    }

    // --- 5. Contador Tally ---
    fun adjustTally(delta: Int) {
        _state.update { it.copy(tallyCount = (it.tallyCount + delta).coerceIn(-999, 9999)) }
    }

    fun resetTally() {
        _state.update { it.copy(tallyCount = 0) }
    }

    fun setTallyTiltEnabled(enabled: Boolean) {
        _state.update { it.copy(tallyTiltEnabled = enabled) }
    }

    fun handleVolumeKey(isUp: Boolean): Boolean {
        if (_state.value.activeTool != ActiveTool.TALLY) return false
        adjustTally(if (isUp) 1 else -1)
        return true
    }

    // --- 6. Guía de respiración ---
    fun setBreathingPreset(preset: BreathingPreset) {
        _state.update { it.copy(breathingPreset = preset) }
        if (_state.value.activeTool == ActiveTool.BREATHING) {
            pushLayerFor(ActiveTool.BREATHING)
        }
    }

    private fun registerSensorsFor(tool: ActiveTool) {
        try {
            when (tool) {
                ActiveTool.COMPASS -> rotationSensor?.let {
                    sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
                }
                ActiveTool.BUBBLE_LEVEL -> accelSensor?.let {
                    sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
                }
                ActiveTool.DICE_COIN, ActiveTool.TALLY -> accelSensor?.let {
                    sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL)
                }
                else -> Unit
            }
        } catch (e: Throwable) {
            Log.w(TAG, "Error registering sensor for $tool", e)
        }
    }

    private fun unregisterSensors() {
        try {
            sensorManager.unregisterListener(this)
        } catch (e: Throwable) {
            Log.w(TAG, "Error unregistering sensors", e)
        }
        hasLastMag = false
        tiltMapper.reset()
    }

    override fun onSensorChanged(event: SensorEvent) {
        val tool = _state.value.activeTool
        val now = System.currentTimeMillis()
        when (event.sensor.type) {
            Sensor.TYPE_ROTATION_VECTOR -> if (tool == ActiveTool.COMPASS) {
                val deg = TiltInputMapper.computeCompassAzimuthDegrees(
                    rotationVector = event.values,
                    rotationMatrix = rotationMatrix,
                    remappedMatrix = remappedRotationMatrix,
                    orientationAngles = orientationAngles
                )
                _state.update { it.copy(compassDegrees = deg) }
            }

            Sensor.TYPE_ACCELEROMETER -> {
                val ax = event.values[0]
                val ay = event.values[1]
                val az = event.values[2]
                val mapped = tiltMapper.mapAccelerometer(ax, ay)
                when (tool) {
                    ActiveTool.BUBBLE_LEVEL -> {
                        val centered = abs(mapped.rawFilteredX) < 0.35f && abs(mapped.rawFilteredY) < 0.35f
                        _state.update { it.copy(levelTiltX = mapped.x, levelTiltY = mapped.y, isLevelCentered = centered) }
                    }
                    ActiveTool.DICE_COIN -> {
                        val mag = sqrt(ax * ax + ay * ay + az * az)
                        if (hasLastMag && abs(mag - lastAccelMag) > 4.6f && now - lastShakeAtMs > 1300L) {
                            lastShakeAtMs = now
                            rollDiceOrCoin()
                        }
                        lastAccelMag = mag
                        hasLastMag = true
                    }
                    ActiveTool.TALLY -> if (_state.value.tallyTiltEnabled && now - lastTiltStepAtMs > 750L) {
                        if (mapped.x > 5.0f) {
                            lastTiltStepAtMs = now
                            adjustTally(1)
                        } else if (mapped.x < -5.0f) {
                            lastTiltStepAtMs = now
                            adjustTally(-1)
                        }
                    }
                    else -> Unit
                }
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    private fun pushLayerFor(tool: ActiveTool) {
        val fps = when (tool) {
            ActiveTool.POMODORO -> 2
            ActiveTool.COMPASS -> 12
            ActiveTool.BUBBLE_LEVEL -> 15
            ActiveTool.DICE_COIN -> 16
            ActiveTool.TALLY -> 4
            ActiveTool.BREATHING -> 16
            ActiveTool.NONE -> return
        }
        val startedAt = System.currentTimeMillis()
        val label = when (tool) {
            ActiveTool.DICE_COIN -> if (_state.value.isCoinMode) "Moneda" else "Dado"
            else -> tool.label
        }
        matrixEngine.activateExclusiveManual(
            MatrixLayer(
                id = LAYER_ID,
                displayName = label,
                priority = MatrixEngine.PRIORITY_MANUAL_EXCLUSIVE,
                targetFps = fps,
                createdAtMs = startedAt
            ) { canvas, now ->
                when (_state.value.activeTool) {
                    ActiveTool.POMODORO -> renderPomodoro(canvas, now)
                    ActiveTool.COMPASS -> renderCompass(canvas)
                    ActiveTool.BUBBLE_LEVEL -> renderBubbleLevel(canvas)
                    ActiveTool.DICE_COIN -> renderDiceCoin(canvas)
                    ActiveTool.TALLY -> renderTally(canvas)
                    ActiveTool.BREATHING -> renderBreathing(canvas, now - startedAt)
                    ActiveTool.NONE -> Unit
                }
            }
        )
    }

    private fun renderPomodoro(canvas: MatrixCanvas, nowMs: Long) {
        val s = _state.value
        if (nowMs < pomodoroAlertUntilMs) {
            val pulse = if (((nowMs / 220L) % 2L) == 0L) 255 else 70
            canvas.drawRect(1, 1, 18, 13, pulse, filled = false)
            canvas.drawText(if (s.pomodoroIsFocus) "FOCO" else "PAUSA", 2, 5, 255, FontSize.SMALL_3X5)
            return
        }
        val totalSec = ((if (s.pomodoroIsFocus) s.pomodoroFocusMin else s.pomodoroBreakMin) * 60).coerceAtLeast(1)
        val progress = (1f - s.pomodoroRemainingSec.toFloat() / totalSec.toFloat()).coerceIn(0f, 1f)
        val mins = s.pomodoroRemainingSec / 60
        val secs = s.pomodoroRemainingSec % 60
        val label = if (mins > 0) "${mins}M" else "${secs}S"
        val phaseChar = if (s.pomodoroIsFocus) "F" else "D"
        canvas.drawText(phaseChar, 2, 2, 140, FontSize.SMALL_3X5)
        val labelX = (canvas.width - (label.length * 4 - 1) - 2).coerceAtLeast(6)
        canvas.drawText(label, labelX, 2, 255, FontSize.SMALL_3X5)
        if (s.pomodoroRunning && ((nowMs / 500L) % 2L) == 0L) {
            canvas.setPixel(18, 2, 220)
        }
        canvas.drawProgressBar(2, 9, 16, 4, progress, 255)
    }

    private fun renderCompass(canvas: MatrixCanvas) {
        val deg = _state.value.compassDegrees
        // El norte magnético relativo al frente del teléfono está en -deg
        val rad = Math.toRadians((-deg).toDouble())
        val cx = 9.5
        val cy = 7.5
        val dx = sin(rad)
        val dy = -cos(rad)
        // Dibujar flecha desde cola a punta
        val tailX = (cx - dx * 4.0).roundToInt()
        val tailY = (cy - dy * 4.0).roundToInt()
        val tipX = (cx + dx * 5.2).roundToInt()
        val tipY = (cy + dy * 5.2).roundToInt()
        canvas.drawLine(tailX, tailY, tipX, tipY, 200)
        canvas.setPixel(tipX, tipY, 255)
        // Puntas laterales de flecha
        val perpX = -dy
        val perpY = dx
        val wing1X = (cx + dx * 2.5 + perpX * 2.0).roundToInt()
        val wing1Y = (cy + dy * 2.5 + perpY * 2.0).roundToInt()
        val wing2X = (cx + dx * 2.5 - perpX * 2.0).roundToInt()
        val wing2Y = (cy + dy * 2.5 - perpY * 2.0).roundToInt()
        canvas.drawLine(tipX, tipY, wing1X, wing1Y, 255)
        canvas.drawLine(tipX, tipY, wing2X, wing2Y, 255)
        // Marca 'N' pequeña fija arriba derecha
        canvas.drawText("N", 16, 1, 140, FontSize.SMALL_3X5)
    }

    private fun renderBubbleLevel(canvas: MatrixCanvas) {
        val s = _state.value
        val ringBri = if (s.isLevelCentered) 220 else 65
        // Mira central 6x7
        canvas.drawRect(7, 4, 6, 7, ringBri, filled = false)
        // Burbuja 2x2 usando los ejes ya normalizados por TiltInputMapper
        val bx = (9f + (s.levelTiltX * 1.6f)).roundToInt().coerceIn(2, 16)
        val by = (7f + (s.levelTiltY * 1.3f)).roundToInt().coerceIn(1, 12)
        canvas.drawRect(bx, by, 2, 2, 255, filled = true)
    }

    private fun renderDiceCoin(canvas: MatrixCanvas) {
        val s = _state.value
        val borderBri = if (s.isRolling) 120 else 190
        canvas.drawRect(2, 1, 16, 13, borderBri, filled = false)
        if (s.isCoinMode) {
            canvas.drawText(s.diceResult, 8, 4, 255, FontSize.STANDARD_5X7)
            return
        }
        val num = s.diceResult.toIntOrNull() ?: 6
        val dots = when (num) {
            1 -> listOf(9 to 7)
            2 -> listOf(6 to 4, 13 to 10)
            3 -> listOf(6 to 4, 9 to 7, 13 to 10)
            4 -> listOf(6 to 4, 13 to 4, 6 to 10, 13 to 10)
            5 -> listOf(6 to 4, 13 to 4, 9 to 7, 6 to 10, 13 to 10)
            else -> listOf(6 to 3, 13 to 3, 6 to 7, 13 to 7, 6 to 11, 13 to 11)
        }
        dots.forEach { (dx, dy) ->
            canvas.drawRect(dx, dy, 2, 2, 255, filled = true)
        }
    }

    private fun renderTally(canvas: MatrixCanvas) {
        val text = _state.value.tallyCount.toString()
        val font = if (text.length <= 3) FontSize.STANDARD_5X7 else FontSize.SMALL_3X5
        val w = text.length * (font.glyphWidth + font.spacing) - font.spacing
        val x = ((canvas.width - w) / 2).coerceAtLeast(1)
        val y = ((canvas.height - font.glyphHeight) / 2).coerceAtLeast(1)
        canvas.drawRect(1, 1, 18, 13, 36, filled = false)
        canvas.drawText(text, x, y, 255, font)
    }

    private fun renderBreathing(canvas: MatrixCanvas, elapsedMs: Long) {
        val preset = _state.value.breathingPreset
        val totalMs = (preset.inSec + preset.hold1Sec + preset.outSec + preset.hold2Sec) * 1000L
        val posMs = elapsedMs % totalMs.coerceAtLeast(1000L)
        val inEnd = preset.inSec * 1000L
        val h1End = inEnd + preset.hold1Sec * 1000L
        val outEnd = h1End + preset.outSec * 1000L

        val (scale, phase) = when {
            posMs < inEnd -> (posMs.toFloat() / inEnd.coerceAtLeast(1)) to "IN"
            posMs < h1End -> 1f to "MANT"
            posMs < outEnd -> (1f - (posMs - h1End).toFloat() / (outEnd - h1End).coerceAtLeast(1)) to "OUT"
            else -> 0f to "PAUS"
        }
        if (_state.value.breathingPhaseLabel != phase) {
            _state.update { it.copy(breathingPhaseLabel = phase) }
        }
        val radius = 1.4f + scale * 5.8f
        val cx = 9.5f
        val cy = 7.0f
        for (y in 0 until MatrixSpec.HEIGHT) {
            for (x in 0 until MatrixSpec.WIDTH) {
                if (!MatrixSpec.isPhysicalLed(x, y)) continue
                val d = sqrt((x - cx) * (x - cx) + (y - cy) * (y - cy))
                if (d <= radius + 0.8f) {
                    val edgeFactor = (1f - ((d / (radius + 0.8f)) * 0.55f)).coerceIn(0.15f, 1f)
                    val bri = ((80 + scale * 175f) * edgeFactor).roundToInt().coerceIn(0, 255)
                    canvas.setPixel(x, y, bri)
                }
            }
        }
    }

    private fun vibrateShort() {
        try {
            vibrator?.vibrate(VibrationEffect.createOneShot(140L, VibrationEffect.DEFAULT_AMPLITUDE))
        } catch (e: Throwable) {
            Log.w(TAG, "Vibration failed", e)
        }
    }
}
