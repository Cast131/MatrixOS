package com.matrixos.note60.engine

import com.matrixos.note60.hardware.MatrixHardwareBridge
import com.matrixos.note60.hardware.MatrixSpec
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.sin

data class MatrixLayer(
    val id: String,
    val displayName: String = id,
    val priority: Int,
    val ttlMs: Long? = null,
    val targetFps: Int = 24,
    val createdAtMs: Long = System.currentTimeMillis(),
    val renderer: (canvas: MatrixCanvas, nowMs: Long) -> Unit
) {
    fun isExpired(nowMs: Long): Boolean = ttlMs != null && (nowMs - createdAtMs) >= ttlMs
}

/**
 * Motor central exclusivo (1 único dueño activo por frame):
 * - Cero superposición entre capas.
 * - Limpia el canvas y usa copias inmutables antes de emitir al simulador o hardware.
 * - Dwell mínimo (400 ms) para transiciones entre capas automáticas no críticas.
 * - Gestor exclusivo de modos manuales (MANUAL_EXCLUSIVE).
 */
class MatrixEngine(
    private val hardwareBridge: MatrixHardwareBridge
) {
    companion object {
        const val PRIORITY_AOD = 10
        const val PRIORITY_CHARGE = 50
        const val PRIORITY_ACTIVE_TASK_MEDIA = 80
        const val PRIORITY_ACTIVE_TASK_TICKER = 81
        const val PRIORITY_ACTIVE_TASK_PROGRESS = 82
        const val PRIORITY_ACTIVE_TASK_MAPS = 85
        const val PRIORITY_TRANSIENT_HUD = 120
        const val PRIORITY_TRANSIENT_NOTIF = 122
        const val PRIORITY_TRANSIENT_WEBHOOK = 125
        const val PRIORITY_MANUAL_EXCLUSIVE = 200

        // Aliases de compatibilidad semántica
        const val PRIORITY_IDLE = PRIORITY_AOD
        const val PRIORITY_MEDIA = PRIORITY_ACTIVE_TASK_MEDIA
        const val PRIORITY_MEDIA_TICKER = PRIORITY_ACTIVE_TASK_TICKER
        const val PRIORITY_PROGRESS = PRIORITY_ACTIVE_TASK_PROGRESS
        const val PRIORITY_MAPS = PRIORITY_ACTIVE_TASK_MAPS
        const val PRIORITY_NOTIFICATION = PRIORITY_TRANSIENT_NOTIF
        const val PRIORITY_TEST = PRIORITY_MANUAL_EXCLUSIVE
        const val PRIORITY_ALERT = PRIORITY_TRANSIENT_WEBHOOK

        private const val KEEP_ALIVE_MS = 1500L
        private const val IDLE_SLEEP_MS = 500L
        private const val NON_CRITICAL_DWELL_MS = 400L
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val layers = ConcurrentHashMap<String, MatrixLayer>()
    private val manualStopHandlers = ConcurrentHashMap<String, () -> Unit>()
    private val canvas = MatrixCanvas()
    private val wakeSignal = Channel<Unit>(Channel.CONFLATED)

    private val _currentLogicalGrid = MutableStateFlow(IntArray(MatrixSpec.LOGICAL_PIXELS))
    val currentLogicalGrid: StateFlow<IntArray> = _currentLogicalGrid.asStateFlow()

    private val _hardwareStreamingEnabled = MutableStateFlow(true)
    val hardwareStreamingEnabled: StateFlow<Boolean> = _hardwareStreamingEnabled.asStateFlow()

    private val _activeLayerId = MutableStateFlow<String?>(null)
    val activeLayerId: StateFlow<String?> = _activeLayerId.asStateFlow()

    private val _activeDisplayName = MutableStateFlow<String>("Apagada")
    val activeDisplayName: StateFlow<String> = _activeDisplayName.asStateFlow()

    private val _activeManualId = MutableStateFlow<String?>(null)
    val activeManualId: StateFlow<String?> = _activeManualId.asStateFlow()

    @Volatile
    private var lastSentFrame: IntArray? = null

    @Volatile
    private var lastSentAtMs: Long = 0L

    @Volatile
    private var activeOwnerId: String? = null

    @Volatile
    private var activeOwnerSinceMs: Long = 0L

    private var renderJob: Job? = null

    init {
        startRenderLoop()
    }

    fun registerManualStopHandler(id: String, onStop: () -> Unit) {
        manualStopHandlers[id] = onStop
    }

    fun hasActiveManualMode(): Boolean {
        val now = System.currentTimeMillis()
        return layers.values.any { it.priority >= PRIORITY_MANUAL_EXCLUSIVE && !it.isExpired(now) }
    }

    /**
     * Activa un modo MANUAL_EXCLUSIVE deteniendo primero cualquier otro modo manual anterior.
     */
    fun activateExclusiveManual(layer: MatrixLayer) {
        val manualLayer = if (layer.priority >= PRIORITY_MANUAL_EXCLUSIVE) {
            layer
        } else {
            layer.copy(priority = PRIORITY_MANUAL_EXCLUSIVE)
        }
        stopOtherManualModes(exceptId = manualLayer.id)
        layers[manualLayer.id] = manualLayer
        _activeManualId.value = manualLayer.id
        wakeSignal.trySend(Unit)
    }

    fun stopManualMode(specificId: String? = null) {
        if (specificId != null) {
            val removed = layers.remove(specificId)
            manualStopHandlers[specificId]?.invoke()
            if (_activeManualId.value == specificId || removed != null) {
                if (!hasActiveManualMode()) {
                    _activeManualId.value = null
                }
            }
        } else {
            stopOtherManualModes(exceptId = null)
            _activeManualId.value = null
        }
        wakeSignal.trySend(Unit)
    }

    private fun stopOtherManualModes(exceptId: String?) {
        val manualIds = layers.values
            .filter { it.priority >= PRIORITY_MANUAL_EXCLUSIVE && it.id != exceptId }
            .map { it.id }
        manualIds.forEach { id ->
            layers.remove(id)
            manualStopHandlers[id]?.invoke()
        }
        manualStopHandlers.keys.forEach { id ->
            if (id != exceptId && id == _activeManualId.value) {
                manualStopHandlers[id]?.invoke()
            }
        }
    }

    fun setHardwareStreamingEnabled(enabled: Boolean) {
        _hardwareStreamingEnabled.value = enabled
        if (!enabled) {
            lastSentFrame = null
            hardwareBridge.turnOff()
        } else {
            lastSentFrame = null
            wakeSignal.trySend(Unit)
        }
    }

    fun setLayer(layer: MatrixLayer) {
        // Las capas automáticas nunca pisan ni se encolan sobre un modo manual exclusivo
        if (layer.priority < PRIORITY_MANUAL_EXCLUSIVE && hasActiveManualMode()) {
            return
        }
        layers[layer.id] = layer
        wakeSignal.trySend(Unit)
    }

    fun removeLayer(id: String) {
        val removed = layers.remove(id)
        if (removed != null) {
            if (_activeManualId.value == id && !hasActiveManualMode()) {
                _activeManualId.value = null
            }
            wakeSignal.trySend(Unit)
        }
    }

    fun clearAllLayers() {
        stopOtherManualModes(exceptId = null)
        layers.clear()
        canvas.clear(0)
        activeOwnerId = null
        _activeManualId.value = null
        _activeLayerId.value = null
        _activeDisplayName.value = "Apagada"
        _currentLogicalGrid.value = IntArray(MatrixSpec.LOGICAL_PIXELS)
        lastSentFrame = null
        wakeSignal.trySend(Unit)
    }

    fun stopAndTurnOff() {
        stopOtherManualModes(exceptId = null)
        layers.clear()
        canvas.clear(0)
        activeOwnerId = null
        _activeManualId.value = null
        _activeLayerId.value = null
        _activeDisplayName.value = "Apagada"
        _currentLogicalGrid.value = IntArray(MatrixSpec.LOGICAL_PIXELS)
        lastSentFrame = null
        lastSentAtMs = 0L
        hardwareBridge.turnOff()
        wakeSignal.trySend(Unit)
    }

    fun triggerTestAnimation(durationMs: Long = 5000L) {
        val start = System.currentTimeMillis()
        val scroller = MarqueeScroller("NOTE 60 PRO", FontSize.SMALL_3X5, pixelsPerSecond = 11f)
        activateExclusiveManual(
            MatrixLayer(
                id = "test_pattern",
                displayName = "Prueba de LEDs",
                priority = PRIORITY_MANUAL_EXCLUSIVE,
                ttlMs = durationMs,
                targetFps = 22,
                createdAtMs = start
            ) { c, now ->
                val elapsed = (now - start).coerceAtLeast(0L)
                val pulse = (120 + 135 * ((sin(elapsed / 180.0) + 1.0) / 2.0)).toInt()
                c.drawRect(0, 0, MatrixSpec.WIDTH, MatrixSpec.HEIGHT, pulse / 2, filled = false)
                scroller.draw(c, y = 4, brightness = 255)
                scroller.advance(1000L / 22)
                val progress = (elapsed.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
                c.drawProgressBar(2, 11, 16, 3, progress, 255)
            }
        )
    }

    private fun startRenderLoop() {
        renderJob?.cancel()
        renderJob = scope.launch {
            while (isActive) {
                val frameStart = System.currentTimeMillis()
                val expiredIds = mutableListOf<String>()
                val active = mutableListOf<MatrixLayer>()
                for ((id, layer) in layers) {
                    if (layer.isExpired(frameStart)) {
                        expiredIds.add(id)
                    } else {
                        active.add(layer)
                    }
                }
                if (expiredIds.isNotEmpty()) {
                    expiredIds.forEach { id ->
                        layers.remove(id)
                        if (_activeManualId.value == id) {
                            _activeManualId.value = null
                        }
                    }
                }

                canvas.clear(0)
                val sleepMs: Long

                if (active.isNotEmpty()) {
                    val highest = active.maxWithOrNull(
                        compareBy<MatrixLayer> { it.priority }.thenBy { it.createdAtMs }
                    )!!

                    val prevOwner = activeOwnerId?.let { prevId -> active.firstOrNull { it.id == prevId } }
                    val winner = if (
                        prevOwner != null &&
                        prevOwner.id != highest.id &&
                        highest.priority < PRIORITY_TRANSIENT_HUD &&
                        (frameStart - activeOwnerSinceMs) < NON_CRITICAL_DWELL_MS
                    ) {
                        prevOwner
                    } else {
                        highest
                    }

                    val ownerChanged = winner.id != activeOwnerId
                    if (ownerChanged) {
                        activeOwnerId = winner.id
                        activeOwnerSinceMs = frameStart
                    }

                    _activeLayerId.value = winner.id
                    _activeDisplayName.value = winner.displayName

                    // Render exclusivo SOLO del dueño activo tras canvas.clear(0)
                    winner.renderer(canvas, frameStart)

                    val logicalCopy = canvas.toLogicalGridCopy().copyOf()
                    if (ownerChanged || !logicalCopy.contentEquals(_currentLogicalGrid.value)) {
                        _currentLogicalGrid.value = logicalCopy
                    }

                    if (_hardwareStreamingEnabled.value) {
                        val hwFrame = canvas.toHardwareFrame().copyOf()
                        val changed = ownerChanged || lastSentFrame == null || !hwFrame.contentEquals(lastSentFrame)
                        val keepAliveDue = (frameStart - lastSentAtMs) >= KEEP_ALIVE_MS
                        if (changed || keepAliveDue) {
                            hardwareBridge.sendFrame(hwFrame)
                            lastSentFrame = hwFrame
                            lastSentAtMs = frameStart
                        }
                    }

                    val effectiveFps = winner.targetFps.coerceIn(1, 30)
                    val intervalMs = (1000L / effectiveFps).coerceAtLeast(33L)
                    val renderTime = System.currentTimeMillis() - frameStart
                    sleepMs = (intervalMs - renderTime).coerceAtLeast(16L)
                } else {
                    if (activeOwnerId != null || _activeLayerId.value != null) {
                        activeOwnerId = null
                        _activeLayerId.value = null
                        _activeDisplayName.value = "Apagada"
                    }
                    if (_currentLogicalGrid.value.any { it != 0 } || lastSentFrame != null) {
                        _currentLogicalGrid.value = IntArray(MatrixSpec.LOGICAL_PIXELS)
                        lastSentFrame = null
                        lastSentAtMs = 0L
                        if (_hardwareStreamingEnabled.value) {
                            hardwareBridge.turnOff()
                        }
                    }
                    sleepMs = IDLE_SLEEP_MS
                }

                withTimeoutOrNull(sleepMs) {
                    wakeSignal.receive()
                }
            }
        }
    }
}
