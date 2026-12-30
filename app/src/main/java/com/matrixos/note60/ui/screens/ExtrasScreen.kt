package com.matrixos.note60.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Casino
import androidx.compose.material.icons.rounded.Explore
import androidx.compose.material.icons.rounded.ExposurePlus1
import androidx.compose.material.icons.rounded.MonetizationOn
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Remove
import androidx.compose.material.icons.rounded.SelfImprovement
import androidx.compose.material.icons.rounded.SportsEsports
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Straighten
import androidx.compose.material.icons.rounded.Timer
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.matrixos.note60.di.MatrixAppContainer
import com.matrixos.note60.modules.ActiveTool
import com.matrixos.note60.modules.ArcadeGame
import com.matrixos.note60.modules.BreathingPreset
import com.matrixos.note60.ui.components.MatrixSimulator20x15
import com.matrixos.note60.ui.theme.BorderSubtle
import com.matrixos.note60.ui.theme.LedCyan
import com.matrixos.note60.ui.theme.LedError
import com.matrixos.note60.ui.theme.SurfaceCard
import com.matrixos.note60.ui.theme.SurfaceElevated
import com.matrixos.note60.ui.theme.TextSecondary
import java.util.Locale

private enum class ExtraTileKind {
    POMODORO,
    COMPASS,
    LEVEL,
    DICE,
    COIN,
    TALLY,
    BREATHING
}

@Composable
fun ExtrasScreen(
    container: MatrixAppContainer,
    onShowMessage: (String) -> Unit
) {
    val logicalGrid by container.matrixEngine.currentLogicalGrid.collectAsStateWithLifecycle()
    val activeDisplayName by container.matrixEngine.activeDisplayName.collectAsStateWithLifecycle()
    val activeManualId by container.matrixEngine.activeManualId.collectAsStateWithLifecycle()
    val toolState by container.toolsController.state.collectAsStateWithLifecycle()
    val arcadeState by container.arcadeController.state.collectAsStateWithLifecycle()

    val isDiceActive = toolState.activeTool == ActiveTool.DICE_COIN && !toolState.isCoinMode
    val isCoinActive = toolState.activeTool == ActiveTool.DICE_COIN && toolState.isCoinMode

    fun toggleUtility(kind: ExtraTileKind) {
        when (kind) {
            ExtraTileKind.POMODORO -> {
                if (toolState.activeTool == ActiveTool.POMODORO) container.toolsController.stopTool()
                else container.toolsController.startTool(ActiveTool.POMODORO)
            }
            ExtraTileKind.COMPASS -> {
                if (toolState.activeTool == ActiveTool.COMPASS) container.toolsController.stopTool()
                else container.toolsController.startTool(ActiveTool.COMPASS)
            }
            ExtraTileKind.LEVEL -> {
                if (toolState.activeTool == ActiveTool.BUBBLE_LEVEL) container.toolsController.stopTool()
                else container.toolsController.startTool(ActiveTool.BUBBLE_LEVEL)
            }
            ExtraTileKind.DICE -> {
                if (isDiceActive) container.toolsController.stopTool()
                else {
                    container.toolsController.setCoinMode(false)
                    container.toolsController.rollDiceOrCoin()
                }
            }
            ExtraTileKind.COIN -> {
                if (isCoinActive) container.toolsController.stopTool()
                else {
                    container.toolsController.setCoinMode(true)
                    container.toolsController.rollDiceOrCoin()
                }
            }
            ExtraTileKind.TALLY -> {
                if (toolState.activeTool == ActiveTool.TALLY) container.toolsController.stopTool()
                else container.toolsController.startTool(ActiveTool.TALLY)
            }
            ExtraTileKind.BREATHING -> {
                if (toolState.activeTool == ActiveTool.BREATHING) container.toolsController.stopTool()
                else container.toolsController.startTool(ActiveTool.BREATHING)
            }
        }
    }

    fun toggleGame(game: ArcadeGame) {
        if (arcadeState.activeGame == game) {
            container.arcadeController.stopGame()
        } else {
            container.arcadeController.startGame(game)
            onShowMessage("Inclina el teléfono o usa los botones para jugar")
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // Vista previa y botón rápido Detener
        Card(
            colors = CardDefaults.cardColors(containerColor = SurfaceCard),
            shape = RoundedCornerShape(16.dp)
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = if (activeManualId != null) "Mostrando ahora: $activeDisplayName" else "Elige una utilidad o juego",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = if (activeManualId != null) LedCyan else TextSecondary,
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
                MatrixSimulator20x15(logicalGrid = logicalGrid)
            }
        }

        // Controles contextuales solo para la utilidad o juego activo
        ActiveUtilityControls(container = container)
        ActiveArcadeControls(container = container)

        // Cuadrícula de Utilidades
        Text(
            text = "Utilidades",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold
        )

        val utilTiles = listOf(
            Triple(ExtraTileKind.POMODORO, "Pomodoro", Icons.Rounded.Timer) to (toolState.activeTool == ActiveTool.POMODORO),
            Triple(ExtraTileKind.COMPASS, "Brújula", Icons.Rounded.Explore) to (toolState.activeTool == ActiveTool.COMPASS),
            Triple(ExtraTileKind.LEVEL, "Nivel", Icons.Rounded.Straighten) to (toolState.activeTool == ActiveTool.BUBBLE_LEVEL),
            Triple(ExtraTileKind.DICE, "Dado", Icons.Rounded.Casino) to isDiceActive,
            Triple(ExtraTileKind.COIN, "Moneda", Icons.Rounded.MonetizationOn) to isCoinActive,
            Triple(ExtraTileKind.TALLY, "Contador", Icons.Rounded.ExposurePlus1) to (toolState.activeTool == ActiveTool.TALLY),
            Triple(ExtraTileKind.BREATHING, "Respiración", Icons.Rounded.SelfImprovement) to (toolState.activeTool == ActiveTool.BREATHING)
        )

        utilTiles.chunked(2).forEach { pair ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                pair.forEach { (item, active) ->
                    val (kind, title, icon) = item
                    ExclusiveGridCard(
                        title = title,
                        icon = icon,
                        active = active,
                        onClick = { toggleUtility(kind) },
                        modifier = Modifier.weight(1f)
                    )
                }
                if (pair.size == 1) {
                    Spacer(Modifier.weight(1f))
                }
            }
        }

        // Cuadrícula de Juegos
        Text(
            text = "Juegos",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold
        )

        val gameTiles = listOf(
            ArcadeGame.TILT_LABYRINTH to "Laberinto",
            ArcadeGame.PONG to "Pong",
            ArcadeGame.BRICK_BREAKER to "Bloques",
            ArcadeGame.ASTEROID_DODGE to "Asteroides"
        )

        gameTiles.chunked(2).forEach { pair ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                pair.forEach { (game, title) ->
                    ExclusiveGridCard(
                        title = title,
                        icon = Icons.Rounded.SportsEsports,
                        active = arcadeState.activeGame == game,
                        onClick = { toggleGame(game) },
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }

        Spacer(Modifier.height(10.dp))
    }
}

@Composable
private fun ExclusiveGridCard(
    title: String,
    icon: ImageVector,
    active: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        onClick = onClick,
        modifier = modifier,
        shape = RoundedCornerShape(16.dp),
        color = if (active) LedCyan.copy(alpha = 0.16f) else SurfaceCard,
        border = BorderStroke(
            width = if (active) 2.dp else 1.dp,
            color = if (active) LedCyan else BorderSubtle
        )
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(icon, contentDescription = null, tint = if (active) LedCyan else TextSecondary)
                if (active) {
                    Text(
                        text = "Activo",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold,
                        color = LedCyan
                    )
                }
            }
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold
            )
        }
    }
}

@Composable
private fun ActiveUtilityControls(container: MatrixAppContainer) {
    val s by container.toolsController.state.collectAsStateWithLifecycle()
    if (s.activeTool == ActiveTool.NONE) return

    Card(
        colors = CardDefaults.cardColors(containerColor = SurfaceCard),
        shape = RoundedCornerShape(16.dp)
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            when (s.activeTool) {
                ActiveTool.POMODORO -> {
                    val mm = s.pomodoroRemainingSec / 60
                    val ss = s.pomodoroRemainingSec % 60
                    Text(
                        text = String.format(Locale.US, "%s · %02d:%02d", if (s.pomodoroIsFocus) "Enfoque" else "Descanso", mm, ss),
                        style = MaterialTheme.typography.titleMedium,
                        color = LedCyan,
                        fontWeight = FontWeight.SemiBold
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { container.toolsController.startOrPausePomodoro() }, modifier = Modifier.weight(1f)) {
                            Icon(if (s.pomodoroRunning) Icons.Rounded.Pause else Icons.Rounded.PlayArrow, contentDescription = null)
                            Spacer(Modifier.width(4.dp))
                            Text(if (s.pomodoroRunning) "Pausar" else "Iniciar")
                        }
                        OutlinedButton(onClick = { container.toolsController.resetPomodoro() }) {
                            Icon(Icons.Rounded.Refresh, contentDescription = null)
                            Spacer(Modifier.width(4.dp))
                            Text("Reiniciar")
                        }
                    }
                }

                ActiveTool.COMPASS -> {
                    Text(
                        text = "Apuntando al Norte (${s.compassDegrees}°)",
                        style = MaterialTheme.typography.bodyMedium,
                        color = LedCyan
                    )
                }

                ActiveTool.BUBBLE_LEVEL -> {
                    Text(
                        text = if (s.isLevelCentered) "Superficie nivelada" else "Mueve el teléfono hasta centrar la burbuja",
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (s.isLevelCentered) LedCyan else TextSecondary
                    )
                }

                ActiveTool.DICE_COIN -> {
                    Button(
                        onClick = { container.toolsController.rollDiceOrCoin() },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Rounded.Casino, contentDescription = null)
                        Spacer(Modifier.width(6.dp))
                        Text(if (s.isCoinMode) "Lanzar moneda (${s.diceResult})" else "Tirar dado (${s.diceResult})")
                    }
                }

                ActiveTool.TALLY -> {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        FilledTonalButton(onClick = { container.toolsController.adjustTally(-1) }) {
                            Icon(Icons.Rounded.Remove, contentDescription = "Restar")
                        }
                        Text(
                            text = "${s.tallyCount}",
                            style = MaterialTheme.typography.headlineSmall,
                            fontWeight = FontWeight.Bold,
                            color = LedCyan
                        )
                        FilledTonalButton(onClick = { container.toolsController.adjustTally(1) }) {
                            Icon(Icons.Rounded.Add, contentDescription = "Sumar")
                        }
                        OutlinedButton(onClick = { container.toolsController.resetTally() }) {
                            Text("0")
                        }
                    }
                }

                ActiveTool.BREATHING -> {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        BreathingPreset.entries.forEach { preset ->
                            FilterChip(
                                selected = s.breathingPreset == preset,
                                onClick = { container.toolsController.setBreathingPreset(preset) },
                                label = { Text(preset.label) }
                            )
                        }
                    }
                }

                ActiveTool.NONE -> Unit
            }
        }
    }
}

@Composable
private fun ActiveArcadeControls(container: MatrixAppContainer) {
    val arcadeState by container.arcadeController.state.collectAsStateWithLifecycle()
    val game = arcadeState.activeGame ?: return

    Card(
        colors = CardDefaults.cardColors(containerColor = SurfaceCard),
        shape = RoundedCornerShape(16.dp)
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            val hudLine = when (game) {
                ArcadeGame.TILT_LABYRINTH -> "Nivel ${arcadeState.level}/3 · Puntos: ${arcadeState.score}"
                ArcadeGame.PONG -> "Tú ${arcadeState.score} - ${arcadeState.secondaryScore} Máquina"
                ArcadeGame.BRICK_BREAKER -> "Puntos: ${arcadeState.score} · Vidas: ${arcadeState.lives}"
                ArcadeGame.ASTEROID_DODGE -> "Puntos: ${arcadeState.score}"
            }
            Text(text = hudLine, style = MaterialTheme.typography.titleSmall, color = LedCyan, fontWeight = FontWeight.SemiBold)

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                HoldPadButton(
                    label = "Izquierda",
                    icon = { Icon(Icons.AutoMirrored.Rounded.KeyboardArrowLeft, contentDescription = null) },
                    onPressState = { held -> container.arcadeController.setDirectionalHold(if (held) -1 else 0) },
                    onTap = { container.arcadeController.nudgeInput(-1) },
                    modifier = Modifier.weight(1f)
                )
                HoldPadButton(
                    label = "Derecha",
                    icon = { Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, contentDescription = null) },
                    onPressState = { held -> container.arcadeController.setDirectionalHold(if (held) 1 else 0) },
                    onTap = { container.arcadeController.nudgeInput(1) },
                    modifier = Modifier.weight(1f)
                )
            }

            if (arcadeState.gameOver) {
                Button(
                    onClick = { container.arcadeController.startGame(game) },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(Icons.Rounded.Refresh, contentDescription = null)
                    Spacer(Modifier.width(6.dp))
                    Text("Jugar otra vez")
                }
            }
        }
    }
}

@Composable
private fun HoldPadButton(
    label: String,
    icon: @Composable () -> Unit,
    onPressState: (Boolean) -> Unit,
    onTap: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier
            .height(52.dp)
            .pointerInput(Unit) {
                detectTapGestures(
                    onPress = {
                        onPressState(true)
                        val released = tryAwaitRelease()
                        onPressState(false)
                        if (released) onTap()
                    }
                )
            },
        shape = RoundedCornerShape(12.dp),
        color = SurfaceElevated
    ) {
        Box(contentAlignment = Alignment.Center) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                icon()
                Text(label, style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}
