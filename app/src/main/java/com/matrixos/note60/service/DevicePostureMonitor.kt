package com.matrixos.note60.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.PowerManager
import androidx.core.content.ContextCompat
import com.matrixos.note60.data.MatrixSettings
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.Calendar
import kotlin.math.abs
import kotlin.math.sqrt

data class PostureSnapshot(
    val isFaceDown: Boolean = false,
    val isProximityNear: Boolean = false,
    val isScreenOn: Boolean = true,
    val lastZAxis: Float = 0f
)

/**
 * Monitoriza orientación (boca abajo con histéresis de 600ms), proximidad opcional,
 * estado de pantalla y gesto rápido de sacudida/toque (cooldown 1.2s).
 */
class DevicePostureMonitor(context: Context) : SensorEventListener {

    companion object {
        private const val FACE_DOWN_THRESHOLD_Z = -7.5f
        private const val FACE_UP_RELEASE_Z = -6.5f
        private const val HYSTERESIS_MS = 600L
        private const val GESTURE_COOLDOWN_MS = 1200L
        private const val SHAKE_JERK_THRESHOLD = 4.2f
    }

    private val appContext = context.applicationContext
    private val sensorManager = appContext.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val powerManager = appContext.getSystemService(Context.POWER_SERVICE) as PowerManager

    private val accelSensor: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    private val proximitySensor: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_PROXIMITY)

    private val _posture = MutableStateFlow(
        PostureSnapshot(isScreenOn = powerManager.isInteractive)
    )
    val posture: StateFlow<PostureSnapshot> = _posture.asStateFlow()

    private val _quickGestures = MutableSharedFlow<Long>(
        extraBufferCapacity = 4,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val quickGestures: SharedFlow<Long> = _quickGestures.asSharedFlow()

    @Volatile
    private var started = false

    private var candidateFaceDownSinceMs: Long = 0L
    private var candidateFaceUpSinceMs: Long = 0L
    private var lastGestureAtMs: Long = 0L
    private var lastAccelMag: Float = 9.81f
    private var hasLastMag = false

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> _posture.update { it.copy(isScreenOn = false) }
                Intent.ACTION_SCREEN_ON -> _posture.update { it.copy(isScreenOn = true) }
            }
        }
    }

    fun start() {
        if (started) return
        started = true
        _posture.update { it.copy(isScreenOn = powerManager.isInteractive) }

        accelSensor?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL)
        }
        proximitySensor?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL)
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
        }
        ContextCompat.registerReceiver(appContext, screenReceiver, filter, ContextCompat.RECEIVER_EXPORTED)
    }

    fun stop() {
        if (!started) return
        started = false
        sensorManager.unregisterListener(this)
        try {
            appContext.unregisterReceiver(screenReceiver)
        } catch (_: Throwable) {
        }
    }

    override fun onSensorChanged(event: SensorEvent) {
        val now = System.currentTimeMillis()
        when (event.sensor.type) {
            Sensor.TYPE_ACCELEROMETER -> {
                val x = event.values[0]
                val y = event.values[1]
                val z = event.values[2]

                // Histéresis de 600ms para boca abajo (z < -7.5f)
                val currentDown = _posture.value.isFaceDown
                var nextDown = currentDown
                if (!currentDown) {
                    if (z < FACE_DOWN_THRESHOLD_Z) {
                        if (candidateFaceDownSinceMs == 0L) candidateFaceDownSinceMs = now
                        if (now - candidateFaceDownSinceMs >= HYSTERESIS_MS) {
                            nextDown = true
                            candidateFaceUpSinceMs = 0L
                        }
                    } else {
                        candidateFaceDownSinceMs = 0L
                    }
                } else {
                    if (z > FACE_UP_RELEASE_Z) {
                        if (candidateFaceUpSinceMs == 0L) candidateFaceUpSinceMs = now
                        if (now - candidateFaceUpSinceMs >= HYSTERESIS_MS) {
                            nextDown = false
                            candidateFaceDownSinceMs = 0L
                        }
                    } else {
                        candidateFaceUpSinceMs = 0L
                    }
                }

                if (nextDown != currentDown || abs(_posture.value.lastZAxis - z) > 0.4f) {
                    _posture.update { it.copy(isFaceDown = nextDown, lastZAxis = z) }
                }

                // Detección de sacudida / toque rápido con cooldown 1.2s
                val mag = sqrt(x * x + y * y + z * z)
                if (hasLastMag) {
                    val delta = abs(mag - lastAccelMag)
                    if (delta > SHAKE_JERK_THRESHOLD && now - lastGestureAtMs >= GESTURE_COOLDOWN_MS) {
                        lastGestureAtMs = now
                        _quickGestures.tryEmit(now)
                    }
                }
                lastAccelMag = mag
                hasLastMag = true
            }

            Sensor.TYPE_PROXIMITY -> {
                val dist = event.values[0]
                val maxRange = event.sensor.maximumRange
                val isNear = dist < maxRange
                _posture.update { it.copy(isProximityNear = isNear) }
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    fun isQuietHoursNow(settings: MatrixSettings): Boolean {
        if (!settings.quietHoursEnabled) return false
        val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        val start = settings.quietStartHour
        val end = settings.quietEndHour
        return if (start == end) {
            false
        } else if (start < end) {
            hour in start until end
        } else {
            hour >= start || hour < end
        }
    }

    fun shouldActivateAod(settings: MatrixSettings, snapshot: PostureSnapshot = _posture.value): Boolean {
        if (!settings.aodEnabled) return false
        if (isQuietHoursNow(settings)) return false
        if (settings.onlyFaceDown && !snapshot.isFaceDown) return false
        if (settings.onlyScreenOff && snapshot.isScreenOn) return false
        return true
    }
}
