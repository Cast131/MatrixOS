package com.matrixos.note60.modules

import android.app.NotificationManager
import android.bluetooth.BluetoothAdapter
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import com.matrixos.note60.data.MatrixPreferences
import com.matrixos.note60.engine.FontSize
import com.matrixos.note60.engine.MatrixEngine
import com.matrixos.note60.engine.MatrixLayer
import kotlin.math.roundToInt

/**
 * HUD de Estados Rápidos (Prioridad 100, TTL 1.5s):
 * Muestra overlays breves ante cambios de Volumen, Timbre/No Molestar, Bluetooth, Wi-Fi/Hotspot y Linterna.
 */
class SystemHudController(
    context: Context,
    private val preferences: MatrixPreferences,
    private val matrixEngine: MatrixEngine
) {
    companion object {
        private const val TAG = "SystemHudController"
        private const val LAYER_ID = "system_hud"
        private const val HUD_TTL_MS = 1500L
        private const val ACTION_VOLUME_CHANGED = "android.media.VOLUME_CHANGED_ACTION"
        private const val ACTION_WIFI_AP_STATE_CHANGED = "android.net.wifi.WIFI_AP_STATE_CHANGED"
    }

    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val cameraManager = appContext.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var active = false
    private var lastTorchOn: Boolean? = null

    private val systemReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            if (intent == null || !active) return
            val settings = preferences.settings.value
            if (!settings.hudEnabled) return

            when (intent.action) {
                ACTION_VOLUME_CHANGED -> {
                    if (!settings.hudVolumeEnabled) return
                    val stream = intent.getIntExtra("android.media.EXTRA_VOLUME_STREAM_TYPE", AudioManager.STREAM_MUSIC)
                    val cur = audioManager.getStreamVolume(stream)
                    val max = audioManager.getStreamMaxVolume(stream).coerceAtLeast(1)
                    val level16 = ((cur.toFloat() / max.toFloat()) * 16f).roundToInt().coerceIn(0, 16)
                    showVolumeOverlay(level16)
                }

                AudioManager.RINGER_MODE_CHANGED_ACTION -> {
                    if (!settings.hudRingerDndEnabled) return
                    val mode = intent.getIntExtra(AudioManager.EXTRA_RINGER_MODE, AudioManager.RINGER_MODE_NORMAL)
                    val label = when (mode) {
                        AudioManager.RINGER_MODE_SILENT -> "MUTE"
                        AudioManager.RINGER_MODE_VIBRATE -> "VIBR"
                        else -> "RING"
                    }
                    showBadgeOverlay(label, isOn = mode == AudioManager.RINGER_MODE_NORMAL)
                }

                NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED -> {
                    if (!settings.hudRingerDndEnabled) return
                    val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                    val dndActive = nm.currentInterruptionFilter != NotificationManager.INTERRUPTION_FILTER_ALL
                    showBadgeOverlay(if (dndActive) "DND" else "ALL", isOn = !dndActive)
                }

                BluetoothAdapter.ACTION_STATE_CHANGED -> {
                    if (!settings.hudBluetoothEnabled) return
                    val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
                    if (state == BluetoothAdapter.STATE_ON) {
                        showBadgeOverlay("BT+", isOn = true)
                    } else if (state == BluetoothAdapter.STATE_OFF) {
                        showBadgeOverlay("BT-", isOn = false)
                    }
                }

                WifiManager.WIFI_STATE_CHANGED_ACTION -> {
                    if (!settings.hudWifiHotspotEnabled) return
                    val state = intent.getIntExtra(WifiManager.EXTRA_WIFI_STATE, WifiManager.WIFI_STATE_UNKNOWN)
                    if (state == WifiManager.WIFI_STATE_ENABLED) {
                        showBadgeOverlay("WIFI", isOn = true)
                    } else if (state == WifiManager.WIFI_STATE_DISABLED) {
                        showBadgeOverlay("NO WF", isOn = false)
                    }
                }

                ACTION_WIFI_AP_STATE_CHANGED -> {
                    if (!settings.hudWifiHotspotEnabled) return
                    val state = intent.getIntExtra("wifi_state", -1)
                    // 13 = WIFI_AP_STATE_ENABLED, 11 = WIFI_AP_STATE_DISABLED
                    if (state == 13) {
                        showBadgeOverlay("AP+", isOn = true)
                    } else if (state == 11) {
                        showBadgeOverlay("AP-", isOn = false)
                    }
                }
            }
        }
    }

    private val torchCallback = object : CameraManager.TorchCallback() {
        override fun onTorchModeChanged(cameraId: String, enabled: Boolean) {
            if (!active) return
            if (lastTorchOn == null) {
                lastTorchOn = enabled
                return
            }
            if (lastTorchOn == enabled) return
            lastTorchOn = enabled
            val settings = preferences.settings.value
            if (!settings.hudEnabled || !settings.hudTorchEnabled) return
            showBadgeOverlay(if (enabled) "LUZ+" else "LUZ-", isOn = enabled)
        }
    }

    fun start() {
        if (active) return
        active = true
        lastTorchOn = null
        val filter = IntentFilter().apply {
            addAction(ACTION_VOLUME_CHANGED)
            addAction(AudioManager.RINGER_MODE_CHANGED_ACTION)
            addAction(NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED)
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            addAction(WifiManager.WIFI_STATE_CHANGED_ACTION)
            addAction(ACTION_WIFI_AP_STATE_CHANGED)
        }
        ContextCompat.registerReceiver(
            appContext,
            systemReceiver,
            filter,
            ContextCompat.RECEIVER_EXPORTED
        )
        try {
            cameraManager.registerTorchCallback(torchCallback, mainHandler)
        } catch (e: Throwable) {
            Log.w(TAG, "Failed registering torch callback", e)
        }
    }

    fun stop() {
        active = false
        try {
            appContext.unregisterReceiver(systemReceiver)
        } catch (e: Throwable) {
            Log.w(TAG, "Failed unregistering systemReceiver", e)
        }
        try {
            cameraManager.unregisterTorchCallback(torchCallback)
        } catch (e: Throwable) {
            Log.w(TAG, "Failed unregistering torch callback", e)
        }
        matrixEngine.removeLayer(LAYER_ID)
    }

    private fun showVolumeOverlay(level16: Int) {
        if (matrixEngine.hasActiveManualMode()) return
        matrixEngine.setLayer(
            MatrixLayer(
                id = LAYER_ID,
                displayName = "Volumen",
                priority = MatrixEngine.PRIORITY_TRANSIENT_HUD,
                ttlMs = HUD_TTL_MS
            ) { canvas, _ ->
                // Ícono altavoz 5x5 en la parte superior izquierda
                canvas.drawRect(3, 3, 2, 3, 255, filled = true)
                canvas.drawLine(5, 2, 6, 1, 255)
                canvas.drawLine(6, 1, 6, 7, 255)
                canvas.drawLine(5, 6, 6, 7, 255)
                if (level16 == 0) {
                    canvas.drawLine(9, 2, 13, 6, 255)
                    canvas.drawLine(9, 6, 13, 2, 255)
                } else {
                    canvas.drawLine(9, 3, 9, 5, 200)
                    canvas.drawLine(11, 2, 11, 6, 255)
                    val pctText = String.format("%2d", level16)
                    canvas.drawText(pctText, 13, 2, 255, FontSize.SMALL_3X5)
                }

                // Barra de 16 niveles (columnas 2..17)
                canvas.drawRect(1, 9, 18, 4, 48, filled = false)
                for (i in 0 until level16) {
                    canvas.setPixel(2 + i, 10, 255)
                    canvas.setPixel(2 + i, 11, 255)
                }
            }
        )
    }

    private fun showBadgeOverlay(label: String, isOn: Boolean) {
        if (matrixEngine.hasActiveManualMode()) return
        matrixEngine.setLayer(
            MatrixLayer(
                id = LAYER_ID,
                displayName = "Estado rápido ($label)",
                priority = MatrixEngine.PRIORITY_TRANSIENT_HUD,
                ttlMs = HUD_TTL_MS
            ) { canvas, _ ->
                val borderBri = if (isOn) 140 else 48
                canvas.drawRect(1, 1, 18, 13, borderBri, filled = false)
                val textW = label.length * 4 - 1
                val x = ((canvas.width - textW) / 2).coerceAtLeast(2)
                canvas.drawText(label, x, 5, 255, FontSize.SMALL_3X5)
            }
        )
    }
}
