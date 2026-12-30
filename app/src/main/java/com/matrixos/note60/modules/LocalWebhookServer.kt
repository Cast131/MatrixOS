package com.matrixos.note60.modules

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.util.Log
import com.matrixos.note60.data.MatrixPreferences
import com.matrixos.note60.engine.FontSize
import com.matrixos.note60.engine.MarqueeScroller
import com.matrixos.note60.engine.MatrixEngine
import com.matrixos.note60.engine.MatrixLayer
import com.matrixos.note60.engine.PixelIconId
import com.matrixos.note60.engine.PixelIcons
import com.matrixos.note60.hardware.MatrixHardwareBridge
import com.matrixos.note60.hardware.MatrixSpec
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

/**
 * Servidor HTTP/1.1 local en Kotlin puro (ServerSocket + Dispatchers.IO) y gestor de alertas externas (Prioridad 100).
 */
class LocalWebhookServer(
    context: Context,
    private val preferences: MatrixPreferences,
    private val hardwareBridge: MatrixHardwareBridge,
    private val matrixEngine: MatrixEngine
) {
    companion object {
        private const val TAG = "LocalWebhookServer"
        private const val LAYER_ID = "webhook_alert"
        private const val DEFAULT_DURATION_MS = 5000L
        private const val ICON_HOLD_MS = 1600L
    }

    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _isRunning = MutableStateFlow(false)
    val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

    private val _activePort = MutableStateFlow(preferences.settings.value.webhookPort)
    val activePort: StateFlow<Int> = _activePort.asStateFlow()

    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    private val _lastRequestSummary = MutableStateFlow<String?>(null)
    val lastRequestSummary: StateFlow<String?> = _lastRequestSummary.asStateFlow()

    private var serverJob: Job? = null

    @Volatile
    private var serverSocket: ServerSocket? = null

    fun startIfEnabled() {
        if (preferences.settings.value.webhookEnabled) {
            start()
        }
    }

    fun start() {
        val port = preferences.settings.value.webhookPort.coerceIn(1024, 65535)
        if (_isRunning.value && _activePort.value == port) return
        stop()
        _lastError.value = null

        serverJob = scope.launch {
            try {
                val ss = ServerSocket(port).apply {
                    reuseAddress = true
                }
                serverSocket = ss
                _activePort.value = port
                _isRunning.value = true
                Log.i(TAG, "Webhook HTTP server listening on port $port")

                while (isActive && !ss.isClosed) {
                    val client = try {
                        ss.accept()
                    } catch (e: Throwable) {
                        if (!ss.isClosed) Log.w(TAG, "accept() error", e)
                        break
                    }
                    launch { handleClient(client) }
                }
            } catch (e: Throwable) {
                Log.w(TAG, "Failed starting HTTP server on port $port", e)
                _lastError.value = "Error en puerto $port: ${e.message}"
            } finally {
                _isRunning.value = false
                closeServerSocket()
            }
        }
    }

    fun stop() {
        serverJob?.cancel()
        serverJob = null
        closeServerSocket()
        _isRunning.value = false
    }

    private fun closeServerSocket() {
        try {
            serverSocket?.close()
        } catch (_: Throwable) {
        }
        serverSocket = null
    }

    fun getLocalWifiIp(): String {
        return try {
            val interfaces = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            val candidates = interfaces
                .filter { it.isUp && !it.isLoopback }
                .flatMap { it.inetAddresses.toList() }
                .filterIsInstance<Inet4Address>()
                .filter { !it.isLoopbackAddress && !it.isLinkLocalAddress }
            val wifiFirst = candidates.firstOrNull { addr ->
                val host = addr.hostAddress.orEmpty()
                host.startsWith("192.168.") || host.startsWith("10.") || host.startsWith("172.")
            } ?: candidates.firstOrNull()
            wifiFirst?.hostAddress ?: "127.0.0.1"
        } catch (_: Throwable) {
            "127.0.0.1"
        }
    }

    fun showExternalAlert(
        iconName: String?,
        text: String?,
        durationMs: Long = DEFAULT_DURATION_MS,
        brightness: Int = MatrixSpec.MAX_BRIGHTNESS
    ) {
        if (matrixEngine.hasActiveManualMode()) return
        val safeDur = durationMs.coerceIn(500L, 60_000L)
        val safeBri = brightness.coerceIn(10, MatrixSpec.MAX_BRIGHTNESS)
        val resolvedIcon = resolveIcon(iconName)
        val cleanText = text?.trim().orEmpty().take(96)
        if (resolvedIcon == null && cleanText.isEmpty()) return

        val startMs = System.currentTimeMillis()
        val scroller = if (cleanText.isNotEmpty()) {
            MarqueeScroller(cleanText, FontSize.SMALL_3X5, pixelsPerSecond = 12f)
        } else null
        var lastTick = startMs

        matrixEngine.setLayer(
            MatrixLayer(
                id = LAYER_ID,
                displayName = "Alerta externa",
                priority = MatrixEngine.PRIORITY_TRANSIENT_WEBHOOK,
                ttlMs = safeDur,
                targetFps = if (scroller != null) 22 else 6,
                createdAtMs = startMs
            ) { canvas, now ->
                val elapsed = (now - startMs).coerceAtLeast(0L)
                if (resolvedIcon != null && (scroller == null || elapsed < ICON_HOLD_MS)) {
                    PixelIcons.drawIcon(canvas, resolvedIcon, brightness = safeBri)
                } else if (scroller != null) {
                    val dt = (now - lastTick).coerceIn(0L, 120L)
                    canvas.drawLine(3, 1, 16, 1, (safeBri * 0.35f).toInt())
                    scroller.advance(dt)
                    scroller.draw(canvas, y = 5, brightness = safeBri)
                    canvas.drawLine(3, 13, 16, 13, (safeBri * 0.35f).toInt())
                }
                lastTick = now
            }
        )
    }

    fun showExternalFrame(pixels: IntArray, durationMs: Long = DEFAULT_DURATION_MS) {
        if (matrixEngine.hasActiveManualMode()) return
        val safeDur = durationMs.coerceIn(500L, 60_000L)
        val logicalGrid = MatrixSpec.toLogicalGrid(pixels).copyOf()
        matrixEngine.setLayer(
            MatrixLayer(
                id = LAYER_ID,
                displayName = "Frame externo",
                priority = MatrixEngine.PRIORITY_TRANSIENT_WEBHOOK,
                ttlMs = safeDur,
                targetFps = 4
            ) { canvas, _ ->
                canvas.drawBitmap20x15(logicalGrid)
            }
        )
    }

    fun clearExternalLayer() {
        matrixEngine.removeLayer(LAYER_ID)
    }

    private fun resolveIcon(iconName: String?): PixelIconId? {
        val raw = iconName?.trim()?.lowercase()?.ifEmpty { null } ?: return null
        return PixelIconId.entries.firstOrNull {
            it.id.equals(raw, ignoreCase = true) ||
                it.name.equals(raw, ignoreCase = true) ||
                it.label.equals(raw, ignoreCase = true)
        } ?: PixelIconId.BELL
    }

    private fun handleClient(socket: Socket) {
        socket.use { client ->
            try {
                client.soTimeout = 4000
                val inp = BufferedInputStream(client.getInputStream())
                val headerBytes = readUntilHeadersEnd(inp) ?: return
                val headerText = String(headerBytes, StandardCharsets.UTF_8)
                val lines = headerText.split("\r\n")
                if (lines.isEmpty()) return

                val reqParts = lines[0].split(" ")
                if (reqParts.size < 2) {
                    writeJsonResponse(client, 400, "Bad Request", """{"error":"malformed_request"}""")
                    return
                }
                val method = reqParts[0].uppercase()
                val rawTarget = reqParts[1]
                val path = rawTarget.substringBefore('?')
                val query = rawTarget.substringAfter('?', "")

                val headers = mutableMapOf<String, String>()
                for (i in 1 until lines.size) {
                    val line = lines[i]
                    val colon = line.indexOf(':')
                    if (colon > 0) {
                        headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
                    }
                }

                // Verificar token si está configurado
                val requiredToken = preferences.settings.value.webhookToken.trim()
                if (requiredToken.isNotEmpty()) {
                    val headerToken = headers["x-token"]
                    val queryToken = extractQueryParam(query, "token")
                    if (headerToken != requiredToken && queryToken != requiredToken) {
                        writeJsonResponse(client, 401, "Unauthorized", """{"error":"invalid_token"}""")
                        return
                    }
                }

                val contentLength = headers["content-length"]?.toIntOrNull()?.coerceIn(0, 65_536) ?: 0
                val bodyBytes = if (contentLength > 0) readExactBytes(inp, contentLength) else ByteArray(0)
                val bodyText = String(bodyBytes, StandardCharsets.UTF_8)

                _lastRequestSummary.value = "$method $path"

                when {
                    method == "GET" && path == "/api/status" -> {
                        val statusJson = buildStatusJson()
                        writeJsonResponse(client, 200, "OK", statusJson)
                    }

                    method == "POST" && path == "/api/text" -> {
                        val json = JSONObject(bodyText.ifBlank { "{}" })
                        val text = json.optString("text", "")
                        val durationMs = json.optLong("durationMs", DEFAULT_DURATION_MS)
                        val brightness = json.optInt("brightness", MatrixSpec.MAX_BRIGHTNESS)
                        if (text.isBlank()) {
                            writeJsonResponse(client, 400, "Bad Request", """{"error":"missing_text"}""")
                        } else {
                            showExternalAlert(null, text, durationMs, brightness)
                            writeJsonResponse(client, 200, "OK", """{"ok":true,"mode":"text"}""")
                        }
                    }

                    method == "POST" && path == "/api/icon" -> {
                        val json = JSONObject(bodyText.ifBlank { "{}" })
                        val icon = json.optString("icon", "bell")
                        val text = json.optString("text", "")
                        val durationMs = json.optLong("durationMs", DEFAULT_DURATION_MS)
                        val brightness = json.optInt("brightness", MatrixSpec.MAX_BRIGHTNESS)
                        showExternalAlert(icon, text, durationMs, brightness)
                        writeJsonResponse(client, 200, "OK", """{"ok":true,"mode":"icon"}""")
                    }

                    method == "POST" && path == "/api/frame" -> {
                        val json = JSONObject(bodyText.ifBlank { "{}" })
                        val arr = json.optJSONArray("pixels")
                        if (arr == null || arr.length() < MatrixSpec.LED_COUNT) {
                            writeJsonResponse(client, 400, "Bad Request", """{"error":"expected_288_or_300_pixels"}""")
                        } else {
                            val pixels = IntArray(arr.length()) { i -> arr.optInt(i, 0) }
                            val durationMs = json.optLong("durationMs", DEFAULT_DURATION_MS)
                            showExternalFrame(pixels, durationMs)
                            writeJsonResponse(client, 200, "OK", """{"ok":true,"mode":"frame"}""")
                        }
                    }

                    method == "POST" && path == "/api/off" -> {
                        clearExternalLayer()
                        writeJsonResponse(client, 200, "OK", """{"ok":true,"mode":"off"}""")
                    }

                    else -> {
                        writeJsonResponse(client, 404, "Not Found", """{"error":"not_found"}""")
                    }
                }
            } catch (e: Throwable) {
                Log.w(TAG, "Error handling webhook client", e)
                try {
                    writeJsonResponse(client, 500, "Internal Server Error", """{"error":"internal_error"}""")
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun buildStatusJson(): String {
        val hw = hardwareBridge.status.value
        val batteryPct = readBatteryPercent()
        val activeLayer = matrixEngine.activeLayerId.value ?: "none"
        return JSONObject().apply {
            put("bridgeState", hw.bridgeState::class.simpleName ?: "Unknown")
            put("halConnected", hw.halAvailable)
            put("batteryPct", batteryPct)
            put("activeLayer", activeLayer)
            put("brightness", hardwareBridge.lastBrightness)
            put("port", _activePort.value)
        }.toString()
    }

    private fun readBatteryPercent(): Int {
        return try {
            val intent = appContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val lvl = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
            if (lvl >= 0 && scale > 0) ((lvl * 100) / scale).coerceIn(0, 100) else 0
        } catch (_: Throwable) {
            0
        }
    }

    private fun extractQueryParam(query: String, key: String): String? {
        if (query.isBlank()) return null
        return query.split('&')
            .mapNotNull { pair ->
                val eq = pair.indexOf('=')
                if (eq > 0) pair.substring(0, eq) to pair.substring(eq + 1) else null
            }
            .firstOrNull { it.first == key }
            ?.second
            ?.let { URLDecoder.decode(it, "UTF-8") }
    }

    private fun readUntilHeadersEnd(inp: BufferedInputStream): ByteArray? {
        val out = ByteArrayOutputStream()
        var matched = 0
        while (out.size() < 16_384) {
            val b = inp.read()
            if (b == -1) return if (out.size() == 0) null else out.toByteArray()
            out.write(b)
            matched = when {
                matched == 0 && b == '\r'.code -> 1
                matched == 1 && b == '\n'.code -> 2
                matched == 2 && b == '\r'.code -> 3
                matched == 3 && b == '\n'.code -> return out.toByteArray()
                b == '\r'.code -> 1
                else -> 0
            }
        }
        return out.toByteArray()
    }

    private fun readExactBytes(inp: BufferedInputStream, length: Int): ByteArray {
        val buf = ByteArray(length)
        var read = 0
        while (read < length) {
            val n = inp.read(buf, read, length - read)
            if (n <= 0) break
            read += n
        }
        return if (read == length) buf else buf.copyOf(read)
    }

    private fun writeJsonResponse(socket: Socket, code: Int, reason: String, jsonBody: String) {
        val bodyBytes = jsonBody.toByteArray(StandardCharsets.UTF_8)
        val headers = buildString {
            append("HTTP/1.1 ").append(code).append(' ').append(reason).append("\r\n")
            append("Content-Type: application/json; charset=utf-8\r\n")
            append("Content-Length: ").append(bodyBytes.size).append("\r\n")
            append("Connection: close\r\n\r\n")
        }
        val out = socket.getOutputStream()
        out.write(headers.toByteArray(StandardCharsets.US_ASCII))
        out.write(bodyBytes)
        out.flush()
    }
}
