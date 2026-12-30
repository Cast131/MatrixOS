package com.matrixos.note60.modules

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaMetadata
import android.media.audiofx.Visualizer
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import com.matrixos.note60.data.MatrixPreferences
import com.matrixos.note60.data.VisualizerMode
import com.matrixos.note60.engine.FontSize
import com.matrixos.note60.engine.MarqueeScroller
import com.matrixos.note60.engine.MatrixCanvas
import com.matrixos.note60.engine.MatrixEngine
import com.matrixos.note60.engine.MatrixLayer
import com.matrixos.note60.hardware.MatrixSpec
import com.matrixos.note60.service.MatrixNotificationListenerService
import com.matrixos.note60.service.NotificationHub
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
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Visualizador de Audio Universal (Prioridad 60, targetFps=20) + Ticker de pista (Prioridad 65, 2.5s):
 * - Usa Visualizer(0) global (Spotify, YouTube, navegador, reproductores locales).
 * - Libera la capa tras 2000ms de silencio para devolver el control al AOD.
 */
class AudioVisualizerController(
    context: Context,
    private val preferences: MatrixPreferences,
    private val matrixEngine: MatrixEngine
) {
    companion object {
        private const val TAG = "AudioVisCtrl"
        private const val VIS_LAYER_ID = "audio_visualizer"
        private const val TICKER_LAYER_ID = "media_track_ticker"
        private const val SILENCE_TIMEOUT_MS = 2000L
        private const val TRACK_TICKER_TTL_MS = 2500L
    }

    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val mediaSessionManager =
        appContext.getSystemService(Context.MEDIA_SESSION_SERVICE) as? MediaSessionManager

    private val listenerComponent = ComponentName(appContext, MatrixNotificationListenerService::class.java)

    private val _hasPermission = MutableStateFlow(checkRecordAudioPermission())
    val hasPermission: StateFlow<Boolean> = _hasPermission.asStateFlow()

    private val _isRunning = MutableStateFlow(false)
    val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

    private val _isDemoRunning = MutableStateFlow(false)
    val isDemoRunning: StateFlow<Boolean> = _isDemoRunning.asStateFlow()

    private val _isSilent = MutableStateFlow(false)
    val isSilent: StateFlow<Boolean> = _isSilent.asStateFlow()

    private val _currentTrackTitle = MutableStateFlow<String?>(null)
    val currentTrackTitle: StateFlow<String?> = _currentTrackTitle.asStateFlow()

    private val _errorMessage = MutableStateFlow<String?>(null)
    val errorMessage: StateFlow<String?> = _errorMessage.asStateFlow()

    private var captureJob: Job? = null
    private var demoJob: Job? = null
    private var visualizer: Visualizer? = null

    private val smoothedBands = FloatArray(10)
    private val peakBands = FloatArray(10)
    private val waveSamples = FloatArray(MatrixSpec.WIDTH)

    @Volatile
    private var bassEnergy: Float = 0f

    @Volatile
    private var sessionMonitorRegistered = false

    private var lastAnnouncedTrack: String? = null
    private val activeControllers = mutableListOf<MediaController>()

    private val controllerCallback = object : MediaController.Callback() {
        override fun onMetadataChanged(metadata: MediaMetadata?) {
            handleMetadata(metadata)
        }
    }

    private val sessionsChangedListener = MediaSessionManager.OnActiveSessionsChangedListener { controllers ->
        syncControllers(controllers.orEmpty())
    }

    fun refreshPermission(): Boolean {
        val granted = checkRecordAudioPermission()
        _hasPermission.value = granted
        return granted
    }

    private fun checkRecordAudioPermission(): Boolean =
        ContextCompat.checkSelfPermission(appContext, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    fun startBackgroundTracking() {
        startSessionTickerMonitor()
        if (preferences.settings.value.visualizerEnabled) {
            startVisualizer()
        }
    }

    fun stopAll() {
        stopVisualizer()
        stopSessionTickerMonitor()
        demoJob?.cancel()
        demoJob = null
        _isDemoRunning.value = false
    }

    fun setVisualizerEnabled(enabled: Boolean) {
        preferences.update { it.copy(visualizerEnabled = enabled) }
        if (enabled) {
            startSessionTickerMonitor()
            startVisualizer()
        } else {
            stopVisualizer()
        }
    }

    fun startVisualizer() {
        if (!refreshPermission()) {
            _errorMessage.value = "Falta permiso RECORD_AUDIO para capturar salida de audio"
            return
        }
        if (captureJob?.isActive == true) return
        _errorMessage.value = null

        captureJob = scope.launch {
            val created = initNativeVisualizer()
            if (!created) {
                _isRunning.value = false
                return@launch
            }
            _isRunning.value = true
            var silentSinceMs = 0L
            var layerActive = false
            val captureSize = visualizer?.captureSize ?: 512
            val fftBuf = ByteArray(captureSize)
            val waveBuf = ByteArray(captureSize)

            try {
                while (isActive && preferences.settings.value.visualizerEnabled) {
                    val vis = visualizer ?: break
                    val fftStatus = try {
                        vis.getFft(fftBuf)
                    } catch (e: Throwable) {
                        Log.w(TAG, "getFft failed", e)
                        Visualizer.ERROR
                    }
                    val waveStatus = try {
                        vis.getWaveForm(waveBuf)
                    } catch (e: Throwable) {
                        Log.w(TAG, "getWaveForm failed", e)
                        Visualizer.ERROR
                    }

                    if (fftStatus != Visualizer.SUCCESS && waveStatus != Visualizer.SUCCESS) {
                        delay(150L)
                        continue
                    }

                    val sens = preferences.settings.value.visualizerSensitivity
                    val now = System.currentTimeMillis()
                    val energy = updateAnalysisBuffers(fftBuf, waveBuf, sens)

                    if (energy < 0.045f) {
                        if (silentSinceMs == 0L) silentSinceMs = now
                        if (now - silentSinceMs >= SILENCE_TIMEOUT_MS) {
                            if (layerActive) {
                                layerActive = false
                                matrixEngine.removeLayer(VIS_LAYER_ID)
                            }
                            _isSilent.value = true
                            delay(180L)
                            continue
                        }
                    } else {
                        silentSinceMs = 0L
                        _isSilent.value = false
                    }

                    if (!layerActive) {
                        layerActive = true
                        pushVisualizerLayer(isDemo = false)
                    }
                    delay(50L) // 20 FPS
                }
            } finally {
                _isRunning.value = false
                _isSilent.value = false
                if (!_isDemoRunning.value) {
                    matrixEngine.removeLayer(VIS_LAYER_ID)
                }
                releaseNativeVisualizer()
            }
        }
    }

    fun stopVisualizer() {
        captureJob?.cancel()
        captureJob = null
        _isRunning.value = false
        _isSilent.value = false
        if (!_isDemoRunning.value) {
            matrixEngine.removeLayer(VIS_LAYER_ID)
        }
        releaseNativeVisualizer()
    }

    fun triggerDemo(durationMs: Long = 5000L) {
        demoJob?.cancel()
        _errorMessage.value = null
        _isDemoRunning.value = true
        _isSilent.value = false
        pushVisualizerLayer(isDemo = true)

        demoJob = scope.launch {
            val start = System.currentTimeMillis()
            try {
                while (isActive && (System.currentTimeMillis() - start) < durationMs) {
                    val t = (System.currentTimeMillis() - start) / 1000f
                    val sens = preferences.settings.value.visualizerSensitivity
                    val beat = ((sin(t * 2f * PI.toFloat() * 2.1f) + 1f) * 0.5f)
                    for (b in 0 until 10) {
                        val raw = (0.25f + 0.65f * abs(sin(t * (3.2f + b * 0.6f) + b * 0.5f)) * (0.4f + 0.6f * beat)) * sens
                        val clamped = raw.coerceIn(0f, 1f)
                        smoothedBands[b] = smoothedBands[b] * 0.45f + clamped * 0.55f
                        peakBands[b] = maxOf(peakBands[b] - 0.03f, smoothedBands[b])
                    }
                    bassEnergy = ((0.3f + 0.7f * beat) * sens).coerceIn(0f, 1f)
                    for (x in 0 until MatrixSpec.WIDTH) {
                        val phase = t * 9f + x * 0.55f
                        waveSamples[x] = (sin(phase) * (0.5f + 0.5f * beat) * sens).coerceIn(-1f, 1f)
                    }
                    delay(50L)
                }
            } finally {
                _isDemoRunning.value = false
                if (!_isRunning.value) {
                    matrixEngine.removeLayer(VIS_LAYER_ID)
                }
            }
        }
    }

    private fun initNativeVisualizer(): Boolean {
        return try {
            releaseNativeVisualizer()
            val v = Visualizer(0)
            val range = Visualizer.getCaptureSizeRange()
            val capSize = 512.coerceIn(range[0], range[1])
            v.enabled = false
            v.captureSize = capSize
            v.enabled = true
            visualizer = v
            true
        } catch (e: Throwable) {
            Log.w(TAG, "Failed to initialize Visualizer(0)", e)
            _errorMessage.value = "Visualizer(0) no disponible: ${e.javaClass.simpleName} (${e.message ?: "sin detalle"})"
            releaseNativeVisualizer()
            false
        }
    }

    private fun releaseNativeVisualizer() {
        try {
            visualizer?.enabled = false
        } catch (e: Throwable) {
            Log.w(TAG, "Failed disabling Visualizer", e)
        }
        try {
            visualizer?.release()
        } catch (e: Throwable) {
            Log.w(TAG, "Failed releasing Visualizer", e)
        }
        visualizer = null
    }

    private fun updateAnalysisBuffers(fft: ByteArray, wave: ByteArray, sensitivity: Float): Float {
        val binsCount = (fft.size / 2).coerceAtLeast(16)
        // Agrupar FFT en 10 bandas logarítmicas
        val binBounds = intArrayOf(1, 2, 3, 5, 8, 13, 22, 38, 66, 115, binsCount - 1)
        var maxEnergy = 0f
        var lowSum = 0f
        for (b in 0 until 10) {
            val from = binBounds[b].coerceIn(1, binsCount - 1)
            val to = binBounds[b + 1].coerceIn(from + 1, binsCount)
            var sumMag = 0f
            var count = 0
            for (k in from until to) {
                val idx = k * 2
                if (idx + 1 >= fft.size) break
                val re = fft[idx].toFloat()
                val im = fft[idx + 1].toFloat()
                sumMag += hypot(re, im)
                count++
            }
            val avg = if (count > 0) sumMag / count else 0f
            // Escala visual log-like para 0..1
            val norm = ((avg / 55f) * sensitivity).coerceIn(0f, 1f)
            smoothedBands[b] = smoothedBands[b] * 0.55f + norm * 0.45f
            peakBands[b] = maxOf(peakBands[b] - 0.025f, smoothedBands[b])
            if (smoothedBands[b] > maxEnergy) maxEnergy = smoothedBands[b]
            if (b <= 2) lowSum += smoothedBands[b]
        }
        bassEnergy = (lowSum / 3f).coerceIn(0f, 1f)

        val step = (wave.size / MatrixSpec.WIDTH).coerceAtLeast(1)
        var waveEnergy = 0f
        for (x in 0 until MatrixSpec.WIDTH) {
            val raw = (wave[(x * step).coerceAtMost(wave.lastIndex)].toInt() and 0xFF) - 128
            val norm = ((raw / 128f) * sensitivity * 1.4f).coerceIn(-1f, 1f)
            waveSamples[x] = waveSamples[x] * 0.4f + norm * 0.6f
            waveEnergy = maxOf(waveEnergy, abs(raw / 128f))
        }
        return maxOf(maxEnergy, waveEnergy)
    }

    private fun pushVisualizerLayer(isDemo: Boolean) {
        if (!isDemo && matrixEngine.hasActiveManualMode()) return
        matrixEngine.setLayer(
            MatrixLayer(
                id = VIS_LAYER_ID,
                displayName = if (isDemo) "Demo música" else "Ritmo de música",
                priority = if (isDemo) MatrixEngine.PRIORITY_TRANSIENT_WEBHOOK else MatrixEngine.PRIORITY_ACTIVE_TASK_MEDIA,
                targetFps = 20
            ) { canvas, _ ->
                when (preferences.settings.value.visualizerMode) {
                    VisualizerMode.SPECTRUM_BARS -> renderSpectrumBars(canvas)
                    VisualizerMode.CENTER_MIRROR -> renderCenterMirror(canvas)
                    VisualizerMode.WAVEFORM -> renderWaveform(canvas)
                    VisualizerMode.BASS_PULSE -> renderBassPulse(canvas)
                }
                if (isDemo) {
                    canvas.setPixel(9, 0, 120)
                    canvas.setPixel(10, 0, 120)
                }
            }
        )
    }

    private fun renderSpectrumBars(canvas: MatrixCanvas) {
        for (b in 0 until 10) {
            val x0 = b * 2
            val barHeight = (smoothedBands[b] * 13.5f).roundToInt().coerceIn(0, 14)
            for (h in 0 until barHeight) {
                val y = MatrixSpec.HEIGHT - 1 - h
                val bri = if (h >= barHeight - 2) 245 else 155
                canvas.setPixel(x0, y, bri)
                canvas.setPixel(x0 + 1, y, bri)
            }
            val peakY = (MatrixSpec.HEIGHT - 1 - (peakBands[b] * 13.5f).roundToInt()).coerceIn(0, MatrixSpec.HEIGHT - 1)
            if (peakBands[b] > 0.08f) {
                canvas.setPixel(x0, peakY, 255)
                canvas.setPixel(x0 + 1, peakY, 255)
            }
        }
    }

    private fun renderCenterMirror(canvas: MatrixCanvas) {
        val midY = 7
        for (b in 0 until 10) {
            val x0 = b * 2
            val halfH = (smoothedBands[b] * 7f).roundToInt().coerceIn(0, 7)
            canvas.setPixel(x0, midY, 210)
            canvas.setPixel(x0 + 1, midY, 210)
            for (d in 1..halfH) {
                val bri = (255 - d * 18).coerceIn(90, 255)
                canvas.setPixel(x0, midY - d, bri)
                canvas.setPixel(x0 + 1, midY - d, bri)
                canvas.setPixel(x0, midY + d, bri)
                canvas.setPixel(x0 + 1, midY + d, bri)
            }
        }
    }

    private fun renderWaveform(canvas: MatrixCanvas) {
        canvas.drawLine(0, 7, 19, 7, 26)
        var prevY = (7f - waveSamples[0] * 6.5f).roundToInt().coerceIn(0, MatrixSpec.HEIGHT - 1)
        for (x in 0 until MatrixSpec.WIDTH) {
            val y = (7f - waveSamples[x] * 6.5f).roundToInt().coerceIn(0, MatrixSpec.HEIGHT - 1)
            canvas.drawLine(if (x == 0) 0 else x - 1, prevY, x, y, 255)
            prevY = y
        }
    }

    private fun renderBassPulse(canvas: MatrixCanvas) {
        val cx = 9.5f
        val cy = 7.0f
        val outerR = 1.8f + bassEnergy * 8.5f
        val innerR = (outerR - 3.6f).coerceAtLeast(0f)
        for (y in 0 until MatrixSpec.HEIGHT) {
            for (x in 0 until MatrixSpec.WIDTH) {
                if (!MatrixSpec.isPhysicalLed(x, y)) continue
                val d = sqrt((x - cx) * (x - cx) + (y - cy) * (y - cy))
                val distOuter = abs(d - outerR)
                val distInner = abs(d - innerR)
                val core = if (d < 1.6f + bassEnergy * 1.5f) (180 + bassEnergy * 75).roundToInt() else 0
                val ring1 = if (distOuter < 1.2f) ((1f - distOuter / 1.2f) * 255f).roundToInt() else 0
                val ring2 = if (innerR > 1.2f && distInner < 1.0f) ((1f - distInner) * 190f).roundToInt() else 0
                val bri = maxOf(core, ring1, ring2).coerceIn(0, 255)
                if (bri > 12) canvas.setPixel(x, y, bri)
            }
        }
    }

    fun startSessionTickerMonitor() {
        if (sessionMonitorRegistered) return
        if (!NotificationHub.isListenerPermissionGranted(appContext)) return
        val mgr = mediaSessionManager ?: return
        try {
            mgr.addOnActiveSessionsChangedListener(sessionsChangedListener, listenerComponent, mainHandler)
            sessionMonitorRegistered = true
            val initial = mgr.getActiveSessions(listenerComponent)
            syncControllers(initial)
        } catch (e: Throwable) {
            Log.w(TAG, "Unable to attach MediaSessionManager listener", e)
        }
    }

    fun stopSessionTickerMonitor() {
        val mgr = mediaSessionManager
        if (sessionMonitorRegistered && mgr != null) {
            try {
                mgr.removeOnActiveSessionsChangedListener(sessionsChangedListener)
            } catch (e: Throwable) {
                Log.w(TAG, "Error removing active sessions listener", e)
            }
        }
        sessionMonitorRegistered = false
        synchronized(activeControllers) {
            activeControllers.forEach {
                try {
                    it.unregisterCallback(controllerCallback)
                } catch (_: Throwable) {
                }
            }
            activeControllers.clear()
        }
        matrixEngine.removeLayer(TICKER_LAYER_ID)
    }

    private fun syncControllers(controllers: List<MediaController>) {
        synchronized(activeControllers) {
            activeControllers.forEach {
                try {
                    it.unregisterCallback(controllerCallback)
                } catch (_: Throwable) {
                }
            }
            activeControllers.clear()
            controllers.forEach { ctrl ->
                try {
                    ctrl.registerCallback(controllerCallback, mainHandler)
                    activeControllers.add(ctrl)
                } catch (e: Throwable) {
                    Log.w(TAG, "Failed registering MediaController callback", e)
                }
            }
        }
        controllers.firstOrNull()?.metadata?.let { handleMetadata(it) }
    }

    private fun handleMetadata(metadata: MediaMetadata?) {
        if (metadata == null) return
        val title = metadata.getString(MediaMetadata.METADATA_KEY_TITLE)?.trim().orEmpty()
        val artist = metadata.getString(MediaMetadata.METADATA_KEY_ARTIST)?.trim().orEmpty()
        if (title.isBlank()) return
        val combined = if (artist.isNotBlank()) "$title - $artist" else title
        _currentTrackTitle.value = combined

        if (!preferences.settings.value.visualizerTrackTicker) return
        if (combined == lastAnnouncedTrack) return
        lastAnnouncedTrack = combined

        showTrackTicker(combined)
    }

    private fun showTrackTicker(trackLabel: String) {
        if (matrixEngine.hasActiveManualMode()) return
        val start = System.currentTimeMillis()
        val scroller = MarqueeScroller(trackLabel.take(64), FontSize.SMALL_3X5, pixelsPerSecond = 13f)
        var lastTick = start
        matrixEngine.setLayer(
            MatrixLayer(
                id = TICKER_LAYER_ID,
                displayName = "Pista musical",
                priority = MatrixEngine.PRIORITY_ACTIVE_TASK_TICKER,
                ttlMs = TRACK_TICKER_TTL_MS,
                targetFps = 22,
                createdAtMs = start
            ) { canvas, now ->
                val dt = (now - lastTick).coerceIn(0L, 120L)
                lastTick = now
                canvas.drawLine(3, 1, 16, 1, 80)
                scroller.advance(dt)
                scroller.draw(canvas, y = 5, brightness = 255)
                canvas.drawLine(3, 13, 16, 13, 80)
            }
        )
    }
}
