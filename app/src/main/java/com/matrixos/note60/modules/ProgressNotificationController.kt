package com.matrixos.note60.modules

import android.app.Notification
import android.util.Log
import com.matrixos.note60.data.MatrixPreferences
import com.matrixos.note60.engine.FontSize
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToInt

private data class TrackedProgressItem(
    val key: String,
    val packageName: String,
    val isTimer: Boolean,
    val progress01: Float,
    val targetEndMs: Long,
    val updatedAtMs: Long
)

/**
 * Monitor de Barras de Progreso en Vivo (Prioridad 70):
 * - Detecta descargas con progreso determinado y temporizadores/alarmas activos.
 * - Al llegar al 100% o finalizar, muestra animación de check (✓) por 3s.
 */
class ProgressNotificationController(
    private val preferences: MatrixPreferences,
    private val notificationHub: NotificationHub,
    private val matrixEngine: MatrixEngine
) {
    companion object {
        private const val TAG = "ProgressNotifCtrl"
        private const val LAYER_ID = "live_progress"
        private const val CHECK_LAYER_ID = "live_progress_done"
        private const val CHECK_DURATION_MS = 3000L
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var eventJob: Job? = null
    private var timerTickJob: Job? = null
    private var testJob: Job? = null

    private val tracked = ConcurrentHashMap<String, TrackedProgressItem>()
    private val timerInitialDurationMs = ConcurrentHashMap<String, Long>()
    private val completedRecently = ConcurrentHashMap<String, Long>()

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
        timerTickJob = scope.launch {
            while (isActive) {
                delay(1000L)
                if (tracked.values.any { it.isTimer }) {
                    renderActiveProgress()
                }
            }
        }
    }

    fun stop() {
        started = false
        eventJob?.cancel()
        timerTickJob?.cancel()
        testJob?.cancel()
        eventJob = null
        timerTickJob = null
        testJob = null
        tracked.clear()
        timerInitialDurationMs.clear()
        matrixEngine.removeLayer(LAYER_ID)
        matrixEngine.removeLayer(CHECK_LAYER_ID)
    }

    fun triggerTestProgress() {
        testJob?.cancel()
        testJob = scope.launch {
            val steps = 20
            for (i in 0..steps) {
                val p = i.toFloat() / steps.toFloat()
                pushProgressLayer(p)
                delay(160L)
            }
            matrixEngine.removeLayer(LAYER_ID)
            showCheckmarkLayer()
        }
    }

    private fun handlePosted(payload: NotificationPayload) {
        val settings = preferences.settings.value
        if (!settings.progressNotificationsEnabled || notificationHub.isQuietHoursActive()) return
        if (!matchesPackageFilter(payload.packageName, settings.progressPackageFilter)) return

        val now = System.currentTimeMillis()
        // 1) Progreso estándar determinado
        if (settings.progressIncludeDownloads &&
            payload.progressMax > 0 &&
            payload.progress >= 0 &&
            !payload.progressIndeterminate
        ) {
            val ratio = (payload.progress.toFloat() / payload.progressMax.toFloat()).coerceIn(0f, 1f)
            if (ratio >= 1f) {
                tracked.remove(payload.key)
                if (markCompletedIfNew(payload.key, now)) {
                    showCheckmarkLayer()
                }
            } else {
                tracked[payload.key] = TrackedProgressItem(
                    key = payload.key,
                    packageName = payload.packageName,
                    isTimer = false,
                    progress01 = ratio,
                    targetEndMs = 0L,
                    updatedAtMs = now
                )
            }
            renderActiveProgress()
            return
        }

        // 2) Temporizador / cronómetro regresivo (DeskClock Google / Transsion / Reloj)
        val looksLikeClock = payload.packageName.contains("deskclock", ignoreCase = true) ||
            payload.packageName.contains("clock", ignoreCase = true) ||
            payload.category == Notification.CATEGORY_ALARM
        if (settings.progressIncludeTimers &&
            payload.showChronometer &&
            looksLikeClock &&
            payload.whenMs > now
        ) {
            val remaining = (payload.whenMs - now).coerceAtLeast(1000L)
            val total = timerInitialDurationMs.getOrPut(payload.key) { remaining }
                .coerceAtLeast(remaining)
            timerInitialDurationMs[payload.key] = total
            val ratio = (1f - (remaining.toFloat() / total.toFloat())).coerceIn(0f, 0.99f)
            tracked[payload.key] = TrackedProgressItem(
                key = payload.key,
                packageName = payload.packageName,
                isTimer = true,
                progress01 = ratio,
                targetEndMs = payload.whenMs,
                updatedAtMs = now
            )
            renderActiveProgress()
            return
        }

        if (tracked.remove(payload.key) != null) {
            renderActiveProgress()
        }
    }

    private fun handleRemoved(payload: NotificationPayload) {
        val prev = tracked.remove(payload.key)
        timerInitialDurationMs.remove(payload.key)
        if (prev != null) {
            val now = System.currentTimeMillis()
            val nearDone = (!prev.isTimer && prev.progress01 >= 0.85f) ||
                (prev.isTimer && prev.targetEndMs in 1L..(now + 2000L))
            if (nearDone && markCompletedIfNew(payload.key, now)) {
                showCheckmarkLayer()
            }
            renderActiveProgress()
        }
    }

    private fun markCompletedIfNew(key: String, nowMs: Long): Boolean {
        val prev = completedRecently[key]
        if (prev != null && (nowMs - prev) < 4000L) return false
        completedRecently[key] = nowMs
        if (completedRecently.size > 32) {
            completedRecently.entries.removeIf { (nowMs - it.value) > 30_000L }
        }
        return true
    }

    private fun matchesPackageFilter(pkg: String, filterRaw: String): Boolean {
        if (filterRaw.isBlank()) return true
        val tokens = filterRaw.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return true
        return tokens.any { pkg.contains(it, ignoreCase = true) }
    }

    private fun renderActiveProgress() {
        val settings = preferences.settings.value
        if (!started || !settings.progressNotificationsEnabled || notificationHub.isQuietHoursActive()) {
            matrixEngine.removeLayer(LAYER_ID)
            return
        }
        val latest = tracked.values.maxByOrNull { it.updatedAtMs }
        if (latest == null) {
            matrixEngine.removeLayer(LAYER_ID)
            return
        }

        val currentProgress = if (latest.isTimer && latest.targetEndMs > 0L) {
            val now = System.currentTimeMillis()
            val total = timerInitialDurationMs[latest.key]?.coerceAtLeast(1000L) ?: 60_000L
            val rem = (latest.targetEndMs - now).coerceAtLeast(0L)
            if (rem == 0L && markCompletedIfNew(latest.key, now)) {
                tracked.remove(latest.key)
                showCheckmarkLayer()
                matrixEngine.removeLayer(LAYER_ID)
                return
            }
            (1f - (rem.toFloat() / total.toFloat())).coerceIn(0f, 1f)
        } else {
            latest.progress01
        }
        pushProgressLayer(currentProgress)
    }

    private fun pushProgressLayer(progress01: Float) {
        if (matrixEngine.hasActiveManualMode()) return
        val pct = (progress01 * 100f).roundToInt().coerceIn(0, 100)
        val label = String.format(Locale.US, "%d%%", pct)
        matrixEngine.setLayer(
            MatrixLayer(
                id = LAYER_ID,
                displayName = "Progreso ($label)",
                priority = MatrixEngine.PRIORITY_ACTIVE_TASK_PROGRESS,
                targetFps = 6
            ) { canvas, _ ->
                val x = ((canvas.width - (label.length * 4 - 1)) / 2).coerceAtLeast(1)
                canvas.drawText(label, x, 2, 255, FontSize.SMALL_3X5)
                canvas.drawProgressBar(2, 9, 16, 4, progress01, 255)
            }
        )
    }

    private fun showCheckmarkLayer() {
        if (matrixEngine.hasActiveManualMode()) return
        val start = System.currentTimeMillis()
        Log.d(TAG, "Progress complete -> showing checkmark animation")
        matrixEngine.setLayer(
            MatrixLayer(
                id = CHECK_LAYER_ID,
                displayName = "Completado",
                priority = MatrixEngine.PRIORITY_ACTIVE_TASK_PROGRESS,
                ttlMs = CHECK_DURATION_MS,
                targetFps = 16,
                createdAtMs = start
            ) { canvas, now ->
                val elapsed = (now - start).coerceAtLeast(0L)
                val grow = (elapsed.toFloat() / 650f).coerceIn(0.1f, 1f)
                PixelIcons.drawCheckmark(canvas, progress01 = grow, brightness = 255)
            }
        )
    }
}
