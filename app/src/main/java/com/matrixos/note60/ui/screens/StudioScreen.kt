package com.matrixos.note60.ui.screens

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoFixHigh
import androidx.compose.material.icons.rounded.CleaningServices
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.InvertColors
import androidx.compose.material.icons.rounded.MovieCreation
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Save
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RangeSlider
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.matrixos.note60.data.MatrixFrame
import com.matrixos.note60.data.SavedClip
import com.matrixos.note60.data.StudioEmojiEntry
import com.matrixos.note60.data.StudioInjectResult
import com.matrixos.note60.di.MatrixAppContainer
import com.matrixos.note60.engine.MatrixEngine
import com.matrixos.note60.engine.MatrixLayer
import com.matrixos.note60.hardware.MatrixSpec
import com.matrixos.note60.media.ConversionOptions
import com.matrixos.note60.media.CropMode
import com.matrixos.note60.media.DecodedMediaSource
import com.matrixos.note60.media.MediaConverter
import com.matrixos.note60.media.MediaPreset
import com.matrixos.note60.media.MediaProbeInfo
import com.matrixos.note60.ui.components.MatrixSimulator20x15
import com.matrixos.note60.ui.theme.BorderSubtle
import com.matrixos.note60.ui.theme.LedAmber
import com.matrixos.note60.ui.theme.LedCyan
import com.matrixos.note60.ui.theme.LedError
import com.matrixos.note60.ui.theme.SurfaceCard
import com.matrixos.note60.ui.theme.SurfaceElevated
import com.matrixos.note60.ui.theme.TextSecondary
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.min
import kotlin.math.roundToInt

private enum class StudioMode(val label: String) {
    CANVAS("Dibujar"),
    CONVERTER("GIF / Video")
}

@Composable
fun StudioScreen(
    container: MatrixAppContainer,
    onShowMessage: (String) -> Unit
) {
    var mode by remember { mutableStateOf(StudioMode.CANVAS) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
            StudioMode.entries.forEachIndexed { index, item ->
                SegmentedButton(
                    selected = mode == item,
                    onClick = { mode = item },
                    shape = SegmentedButtonDefaults.itemShape(index = index, count = StudioMode.entries.size)
                ) {
                    Text(item.label)
                }
            }
        }

        when (mode) {
            StudioMode.CANVAS -> LiveCanvasSection(container, onShowMessage)
            StudioMode.CONVERTER -> MediaConverterSection(container, onShowMessage)
        }

        SavedClipsSection(container, onShowMessage)
        StudioSavedEntriesCard(container, onShowMessage)

        Spacer(Modifier.height(12.dp))
    }
}

@Composable
private fun LiveCanvasSection(
    container: MatrixAppContainer,
    onShowMessage: (String) -> Unit
) {
    val scope = rememberCoroutineScope()
    var canvasGrid by remember { mutableStateOf(IntArray(MatrixSpec.LOGICAL_PIXELS)) }
    var brushLevel by remember { mutableIntStateOf(255) }
    var mirrorLive by remember { mutableStateOf(true) }
    var designName by remember { mutableStateOf("Mi dibujo") }
    var isSaving by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        container.matrixEngine.registerManualStopHandler("studio_canvas") {
            mirrorLive = false
        }
    }

    LaunchedEffect(canvasGrid, mirrorLive) {
        if (mirrorLive) {
            val snapshot = canvasGrid.copyOf()
            container.matrixEngine.activateExclusiveManual(
                MatrixLayer(
                    id = "studio_canvas",
                    displayName = "Dibujo en vivo",
                    priority = MatrixEngine.PRIORITY_MANUAL_EXCLUSIVE,
                    targetFps = 6
                ) { canvas, _ ->
                    canvas.drawBitmap20x15(snapshot)
                }
            )
        } else {
            container.matrixEngine.stopManualMode("studio_canvas")
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            container.matrixEngine.stopManualMode("studio_canvas")
        }
    }

    Card(
        colors = CardDefaults.cardColors(containerColor = SurfaceCard),
        shape = RoundedCornerShape(16.dp)
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            MatrixSimulator20x15(
                logicalGrid = canvasGrid,
                interactive = true,
                showCutoutGuides = true,
                onCellInteract = { x, y ->
                    val idx = y * MatrixSpec.WIDTH + x
                    if (canvasGrid[idx] != brushLevel) {
                        val copy = canvasGrid.copyOf()
                        copy[idx] = brushLevel
                        canvasGrid = copy
                    }
                }
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                val levels = listOf(0 to "Borrar", 64 to "Suave", 140 to "Medio", 255 to "Fuerte")
                levels.forEach { (lvl, label) ->
                    FilterChip(
                        selected = brushLevel == lvl,
                        onClick = { brushLevel = lvl },
                        label = { Text(label) },
                        modifier = Modifier.weight(1f)
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Ver atrás en vivo", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                Switch(
                    checked = mirrorLive,
                    onCheckedChange = { mirrorLive = it }
                )
            }

            OutlinedTextField(
                value = designName,
                onValueChange = { designName = it },
                label = { Text("Nombre del diseño") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(
                    onClick = { canvasGrid = IntArray(MatrixSpec.LOGICAL_PIXELS) },
                    modifier = Modifier.weight(0.36f)
                ) {
                    Icon(Icons.Rounded.CleaningServices, contentDescription = null)
                    Spacer(Modifier.width(4.dp))
                    Text("Limpiar")
                }

                FilledTonalButton(
                    enabled = !isSaving,
                    onClick = {
                        scope.launch {
                            isSaving = true
                            val saved = container.savedClipsRepository.saveClip(
                                name = designName,
                                frames = listOf(MatrixFrame(1500, canvasGrid.copyOf()))
                            )
                            isSaving = false
                            onShowMessage(if (saved != null) "Guardado en MatrixOS" else "Error al guardar")
                        }
                    },
                    modifier = Modifier.weight(0.64f)
                ) {
                    Icon(Icons.Rounded.Save, contentDescription = null)
                    Spacer(Modifier.width(4.dp))
                    Text("Guardar en MatrixOS")
                }
            }

            Button(
                enabled = !isSaving,
                onClick = {
                    scope.launch {
                        isSaving = true
                        val result = container.studioRepository.injectDesign(
                            name = designName,
                            frames = listOf(MatrixFrame(durationMs = 2000, pixels20x15 = canvasGrid.copyOf()))
                        )
                        isSaving = false
                        when (result) {
                            is StudioInjectResult.Success -> onShowMessage("Guardado en el teléfono")
                            is StudioInjectResult.Failure -> onShowMessage("No se pudo guardar: ${result.reason}")
                        }
                    }
                },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Guardar en Active Matrix Studio")
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MediaConverterSection(
    container: MatrixAppContainer,
    onShowMessage: (String) -> Unit
) {
    val scope = rememberCoroutineScope()

    var selectedUri by remember { mutableStateOf<android.net.Uri?>(null) }
    var probeInfo by remember { mutableStateOf<MediaProbeInfo?>(null) }
    var decodedSource by remember { mutableStateOf<DecodedMediaSource?>(null) }
    var isDecoding by remember { mutableStateOf(false) }
    var isSaving by remember { mutableStateOf(false) }
    var showManualTuning by remember { mutableStateOf(false) }

    // Segmento de video (segundos) y FPS de captura
    var videoRange by remember { mutableStateOf(0f..6f) }
    var videoCaptureFps by remember { mutableFloatStateOf(15f) }

    // Presets y controles visuales
    var preset by remember { mutableStateOf(MediaPreset.AUTO) }
    var cropMode by remember { mutableStateOf(CropMode.FILL) }
    var zoom by remember { mutableFloatStateOf(1.0f) }
    var invertColors by remember { mutableStateOf(false) }
    var speedMultiplier by remember { mutableFloatStateOf(1.0f) }
    var pingPong by remember { mutableStateOf(false) }

    // Ajuste manual colapsable
    var manualContrast by remember { mutableFloatStateOf(1.0f) }
    var manualThreshold by remember { mutableFloatStateOf(0f) }
    var manualGamma by remember { mutableFloatStateOf(2.2f) }

    var designName by remember { mutableStateOf("Mi clip") }
    var convertedFrames by remember { mutableStateOf<List<MatrixFrame>>(emptyList()) }
    var previewIndex by remember { mutableIntStateOf(0) }
    var isPlayingLive by remember { mutableStateOf(false) }

    fun decodeSelected(startSec: Float, endSec: Float, fps: Int) {
        val uri = selectedUri ?: return
        scope.launch {
            isDecoding = true
            isPlayingLive = false
            container.matrixEngine.stopManualMode("studio_converter")
            val res = container.mediaConverter.decodeUri(
                uri = uri,
                videoStartMs = (startSec * 1000f).toLong(),
                videoEndMs = (endSec * 1000f).toLong(),
                videoFps = fps
            )
            isDecoding = false
            res.onSuccess { src ->
                decodedSource = src
                designName = src.displayName.substringBeforeLast('.').take(24).ifEmpty { "Mi clip" }
                previewIndex = 0
                isPlayingLive = true
            }.onFailure { err ->
                onShowMessage("No se pudo decodificar: ${err.message}")
            }
        }
    }

    val launcher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        selectedUri = uri
        scope.launch {
            isDecoding = true
            val probe = container.mediaConverter.probeMedia(uri).getOrNull()
            probeInfo = probe
            if (probe?.isVideo == true) {
                val totalSec = (probe.durationMs / 1000f).coerceAtLeast(0.5f)
                val endSec = minOf(totalSec, 6f).coerceAtLeast(minOf(totalSec, 0.5f))
                videoRange = 0f..endSec
                decodeSelected(0f, endSec, videoCaptureFps.roundToInt())
            } else {
                decodeSelected(0f, 6f, 15)
            }
        }
    }

    LaunchedEffect(Unit) {
        container.matrixEngine.registerManualStopHandler("studio_converter") {
            isPlayingLive = false
        }
    }

    LaunchedEffect(
        decodedSource,
        preset,
        cropMode,
        zoom,
        invertColors,
        speedMultiplier,
        pingPong,
        manualContrast,
        manualThreshold,
        manualGamma
    ) {
        val src = decodedSource ?: return@LaunchedEffect
        val opts = ConversionOptions(
            preset = preset,
            cropMode = cropMode,
            zoom = zoom,
            invertColors = invertColors,
            speedMultiplier = speedMultiplier,
            pingPong = pingPong,
            contrast = manualContrast,
            threshold = manualThreshold.roundToInt(),
            gamma = manualGamma
        )
        convertedFrames = container.mediaConverter.processFrames(src, opts)
        if (previewIndex >= convertedFrames.size) previewIndex = 0
    }

    // Avance de vista previa respetando durationMs real de cada cuadro
    LaunchedEffect(convertedFrames) {
        if (convertedFrames.size <= 1) return@LaunchedEffect
        while (true) {
            val frame = convertedFrames.getOrNull(previewIndex) ?: break
            delay(frame.durationMs.toLong().coerceAtLeast(25L))
            previewIndex = (previewIndex + 1) % convertedFrames.size
        }
    }

    // Reproducción en matriz LED respetando timestamps exactos
    LaunchedEffect(convertedFrames, isPlayingLive) {
        if (convertedFrames.isEmpty() || !isPlayingLive) {
            container.matrixEngine.stopManualMode("studio_converter")
            return@LaunchedEffect
        }
        val framesCopy = convertedFrames.map { MatrixFrame(it.durationMs, it.pixels20x15.copyOf()) }
        val totalCycleMs = framesCopy.sumOf { it.durationMs.toLong() }.coerceAtLeast(50L)
        val startedAt = System.currentTimeMillis()
        val avgFps = ((framesCopy.size * 1000f) / totalCycleMs.toFloat()).roundToInt().coerceIn(4, 24)

        container.matrixEngine.activateExclusiveManual(
            MatrixLayer(
                id = "studio_converter",
                displayName = "GIF / Video en vivo",
                priority = MatrixEngine.PRIORITY_MANUAL_EXCLUSIVE,
                targetFps = avgFps,
                createdAtMs = startedAt
            ) { canvas, now ->
                val elapsed = (now - startedAt).coerceAtLeast(0L) % totalCycleMs
                var acc = 0L
                var chosen = framesCopy.last()
                for (f in framesCopy) {
                    acc += f.durationMs
                    if (elapsed < acc) {
                        chosen = f
                        break
                    }
                }
                canvas.drawBitmap20x15(chosen.pixels20x15)
            }
        )
    }

    DisposableEffect(Unit) {
        onDispose {
            container.matrixEngine.stopManualMode("studio_converter")
        }
    }

    Card(
        colors = CardDefaults.cardColors(containerColor = SurfaceCard),
        shape = RoundedCornerShape(16.dp)
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Button(
                onClick = { launcher.launch(arrayOf("image/*", "video/*")) },
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(Icons.Rounded.MovieCreation, contentDescription = null)
                Spacer(Modifier.width(6.dp))
                Text("Elegir GIF o video")
            }

            if (isDecoding) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }

            // Recorte de segmento para videos
            val vidInfo = probeInfo
            if (vidInfo != null && vidInfo.isVideo && vidInfo.durationMs > 500L) {
                val totalSec = (vidInfo.durationMs / 1000f).coerceAtLeast(0.5f)
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(SurfaceElevated, RoundedCornerShape(12.dp))
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = String.format(
                            Locale.US,
                            "Tramo del video: %.1fs – %.1fs (de %.1fs · máx 12s)",
                            videoRange.start,
                            videoRange.endInclusive,
                            totalSec
                        ),
                        style = MaterialTheme.typography.labelLarge,
                        color = LedCyan
                    )
                    RangeSlider(
                        value = videoRange,
                        onValueChange = { next ->
                            val start = next.start.coerceIn(0f, (totalSec - 0.5f).coerceAtLeast(0f))
                            var end = next.endInclusive.coerceIn(start + 0.5f, totalSec)
                            if (end - start > MediaConverter.MAX_VIDEO_SPAN_MS / 1000f) {
                                end = start + MediaConverter.MAX_VIDEO_SPAN_MS / 1000f
                            }
                            videoRange = start..end
                        },
                        valueRange = 0f..totalSec
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Fluidez: ${videoCaptureFps.roundToInt()} cuadros/s",
                            style = MaterialTheme.typography.labelMedium
                        )
                        FilledTonalButton(
                            enabled = !isDecoding,
                            onClick = {
                                decodeSelected(
                                    videoRange.start,
                                    videoRange.endInclusive,
                                    videoCaptureFps.roundToInt()
                                )
                            }
                        ) {
                            Text("Aplicar tramo")
                        }
                    }
                    Slider(
                        value = videoCaptureFps,
                        onValueChange = { videoCaptureFps = it },
                        valueRange = 8f..24f
                    )
                }
            }

            val currentGrid = convertedFrames.getOrNull(previewIndex)?.pixels20x15
                ?: IntArray(MatrixSpec.LOGICAL_PIXELS)

            MatrixSimulator20x15(logicalGrid = currentGrid, showCutoutGuides = false)

            if (convertedFrames.isNotEmpty()) {
                val totalClipMs = convertedFrames.sumOf { it.durationMs }
                Text(
                    text = String.format(Locale.US, "%d cuadros · %.1fs", convertedFrames.size, totalClipMs / 1000f),
                    style = MaterialTheme.typography.bodySmall,
                    color = LedCyan
                )
            }

            // Aviso inteligente de fondo blanco
            if (decodedSource?.hasBrightBackground == true && !invertColors) {
                Surface(
                    onClick = { invertColors = true },
                    color = LedAmber.copy(alpha = 0.16f),
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(1.dp, LedAmber.copy(alpha = 0.5f))
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(10.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Fondo blanco detectado · Toca para invertir colores",
                            style = MaterialTheme.typography.labelMedium,
                            color = LedAmber,
                            modifier = Modifier.weight(1f)
                        )
                        Icon(Icons.Rounded.InvertColors, contentDescription = null, tint = LedAmber)
                    }
                }
            }

            // 5 Presets de 1 toque
            Text("Estilo visual", style = MaterialTheme.typography.labelLarge, color = TextSecondary)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                MediaPreset.entries.forEach { p ->
                    FilterChip(
                        selected = preset == p,
                        onClick = { preset = p },
                        label = { Text(p.label) }
                    )
                }
            }

            // Encuadre y Zoom
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                CropMode.entries.forEach { cm ->
                    FilterChip(
                        selected = cropMode == cm,
                        onClick = { cropMode = cm },
                        label = { Text(cm.label) }
                    )
                }
                Spacer(Modifier.width(4.dp))
                Text(
                    text = String.format(Locale.US, "Zoom %.1fx", zoom),
                    style = MaterialTheme.typography.labelLarge,
                    color = LedCyan
                )
            }
            Slider(
                value = zoom,
                onValueChange = { zoom = it },
                valueRange = 1.0f..2.5f
            )

            // Invertir, Velocidad y Rebote
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                val speeds = listOf(0.5f to "0.5x", 1.0f to "1x", 1.5f to "1.5x", 2.0f to "2x")
                speeds.forEach { (sp, lbl) ->
                    FilterChip(
                        selected = speedMultiplier == sp,
                        onClick = { speedMultiplier = sp },
                        label = { Text(lbl) }
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Invertir colores", style = MaterialTheme.typography.bodyMedium)
                Switch(checked = invertColors, onCheckedChange = { invertColors = it })
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Rebote (Ping-Pong)", style = MaterialTheme.typography.bodyMedium)
                Switch(checked = pingPong, onCheckedChange = { pingPong = it })
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Ver atrás en vivo", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                Switch(
                    checked = isPlayingLive,
                    enabled = convertedFrames.isNotEmpty(),
                    onCheckedChange = { isPlayingLive = it }
                )
            }

            // Ajuste manual colapsado
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { showManualTuning = !showManualTuning }
                    .padding(vertical = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Rounded.AutoFixHigh, contentDescription = null, tint = TextSecondary)
                    Spacer(Modifier.width(6.dp))
                    Text("Ajuste manual", style = MaterialTheme.typography.labelLarge, color = TextSecondary)
                }
                Icon(
                    if (showManualTuning) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                    contentDescription = null,
                    tint = TextSecondary
                )
            }

            if (showManualTuning) {
                Text(String.format(Locale.US, "Contraste: %.2fx", manualContrast), style = MaterialTheme.typography.labelMedium)
                Slider(value = manualContrast, onValueChange = { manualContrast = it }, valueRange = 0.5f..2.5f)

                Text("Umbral negro: ${manualThreshold.roundToInt()}", style = MaterialTheme.typography.labelMedium)
                Slider(value = manualThreshold, onValueChange = { manualThreshold = it }, valueRange = 0f..200f)

                Text(String.format(Locale.US, "Gamma LED: %.1f", manualGamma), style = MaterialTheme.typography.labelMedium)
                Slider(value = manualGamma, onValueChange = { manualGamma = it }, valueRange = 1.2f..3.0f)
            }

            OutlinedTextField(
                value = designName,
                onValueChange = { designName = it },
                label = { Text("Nombre del clip") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                FilledTonalButton(
                    enabled = convertedFrames.isNotEmpty() && !isSaving,
                    onClick = {
                        scope.launch {
                            isSaving = true
                            val saved = container.savedClipsRepository.saveClip(designName, convertedFrames)
                            isSaving = false
                            onShowMessage(if (saved != null) "Guardado en MatrixOS" else "Error al guardar")
                        }
                    },
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Rounded.Save, contentDescription = null)
                    Spacer(Modifier.width(4.dp))
                    Text("Guardar en MatrixOS")
                }

                Button(
                    enabled = convertedFrames.isNotEmpty() && !isSaving,
                    onClick = {
                        scope.launch {
                            isSaving = true
                            val result = container.studioRepository.injectDesign(
                                name = designName,
                                frames = convertedFrames
                            )
                            isSaving = false
                            when (result) {
                                is StudioInjectResult.Success -> onShowMessage("Guardado en Active Matrix Studio")
                                is StudioInjectResult.Failure -> onShowMessage("Error: ${result.reason}")
                            }
                        }
                    },
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Guardar en Studio")
                }
            }
        }
    }
}

@Composable
private fun SavedClipsSection(
    container: MatrixAppContainer,
    onShowMessage: (String) -> Unit
) {
    val scope = rememberCoroutineScope()
    val clips by container.savedClipsRepository.clips.collectAsStateWithLifecycle()
    val activeManualId by container.matrixEngine.activeManualId.collectAsStateWithLifecycle()

    Card(
        colors = CardDefaults.cardColors(containerColor = SurfaceCard),
        shape = RoundedCornerShape(16.dp)
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                text = "Tus creaciones (${clips.size})",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold
            )

            if (clips.isEmpty()) {
                Text(
                    text = "Guarda tus dibujos o clips para reproducirlos en 1 toque.",
                    style = MaterialTheme.typography.bodySmall,
                    color = TextSecondary
                )
            } else {
                LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    items(clips, key = { it.id }) { clip ->
                        val layerId = "saved_clip_${clip.id}"
                        val isPlayingThis = activeManualId == layerId
                        SavedClipTile(
                            clip = clip,
                            isPlaying = isPlayingThis,
                            onClick = {
                                if (isPlayingThis) {
                                    container.matrixEngine.stopManualMode(layerId)
                                } else {
                                    playSavedClip(container, clip)
                                    onShowMessage("Reproduciendo \"${clip.name}\"")
                                }
                            },
                            onDelete = {
                                if (isPlayingThis) container.matrixEngine.stopManualMode(layerId)
                                scope.launch { container.savedClipsRepository.deleteClip(clip.id) }
                            }
                        )
                    }
                }
            }
        }
    }
}

private fun playSavedClip(container: MatrixAppContainer, clip: SavedClip) {
    val layerId = "saved_clip_${clip.id}"
    val framesCopy = clip.frames.map { MatrixFrame(it.durationMs, it.pixels20x15.copyOf()) }
    val totalMs = framesCopy.sumOf { it.durationMs.toLong() }.coerceAtLeast(50L)
    val startedAt = System.currentTimeMillis()
    val avgFps = if (framesCopy.size <= 1) 4 else ((framesCopy.size * 1000f) / totalMs).roundToInt().coerceIn(4, 24)

    container.matrixEngine.activateExclusiveManual(
        MatrixLayer(
            id = layerId,
            displayName = clip.name,
            priority = MatrixEngine.PRIORITY_MANUAL_EXCLUSIVE,
            targetFps = avgFps,
            createdAtMs = startedAt
        ) { canvas, now ->
            if (framesCopy.size == 1) {
                canvas.drawBitmap20x15(framesCopy[0].pixels20x15)
            } else {
                val elapsed = (now - startedAt).coerceAtLeast(0L) % totalMs
                var acc = 0L
                var chosen = framesCopy.last()
                for (f in framesCopy) {
                    acc += f.durationMs
                    if (elapsed < acc) {
                        chosen = f
                        break
                    }
                }
                canvas.drawBitmap20x15(chosen.pixels20x15)
            }
        }
    )
}

@Composable
private fun SavedClipTile(
    clip: SavedClip,
    isPlaying: Boolean,
    onClick: () -> Unit,
    onDelete: () -> Unit
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(12.dp),
        color = if (isPlaying) LedCyan.copy(alpha = 0.16f) else SurfaceElevated,
        border = BorderStroke(if (isPlaying) 2.dp else 1.dp, if (isPlaying) LedCyan else BorderSubtle),
        modifier = Modifier.width(126.dp)
    ) {
        Column(
            modifier = Modifier.padding(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            ClipThumbPreview(
                grid = clip.thumbnailGrid,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(66.dp)
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = clip.name,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                IconButton(
                    onClick = onDelete,
                    modifier = Modifier.size(24.dp)
                ) {
                    Icon(
                        if (isPlaying) Icons.Rounded.Stop else Icons.Rounded.Delete,
                        contentDescription = null,
                        tint = if (isPlaying) LedCyan else LedError,
                        modifier = Modifier.size(16.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun ClipThumbPreview(grid: IntArray, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(8.dp))
            .background(Color(0xFF05070A))
            .padding(3.dp)
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val cellW = size.width / MatrixSpec.WIDTH
            val cellH = size.height / MatrixSpec.HEIGHT
            val r = min(cellW, cellH) * 0.36f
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

@Composable
private fun StudioSavedEntriesCard(
    container: MatrixAppContainer,
    onShowMessage: (String) -> Unit
) {
    val scope = rememberCoroutineScope()
    var entries by remember { mutableStateOf<List<StudioEmojiEntry>>(emptyList()) }

    fun reload() {
        scope.launch {
            entries = container.studioRepository.listCustomEntries()
        }
    }

    LaunchedEffect(Unit) { reload() }

    Card(
        colors = CardDefaults.cardColors(containerColor = SurfaceCard),
        shape = RoundedCornerShape(16.dp)
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "En Active Matrix Studio (${entries.size})",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold
                )
                IconButton(onClick = { reload() }) {
                    Icon(Icons.Rounded.Refresh, contentDescription = "Actualizar")
                }
            }

            if (entries.isEmpty()) {
                Text(
                    text = "Todavía no hay diseños inyectados.",
                    style = MaterialTheme.typography.bodySmall,
                    color = TextSecondary
                )
            } else {
                entries.take(8).forEach { entry ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(entry.name, style = MaterialTheme.typography.bodyMedium)
                            Text(
                                text = if (entry.type == "animation") "Animación" else "Imagen fija",
                                style = MaterialTheme.typography.bodySmall,
                                color = TextSecondary
                            )
                        }
                        IconButton(
                            onClick = {
                                scope.launch {
                                    if (container.studioRepository.deleteEntry(entry.id)) {
                                        onShowMessage("Diseño eliminado")
                                        reload()
                                    }
                                }
                            }
                        ) {
                            Icon(Icons.Rounded.Delete, contentDescription = "Eliminar", tint = LedError)
                        }
                    }
                }
            }
        }
    }
}
