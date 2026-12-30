package com.matrixos.note60.ui.screens

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.BatteryChargingFull
import androidx.compose.material.icons.rounded.BrightnessHigh
import androidx.compose.material.icons.rounded.DarkMode
import androidx.compose.material.icons.rounded.Directions
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.matrixos.note60.data.AodSkin
import com.matrixos.note60.data.VisualizerMode
import com.matrixos.note60.di.MatrixAppContainer
import com.matrixos.note60.hardware.BridgeState
import com.matrixos.note60.service.MatrixForegroundService
import com.matrixos.note60.ui.components.MatrixSimulator20x15
import com.matrixos.note60.ui.theme.LedAmber
import com.matrixos.note60.ui.theme.LedCyan
import com.matrixos.note60.ui.theme.LedError
import com.matrixos.note60.ui.theme.LedSuccess
import com.matrixos.note60.ui.theme.SurfaceCard
import com.matrixos.note60.ui.theme.TextSecondary
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

private fun AodSkin.simpleLabel(): String = when (this) {
    AodSkin.DIGITAL_LARGE -> "Grande"
    AodSkin.COMPACT_SECONDS -> "Compacto"
    AodSkin.VERTICAL -> "Vertical"
    AodSkin.BINARY_DOTS -> "Puntos"
}

private fun VisualizerMode.simpleLabel(): String = when (this) {
    VisualizerMode.SPECTRUM_BARS -> "Barras"
    VisualizerMode.CENTER_MIRROR -> "Espejo"
    VisualizerMode.WAVEFORM -> "Onda"
    VisualizerMode.BASS_PULSE -> "Graves"
}

@Composable
fun HomeScreen(
    container: MatrixAppContainer,
    onShowMessage: (String) -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()

    val hwStatus by container.hardwareBridge.status.collectAsStateWithLifecycle()
    val logicalGrid by container.matrixEngine.currentLogicalGrid.collectAsStateWithLifecycle()
    val activeDisplayName by container.matrixEngine.activeDisplayName.collectAsStateWithLifecycle()
    val activeManualId by container.matrixEngine.activeManualId.collectAsStateWithLifecycle()
    val settings by container.preferences.settings.collectAsStateWithLifecycle()
    val serviceRunning by MatrixForegroundService.isRunning.collectAsStateWithLifecycle()
    val listenerGranted by container.notificationHub.permissionGranted.collectAsStateWithLifecycle()
    val audioGranted by container.audioVisualizer.hasPermission.collectAsStateWithLifecycle()

    var brightnessPct by remember {
        mutableFloatStateOf(((container.hardwareBridge.lastBrightness / 255f) * 100f).roundToInt().toFloat())
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                container.notificationHub.refreshPermissionState()
                container.audioVisualizer.refreshPermission()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val postNotifLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) {
        container.preferences.update { it.copy(serviceEnabled = true) }
        MatrixForegroundService.start(context)
    }

    val recordAudioLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        container.audioVisualizer.refreshPermission()
        if (granted) {
            container.audioVisualizer.setVisualizerEnabled(true)
        } else {
            onShowMessage("Activa el permiso de audio para usar Ritmo de música")
        }
    }

    fun toggleMasterScreen(enable: Boolean) {
        if (enable) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                postNotifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                container.preferences.update { it.copy(serviceEnabled = true) }
                MatrixForegroundService.start(context)
            }
        } else {
            container.preferences.update { it.copy(serviceEnabled = false) }
            container.audioVisualizer.setVisualizerEnabled(false)
            MatrixForegroundService.stop(context)
            container.matrixEngine.stopAndTurnOff()
            scope.launch {
                container.hardwareBridge.setXosPaused(false)
            }
        }
    }

    fun openNotificationAccessSettings(featureName: String) {
        onShowMessage("Activa MatrixOS en acceso a notificaciones para usar $featureName")
        val intent = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }

    val masterOn = serviceRunning || settings.serviceEnabled
    val isReady = hwStatus.bridgeState !is BridgeState.Disconnected && hwStatus.halAvailable

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // 1. Encabezado persistente: Interruptor maestro + Estado simple
        Card(
            colors = CardDefaults.cardColors(containerColor = SurfaceCard),
            shape = RoundedCornerShape(18.dp)
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        modifier = Modifier.weight(1f),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Icon(
                            Icons.Rounded.PowerSettingsNew,
                            contentDescription = null,
                            tint = if (masterOn) LedCyan else TextSecondary,
                            modifier = Modifier.size(28.dp)
                        )
                        Column {
                            Text(
                                text = "Pantalla Trasera",
                                style = MaterialTheme.typography.titleLarge,
                                fontWeight = FontWeight.Bold
                            )
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(9.dp)
                                        .clip(CircleShape)
                                        .background(if (isReady) LedSuccess else LedAmber)
                                )
                                Text(
                                    text = if (isReady) "Lista" else "Requiere activación",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = if (isReady) LedSuccess else LedAmber
                                )
                            }
                        }
                    }

                    Switch(
                        checked = masterOn,
                        onCheckedChange = { toggleMasterScreen(it) }
                    )
                }

                if (!isReady) {
                    Button(
                        onClick = {
                            container.hardwareBridge.reconnectAll()
                            onShowMessage("Buscando pantalla trasera...")
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Rounded.Refresh, contentDescription = null)
                        Spacer(Modifier.width(6.dp))
                        Text("Activar conexión")
                    }
                }
            }
        }

        // 2. Tarjeta compacta con Simulador LED + Mostrando ahora + Brillo
        Card(
            colors = CardDefaults.cardColors(containerColor = SurfaceCard),
            shape = RoundedCornerShape(18.dp)
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Mostrando ahora: $activeDisplayName",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = LedCyan,
                        modifier = Modifier.weight(1f)
                    )
                    if (activeManualId != null) {
                        FilledTonalButton(
                            onClick = { container.matrixEngine.stopManualMode() },
                            colors = ButtonDefaults.filledTonalButtonColors(
                                containerColor = LedError.copy(alpha = 0.18f),
                                contentColor = LedError
                            )
                        ) {
                            Icon(Icons.Rounded.Stop, contentDescription = null)
                            Spacer(Modifier.width(4.dp))
                            Text("Detener")
                        }
                    }
                }

                MatrixSimulator20x15(logicalGrid = logicalGrid, showCutoutGuides = false)

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Icon(Icons.Rounded.BrightnessHigh, contentDescription = null, tint = LedCyan)
                        Text("Brillo", style = MaterialTheme.typography.labelLarge)
                    }
                    Text("${brightnessPct.roundToInt()}%", style = MaterialTheme.typography.labelLarge, color = LedCyan)
                }

                Slider(
                    value = brightnessPct,
                    onValueChange = { brightnessPct = it },
                    onValueChangeFinished = {
                        val hwLevel = ((brightnessPct / 100f) * 255f).roundToInt().coerceIn(0, 255)
                        scope.launch { container.hardwareBridge.setBrightness(hwLevel) }
                    },
                    valueRange = 0f..100f
                )
            }
        }

        // 3. Interruptores simples ON/OFF (cero jerga técnica)
        SimpleFeatureCard(
            icon = Icons.Rounded.DarkMode,
            title = "Reloj en pantalla",
            subtitle = "Muestra la hora cuando no estás usando el teléfono",
            checked = settings.aodEnabled,
            onCheckedChange = { on -> container.preferences.update { it.copy(aodEnabled = on) } }
        ) {
            if (settings.aodEnabled) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    AodSkin.entries.forEach { skin ->
                        FilterChip(
                            selected = settings.aodSkin == skin,
                            onClick = { container.preferences.update { it.copy(aodSkin = skin) } },
                            label = { Text(skin.simpleLabel()) }
                        )
                    }
                }
            }
        }

        SimpleFeatureCard(
            icon = Icons.Rounded.BatteryChargingFull,
            title = "Mostrar carga",
            subtitle = "Muestra el porcentaje y velocidad al enchufar el cable",
            checked = settings.chargingMonitorEnabled,
            onCheckedChange = { on -> container.preferences.update { it.copy(chargingMonitorEnabled = on) } }
        )

        SimpleFeatureCard(
            icon = Icons.Rounded.NotificationsActive,
            title = "Notificaciones",
            subtitle = if (listenerGranted) {
                "Muestra un ícono al recibir mensajes o llamadas"
            } else {
                "Toca para conceder permiso y mostrar íconos"
            },
            checked = settings.smartNotificationsEnabled && listenerGranted,
            onCheckedChange = { on ->
                if (on && !listenerGranted) {
                    container.preferences.update { it.copy(smartNotificationsEnabled = true) }
                    openNotificationAccessSettings("Notificaciones")
                } else {
                    container.preferences.update { it.copy(smartNotificationsEnabled = on) }
                }
            }
        )

        SimpleFeatureCard(
            icon = Icons.AutoMirrored.Rounded.VolumeUp,
            title = "Volumen y silencio",
            subtitle = "Muestra una barra al subir, bajar o silenciar",
            checked = settings.hudEnabled,
            onCheckedChange = { on -> container.preferences.update { it.copy(hudEnabled = on) } }
        )

        SimpleFeatureCard(
            icon = Icons.Rounded.Directions,
            title = "Navegación Maps",
            subtitle = "Flechas de giro paso a paso mientras conduces",
            checked = settings.mapsNavigationEnabled && listenerGranted,
            onCheckedChange = { on ->
                if (on && !listenerGranted) {
                    container.preferences.update { it.copy(mapsNavigationEnabled = true) }
                    openNotificationAccessSettings("Navegación Maps")
                } else {
                    container.preferences.update { it.copy(mapsNavigationEnabled = on) }
                }
            }
        )

        SimpleFeatureCard(
            icon = Icons.Rounded.Download,
            title = "Descargas y temporizadores",
            subtitle = "Barra de progreso automática al descargar o usar reloj",
            checked = settings.progressNotificationsEnabled && listenerGranted,
            onCheckedChange = { on ->
                if (on && !listenerGranted) {
                    container.preferences.update { it.copy(progressNotificationsEnabled = true) }
                    openNotificationAccessSettings("Descargas y temporizadores")
                } else {
                    container.preferences.update { it.copy(progressNotificationsEnabled = on) }
                }
            }
        )

        SimpleFeatureCard(
            icon = Icons.Rounded.GraphicEq,
            title = "Ritmo de música",
            subtitle = "Visualizador animado con Spotify, YouTube o cualquier app",
            checked = settings.visualizerEnabled && audioGranted,
            onCheckedChange = { on ->
                if (on && !audioGranted) {
                    recordAudioLauncher.launch(Manifest.permission.RECORD_AUDIO)
                } else {
                    container.audioVisualizer.setVisualizerEnabled(on)
                }
            }
        ) {
            if (settings.visualizerEnabled && audioGranted) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    VisualizerMode.entries.forEach { mode ->
                        FilterChip(
                            selected = settings.visualizerMode == mode,
                            onClick = { container.preferences.update { it.copy(visualizerMode = mode) } },
                            label = { Text(mode.simpleLabel()) }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SimpleFeatureCard(
    icon: ImageVector,
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    extraContent: (@Composable () -> Unit)? = null
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = SurfaceCard),
        shape = RoundedCornerShape(16.dp)
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Icon(icon, contentDescription = null, tint = if (checked) LedCyan else TextSecondary)
                    Column {
                        Text(
                            text = title,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = subtitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = TextSecondary
                        )
                    }
                }
                Switch(checked = checked, onCheckedChange = onCheckedChange)
            }
            extraContent?.invoke()
        }
    }
}
