package com.matrixos.note60.hardware

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import com.matrixos.note60.BuildConfig
import com.matrixos.note60.IMatrixLedService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

sealed class BridgeState {
    data object ConnectedShizuku : BridgeState()
    data object ConnectedAdbDaemon : BridgeState()
    data object Disconnected : BridgeState()
}

data class HardwareStatus(
    val bridgeState: BridgeState = BridgeState.Disconnected,
    val shizukuInstalled: Boolean = false,
    val shizukuWaitingPermission: Boolean = false,
    val halAvailable: Boolean = false,
    val currentFps: Float = 0f,
    val statusDetail: String = "Sin puente activo",
    val lastError: String? = null,
    val adbLaunchCommand: String = ""
)

/**
 * Puente Dual en tiempo real:
 * - Prioridad 1: Shizuku UserService (si está instalado, autorizado y enlazado).
 * - Prioridad 2: Daemon ADB loopback (127.0.0.1:19288) sin requerir Shizuku.
 * - Control de FPS (20-30 FPS, 40ms intervalo mínimo) con Channel.CONFLATED.
 * Nunca bloquea el Simulador LED ni el Inyector de Studio si está Disconnected.
 */
class MatrixHardwareBridge(context: Context) {

    companion object {
        private const val REQUEST_CODE_SHIZUKU = 6001
        private const val MIN_FRAME_INTERVAL_MS = 40L // ~25 FPS
        private const val DAEMON_RECONNECT_MS = 3000L
        private const val SOCKET_TIMEOUT_MS = 1200
    }

    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val defaultAdbCommand: String by lazy {
        val apkPath = try {
            appContext.packageCodePath
        } catch (_: Throwable) {
            "<ruta_apk>"
        }
        "adb shell \"nohup sh -c 'CLASSPATH=\\\"$apkPath\\\" app_process / com.matrixos.note60.hardware.MatrixAdbDaemon' </dev/null >/data/local/tmp/matrix_daemon.log 2>&1 &\""
    }

    private val _status = MutableStateFlow(
        HardwareStatus(adbLaunchCommand = defaultAdbCommand)
    )
    val status: StateFlow<HardwareStatus> = _status.asStateFlow()

    @Volatile
    private var shizukuService: IMatrixLedService? = null

    @Volatile
    private var isBindingShizuku = false

    private val socketLock = Any()
    private var daemonSocket: Socket? = null
    private var daemonIn: DataInputStream? = null
    private var daemonOut: DataOutputStream? = null

    private val frameChannel = Channel<IntArray>(Channel.CONFLATED)
    private val lastSendTimeMs = AtomicLong(0L)
    private val sentCountWindow = AtomicInteger(0)
    private val fpsWindowStartMs = AtomicLong(System.currentTimeMillis())

    @Volatile
    var lastBrightness: Int = 200
        private set

    @Volatile
    private var desiredXosPaused: Boolean = false

    @Volatile
    var xosPausedActive: Boolean = false
        private set

    private val userServiceArgs = Shizuku.UserServiceArgs(
        ComponentName(appContext, MatrixLedUserService::class.java)
    )
        .daemon(false)
        .processNameSuffix("matrix_led")
        .debuggable(BuildConfig.DEBUG)
        .version(BuildConfig.VERSION_CODE)

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            isBindingShizuku = false
            val ledService = IMatrixLedService.Stub.asInterface(binder)
            shizukuService = ledService
            val halOk = try {
                ledService?.isHalAvailable() == true
            } catch (_: Throwable) {
                false
            }
            if (desiredXosPaused) {
                try {
                    xosPausedActive = ledService?.setXosPaused(true) == true
                } catch (_: Throwable) {
                }
            }
            _status.update {
                it.copy(
                    bridgeState = BridgeState.ConnectedShizuku,
                    shizukuInstalled = true,
                    shizukuWaitingPermission = false,
                    halAvailable = halOk,
                    statusDetail = if (halOk) "uid=2000 · HAL activo" else "uid=2000 · HAL no responde",
                    lastError = null
                )
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            isBindingShizuku = false
            shizukuService = null
            scope.launch { evaluateConnection() }
        }
    }

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        refreshState()
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        shizukuService = null
        isBindingShizuku = false
        scope.launch { evaluateConnection() }
    }

    private val permissionListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        if (requestCode == REQUEST_CODE_SHIZUKU) {
            if (grantResult == PackageManager.PERMISSION_GRANTED) {
                bindShizukuService()
            } else {
                scope.launch { evaluateConnection() }
            }
        }
    }

    init {
        try {
            Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
            Shizuku.addBinderDeadListener(binderDeadListener)
            Shizuku.addRequestPermissionResultListener(permissionListener)
        } catch (_: Throwable) {
        }
        startFramePump()
        startDaemonAutoReconnectLoop()
        refreshState()
    }

    private fun startFramePump() {
        scope.launch {
            for (frame in frameChannel) {
                val now = System.currentTimeMillis()
                val elapsed = now - lastSendTimeMs.get()
                if (elapsed < MIN_FRAME_INTERVAL_MS) {
                    delay(MIN_FRAME_INTERVAL_MS - elapsed)
                }
                val sent = sendFrameInternal(frame)
                lastSendTimeMs.set(System.currentTimeMillis())
                if (sent) {
                    val count = sentCountWindow.incrementAndGet()
                    val winElapsed = System.currentTimeMillis() - fpsWindowStartMs.get()
                    if (winElapsed >= 1000L) {
                        val fps = (count * 1000f) / winElapsed.coerceAtLeast(1L)
                        sentCountWindow.set(0)
                        fpsWindowStartMs.set(System.currentTimeMillis())
                        _status.update { it.copy(currentFps = fps, halAvailable = true) }
                    }
                }
            }
        }
    }

    private fun startDaemonAutoReconnectLoop() {
        scope.launch {
            while (isActive) {
                delay(DAEMON_RECONNECT_MS)
                val cur = _status.value.bridgeState
                if (cur is BridgeState.Disconnected) {
                    evaluateConnection()
                }
            }
        }
    }

    fun refreshState() {
        scope.launch { evaluateConnection() }
    }

    fun reconnectAdbDaemon() {
        scope.launch {
            closeDaemonSocket()
            evaluateConnection(forceDaemonProbe = true)
        }
    }

    fun reconnectAll() {
        scope.launch {
            closeDaemonSocket()
            shizukuService = null
            isBindingShizuku = false
            try {
                Shizuku.unbindUserService(userServiceArgs, serviceConnection, true)
            } catch (_: Throwable) {
            }
            evaluateConnection(forceDaemonProbe = true)
        }
    }

    private fun evaluateConnection(forceDaemonProbe: Boolean = false) {
        val shizukuAlive = try {
            Shizuku.pingBinder()
        } catch (_: Throwable) {
            false
        }

        val shizukuGranted = if (shizukuAlive) {
            try {
                !Shizuku.isPreV11() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
            } catch (_: Throwable) {
                false
            }
        } else {
            false
        }

        // Prioridad 1: Shizuku activo y autorizado
        if (shizukuAlive && shizukuGranted) {
            val bound = shizukuService
            if (bound?.asBinder()?.isBinderAlive == true) {
                val halOk = try {
                    bound.isHalAvailable()
                } catch (_: Throwable) {
                    false
                }
                _status.update {
                    it.copy(
                        bridgeState = BridgeState.ConnectedShizuku,
                        shizukuInstalled = true,
                        shizukuWaitingPermission = false,
                        halAvailable = halOk,
                        statusDetail = if (halOk) "uid=2000 · HAL activo" else "uid=2000 · HAL no detectado",
                        lastError = null
                    )
                }
                return
            } else {
                bindShizukuService()
            }
        }

        // Prioridad 2: Daemon ADB loopback en 127.0.0.1:19288
        val daemonHal = probeOrConnectDaemon(forceReconnect = forceDaemonProbe)
        if (daemonHal != null) {
            if (desiredXosPaused && !xosPausedActive) {
                xosPausedActive = sendXosPausedOverDaemon(true)
            }
            _status.update {
                it.copy(
                    bridgeState = BridgeState.ConnectedAdbDaemon,
                    shizukuInstalled = shizukuAlive,
                    shizukuWaitingPermission = shizukuAlive && !shizukuGranted,
                    halAvailable = daemonHal,
                    statusDetail = if (daemonHal) {
                        "127.0.0.1:${MatrixAdbDaemon.PORT} · HAL activo"
                    } else {
                        "127.0.0.1:${MatrixAdbDaemon.PORT} · HAL no responde"
                    },
                    lastError = null
                )
            }
            return
        }

        // Ningún puente activo
        _status.update {
            it.copy(
                bridgeState = BridgeState.Disconnected,
                shizukuInstalled = shizukuAlive,
                shizukuWaitingPermission = shizukuAlive && !shizukuGranted,
                halAvailable = false,
                currentFps = 0f,
                statusDetail = "Simulador y Studio disponibles"
            )
        }
    }

    fun requestShizukuPermission() {
        try {
            if (!Shizuku.pingBinder()) {
                refreshState()
                return
            }
            if (Shizuku.isPreV11()) {
                _status.update { it.copy(lastError = "Versión de Shizuku no soportada (<v11)") }
                return
            }
            if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
                bindShizukuService()
            } else {
                Shizuku.requestPermission(REQUEST_CODE_SHIZUKU)
            }
        } catch (t: Throwable) {
            _status.update { it.copy(lastError = t.message) }
        }
    }

    private fun bindShizukuService() {
        if (isBindingShizuku) return
        isBindingShizuku = true
        try {
            Shizuku.bindUserService(userServiceArgs, serviceConnection)
        } catch (t: Throwable) {
            isBindingShizuku = false
            _status.update { it.copy(lastError = t.message) }
        }
    }

    private fun probeOrConnectDaemon(forceReconnect: Boolean = false): Boolean? {
        synchronized(socketLock) {
            if (forceReconnect) {
                closeDaemonSocketLocked()
            }
            if (daemonSocket == null || daemonSocket?.isClosed == true || daemonSocket?.isConnected != true) {
                if (!openDaemonSocketLocked()) return null
            }
            return try {
                val out = daemonOut ?: return null
                val inp = daemonIn ?: return null
                out.writeByte(MatrixAdbDaemon.CMD_PING)
                out.flush()
                val resp = inp.readUnsignedByte()
                resp == 1
            } catch (_: Throwable) {
                closeDaemonSocketLocked()
                null
            }
        }
    }

    private fun openDaemonSocketLocked(): Boolean {
        return try {
            val s = Socket()
            s.tcpNoDelay = true
            s.soTimeout = SOCKET_TIMEOUT_MS
            s.connect(InetSocketAddress(MatrixAdbDaemon.HOST, MatrixAdbDaemon.PORT), SOCKET_TIMEOUT_MS)
            daemonSocket = s
            daemonIn = DataInputStream(BufferedInputStream(s.getInputStream()))
            daemonOut = DataOutputStream(BufferedOutputStream(s.getOutputStream()))
            true
        } catch (_: Throwable) {
            closeDaemonSocketLocked()
            false
        }
    }

    private fun closeDaemonSocket() {
        synchronized(socketLock) {
            closeDaemonSocketLocked()
        }
    }

    private fun closeDaemonSocketLocked() {
        try {
            daemonSocket?.close()
        } catch (_: Throwable) {
        }
        daemonSocket = null
        daemonIn = null
        daemonOut = null
    }

    private fun sendFrameInternal(frame290: IntArray): Boolean {
        val svc = shizukuService
        if (svc != null && svc.asBinder().isBinderAlive) {
            return try {
                svc.sendFrame(frame290)
            } catch (t: Throwable) {
                _status.update { it.copy(lastError = t.message) }
                false
            }
        }

        synchronized(socketLock) {
            if (daemonSocket == null || daemonSocket?.isClosed == true) {
                if (!openDaemonSocketLocked()) return false
            }
            return try {
                val out = daemonOut ?: return false
                val inp = daemonIn ?: return false
                out.writeByte(MatrixAdbDaemon.CMD_SEND_FRAME)
                for (i in 0 until MatrixSpec.FRAME_PACKET_SIZE) {
                    val v = if (i < frame290.size) frame290[i] else 0
                    out.writeInt(v)
                }
                out.flush()
                inp.readUnsignedByte() == 1
            } catch (t: Throwable) {
                closeDaemonSocketLocked()
                _status.update {
                    it.copy(
                        bridgeState = BridgeState.Disconnected,
                        halAvailable = false,
                        currentFps = 0f,
                        statusDetail = "Daemon ADB desconectado",
                        lastError = t.message
                    )
                }
                false
            }
        }
    }

    /** Encola el último frame descartando pendientes (sin backlog). */
    fun sendFrame(frame290: IntArray) {
        if (_status.value.bridgeState is BridgeState.Disconnected) return
        frameChannel.trySend(frame290)
    }

    suspend fun setBrightness(level: Int): Boolean = withContext(Dispatchers.IO) {
        val clamped = level.coerceIn(0, MatrixSpec.MAX_BRIGHTNESS)
        val svc = shizukuService
        if (svc != null && svc.asBinder().isBinderAlive) {
            return@withContext try {
                svc.setBrightness(clamped).also { ok ->
                    if (ok) lastBrightness = clamped
                }
            } catch (t: Throwable) {
                _status.update { it.copy(lastError = t.message) }
                false
            }
        }

        synchronized(socketLock) {
            if (daemonSocket == null || daemonSocket?.isClosed == true) {
                if (!openDaemonSocketLocked()) return@withContext false
            }
            return@withContext try {
                val out = daemonOut ?: return@withContext false
                val inp = daemonIn ?: return@withContext false
                out.writeByte(MatrixAdbDaemon.CMD_SET_BRIGHTNESS)
                out.writeInt(clamped)
                out.flush()
                val ok = inp.readUnsignedByte() == 1
                if (ok) lastBrightness = clamped
                ok
            } catch (t: Throwable) {
                closeDaemonSocketLocked()
                _status.update {
                    it.copy(
                        bridgeState = BridgeState.Disconnected,
                        halAvailable = false,
                        lastError = t.message
                    )
                }
                false
            }
        }
    }

    suspend fun setXosPaused(paused: Boolean): Boolean = withContext(Dispatchers.IO) {
        desiredXosPaused = paused
        val svc = shizukuService
        if (svc != null && svc.asBinder().isBinderAlive) {
            return@withContext try {
                val ok = svc.setXosPaused(paused)
                if (ok) xosPausedActive = paused
                ok
            } catch (_: Throwable) {
                false
            }
        }
        val ok = sendXosPausedOverDaemon(paused)
        if (ok) xosPausedActive = paused
        ok
    }

    private fun sendXosPausedOverDaemon(paused: Boolean): Boolean {
        synchronized(socketLock) {
            if (daemonSocket == null || daemonSocket?.isClosed == true) {
                if (!openDaemonSocketLocked()) return false
            }
            return try {
                val out = daemonOut ?: return false
                val inp = daemonIn ?: return false
                out.writeByte(MatrixAdbDaemon.CMD_SET_XOS_PAUSED)
                out.writeByte(if (paused) 1 else 0)
                out.flush()
                inp.readUnsignedByte() == 1
            } catch (_: Throwable) {
                closeDaemonSocketLocked()
                false
            }
        }
    }

    fun turnOff() {
        scope.launch {
            turnOffSync()
        }
    }

    suspend fun turnOffSync(): Boolean = withContext(Dispatchers.IO) {
        _status.update { it.copy(currentFps = 0f) }
        val svc = shizukuService
        if (svc != null && svc.asBinder().isBinderAlive) {
            return@withContext try {
                svc.turnOff()
            } catch (t: Throwable) {
                _status.update { it.copy(lastError = t.message) }
                false
            }
        }

        synchronized(socketLock) {
            if (daemonSocket == null || daemonSocket?.isClosed == true) {
                if (!openDaemonSocketLocked()) return@withContext false
            }
            return@withContext try {
                val out = daemonOut ?: return@withContext false
                val inp = daemonIn ?: return@withContext false
                out.writeByte(MatrixAdbDaemon.CMD_TURN_OFF)
                out.flush()
                inp.readUnsignedByte() == 1
            } catch (_: Throwable) {
                closeDaemonSocketLocked()
                false
            }
        }
    }

    fun release() {
        try {
            Shizuku.removeBinderReceivedListener(binderReceivedListener)
            Shizuku.removeBinderDeadListener(binderDeadListener)
            Shizuku.removeRequestPermissionResultListener(permissionListener)
            Shizuku.unbindUserService(userServiceArgs, serviceConnection, true)
        } catch (_: Throwable) {
        }
        closeDaemonSocket()
        frameChannel.close()
    }
}
