package com.matrixos.note60.modules

import android.app.Notification
import android.util.Log
import com.matrixos.note60.data.MatrixPreferences
import com.matrixos.note60.data.NotificationRule
import com.matrixos.note60.data.NotificationRulesRepository
import com.matrixos.note60.engine.FontSize
import com.matrixos.note60.engine.MarqueeScroller
import com.matrixos.note60.engine.MatrixEngine
import com.matrixos.note60.engine.MatrixLayer
import com.matrixos.note60.engine.PixelIconId
import com.matrixos.note60.engine.PixelIcons
import com.matrixos.note60.service.NotificationHub
import com.matrixos.note60.service.NotificationHubEvent
import com.matrixos.note60.service.NotificationPayload
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Notificaciones Inteligentes (TRANSIENT_ALERT Prioridad 122, 4.5s):
 * - Funciona lista para usar con íconos automáticos por defecto sin requerir reglas manuales.
 * - Si hay notificaciones sin leer, expone `hasUnreadNotification` para que AOD dibuje un punto 2x2 fijo sin parpadeo.
 */
class SmartNotificationController(
    private val preferences: MatrixPreferences,
    private val rulesRepository: NotificationRulesRepository,
    private val notificationHub: NotificationHub,
    private val matrixEngine: MatrixEngine
) {
    companion object {
        private const val TAG = "SmartNotifCtrl"
        private const val ALERT_LAYER_ID = "smart_notif_alert"
        private const val ALERT_DURATION_MS = 4500L
        private const val ICON_HOLD_MS = 1800L
        private const val DEDUP_WINDOW_MS = 2500L
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var collectorJob: Job? = null
    private var prefsJob: Job? = null

    private val persistentKeys = ConcurrentHashMap<String, PixelIconId>()
    private val recentFingerprints = ConcurrentHashMap<String, Long>()

    private val _hasUnreadNotification = MutableStateFlow(false)
    val hasUnreadNotification: StateFlow<Boolean> = _hasUnreadNotification.asStateFlow()

    @Volatile
    private var started = false

    fun start() {
        if (started) return
        started = true
        collectorJob = scope.launch {
            notificationHub.events.collect { event ->
                when (event) {
                    is NotificationHubEvent.Posted -> handlePosted(event.payload)
                    is NotificationHubEvent.Removed -> handleRemoved(event.payload)
                }
            }
        }
        prefsJob = scope.launch {
            preferences.settings.collect { settings ->
                if (!settings.smartNotificationsEnabled) {
                    persistentKeys.clear()
                    _hasUnreadNotification.value = false
                    matrixEngine.removeLayer(ALERT_LAYER_ID)
                }
            }
        }
    }

    fun stop() {
        started = false
        collectorJob?.cancel()
        prefsJob?.cancel()
        collectorJob = null
        prefsJob = null
        persistentKeys.clear()
        _hasUnreadNotification.value = false
        matrixEngine.removeLayer(ALERT_LAYER_ID)
    }

    fun triggerTestRule(rule: NotificationRule, sampleSender: String = "Juan") {
        val sender = sampleSender.ifBlank { rule.contactFilter.ifBlank { rule.label } }
        showAlertLayer(rule.iconId, rule.scrollSender, sender, rule.label)
    }

    private fun handlePosted(payload: NotificationPayload) {
        val settings = preferences.settings.value
        if (!settings.smartNotificationsEnabled) return
        if (notificationHub.isQuietHoursActive()) return
        if (matrixEngine.hasActiveManualMode()) return
        if (payload.isGroupSummary && payload.title.isBlank() && payload.text.isBlank()) return
        if (payload.packageName == MapsNavigationController.MAPS_PACKAGE && payload.isOngoing) return
        if (payload.progressMax > 0 && !payload.progressIndeterminate) return
        if (payload.isOngoing && payload.category == Notification.CATEGORY_TRANSPORT) return

        val body = listOf(payload.text, payload.bigText, payload.subText)
            .filter { it.isNotBlank() }
            .joinToString(" ")

        val matchedRule = rulesRepository.findMatchingRule(payload.packageName, payload.title, body)
        val iconId: PixelIconId
        val scrollSender: Boolean
        val trackUnread: Boolean
        val displayTitle: String

        if (matchedRule != null) {
            iconId = matchedRule.iconId
            scrollSender = matchedRule.scrollSender
            trackUnread = matchedRule.persistentIndicator
            displayTitle = matchedRule.label
        } else {
            // Ignorar ruido continuo de sistema si no coincide con regla explícita
            if (payload.isOngoing || payload.packageName == "android" || payload.packageName == "com.android.systemui") {
                return
            }
            if (payload.title.isBlank() && body.isBlank()) return
            iconId = inferDefaultIcon(payload.packageName, "${payload.title} $body", payload.category)
            scrollSender = true
            trackUnread = true
            displayTitle = "Notificación"
        }

        val now = System.currentTimeMillis()
        val fp = "${payload.key}|${payload.title}|${payload.text}"
        val prevAt = recentFingerprints[fp]
        if (prevAt != null && (now - prevAt) < DEDUP_WINDOW_MS) {
            return
        }
        recentFingerprints[fp] = now
        if (recentFingerprints.size > 64) {
            recentFingerprints.entries.removeIf { (now - it.value) > 30_000L }
        }

        Log.d(TAG, "Showing notification icon=$iconId pkg=${payload.packageName}")
        showAlertLayer(iconId, scrollSender, payload.title, displayTitle)

        if (trackUnread) {
            persistentKeys[payload.key] = iconId
            _hasUnreadNotification.value = true
        }
    }

    private fun handleRemoved(payload: NotificationPayload) {
        if (persistentKeys.remove(payload.key) != null) {
            _hasUnreadNotification.value = persistentKeys.isNotEmpty()
        }
    }

    private fun inferDefaultIcon(pkg: String, text: String, category: String?): PixelIconId {
        val p = pkg.lowercase(Locale.US)
        val t = text.lowercase(Locale.US)
        return when {
            category == Notification.CATEGORY_CALL ||
                p.contains("dialer") || p.contains("telecom") || p.contains("incallui") || p.contains("phone") ->
                PixelIconId.PHONE

            p.contains("whatsapp") || p.contains("telegram") || p.contains("orca") ||
                p.contains("signal") || p.contains("discord") || p.contains("messaging") ||
                p.contains("mms") || p.contains("instagram") ->
                PixelIconId.CHAT

            category == Notification.CATEGORY_EMAIL ||
                p.contains("gm") || p.contains("mail") || p.contains("outlook") || p.contains("yahoo") ->
                PixelIconId.ENVELOPE

            p.contains("bank") || p.contains("wallet") || p.contains("paypal") ||
                p.contains("pichincha") || p.contains("guayaquil") || p.contains("produbanco") ||
                p.contains("pacifico") || p.contains("bbva") || p.contains("santander") ||
                p.contains("nubank") || p.contains("mercadopago") ||
                t.contains("otp") || t.contains("código") || t.contains("codigo") ||
                t.contains("transferencia") || t.contains("banco") ->
                PixelIconId.BANK_KEY

            else -> PixelIconId.BELL
        }
    }

    private fun showAlertLayer(
        iconId: PixelIconId,
        scrollSender: Boolean,
        sender: String,
        displayTitle: String
    ) {
        if (matrixEngine.hasActiveManualMode()) return
        val cleanSender = sender.trim().take(48)
        val shouldScroll = scrollSender && cleanSender.isNotEmpty()
        val startMs = System.currentTimeMillis()
        val scroller = if (shouldScroll) {
            MarqueeScroller(cleanSender, FontSize.SMALL_3X5, pixelsPerSecond = 11f)
        } else {
            null
        }
        var lastTickMs = startMs

        matrixEngine.setLayer(
            MatrixLayer(
                id = ALERT_LAYER_ID,
                displayName = displayTitle,
                priority = MatrixEngine.PRIORITY_TRANSIENT_NOTIF,
                ttlMs = ALERT_DURATION_MS,
                targetFps = if (shouldScroll) 20 else 6,
                createdAtMs = startMs
            ) { canvas, now ->
                val elapsed = (now - startMs).coerceAtLeast(0L)
                if (!shouldScroll || scroller == null || elapsed < ICON_HOLD_MS) {
                    PixelIcons.drawIcon(canvas, iconId, brightness = 255)
                } else {
                    canvas.drawLine(3, 1, 16, 1, 90)
                    val dt = (now - lastTickMs).coerceIn(0L, 120L)
                    scroller.advance(dt)
                    scroller.draw(canvas, y = 5, brightness = 255)
                    canvas.drawLine(3, 13, 16, 13, 90)
                }
                lastTickMs = now
            }
        )
    }
}
