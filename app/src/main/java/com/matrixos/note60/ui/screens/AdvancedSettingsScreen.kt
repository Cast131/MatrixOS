package com.matrixos.note60.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Build
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Http
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale
import com.matrixos.note60.data.NotificationRule
import com.matrixos.note60.di.MatrixAppContainer
import com.matrixos.note60.engine.MapManeuver
import com.matrixos.note60.engine.PixelIconId
import com.matrixos.note60.engine.PixelIcons
import com.matrixos.note60.hardware.BridgeState
import com.matrixos.note60.hardware.MatrixSpec
import com.matrixos.note60.service.MatrixForegroundService
import com.matrixos.note60.ui.theme.BorderSubtle
import com.matrixos.note60.ui.theme.LedAmber
import com.matrixos.note60.ui.theme.LedCyan
import com.matrixos.note60.ui.theme.LedError
import com.matrixos.note60.ui.theme.LedSuccess
import com.matrixos.note60.ui.theme.SurfaceCard
import com.matrixos.note60.ui.theme.SurfaceElevated
import com.matrixos.note60.ui.theme.TextSecondary
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

private data class InstalledAppOption(
    val packageName: String,
    val appLabel: String
)

/**
 * Ajustes Avanzados (⚙️): conserva toda la configuración técnica, reglas personalizadas,
 * simuladores de prueba, servidor Webhook HTTP y diagnóstico ADB/Shizuku.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AdvancedSettingsScreen(
    container: MatrixAppContainer,
    onShowMessage: (String) -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    val settings by container.preferences.settings.collectAsStateWithLifecycle()
    val hwStatus by container.hardwareBridge.status.collectAsStateWithLifecycle()
    val posture by container.postureMonitor.posture.collectAsStateWithLifecycle()
    val charging by container.chargingMonitor.telemetry.collectAsStateWithLifecycle()
    val serviceRunning by MatrixForegroundService.isRunning.collectAsStateWithLifecycle()
    val rules by container.rulesRepository.rules.collectAsStateWithLifecycle()
    val permissionGranted by container.notificationHub.permissionGranted.collectAsStateWithLifecycle()
    val listenerConnected by container.notificationHub.listenerConnected.collectAsStateWithLifecycle()
    val webhookRunning by container.webhookServer.isRunning.collectAsStateWithLifecycle()
    val activePort by container.webhookServer.activePort.collectAsStateWithLifecycle()
    val webhookErr by container.webhookServer.lastError.collectAsStateWithLifecycle()
    val webhookReq by container.webhookServer.lastRequestSummary.collectAsStateWithLifecycle()

    var editingRule by remember { mutableStateOf<NotificationRule?>(null) }
    var showRuleDialog by remember { mutableStateOf(false) }
    var portText by remember(settings.webhookPort) { mutableStateOf(settings.webhookPort.toString()) }
    var tokenText by remember(settings.webhookToken) { mutableStateOf(settings.webhookToken) }
    var localIp by remember { mutableStateOf("127.0.0.1") }
    LaunchedEffect(webhookRunning) {
        localIp = withContext(Dispatchers.IO) {
            container.webhookServer.getLocalWifiIp()
        }
    }
    val baseUrl = "http://$localIp:$activePort"

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                container.notificationHub.refreshPermissionState()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // 1. Condiciones de activación, batería y eventos HUD
        Card(
            colors = CardDefaults.cardColors(containerColor = SurfaceCard),
            shape = RoundedCornerShape(16.dp)
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text("Activación, batería y HUD", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)

                AdvSwitchRow("Solo boca abajo (z < -7.5)", settings.onlyFaceDown) { v ->
                    container.preferences.update { it.copy(onlyFaceDown = v) }
                }
                AdvSwitchRow("Solo con pantalla apagada", settings.onlyScreenOff) { v ->
                    container.preferences.update { it.copy(onlyScreenOff = v) }
                }
                AdvSwitchRow("Horario silencioso (${settings.quietStartHour}:00 - ${settings.quietEndHour}:00)", settings.quietHoursEnabled) { v ->
                    container.preferences.update { it.copy(quietHoursEnabled = v) }
                }
                AdvSwitchRow("Invertir eje horizontal (juegos y nivel)", settings.invertTiltX) { v ->
                    container.preferences.update { it.copy(invertTiltX = v) }
                }
                AdvSwitchRow("Invertir eje vertical (juegos y nivel)", settings.invertTiltY) { v ->
                    container.preferences.update { it.copy(invertTiltY = v) }
                }

                HorizontalDivider(color = BorderSubtle)

                Text(
                    text = "Límite de batería (aviso 6s): ${settings.chargeLimitPercent}%",
                    style = MaterialTheme.typography.labelLarge
                )
                Slider(
                    value = settings.chargeLimitPercent.toFloat(),
                    onValueChange = { p -> container.preferences.update { it.copy(chargeLimitPercent = p.roundToInt().coerceIn(70, 100)) } },
                    valueRange = 70f..100f
                )
                AdvSwitchRow("Vibración única al alcanzar límite", settings.chargeLimitVibrate) { v ->
                    container.preferences.update { it.copy(chargeLimitVibrate = v) }
                }

                HorizontalDivider(color = BorderSubtle)
                Text("Eventos individuales de estado rápido (HUD)", style = MaterialTheme.typography.labelLarge, color = TextSecondary)
                AdvSwitchRow("Volumen", settings.hudVolumeEnabled) { v ->
                    container.preferences.update { it.copy(hudVolumeEnabled = v) }
                }
                AdvSwitchRow("Timbre / Silencio / No molestar", settings.hudRingerDndEnabled) { v ->
                    container.preferences.update { it.copy(hudRingerDndEnabled = v) }
                }
                AdvSwitchRow("Bluetooth", settings.hudBluetoothEnabled) { v ->
                    container.preferences.update { it.copy(hudBluetoothEnabled = v) }
                }
                AdvSwitchRow("Wi-Fi / Hotspot", settings.hudWifiHotspotEnabled) { v ->
                    container.preferences.update { it.copy(hudWifiHotspotEnabled = v) }
                }
                AdvSwitchRow("Linterna", settings.hudTorchEnabled) { v ->
                    container.preferences.update { it.copy(hudTorchEnabled = v) }
                }
            }
        }

        // 2. Reglas personalizadas de notificaciones y progreso
        Card(
            colors = CardDefaults.cardColors(containerColor = SurfaceCard),
            shape = RoundedCornerShape(16.dp)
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
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(
                            if (permissionGranted) Icons.Rounded.CheckCircle else Icons.Rounded.Warning,
                            contentDescription = null,
                            tint = if (permissionGranted) LedSuccess else LedAmber
                        )
                        Column {
                            Text("Reglas de notificaciones", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                            Text(
                                text = if (permissionGranted && listenerConnected) "Listener conectado" else if (permissionGranted) "Permiso concedido" else "Permiso pendiente",
                                style = MaterialTheme.typography.bodySmall,
                                color = TextSecondary
                            )
                        }
                    }
                    OutlinedButton(onClick = {
                        context.startActivity(
                            Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        )
                    }) {
                        Icon(Icons.Rounded.Settings, contentDescription = null)
                    }
                }

                Button(
                    onClick = {
                        editingRule = null
                        showRuleDialog = true
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(Icons.Rounded.Add, contentDescription = null)
                    Spacer(Modifier.width(6.dp))
                    Text("Nueva regla personalizada")
                }

                rules.forEach { rule ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(SurfaceElevated, RoundedCornerShape(10.dp))
                            .padding(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        MiniPixelPreview(
                            grid = remember(rule.iconId) { PixelIcons.getIconBitmap20x15(rule.iconId) },
                            modifier = Modifier.size(44.dp, 33.dp)
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(rule.label, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(
                                text = rule.packageName.ifBlank { "Todas las apps" },
                                style = MaterialTheme.typography.bodySmall,
                                color = TextSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        IconButton(onClick = {
                            container.smartNotificationController.triggerTestRule(rule)
                            onShowMessage("Probando regla \"${rule.label}\"")
                        }) {
                            Icon(Icons.Rounded.PlayArrow, contentDescription = "Probar", tint = LedSuccess)
                        }
                        IconButton(onClick = {
                            editingRule = rule
                            showRuleDialog = true
                        }) {
                            Icon(Icons.Rounded.Edit, contentDescription = "Editar", tint = LedCyan)
                        }
                        IconButton(onClick = {
                            container.rulesRepository.deleteRule(rule.id)
                            onShowMessage("Regla eliminada")
                        }) {
                            Icon(Icons.Rounded.Delete, contentDescription = "Borrar", tint = LedError)
                        }
                        Switch(
                            checked = rule.enabled,
                            onCheckedChange = { on -> container.rulesRepository.toggleRule(rule.id, on) }
                        )
                    }
                }

                HorizontalDivider(color = BorderSubtle)
                Text("Opciones de barras de progreso", style = MaterialTheme.typography.labelLarge, color = TextSecondary)
                AdvSwitchRow("Incluir descargas nativas", settings.progressIncludeDownloads) { v ->
                    container.preferences.update { it.copy(progressIncludeDownloads = v) }
                }
                AdvSwitchRow("Incluir temporizadores", settings.progressIncludeTimers) { v ->
                    container.preferences.update { it.copy(progressIncludeTimers = v) }
                }
                OutlinedTextField(
                    value = settings.progressPackageFilter,
                    onValueChange = { pkg -> container.preferences.update { it.copy(progressPackageFilter = pkg) } },
                    label = { Text("Filtro de paquetes (coma-separado)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }

        // 3. Simulador de pruebas (Demo LEDs, Barra, Audio, Maps, Webhook)
        Card(
            colors = CardDefaults.cardColors(containerColor = SurfaceCard),
            shape = RoundedCornerShape(16.dp)
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text("Simulador de pruebas en LEDs", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)

                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    FilledTonalButton(onClick = {
                        container.matrixEngine.triggerTestAnimation(5000L)
                        onShowMessage("Prueba de LEDs (5s)")
                    }) { Text("Prueba de LEDs") }

                    FilledTonalButton(onClick = {
                        container.progressNotificationController.triggerTestProgress()
                        onShowMessage("Progreso 0→100% + ✓")
                    }) { Text("Probar progreso") }

                    FilledTonalButton(onClick = {
                        container.audioVisualizer.triggerDemo(5000L)
                        onShowMessage("Demo de música (5s)")
                    }) { Text("Demo música") }

                    FilledTonalButton(onClick = {
                        container.webhookServer.showExternalAlert("bolt", "WEBHOOK OK", 4000L, 255)
                        onShowMessage("Alerta Webhook (4s)")
                    }) { Text("Probar Webhook") }
                }

                Text("Simular giro Google Maps:", style = MaterialTheme.typography.labelLarge, color = TextSecondary)
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    MapManeuver.entries.forEach { m ->
                        FilledTonalButton(onClick = {
                            container.mapsNavigationController.triggerTestManeuver(m, "150 m")
                            onShowMessage("Maps: ${m.label}")
                        }) {
                            Text(m.label)
                        }
                    }
                }
            }
        }

        // 4. Servidor Webhook / Domótica
        Card(
            colors = CardDefaults.cardColors(containerColor = SurfaceCard),
            shape = RoundedCornerShape(16.dp)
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
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(Icons.Rounded.Http, contentDescription = null, tint = LedCyan)
                        Column {
                            Text("Servidor Webhook / Domótica", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                            Text(
                                text = if (webhookRunning) "Activo en $baseUrl" else "Detenido",
                                style = MaterialTheme.typography.bodySmall,
                                color = if (webhookRunning) LedSuccess else TextSecondary
                            )
                        }
                    }
                    Switch(
                        checked = webhookRunning || settings.webhookEnabled,
                        onCheckedChange = { enable ->
                            val port = portText.toIntOrNull()?.coerceIn(1024, 65535) ?: 8765
                            container.preferences.update {
                                it.copy(webhookEnabled = enable, webhookPort = port, webhookToken = tokenText.trim())
                            }
                            if (enable) container.webhookServer.start() else container.webhookServer.stop()
                        }
                    )
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = portText,
                        onValueChange = { portText = it.filter { ch -> ch.isDigit() }.take(5) },
                        label = { Text("Puerto") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        singleLine = true,
                        modifier = Modifier.weight(0.4f)
                    )
                    OutlinedTextField(
                        value = tokenText,
                        onValueChange = { tokenText = it },
                        label = { Text("Token (X-Token)") },
                        singleLine = true,
                        modifier = Modifier.weight(0.6f)
                    )
                }

                Button(
                    onClick = {
                        val port = portText.toIntOrNull()?.coerceIn(1024, 65535) ?: 8765
                        container.preferences.update {
                            it.copy(webhookPort = port, webhookToken = tokenText.trim())
                        }
                        if (webhookRunning) container.webhookServer.start()
                        onShowMessage("Puerto/token aplicados")
                    },
                    modifier = Modifier.fillMaxWidth()
                ) { Text("Aplicar puerto / token") }

                webhookReq?.let { Text("Última petición: $it", style = MaterialTheme.typography.bodySmall, color = LedCyan) }
                webhookErr?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = LedError) }

                val curlText = buildString {
                    val hdr = if (tokenText.isNotBlank()) " -H \"X-Token: ${tokenText.trim()}\"" else ""
                    append("curl -s $baseUrl/api/status$hdr\n")
                    append("curl -X POST $baseUrl/api/text$hdr -d '{\"text\":\"Puerta abierta\",\"durationMs\":6000}'\n")
                    append("curl -X POST $baseUrl/api/icon$hdr -d '{\"icon\":\"camera\",\"text\":\"Movimiento\"}'")
                }
                Surface(color = SurfaceElevated, shape = RoundedCornerShape(10.dp)) {
                    Column(modifier = Modifier.padding(10.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("Ejemplos cURL", style = MaterialTheme.typography.labelMedium, color = LedCyan)
                            IconButton(onClick = {
                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                cm.setPrimaryClip(ClipData.newPlainText("MatrixOS cURL", curlText))
                                onShowMessage("cURL copiado")
                            }) {
                                Icon(Icons.Rounded.ContentCopy, contentDescription = "Copiar", tint = LedCyan)
                            }
                        }
                        Text(curlText, style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace), color = TextSecondary)
                    }
                }
            }
        }

        // 5. Diagnóstico técnico (Daemon ADB / Shizuku / FPS / Sensores / Batería)
        Card(
            colors = CardDefaults.cardColors(containerColor = SurfaceCard),
            shape = RoundedCornerShape(16.dp)
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(Icons.Rounded.Build, contentDescription = null, tint = LedCyan)
                    Text("Diagnóstico técnico", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                }

                val bridgeName = when (hwStatus.bridgeState) {
                    BridgeState.ConnectedAdbDaemon -> "Daemon ADB"
                    BridgeState.ConnectedShizuku -> "Shizuku"
                    BridgeState.Disconnected -> "Desconectado"
                }
                Text("Puente: $bridgeName · ${hwStatus.statusDetail}", style = MaterialTheme.typography.bodySmall, color = TextSecondary)
                Text(
                    text = String.format(
                        Locale.US,
                        "FPS puente: %.1f · HAL=%s · XOS pausado=%s",
                        hwStatus.currentFps,
                        hwStatus.halAvailable.toString(),
                        container.hardwareBridge.xosPausedActive.toString()
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = TextSecondary
                )
                Text(
                    text = String.format(
                        Locale.US,
                        "Servicio FGS=%s · z=%.2f · Boca abajo=%s · Pantalla=%s",
                        serviceRunning.toString(),
                        posture.lastZAxis,
                        posture.isFaceDown.toString(),
                        posture.isScreenOn.toString()
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = TextSecondary
                )
                Text(
                    text = String.format(
                        Locale.US,
                        "Batería: %d%% · %.1f W (%d mA @ %d mV)",
                        charging.percent,
                        charging.watts,
                        abs(charging.currentMa).roundToInt(),
                        charging.voltageMv
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = TextSecondary
                )

                hwStatus.lastError?.let { Text("Último error: $it", style = MaterialTheme.typography.bodySmall, color = LedError) }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = {
                            container.hardwareBridge.reconnectAdbDaemon()
                            onShowMessage("Reconectando Daemon ADB...")
                        },
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Rounded.Refresh, contentDescription = null)
                        Spacer(Modifier.width(4.dp))
                        Text("Reconectar Daemon")
                    }
                    if (hwStatus.shizukuInstalled) {
                        OutlinedButton(onClick = {
                            if (hwStatus.shizukuWaitingPermission) container.hardwareBridge.requestShizukuPermission()
                            else container.hardwareBridge.reconnectAll()
                        }) {
                            Text(if (hwStatus.shizukuWaitingPermission) "Permiso Shizuku" else "Shizuku")
                        }
                    }
                }

                Surface(color = SurfaceElevated, shape = RoundedCornerShape(10.dp)) {
                    Column(modifier = Modifier.padding(10.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("Comando ADB Daemon", style = MaterialTheme.typography.labelMedium, color = LedCyan)
                            IconButton(onClick = {
                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                cm.setPrimaryClip(ClipData.newPlainText("MatrixAdbDaemon", hwStatus.adbLaunchCommand))
                                onShowMessage("Comando ADB copiado")
                            }) {
                                Icon(Icons.Rounded.ContentCopy, contentDescription = "Copiar ADB", tint = LedCyan)
                            }
                        }
                        Text(hwStatus.adbLaunchCommand, style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace), color = TextSecondary)
                    }
                }
            }
        }
    }

    if (showRuleDialog) {
        AdvRuleEditorDialog(
            initial = editingRule,
            onDismiss = { showRuleDialog = false },
            onSave = { rule ->
                container.rulesRepository.upsertRule(rule)
                showRuleDialog = false
                onShowMessage("Regla \"${rule.label}\" guardada")
            }
        )
    }
}

@Composable
private fun AdvSwitchRow(
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(text = title, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AdvRuleEditorDialog(
    initial: NotificationRule?,
    onDismiss: () -> Unit,
    onSave: (NotificationRule) -> Unit
) {
    val context = LocalContext.current
    var label by remember { mutableStateOf(initial?.label ?: "") }
    var packageName by remember { mutableStateOf(initial?.packageName ?: "") }
    var contactFilter by remember { mutableStateOf(initial?.contactFilter ?: "") }
    var keywordFilter by remember { mutableStateOf(initial?.keywordFilter ?: "") }
    var iconId by remember { mutableStateOf(initial?.iconId ?: PixelIconId.BELL) }
    var scrollSender by remember { mutableStateOf(initial?.scrollSender ?: true) }
    var persistentIndicator by remember { mutableStateOf(initial?.persistentIndicator ?: false) }
    var showAppPicker by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (initial == null) "Nueva regla" else "Editar regla") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 460.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedTextField(value = label, onValueChange = { label = it }, label = { Text("Nombre") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(value = packageName, onValueChange = { packageName = it }, label = { Text("Paquete app") }, singleLine = true, modifier = Modifier.weight(1f))
                    OutlinedButton(onClick = { showAppPicker = true }) { Text("Apps") }
                }
                OutlinedTextField(value = contactFilter, onValueChange = { contactFilter = it }, label = { Text("Filtro contacto") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = keywordFilter, onValueChange = { keywordFilter = it }, label = { Text("Palabras clave") }, singleLine = true, modifier = Modifier.fillMaxWidth())

                Text("Ícono 20×15", style = MaterialTheme.typography.labelLarge)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    PixelIconId.entries.forEach { candidate ->
                        val selected = candidate == iconId
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            modifier = Modifier
                                .clip(RoundedCornerShape(10.dp))
                                .border(if (selected) 2.dp else 1.dp, if (selected) LedCyan else BorderSubtle, RoundedCornerShape(10.dp))
                                .background(if (selected) LedCyan.copy(alpha = 0.14f) else SurfaceElevated)
                                .clickable { iconId = candidate }
                                .padding(6.dp)
                        ) {
                            MiniPixelPreview(
                                grid = remember(candidate) { PixelIcons.getIconBitmap20x15(candidate) },
                                modifier = Modifier.size(44.dp, 33.dp)
                            )
                            Text(candidate.label, style = MaterialTheme.typography.labelSmall, maxLines = 1)
                        }
                    }
                }
                AdvSwitchRow("Scroll del remitente", scrollSender) { scrollSender = it }
                AdvSwitchRow("Indicador fijo en reloj hasta leer", persistentIndicator) { persistentIndicator = it }
            }
        },
        confirmButton = {
            Button(onClick = {
                val cleanLabel = label.trim().ifEmpty {
                    if (packageName.isNotBlank()) packageName.substringAfterLast('.') else iconId.label
                }
                onSave(
                    NotificationRule(
                        id = initial?.id ?: java.util.UUID.randomUUID().toString(),
                        enabled = initial?.enabled ?: true,
                        label = cleanLabel,
                        packageName = packageName.trim(),
                        contactFilter = contactFilter.trim(),
                        keywordFilter = keywordFilter.trim(),
                        iconId = iconId,
                        scrollSender = scrollSender,
                        persistentIndicator = persistentIndicator
                    )
                )
            }) { Text("Guardar") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancelar") }
        }
    )

    if (showAppPicker) {
        val installedApps = remember {
            val pm = context.packageManager
            val mainIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            pm.queryIntentActivities(mainIntent, PackageManager.MATCH_ALL)
                .mapNotNull { ri ->
                    val pkg = ri.activityInfo?.packageName ?: return@mapNotNull null
                    val lbl = ri.loadLabel(pm)?.toString() ?: pkg
                    InstalledAppOption(pkg, lbl)
                }
                .distinctBy { it.packageName }
                .sortedBy { it.appLabel.lowercase() }
        }
        var query by remember { mutableStateOf("") }
        val filtered = remember(query, installedApps) {
            if (query.isBlank()) installedApps
            else installedApps.filter { it.appLabel.contains(query, true) || it.packageName.contains(query, true) }
        }
        AlertDialog(
            onDismissRequest = { showAppPicker = false },
            title = { Text("Elegir aplicación") },
            text = {
                Column(modifier = Modifier.fillMaxWidth().heightIn(max = 360.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(value = query, onValueChange = { query = it }, label = { Text("Buscar") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    FilterChip(selected = packageName.isBlank(), onClick = { packageName = ""; showAppPicker = false }, label = { Text("Todas las apps") })
                    LazyColumn(modifier = Modifier.weight(1f, fill = false)) {
                        items(filtered, key = { it.packageName }) { app ->
                            Column(
                                modifier = Modifier.fillMaxWidth().clickable { packageName = app.packageName; showAppPicker = false }.padding(vertical = 8.dp)
                            ) {
                                Text(app.appLabel, style = MaterialTheme.typography.bodyMedium)
                                Text(app.packageName, style = MaterialTheme.typography.bodySmall, color = TextSecondary)
                            }
                            HorizontalDivider(color = BorderSubtle)
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showAppPicker = false }) { Text("Cerrar") } }
        )
    }
}

@Composable
private fun MiniPixelPreview(
    grid: IntArray,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(6.dp))
            .background(Color(0xFF05070A))
            .padding(2.dp)
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val cellW = size.width / MatrixSpec.WIDTH
            val cellH = size.height / MatrixSpec.HEIGHT
            val r = min(cellW, cellH) * 0.38f
            for (y in 0 until MatrixSpec.HEIGHT) {
                for (x in 0 until MatrixSpec.WIDTH) {
                    if (!MatrixSpec.isPhysicalLed(x, y)) continue
                    val v = grid.getOrElse(y * MatrixSpec.WIDTH + x) { 0 }
                    drawCircle(
                        color = if (v > 0) Color.White.copy(alpha = (0.25f + (v / 255f) * 0.75f).coerceIn(0f, 1f)) else Color(0xFF1A202B),
                        radius = r,
                        center = Offset((x + 0.5f) * cellW, (y + 0.5f) * cellH)
                    )
                }
            }
        }
    }
}
