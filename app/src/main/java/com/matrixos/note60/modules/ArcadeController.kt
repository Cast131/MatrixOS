package com.matrixos.note60.modules

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.util.Log
import com.matrixos.note60.data.MatrixPreferences
import com.matrixos.note60.engine.FontSize
import com.matrixos.note60.engine.MarqueeScroller
import com.matrixos.note60.engine.MatrixCanvas
import com.matrixos.note60.engine.MatrixEngine
import com.matrixos.note60.engine.MatrixLayer
import com.matrixos.note60.hardware.MatrixSpec
import com.matrixos.note60.hardware.TiltInputMapper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.random.Random

enum class ArcadeGame(val label: String) {
    TILT_LABYRINTH("Laberinto"),
    PONG("Pong"),
    BRICK_BREAKER("Bricks"),
    ASTEROID_DODGE("Asteroides")
}

data class ArcadeUiState(
    val activeGame: ArcadeGame? = null,
    val score: Int = 0,
    val secondaryScore: Int = 0,
    val level: Int = 1,
    val lives: Int = 3,
    val gameOver: Boolean = false
)

/**
 * Micro-Arcade 20x15 (Prioridad 90, targetFps=18):
 * Controles por inclinación (TYPE_ACCELEROMETER), botones táctiles Izq/Der y botones de volumen.
 */
class ArcadeController(
    context: Context,
    preferences: MatrixPreferences,
    private val matrixEngine: MatrixEngine
) : SensorEventListener {

    companion object {
        private const val TAG = "ArcadeController"
        private const val LAYER_ID = "extras_arcade"
        private const val STEP_MS = 55L // ~18 FPS
    }

    private val appContext = context.applicationContext
    private val sensorManager = appContext.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val accelSensor: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val tiltMapper = TiltInputMapper(preferences, alpha = 0.28f, deadzone = 0.35f)

    var onWillStart: (() -> Unit)? = null

    private val _state = MutableStateFlow(ArcadeUiState())
    val state: StateFlow<ArcadeUiState> = _state.asStateFlow()

    val isPlaying: Boolean
        get() = _state.value.activeGame != null

    private var gameJob: Job? = null

    @Volatile
    private var tiltX: Float = 0f

    @Volatile
    private var tiltY: Float = 0f

    @Volatile
    private var buttonDir: Int = 0 // -1 izq, 0 centro, +1 der

    // --- Estado Laberinto ---
    private var mazeBallX = 3f
    private var mazeBallY = 3f
    private var mazeVx = 0f
    private var mazeVy = 0f
    private var mazeWinBannerUntil = 0L

    private val mazeLevels: List<List<String>> = listOf(
        listOf(
            "..################..",
            ".#S.......#.......#.",
            "#...####..#..###...#",
            "#......#.....#.....#",
            "#####..#######..####",
            "#...........#......#",
            "#..#######..#..##..#",
            "#..#.....#.....#...#",
            "#..#..#..#######...#",
            "#.....#............#",
            "####..########..####",
            "#........#.........#",
            "#..####..#..#####..#",
            ".#...............G#.",
            "..################.."
        ),
        listOf(
            "..################..",
            ".#S.....#.........#.",
            "#..###..#..#####...#",
            "#..#....#......#...#",
            "#..#.########..#..##",
            "#..#........#..#...#",
            "#..#######..#..##..#",
            "#........#.........#",
            "#######..#######..##",
            "#......#.....#.....#",
            "#..##..#..#..#..#..#",
            "#..#......#.....#..#",
            "#..#.##########.#..#",
            ".#..............#G#.",
            "..################.."
        ),
        listOf(
            "..################..",
            ".#S..#.......#....#.",
            "#....#..###..#..#..#",
            "###..#....#.....#..#",
            "#....###..#######..#",
            "#..#......#........#",
            "#..#######...#####.#",
            "#..........#.......#",
            "#####..######..#####",
            "#......#.....#.....#",
            "#..##..#..#..#..##.#",
            "#..#......#........#",
            "#..###########..####",
            ".#................G#",
            "..################.."
        )
    )

    // --- Estado Pong ---
    private var pongPlayerY = 5.5f
    private var pongAiY = 5.5f
    private var pongBallX = 9.5f
    private var pongBallY = 7f
    private var pongVx = 0.34f
    private var pongVy = 0.22f
    private var pongBannerUntil = 0L

    // --- Estado Brick Breaker ---
    private var bbPaddleX = 8f
    private var bbBallX = 9.5f
    private var bbBallY = 11f
    private var bbVx = 0.28f
    private var bbVy = -0.30f
    private val bricks = Array(3) { IntArray(16) } // 3 filas x 16 cols (x=2..17, y=2..4)

    // --- Estado Asteroides ---
    private data class Asteroid(var x: Int, var y: Float)
    private var shipX = 9
    private val asteroids = mutableListOf<Asteroid>()
    private var asteroidSpawnTick = 0
    private var asteroidSpeed = 0.22f
    private var gameOverScroller: MarqueeScroller? = null
    private var gameOverScrollLastTick = 0L

    init {
        matrixEngine.registerManualStopHandler(LAYER_ID) {
            stopGameInternalOnly()
        }
    }

    fun startGame(game: ArcadeGame) {
        onWillStart?.invoke()
        stopGameInternal()
        registerAccel()
        initGameState(game, level = 1)
        _state.value = ArcadeUiState(activeGame = game, score = 0, secondaryScore = 0, level = 1, lives = 3, gameOver = false)
        pushArcadeLayer(game)
        startLoop()
    }

    fun stopGame() {
        stopGameInternalOnly()
        matrixEngine.stopManualMode(LAYER_ID)
    }

    private fun stopGameInternalOnly() {
        stopGameInternal()
        _state.value = ArcadeUiState()
    }

    private fun stopGameInternal() {
        gameJob?.cancel()
        gameJob = null
        buttonDir = 0
        unregisterAccel()
    }

    fun setDirectionalHold(dir: Int) {
        buttonDir = dir.coerceIn(-1, 1)
    }

    fun nudgeInput(dir: Int) {
        val g = _state.value.activeGame ?: return
        if (_state.value.gameOver) {
            startGame(g)
            return
        }
        when (g) {
            ArcadeGame.TILT_LABYRINTH -> mazeVx = (mazeVx + dir * 0.45f).coerceIn(-0.6f, 0.6f)
            ArcadeGame.PONG -> pongPlayerY = (pongPlayerY + dir * 1.4f).coerceIn(1f, 10f)
            ArcadeGame.BRICK_BREAKER -> bbPaddleX = (bbPaddleX + dir * 1.8f).coerceIn(1f, 15f)
            ArcadeGame.ASTEROID_DODGE -> shipX = (shipX + dir).coerceIn(2, 17)
        }
    }

    fun handleVolumeKey(isUp: Boolean): Boolean {
        if (!isPlaying) return false
        val g = _state.value.activeGame ?: return false
        val dir = when (g) {
            ArcadeGame.PONG -> if (isUp) -1 else 1
            else -> if (isUp) 1 else -1
        }
        nudgeInput(dir)
        return true
    }

    private fun initGameState(game: ArcadeGame, level: Int) {
        when (game) {
            ArcadeGame.TILT_LABYRINTH -> {
                val lvlMap = mazeLevels[(level - 1).coerceIn(0, mazeLevels.lastIndex)]
                mazeBallX = 2.5f
                mazeBallY = 1.5f
                for (y in lvlMap.indices) {
                    val sx = lvlMap[y].indexOf('S')
                    if (sx >= 0) {
                        mazeBallX = sx.toFloat()
                        mazeBallY = y.toFloat()
                    }
                }
                mazeVx = 0f
                mazeVy = 0f
                mazeWinBannerUntil = 0L
            }

            ArcadeGame.PONG -> {
                pongPlayerY = 5.5f
                pongAiY = 5.5f
                resetPongBall(towardsPlayer = false)
                pongBannerUntil = 0L
            }

            ArcadeGame.BRICK_BREAKER -> {
                bbPaddleX = 8f
                bbBallX = 9.5f
                bbBallY = 11f
                bbVx = if (Random.nextBoolean()) 0.28f else -0.28f
                bbVy = -0.32f
                for (r in 0 until 3) {
                    for (c in 0 until 16) {
                        bricks[r][c] = if (r == 0) 2 else 1
                    }
                }
            }

            ArcadeGame.ASTEROID_DODGE -> {
                shipX = 9
                asteroids.clear()
                asteroidSpawnTick = 0
                asteroidSpeed = 0.22f
                gameOverScroller = null
            }
        }
    }

    private fun resetPongBall(towardsPlayer: Boolean) {
        pongBallX = 9.5f
        pongBallY = 7f
        pongVx = if (towardsPlayer) -0.35f else 0.35f
        pongVy = (Random.nextFloat() - 0.5f) * 0.45f
        if (abs(pongVy) < 0.14f) pongVy = 0.18f
    }

    private fun startLoop() {
        gameJob = scope.launch {
            while (isActive && _state.value.activeGame != null) {
                val now = System.currentTimeMillis()
                when (_state.value.activeGame) {
                    ArcadeGame.TILT_LABYRINTH -> stepMaze(now)
                    ArcadeGame.PONG -> stepPong(now)
                    ArcadeGame.BRICK_BREAKER -> stepBricks()
                    ArcadeGame.ASTEROID_DODGE -> stepAsteroids()
                    null -> Unit
                }
                delay(STEP_MS)
            }
        }
    }

    private fun stepMaze(now: Long) {
        if (now < mazeWinBannerUntil) return
        val lvlIdx = (_state.value.level - 1).coerceIn(0, mazeLevels.lastIndex)
        val map = mazeLevels[lvlIdx]

        // Inclinación normalizada + botón
        val axInput = (tiltX * 0.055f) + (buttonDir * 0.18f)
        val ayInput = (tiltY * 0.055f)
        mazeVx = (mazeVx * 0.80f + axInput).coerceIn(-0.42f, 0.42f)
        mazeVy = (mazeVy * 0.80f + ayInput).coerceIn(-0.42f, 0.42f)

        val nx = (mazeBallX + mazeVx).coerceIn(1f, 18f)
        if (!isMazeWall(map, nx.roundToInt(), mazeBallY.roundToInt())) {
            mazeBallX = nx
        } else {
            mazeVx = 0f
        }
        val ny = (mazeBallY + mazeVy).coerceIn(1f, 13f)
        if (!isMazeWall(map, mazeBallX.roundToInt(), ny.roundToInt())) {
            mazeBallY = ny
        } else {
            mazeVy = 0f
        }

        val gx = mazeBallX.roundToInt()
        val gy = mazeBallY.roundToInt()
        if (gy in map.indices && gx in map[gy].indices && map[gy][gx] == 'G') {
            val nextLevel = (_state.value.level % mazeLevels.size) + 1
            _state.update { it.copy(score = it.score + 100, level = nextLevel) }
            mazeWinBannerUntil = now + 1300L
            initGameState(ArcadeGame.TILT_LABYRINTH, nextLevel)
            mazeWinBannerUntil = now + 1300L
        }
    }

    private fun isMazeWall(map: List<String>, x: Int, y: Int): Boolean {
        if (y !in map.indices || x !in 0 until MatrixSpec.WIDTH) return true
        return map[y][x] == '#'
    }

    private fun stepPong(now: Long) {
        if (now < pongBannerUntil) return
        // Jugador controlado por inclinación Y normalizada y botones
        val delta = (tiltY * 0.16f) + (buttonDir * 0.55f)
        pongPlayerY = (pongPlayerY + delta).coerceIn(1f, 10f)

        // IA sigue pelota con velocidad limitada
        val aiCenter = pongAiY + 1.5f
        if (pongBallY > aiCenter + 0.5f) pongAiY += 0.25f
        else if (pongBallY < aiCenter - 0.5f) pongAiY -= 0.25f
        pongAiY = pongAiY.coerceIn(1f, 10f)

        pongBallX += pongVx
        pongBallY += pongVy

        if (pongBallY <= 1f) {
            pongBallY = 1f
            pongVy = abs(pongVy)
        } else if (pongBallY >= 13f) {
            pongBallY = 13f
            pongVy = -abs(pongVy)
        }

        // Rebote paleta jugador (x = 1)
        if (pongBallX <= 2f && pongVx < 0f && pongBallY in (pongPlayerY - 0.6f)..(pongPlayerY + 3.6f)) {
            pongBallX = 2f
            pongVx = abs(pongVx) * 1.04f
            pongVy = ((pongBallY - (pongPlayerY + 1.5f)) * 0.18f).coerceIn(-0.45f, 0.45f)
        }
        // Rebote paleta IA (x = 18)
        if (pongBallX >= 17f && pongVx > 0f && pongBallY in (pongAiY - 0.6f)..(pongAiY + 3.6f)) {
            pongBallX = 17f
            pongVx = -abs(pongVx) * 1.03f
            pongVy = ((pongBallY - (pongAiY + 1.5f)) * 0.16f).coerceIn(-0.45f, 0.45f)
        }

        if (pongBallX < 0f) {
            _state.update { it.copy(secondaryScore = it.secondaryScore + 1) }
            pongBannerUntil = now + 1100L
            resetPongBall(towardsPlayer = false)
        } else if (pongBallX > 19f) {
            _state.update { it.copy(score = it.score + 1) }
            pongBannerUntil = now + 1100L
            resetPongBall(towardsPlayer = true)
        }
    }

    private fun stepBricks() {
        if (_state.value.gameOver) return
        val delta = (tiltX * 0.18f) + (buttonDir * 0.65f)
        bbPaddleX = (bbPaddleX + delta).coerceIn(1f, 15f)

        bbBallX += bbVx
        bbBallY += bbVy

        if (bbBallX <= 1f) {
            bbBallX = 1f
            bbVx = abs(bbVx)
        } else if (bbBallX >= 18f) {
            bbBallX = 18f
            bbVx = -abs(bbVx)
        }
        if (bbBallY <= 1f) {
            bbBallY = 1f
            bbVy = abs(bbVy)
        }

        // Colisión ladrillos (filas 2..4, cols 2..17)
        val bx = bbBallX.roundToInt()
        val by = bbBallY.roundToInt()
        if (by in 2..4 && bx in 2..17) {
            val r = by - 2
            val c = bx - 2
            if (bricks[r][c] > 0) {
                bricks[r][c] -= 1
                bbVy = -bbVy
                _state.update { it.copy(score = it.score + 10) }
                if (bricks.all { row -> row.all { it == 0 } }) {
                    val nextLvl = _state.value.level + 1
                    _state.update { it.copy(level = nextLvl) }
                    initGameState(ArcadeGame.BRICK_BREAKER, nextLvl)
                    return
                }
            }
        }

        // Rebote paleta (y = 13, ancho 4)
        if (bbBallY >= 12.4f && bbVy > 0f && bbBallX in (bbPaddleX - 0.5f)..(bbPaddleX + 3.5f)) {
            bbBallY = 12.3f
            bbVy = -abs(bbVy)
            bbVx = ((bbBallX - (bbPaddleX + 1.5f)) * 0.18f).coerceIn(-0.45f, 0.45f)
            if (abs(bbVx) < 0.08f) bbVx = 0.12f
        } else if (bbBallY > 14f) {
            val remLives = _state.value.lives - 1
            if (remLives <= 0) {
                _state.update { it.copy(lives = 0, gameOver = true) }
            } else {
                _state.update { it.copy(lives = remLives) }
                bbBallX = bbPaddleX + 1.5f
                bbBallY = 11f
                bbVy = -0.32f
            }
        }
    }

    private fun stepAsteroids() {
        if (_state.value.gameOver) return
        val delta = (tiltX * 0.14f) + (buttonDir * 0.45f)
        if (abs(delta) > 0.25f) {
            shipX = (shipX + if (delta > 0f) 1 else -1).coerceIn(2, 17)
        }

        asteroidSpawnTick++
        val spawnEvery = (11 - (_state.value.score / 15)).coerceIn(4, 11)
        if (asteroidSpawnTick >= spawnEvery) {
            asteroidSpawnTick = 0
            asteroids.add(Asteroid(Random.nextInt(1, 19), 0f))
        }

        val iter = asteroids.iterator()
        while (iter.hasNext()) {
            val a = iter.next()
            a.y += asteroidSpeed
            val ay = a.y.roundToInt()
            // Nave ocupa (shipX-1..shipX+1 en y=13) y punta (shipX en y=12)
            val hit = (ay == 13 && a.x in (shipX - 1)..(shipX + 1)) || (ay == 12 && a.x == shipX)
            if (hit) {
                val finalScore = _state.value.score
                _state.update { it.copy(gameOver = true) }
                gameOverScroller = MarqueeScroller("SCORE $finalScore", FontSize.SMALL_3X5, pixelsPerSecond = 12f)
                gameOverScrollLastTick = System.currentTimeMillis()
                return
            }
            if (a.y > 14.5f) {
                iter.remove()
                _state.update { it.copy(score = it.score + 1) }
                asteroidSpeed = (0.22f + _state.value.score * 0.0025f).coerceAtMost(0.55f)
            }
        }
    }

    private fun pushArcadeLayer(game: ArcadeGame) {
        matrixEngine.activateExclusiveManual(
            MatrixLayer(
                id = LAYER_ID,
                displayName = "Juego: ${game.label}",
                priority = MatrixEngine.PRIORITY_MANUAL_EXCLUSIVE,
                targetFps = 18
            ) { canvas, now ->
                when (_state.value.activeGame) {
                    ArcadeGame.TILT_LABYRINTH -> renderMaze(canvas, now)
                    ArcadeGame.PONG -> renderPong(canvas, now)
                    ArcadeGame.BRICK_BREAKER -> renderBricks(canvas)
                    ArcadeGame.ASTEROID_DODGE -> renderAsteroids(canvas, now)
                    null -> Unit
                }
            }
        )
    }

    private fun renderMaze(canvas: MatrixCanvas, now: Long) {
        if (now < mazeWinBannerUntil) {
            canvas.drawText("LVL${_state.value.level}", 2, 5, 255, FontSize.SMALL_3X5)
            return
        }
        val map = mazeLevels[(_state.value.level - 1).coerceIn(0, mazeLevels.lastIndex)]
        val blink = ((now / 260L) % 2L) == 0L
        for (y in map.indices) {
            val row = map[y]
            for (x in row.indices) {
                when (row[x]) {
                    '#' -> canvas.setPixel(x, y, 75)
                    'G' -> canvas.setPixel(x, y, if (blink) 255 else 110)
                }
            }
        }
        canvas.setPixel(mazeBallX.roundToInt(), mazeBallY.roundToInt(), 255)
    }

    private fun renderPong(canvas: MatrixCanvas, now: Long) {
        val s = _state.value
        if (now < pongBannerUntil) {
            val msg = "${s.score}-${s.secondaryScore}"
            val x = ((canvas.width - (msg.length * 4 - 1)) / 2).coerceAtLeast(1)
            canvas.drawText(msg, x, 5, 255, FontSize.SMALL_3X5)
            return
        }
        // Línea central punteada
        for (y in 1..13 step 2) canvas.setPixel(9, y, 36)
        // Paletas
        canvas.drawRect(1, pongPlayerY.roundToInt(), 1, 4, 240, filled = true)
        canvas.drawRect(18, pongAiY.roundToInt(), 1, 4, 200, filled = true)
        // Pelota
        canvas.setPixel(pongBallX.roundToInt(), pongBallY.roundToInt(), 255)
    }

    private fun renderBricks(canvas: MatrixCanvas) {
        if (_state.value.gameOver) {
            canvas.drawText("FIN", 4, 2, 255, FontSize.SMALL_3X5)
            canvas.drawText("${_state.value.score}", 4, 8, 220, FontSize.SMALL_3X5)
            return
        }
        for (r in 0 until 3) {
            for (c in 0 until 16) {
                val hp = bricks[r][c]
                if (hp > 0) {
                    canvas.setPixel(2 + c, 2 + r, if (hp >= 2) 255 else 115)
                }
            }
        }
        canvas.drawRect(bbPaddleX.roundToInt(), 13, 4, 1, 240, filled = true)
        canvas.setPixel(bbBallX.roundToInt(), bbBallY.roundToInt(), 255)
    }

    private fun renderAsteroids(canvas: MatrixCanvas, now: Long) {
        if (_state.value.gameOver) {
            val scroller = gameOverScroller
            if (scroller != null) {
                val dt = (now - gameOverScrollLastTick).coerceIn(0L, 120L)
                gameOverScrollLastTick = now
                scroller.advance(dt)
                scroller.draw(canvas, y = 5, brightness = 255)
            } else {
                canvas.drawText("FIN", 4, 5, 255, FontSize.SMALL_3X5)
            }
            return
        }
        // Nave
        canvas.setPixel(shipX, 12, 255)
        canvas.drawRect(shipX - 1, 13, 3, 1, 210, filled = true)
        // Asteroides
        asteroids.forEach { a ->
            canvas.setPixel(a.x, a.y.roundToInt(), 230)
        }
    }

    private fun registerAccel() {
        try {
            accelSensor?.let {
                sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
            }
        } catch (e: Throwable) {
            Log.w(TAG, "Failed registering accelerometer for Arcade", e)
        }
    }

    private fun unregisterAccel() {
        try {
            sensorManager.unregisterListener(this)
        } catch (e: Throwable) {
            Log.w(TAG, "Failed unregistering accelerometer for Arcade", e)
        }
        tiltMapper.reset()
        tiltX = 0f
        tiltY = 0f
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (event.sensor.type == Sensor.TYPE_ACCELEROMETER) {
            val mapped = tiltMapper.mapAccelerometer(event.values[0], event.values[1])
            tiltX = mapped.x
            tiltY = mapped.y
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
}
