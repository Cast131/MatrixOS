package com.matrixos.note60.modules

import android.util.Log
import com.matrixos.note60.data.MatrixPreferences
import com.matrixos.note60.engine.FontSize
import com.matrixos.note60.engine.MapManeuver
import com.matrixos.note60.engine.MatrixEngine
import com.matrixos.note60.engine.MatrixLayer
import com.matrixos.note60.engine.PixelIcons
import com.matrixos.note60.service.NotificationHub
import com.matrixos.note60.service.NotificationHubEvent
import com.matrixos.note60.service.NotificationPayload
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.text.Normalizer
import java.util.Locale

data class ParsedNavStep(
    val maneuver: MapManeuver,
    val compactDistance: String?
)

/**
 * Navegación Paso a Paso de Google Maps (Prioridad 85):
 * Parsea título/texto/subtexto en español o inglés y alterna flecha direccional <-> distancia.
 */
class MapsNavigationController(
    private val preferences: MatrixPreferences,
    private val notificationHub: NotificationHub,
    private val matrixEngine: MatrixEngine
) {
    companion object {
        private const val TAG = "MapsNavCtrl"
        const val MAPS_PACKAGE = "com.google.android.apps.maps"
        private const val LAYER_ID = "maps_navigation"
        private const val ARROW_PHASE_MS = 2200L
        private const val DIST_PHASE_MS = 1500L
        private const val TEST_DURATION_MS = 7400L

        private val DISTANCE_REGEX = Regex(
            """(\d+(?:[.,]\d+)?)\s*(kilometros?|km|metros?|m|pies|ft|millas?|mi)\b""",
            RegexOption.IGNORE_CASE
        )
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var eventJob: Job? = null
    private var prefsJob: Job? = null

    @Volatile
    private var activeNavKey: String? = null

    @Volatile
    private var started = false

    fun start() {
        if (started) return
        started = true
        eventJob = scope.launch {
            notificationHub.events.collect { ev ->
                when (ev) {
                    is NotificationHubEvent.Posted -> handlePosted(ev.payload)
                    is NotificationHubEvent.Removed -> handleRemoved(ev.payload)
                }
            }
        }
        prefsJob = scope.launch {
            preferences.settings.collect { settings ->
                if (!settings.mapsNavigationEnabled) {
                    activeNavKey = null
                    matrixEngine.removeLayer(LAYER_ID)
                }
            }
        }
    }

    fun stop() {
        started = false
        eventJob?.cancel()
        prefsJob?.cancel()
        eventJob = null
        prefsJob = null
        activeNavKey = null
        matrixEngine.removeLayer(LAYER_ID)
    }

    fun triggerTestManeuver(maneuver: MapManeuver, sampleDistance: String = "150 m") {
        val compact = extractCompactDistance(sampleDistance)
        showNavLayer(ParsedNavStep(maneuver, compact), ttlMs = TEST_DURATION_MS)
    }

    private fun handlePosted(payload: NotificationPayload) {
        if (payload.packageName != MAPS_PACKAGE) return
        val settings = preferences.settings.value
        if (!settings.mapsNavigationEnabled || notificationHub.isQuietHoursActive()) return

        val combined = listOf(payload.title, payload.text, payload.bigText, payload.subText)
            .filter { it.isNotBlank() }
            .joinToString(" · ")
        if (combined.isBlank()) return

        val step = parseNavigationText(combined) ?: return
        activeNavKey = payload.key
        Log.d(TAG, "Maps nav step: ${step.maneuver} dist=${step.compactDistance}")
        showNavLayer(step, ttlMs = null)
    }

    private fun handleRemoved(payload: NotificationPayload) {
        if (payload.packageName != MAPS_PACKAGE) return
        if (activeNavKey == payload.key || activeNavKey == null) {
            activeNavKey = null
            matrixEngine.removeLayer(LAYER_ID)
        }
    }

    fun parseNavigationText(rawText: String): ParsedNavStep? {
        val norm = normalizeAscii(rawText)
        val maneuver = when {
            containsAny(norm, "vuelta en u", "giro en u", "cambio de sentido", "u-turn", "u turn", "make a u") ->
                MapManeuver.U_TURN
            containsAny(norm, "rotonda", "glorieta", "roundabout", "rotary", "traffic circle") ->
                MapManeuver.ROUNDABOUT
            containsAny(norm, "leve a la izquierda", "ligeramente a la izquierda", "mantente a la izquierda", "gira a la izquierda levemente", "slight left", "keep left", "bear left") ->
                MapManeuver.SLIGHT_LEFT
            containsAny(norm, "leve a la derecha", "ligeramente a la derecha", "mantente a la derecha", "gira a la derecha levemente", "slight right", "keep right", "bear right") ->
                MapManeuver.SLIGHT_RIGHT
            containsAny(norm, "izquierda", "turn left", "left onto", "left toward") ->
                MapManeuver.LEFT
            containsAny(norm, "derecha", "turn right", "right onto", "right toward") ->
                MapManeuver.RIGHT
            containsAny(norm, "llegaste", "tu destino", "destino a la", "has llegado", "arrived", "destination") ->
                MapManeuver.ARRIVE
            containsAny(norm, "recto", "sigue derecho", "continua", "hacia el", "straight", "continue", "head north", "head south", "head east", "head west") ->
                MapManeuver.STRAIGHT
            else -> null
        } ?: return null

        val dist = extractCompactDistance(norm)
        return ParsedNavStep(maneuver = maneuver, compactDistance = dist)
    }

    private fun extractCompactDistance(text: String): String? {
        val norm = normalizeAscii(text)
        val m = DISTANCE_REGEX.find(norm) ?: return null
        val numRaw = m.groupValues[1].replace(',', '.')
        val unitRaw = m.groupValues[2].lowercase(Locale.US)
        val unitChar = when {
            unitRaw.startsWith("km") || unitRaw.startsWith("kilo") -> "K"
            unitRaw == "m" || unitRaw.startsWith("metro") -> "M"
            unitRaw == "ft" || unitRaw.startsWith("pie") -> "F"
            unitRaw == "mi" || unitRaw.startsWith("milla") -> "MI"
            else -> ""
        }
        val compactNum = if (numRaw.endsWith(".0")) numRaw.dropLast(2) else numRaw
        return "$compactNum$unitChar".take(5)
    }

    private fun showNavLayer(step: ParsedNavStep, ttlMs: Long?) {
        if (ttlMs == null && matrixEngine.hasActiveManualMode()) return
        val start = System.currentTimeMillis()
        val cycleMs = ARROW_PHASE_MS + DIST_PHASE_MS
        matrixEngine.setLayer(
            MatrixLayer(
                id = LAYER_ID,
                displayName = "Maps: ${step.maneuver.label}",
                priority = MatrixEngine.PRIORITY_ACTIVE_TASK_MAPS,
                ttlMs = ttlMs,
                targetFps = 8,
                createdAtMs = start
            ) { canvas, now ->
                val elapsed = (now - start).coerceAtLeast(0L)
                val dist = step.compactDistance
                val inArrowPhase = dist.isNullOrBlank() || (elapsed % cycleMs) < ARROW_PHASE_MS
                if (inArrowPhase) {
                    PixelIcons.drawMapManeuver(canvas, step.maneuver, brightness = 255)
                } else {
                    canvas.drawRect(2, 1, 16, 1, 110, filled = true)
                    val textW = dist.length * 4 - 1
                    val x = ((canvas.width - textW) / 2).coerceAtLeast(1)
                    canvas.drawText(dist, x, 5, 255, FontSize.SMALL_3X5)
                    canvas.drawRect(2, 13, 16, 1, 110, filled = true)
                }
            }
        )
    }

    private fun normalizeAscii(s: String): String {
        val decomposed = Normalizer.normalize(s, Normalizer.Form.NFD)
        return decomposed.replace(Regex("\\p{InCombiningDiacriticalMarks}+"), "").lowercase(Locale.US)
    }

    private fun containsAny(text: String, vararg tokens: String): Boolean =
        tokens.any { text.contains(it) }
}
