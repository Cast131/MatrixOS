package com.matrixos.note60.modules

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.provider.Settings
import android.util.Log
import com.matrixos.note60.data.AodSkin
import com.matrixos.note60.data.MatrixPreferences
import com.matrixos.note60.engine.FontSize
import com.matrixos.note60.engine.MatrixCanvas
import com.matrixos.note60.engine.MatrixEngine
import com.matrixos.note60.engine.MatrixLayer
import com.matrixos.note60.service.DevicePostureMonitor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.util.Calendar
import java.util.Locale
import kotlin.math.roundToInt

private enum class AodWidgetPage {
    CLOCK,
    DATE,
    BATTERY,
    WEATHER
}

/**
 * Reloj AOD Adaptativo (Prioridad 10):
 * - 4 skins de reloj + rotación por sacudida/toque (Fecha -> Batería -> Clima -> Reloj).
 * - Dibuja punto testigo 2x2 fijo en esquina inferior izquierda si hay notificaciones sin leer.
 */
class AodController(
    context: Context,
    private val preferences: MatrixPreferences,
    private val postureMonitor: DevicePostureMonitor,
    private val matrixEngine: MatrixEngine,
    private val hasUnreadNotification: StateFlow<Boolean>
) {
    companion object {
        private const val TAG = "AodController"
        private const val LAYER_ID = "aod_clock"
        private const val WIDGET_HOLD_MS = 4000L
    }

    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private var monitorJob: Job? = null
    private var gestureJob: Job? = null
    private var tickJob: Job? = null

    @Volatile
    private var widgetPage = AodWidgetPage.CLOCK

    @Volatile
    private var widgetExpiresAtMs = 0L

    @Volatile
    private var cachedWeatherText: String? = null

    @Volatile
    private var active = false

    fun start() {
        if (active) return
        active = true
        cachedWeatherText = readSystemWeatherText()

        monitorJob = scope.launch {
            combine(preferences.settings, postureMonitor.posture) { settings, snapshot ->
                settings to snapshot
            }.collect { (settings, snapshot) ->
                val show = postureMonitor.shouldActivateAod(settings, snapshot)
                if (show) {
                    pushOrUpdateLayer(settings.aodSkin)
                } else {
                    widgetPage = AodWidgetPage.CLOCK
                    matrixEngine.removeLayer(LAYER_ID)
                }
            }
        }

        gestureJob = scope.launch {
            postureMonitor.quickGestures.collect { now ->
                val settings = preferences.settings.value
                if (!postureMonitor.shouldActivateAod(settings)) return@collect
                cachedWeatherText = readSystemWeatherText()
                widgetPage = nextWidgetPage(widgetPage, hasWeather = cachedWeatherText != null)
                widgetExpiresAtMs = if (widgetPage == AodWidgetPage.CLOCK) 0L else now + WIDGET_HOLD_MS
            }
        }

        tickJob = scope.launch {
            while (isActive) {
                delay(1000L)
                val now = System.currentTimeMillis()
                if (widgetPage != AodWidgetPage.CLOCK && now >= widgetExpiresAtMs) {
                    widgetPage = AodWidgetPage.CLOCK
                }
                val settings = preferences.settings.value
                if (postureMonitor.shouldActivateAod(settings)) {
                    pushOrUpdateLayer(settings.aodSkin)
                }
            }
        }
    }

    fun stop() {
        active = false
        monitorJob?.cancel()
        gestureJob?.cancel()
        tickJob?.cancel()
        monitorJob = null
        gestureJob = null
        tickJob = null
        matrixEngine.removeLayer(LAYER_ID)
    }

    private fun nextWidgetPage(current: AodWidgetPage, hasWeather: Boolean): AodWidgetPage {
        return when (current) {
            AodWidgetPage.CLOCK -> AodWidgetPage.DATE
            AodWidgetPage.DATE -> AodWidgetPage.BATTERY
            AodWidgetPage.BATTERY -> if (hasWeather) AodWidgetPage.WEATHER else AodWidgetPage.CLOCK
            AodWidgetPage.WEATHER -> AodWidgetPage.CLOCK
        }
    }

    private fun pushOrUpdateLayer(skin: AodSkin) {
        matrixEngine.setLayer(
            MatrixLayer(
                id = LAYER_ID,
                displayName = "Reloj",
                priority = MatrixEngine.PRIORITY_AOD,
                targetFps = 2
            ) { canvas, now ->
                if (widgetPage != AodWidgetPage.CLOCK && now >= widgetExpiresAtMs) {
                    widgetPage = AodWidgetPage.CLOCK
                }
                when (widgetPage) {
                    AodWidgetPage.CLOCK -> renderClock(canvas, skin, now)
                    AodWidgetPage.DATE -> renderDateWidget(canvas)
                    AodWidgetPage.BATTERY -> renderBatteryWidget(canvas)
                    AodWidgetPage.WEATHER -> renderWeatherWidget(canvas)
                }
                if (hasUnreadNotification.value) {
                    // Punto testigo 2x2 fijo en esquina libre inferior izquierda (sin parpadeo)
                    canvas.drawRect(0, 11, 2, 2, 130, filled = true)
                }
            }
        )
    }

    private fun renderClock(canvas: MatrixCanvas, skin: AodSkin, nowMs: Long) {
        val cal = Calendar.getInstance()
        val hour = cal.get(Calendar.HOUR_OF_DAY)
        val minute = cal.get(Calendar.MINUTE)
        val second = cal.get(Calendar.SECOND)
        val blink = ((nowMs / 500L) % 2L) == 0L

        when (skin) {
            AodSkin.DIGITAL_LARGE -> {
                val hh = String.format(Locale.US, "%02d", hour)
                val mm = String.format(Locale.US, "%02d", minute)
                // Dos dígitos 3x5 cada uno (7px) + ':' + dos dígitos (7px) -> centrado en 20px
                canvas.drawText(hh, 1, 4, 255, FontSize.SMALL_3X5)
                if (blink) {
                    canvas.setPixel(9, 5, 220)
                    canvas.setPixel(9, 7, 220)
                }
                canvas.drawText(mm, 11, 4, 255, FontSize.SMALL_3X5)
                // Pequeño indicador inferior de segundos
                val secX = 2 + ((second * 15) / 59)
                canvas.setPixel(secX, 13, 140)
            }

            AodSkin.COMPACT_SECONDS -> {
                val hhmm = String.format(Locale.US, "%02d%s%02d", hour, if (blink) ":" else " ", minute)
                canvas.drawText(hhmm, 2, 1, 255, FontSize.SMALL_3X5)
                val ss = String.format(Locale.US, "%02dS", second)
                canvas.drawText(ss, 4, 8, 175, FontSize.SMALL_3X5)
                canvas.drawProgressBar(2, 14, 16, 1, second / 59f, 180)
            }

            AodSkin.VERTICAL -> {
                val hh = String.format(Locale.US, "%02d", hour)
                val mm = String.format(Locale.US, "%02d", minute)
                canvas.drawText(hh, 6, 1, 255, FontSize.SMALL_3X5)
                // Separador horizontal tenue pulsante
                val sepBri = if (blink) 180 else 70
                canvas.drawLine(6, 7, 13, 7, sepBri)
                canvas.drawText(mm, 6, 9, 255, FontSize.SMALL_3X5)
            }

            AodSkin.BINARY_DOTS -> {
                // 6 columnas BCD: H1, H0, M1, M0, S1, S0 (4 bits de abajo hacia arriba)
                val digits = intArrayOf(
                    hour / 10, hour % 10,
                    minute / 10, minute % 10,
                    second / 10, second % 10
                )
                val colXs = intArrayOf(2, 5, 9, 12, 15, 18)
                for (i in digits.indices) {
                    val d = digits[i]
                    val cx = colXs[i]
                    for (bit in 0..3) {
                        val py = 11 - bit * 3
                        val on = ((d ushr bit) and 1) == 1
                        val bri = if (on) 255 else 24
                        canvas.drawRect(cx, py, 2, 2, bri, filled = true)
                    }
                }
            }
        }
    }

    private fun renderDateWidget(canvas: MatrixCanvas) {
        val cal = Calendar.getInstance()
        val day = cal.get(Calendar.DAY_OF_MONTH)
        val month = cal.get(Calendar.MONTH) + 1
        val text = String.format(Locale.US, "%02d/%02d", day, month)
        canvas.drawText("FECHA", 1, 1, 130, FontSize.SMALL_3X5)
        canvas.drawText(text, 1, 8, 255, FontSize.SMALL_3X5)
    }

    private fun renderBatteryWidget(canvas: MatrixCanvas) {
        val pct = readBatteryPercent()
        val text = String.format(Locale.US, "%d%%", pct)
        canvas.drawText("BAT", 4, 1, 130, FontSize.SMALL_3X5)
        canvas.drawText(text, 3, 7, 255, FontSize.SMALL_3X5)
        canvas.drawProgressBar(2, 13, 16, 2, pct / 100f, 220)
    }

    private fun renderWeatherWidget(canvas: MatrixCanvas) {
        val weather = cachedWeatherText ?: return renderDateWidget(canvas)
        canvas.drawText("CLIMA", 1, 1, 140, FontSize.SMALL_3X5)
        canvas.drawText(weather.take(5), 2, 8, 255, FontSize.SMALL_3X5)
    }

    private fun readBatteryPercent(): Int {
        val intent = appContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        return if (level >= 0 && scale > 0) ((level * 100) / scale).coerceIn(0, 100) else 0
    }

    private fun readSystemWeatherText(): String? {
        return try {
            val raw = Settings.System.getString(
                appContext.contentResolver,
                "tran_led_weather_lighting_setting"
            )?.trim()
            if (raw.isNullOrEmpty() || raw == "null") return null
            if (raw.startsWith("{")) {
                val json = JSONObject(raw)
                if (json.has("temperature")) {
                    val temp = json.optDouble("temperature", Double.NaN)
                    if (!temp.isNaN()) {
                        val unit = if (json.optBoolean("unitC", true)) "C" else "F"
                        return "${temp.roundToInt()}$unit"
                    }
                }
                return null
            }
            raw.takeIf { it.length <= 8 }
        } catch (e: Throwable) {
            Log.w(TAG, "Failed to read or parse tran_led_weather_lighting_setting", e)
            null
        }
    }
}
