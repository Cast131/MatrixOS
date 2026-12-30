package com.matrixos.note60.data

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class AodSkin(val label: String) {
    DIGITAL_LARGE("Digital Grande"),
    COMPACT_SECONDS("Compacto + Seg"),
    VERTICAL("Vertical"),
    BINARY_DOTS("Binario / Puntos")
}

enum class VisualizerMode(val label: String) {
    SPECTRUM_BARS("Barras espectro"),
    CENTER_MIRROR("Espejo central"),
    WAVEFORM("Onda"),
    BASS_PULSE("Pulso graves")
}

data class MatrixSettings(
    val serviceEnabled: Boolean = false,
    val onlyFaceDown: Boolean = true,
    val onlyScreenOff: Boolean = true,
    val quietHoursEnabled: Boolean = false,
    val quietStartHour: Int = 23,
    val quietEndHour: Int = 7,
    val aodEnabled: Boolean = true,
    val aodSkin: AodSkin = AodSkin.DIGITAL_LARGE,
    val chargingMonitorEnabled: Boolean = true,
    val chargeLimitPercent: Int = 90,
    val chargeLimitVibrate: Boolean = true,
    val hudEnabled: Boolean = true,
    val hudVolumeEnabled: Boolean = true,
    val hudRingerDndEnabled: Boolean = true,
    val hudBluetoothEnabled: Boolean = true,
    val hudWifiHotspotEnabled: Boolean = true,
    val hudTorchEnabled: Boolean = true,
    val smartNotificationsEnabled: Boolean = true,
    val progressNotificationsEnabled: Boolean = true,
    val progressIncludeDownloads: Boolean = true,
    val progressIncludeTimers: Boolean = true,
    val progressPackageFilter: String = "",
    val mapsNavigationEnabled: Boolean = true,
    val visualizerEnabled: Boolean = false,
    val visualizerMode: VisualizerMode = VisualizerMode.SPECTRUM_BARS,
    val visualizerSensitivity: Float = 1.4f,
    val visualizerTrackTicker: Boolean = true,
    val webhookEnabled: Boolean = false,
    val webhookPort: Int = 8765,
    val webhookToken: String = "",
    val invertTiltX: Boolean = false,
    val invertTiltY: Boolean = false
)

class MatrixPreferences(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences("matrix_os_prefs", Context.MODE_PRIVATE)

    private val _settings = MutableStateFlow(load())
    val settings: StateFlow<MatrixSettings> = _settings.asStateFlow()

    private fun load(): MatrixSettings {
        val skinName = prefs.getString("aodSkin", AodSkin.DIGITAL_LARGE.name)
        val skin = AodSkin.entries.firstOrNull { it.name == skinName } ?: AodSkin.DIGITAL_LARGE
        val visName = prefs.getString("visualizerMode", VisualizerMode.SPECTRUM_BARS.name)
        val visMode = VisualizerMode.entries.firstOrNull { it.name == visName } ?: VisualizerMode.SPECTRUM_BARS
        return MatrixSettings(
            serviceEnabled = prefs.getBoolean("serviceEnabled", false),
            onlyFaceDown = prefs.getBoolean("soloBocaAbajo", true),
            onlyScreenOff = prefs.getBoolean("soloPantallaApagada", true),
            quietHoursEnabled = prefs.getBoolean("horarioSilenciosoActivo", false),
            quietStartHour = prefs.getInt("horaInicioSilencio", 23).coerceIn(0, 23),
            quietEndHour = prefs.getInt("horaFinSilencio", 7).coerceIn(0, 23),
            aodEnabled = prefs.getBoolean("aodEnabled", true),
            aodSkin = skin,
            chargingMonitorEnabled = prefs.getBoolean("chargingMonitorEnabled", true),
            chargeLimitPercent = prefs.getInt("chargeLimitPercent", 90).coerceIn(70, 100),
            chargeLimitVibrate = prefs.getBoolean("chargeLimitVibrate", true),
            hudEnabled = prefs.getBoolean("hudEnabled", true),
            hudVolumeEnabled = prefs.getBoolean("hudVolumeEnabled", true),
            hudRingerDndEnabled = prefs.getBoolean("hudRingerDndEnabled", true),
            hudBluetoothEnabled = prefs.getBoolean("hudBluetoothEnabled", true),
            hudWifiHotspotEnabled = prefs.getBoolean("hudWifiHotspotEnabled", true),
            hudTorchEnabled = prefs.getBoolean("hudTorchEnabled", true),
            smartNotificationsEnabled = prefs.getBoolean("smartNotificationsEnabled", true),
            progressNotificationsEnabled = prefs.getBoolean("progressNotificationsEnabled", true),
            progressIncludeDownloads = prefs.getBoolean("progressIncludeDownloads", true),
            progressIncludeTimers = prefs.getBoolean("progressIncludeTimers", true),
            progressPackageFilter = prefs.getString("progressPackageFilter", "") ?: "",
            mapsNavigationEnabled = prefs.getBoolean("mapsNavigationEnabled", true),
            visualizerEnabled = prefs.getBoolean("visualizerEnabled", false),
            visualizerMode = visMode,
            visualizerSensitivity = prefs.getFloat("visualizerSensitivity", 1.4f).coerceIn(0.5f, 3.0f),
            visualizerTrackTicker = prefs.getBoolean("visualizerTrackTicker", true),
            webhookEnabled = prefs.getBoolean("webhookEnabled", false),
            webhookPort = prefs.getInt("webhookPort", 8765).coerceIn(1024, 65535),
            webhookToken = prefs.getString("webhookToken", "") ?: "",
            invertTiltX = prefs.getBoolean("invertTiltX", false),
            invertTiltY = prefs.getBoolean("invertTiltY", false)
        )
    }

    fun update(transform: (MatrixSettings) -> MatrixSettings) {
        val next = transform(_settings.value)
        _settings.value = next
        prefs.edit()
            .putBoolean("serviceEnabled", next.serviceEnabled)
            .putBoolean("soloBocaAbajo", next.onlyFaceDown)
            .putBoolean("soloPantallaApagada", next.onlyScreenOff)
            .putBoolean("horarioSilenciosoActivo", next.quietHoursEnabled)
            .putInt("horaInicioSilencio", next.quietStartHour)
            .putInt("horaFinSilencio", next.quietEndHour)
            .putBoolean("aodEnabled", next.aodEnabled)
            .putString("aodSkin", next.aodSkin.name)
            .putBoolean("chargingMonitorEnabled", next.chargingMonitorEnabled)
            .putInt("chargeLimitPercent", next.chargeLimitPercent)
            .putBoolean("chargeLimitVibrate", next.chargeLimitVibrate)
            .putBoolean("hudEnabled", next.hudEnabled)
            .putBoolean("hudVolumeEnabled", next.hudVolumeEnabled)
            .putBoolean("hudRingerDndEnabled", next.hudRingerDndEnabled)
            .putBoolean("hudBluetoothEnabled", next.hudBluetoothEnabled)
            .putBoolean("hudWifiHotspotEnabled", next.hudWifiHotspotEnabled)
            .putBoolean("hudTorchEnabled", next.hudTorchEnabled)
            .putBoolean("smartNotificationsEnabled", next.smartNotificationsEnabled)
            .putBoolean("progressNotificationsEnabled", next.progressNotificationsEnabled)
            .putBoolean("progressIncludeDownloads", next.progressIncludeDownloads)
            .putBoolean("progressIncludeTimers", next.progressIncludeTimers)
            .putString("progressPackageFilter", next.progressPackageFilter)
            .putBoolean("mapsNavigationEnabled", next.mapsNavigationEnabled)
            .putBoolean("visualizerEnabled", next.visualizerEnabled)
            .putString("visualizerMode", next.visualizerMode.name)
            .putFloat("visualizerSensitivity", next.visualizerSensitivity)
            .putBoolean("visualizerTrackTicker", next.visualizerTrackTicker)
            .putBoolean("webhookEnabled", next.webhookEnabled)
            .putInt("webhookPort", next.webhookPort)
            .putString("webhookToken", next.webhookToken)
            .putBoolean("invertTiltX", next.invertTiltX)
            .putBoolean("invertTiltY", next.invertTiltY)
            .apply()
    }
}
