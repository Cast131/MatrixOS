package com.matrixos.note60.modules

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import androidx.core.content.ContextCompat
import com.matrixos.note60.data.MatrixPreferences
import com.matrixos.note60.engine.FontSize
import com.matrixos.note60.engine.MatrixEngine
import com.matrixos.note60.engine.MatrixLayer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin

data class ChargingTelemetry(
    val isPlugged: Boolean = false,
    val percent: Int = 0,
    val currentMa: Float = 0f,
    val voltageMv: Int = 0,
    val watts: Float = 0f,
    val limitReached: Boolean = false
)

/**
 * Monitor de Carga Real (Prioridad 50):
 * - Escucha ACTION_BATTERY_CHANGED + polling cada 2s mientras está conectado.
 * - Normaliza µA vs mA a mA reales y calcula W = (|mA| * mV) / 1_000_000f.
 * - Barra de progreso + alternancia entre XX% y XXW + alarma pulsante "MAX" al alcanzar el límite.
 */
class ChargingMonitorController(
    context: Context,
    private val preferences: MatrixPreferences,
    private val matrixEngine: MatrixEngine
) {
    companion object {
        private const val TAG = "ChargingMonitor"
        private const val LAYER_ID = "charging_monitor"
        private const val POLL_INTERVAL_MS = 2000L
        private const val LIMIT_NOTICE_MS = 6000L
    }

    private val appContext = context.applicationContext
    private val batteryManager = appContext.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
    private val vibrator: Vibrator? = run {
        val vm = appContext.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
        vm?.defaultVibrator
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val _telemetry = MutableStateFlow(ChargingTelemetry())
    val telemetry: StateFlow<ChargingTelemetry> = _telemetry.asStateFlow()

    @Volatile
    private var active = false

    private var pollJob: Job? = null
    private var prefsJob: Job? = null

    @Volatile
    private var limitAlertVibratedForSession = false

    @Volatile
    private var limitNoticeShownUntilMs = 0L

    @Volatile
    private var limitNoticeDismissedForSession = false

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            refreshFromIntent(intent)
        }
    }

    fun start() {
        if (active) return
        active = true
        val sticky = ContextCompat.registerReceiver(
            appContext,
            batteryReceiver,
            IntentFilter(Intent.ACTION_BATTERY_CHANGED),
            ContextCompat.RECEIVER_EXPORTED
        )
        refreshFromIntent(sticky)

        pollJob = scope.launch {
            while (isActive) {
                delay(POLL_INTERVAL_MS)
                if (_telemetry.value.isPlugged) {
                    val intent = appContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                    refreshFromIntent(intent)
                }
            }
        }

        prefsJob = scope.launch {
            preferences.settings.collect {
                updateLayer(_telemetry.value)
            }
        }
    }

    fun stop() {
        active = false
        pollJob?.cancel()
        prefsJob?.cancel()
        pollJob = null
        prefsJob = null
        try {
            appContext.unregisterReceiver(batteryReceiver)
        } catch (e: Throwable) {
            Log.w(TAG, "Error unregistering batteryReceiver", e)
        }
        matrixEngine.removeLayer(LAYER_ID)
    }

    private fun refreshFromIntent(intent: Intent?) {
        if (intent == null) return
        val plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
        val percent = if (level >= 0) ((level * 100) / scale).coerceIn(0, 100) else _telemetry.value.percent

        val rawVoltage = intent.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0)
        val voltageMv = when {
            rawVoltage <= 0 -> 0
            rawVoltage < 100 -> rawVoltage * 1000 // Si viniera en V
            else -> rawVoltage
        }

        val rawCurrent = batteryManager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
        val currentMa = normalizeCurrentToMa(rawCurrent)
        val watts = if (voltageMv > 0) (abs(currentMa) * voltageMv) / 1_000_000f else 0f

        val settings = preferences.settings.value
        val atFullOrLimit = plugged && (percent >= 100 || percent >= settings.chargeLimitPercent)
        val resetThreshold = (minOf(97, settings.chargeLimitPercent - 3)).coerceAtLeast(0)

        if (!plugged || percent < resetThreshold) {
            limitAlertVibratedForSession = false
            limitNoticeDismissedForSession = false
            limitNoticeShownUntilMs = 0L
        } else if (atFullOrLimit && !limitNoticeDismissedForSession && limitNoticeShownUntilMs == 0L) {
            limitNoticeShownUntilMs = System.currentTimeMillis() + LIMIT_NOTICE_MS
        }

        val snapshot = ChargingTelemetry(
            isPlugged = plugged,
            percent = percent,
            currentMa = currentMa,
            voltageMv = voltageMv,
            watts = watts,
            limitReached = atFullOrLimit
        )
        _telemetry.value = snapshot
        updateLayer(snapshot)

        if (atFullOrLimit && settings.chargingMonitorEnabled && settings.chargeLimitVibrate) {
            if (!limitAlertVibratedForSession) {
                limitAlertVibratedForSession = true
                vibrateBrief()
            }
        }
    }

    private fun normalizeCurrentToMa(raw: Int): Float {
        if (raw == Int.MIN_VALUE || raw == 0) return 0f
        // En Android estándar BATTERY_PROPERTY_CURRENT_NOW viene en µA (~500_000 - 10_000_000 µA).
        // Algunos kernels devuelven mA (~500 - 8000 mA). Normalizamos valores > 20_000 como µA.
        val absVal = abs(raw.toLong())
        return if (absVal > 20_000L) raw / 1000f else raw.toFloat()
    }

    private fun vibrateBrief() {
        try {
            vibrator?.vibrate(
                VibrationEffect.createOneShot(180L, VibrationEffect.DEFAULT_AMPLITUDE)
            )
        } catch (e: Throwable) {
            Log.w(TAG, "Failed triggering charge limit vibration", e)
        }
    }

    private fun updateLayer(state: ChargingTelemetry) {
        val settings = preferences.settings.value
        if (!active || !settings.chargingMonitorEnabled || !state.isPlugged) {
            matrixEngine.removeLayer(LAYER_ID)
            return
        }
        val now = System.currentTimeMillis()
        if (state.limitReached) {
            if (limitNoticeDismissedForSession || (limitNoticeShownUntilMs > 0L && now >= limitNoticeShownUntilMs)) {
                limitNoticeDismissedForSession = true
                matrixEngine.removeLayer(LAYER_ID)
                return
            }
        }
        if (matrixEngine.hasActiveManualMode()) return

        matrixEngine.setLayer(
            MatrixLayer(
                id = LAYER_ID,
                displayName = "Carga de batería",
                priority = MatrixEngine.PRIORITY_CHARGE,
                ttlMs = if (state.limitReached && limitNoticeShownUntilMs > now) (limitNoticeShownUntilMs - now) else null,
                targetFps = if (state.limitReached) 6 else 2
            ) { canvas, frameNow ->
                if (state.limitReached) {
                    val pulse = (90 + 165 * ((sin(frameNow / 150.0) + 1.0) / 2.0)).roundToInt()
                    canvas.drawRect(1, 0, 18, 15, pulse / 2, filled = false)
                    canvas.drawText(if (state.percent >= 100) "100" else "MAX", 4, 2, pulse, FontSize.SMALL_3X5)
                    val pctText = String.format(Locale.US, "%d%%", state.percent)
                    canvas.drawText(pctText, 3, 9, 255, FontSize.SMALL_3X5)
                } else {
                    val phase = (frameNow / 2500L) % 2L
                    val label = if (phase == 0L || state.watts < 0.5f) {
                        String.format(Locale.US, "%d%%", state.percent)
                    } else {
                        String.format(Locale.US, "%dW", state.watts.roundToInt().coerceAtLeast(1))
                    }
                    val x = ((canvas.width - (label.length * 4 - 1)) / 2).coerceAtLeast(1)
                    canvas.drawText(label, x, 2, 255, FontSize.SMALL_3X5)
                    canvas.drawProgressBar(2, 9, 16, 4, state.percent / 100f, 255)
                }
            }
        )
    }
}
