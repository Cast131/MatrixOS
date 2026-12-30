package com.matrixos.note60.service

import android.app.Notification
import android.content.Context
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationManagerCompat
import com.matrixos.note60.data.MatrixPreferences
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.ConcurrentHashMap

data class NotificationPayload(
    val key: String,
    val packageName: String,
    val postTime: Long,
    val title: String,
    val text: String,
    val subText: String,
    val bigText: String,
    val progress: Int,
    val progressMax: Int,
    val progressIndeterminate: Boolean,
    val showChronometer: Boolean,
    val whenMs: Long,
    val isOngoing: Boolean,
    val isGroupSummary: Boolean,
    val category: String?
)

sealed class NotificationHubEvent {
    data class Posted(val payload: NotificationPayload) : NotificationHubEvent()
    data class Removed(val payload: NotificationPayload) : NotificationHubEvent()
}

/**
 * Bus compartido entre MatrixNotificationListenerService y los controladores de Fase 3.
 */
class NotificationHub(
    context: Context,
    private val preferences: MatrixPreferences,
    private val postureMonitor: DevicePostureMonitor
) {
    private val appContext = context.applicationContext
    private val ownPackageName = appContext.packageName

    private val _listenerConnected = MutableStateFlow(false)
    val listenerConnected: StateFlow<Boolean> = _listenerConnected.asStateFlow()

    private val _permissionGranted = MutableStateFlow(isListenerPermissionGranted(appContext))
    val permissionGranted: StateFlow<Boolean> = _permissionGranted.asStateFlow()

    private val activeMap = ConcurrentHashMap<String, NotificationPayload>()
    private val _activeCount = MutableStateFlow(0)
    val activeCount: StateFlow<Int> = _activeCount.asStateFlow()

    private val _events = MutableSharedFlow<NotificationHubEvent>(
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val events: SharedFlow<NotificationHubEvent> = _events.asSharedFlow()

    fun refreshPermissionState() {
        _permissionGranted.value = isListenerPermissionGranted(appContext)
    }

    fun isQuietHoursActive(): Boolean = postureMonitor.isQuietHoursNow(preferences.settings.value)

    fun onListenerConnected(current: Array<StatusBarNotification>?) {
        _listenerConnected.value = true
        refreshPermissionState()
        activeMap.clear()
        current?.forEach { sbn ->
            val payload = toPayload(sbn) ?: return@forEach
            activeMap[payload.key] = payload
            _events.tryEmit(NotificationHubEvent.Posted(payload))
        }
        _activeCount.value = activeMap.size
    }

    fun onListenerDisconnected() {
        _listenerConnected.value = false
        refreshPermissionState()
    }

    fun onNotificationPosted(sbn: StatusBarNotification?) {
        val payload = toPayload(sbn) ?: return
        activeMap[payload.key] = payload
        _activeCount.value = activeMap.size
        _events.tryEmit(NotificationHubEvent.Posted(payload))
    }

    fun onNotificationRemoved(sbn: StatusBarNotification?) {
        val key = sbn?.key ?: return
        val existing = activeMap.remove(key) ?: toPayload(sbn) ?: return
        _activeCount.value = activeMap.size
        _events.tryEmit(NotificationHubEvent.Removed(existing))
    }

    fun getActiveSnapshot(): List<NotificationPayload> = activeMap.values.toList()

    private fun toPayload(sbn: StatusBarNotification?): NotificationPayload? {
        if (sbn == null) return null
        if (sbn.packageName == ownPackageName) return null
        val n = sbn.notification ?: return null
        val extras = n.extras
        val title = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val text = extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()
        val subText = extras?.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString()?.trim().orEmpty()
        val bigText = extras?.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.trim().orEmpty()
        val progress = extras?.getInt(Notification.EXTRA_PROGRESS, -1) ?: -1
        val progressMax = extras?.getInt(Notification.EXTRA_PROGRESS_MAX, 0) ?: 0
        val indeterminate = extras?.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE, false) ?: false
        val showChronometer = extras?.getBoolean(Notification.EXTRA_SHOW_CHRONOMETER, false) ?: false
        val isOngoing = (n.flags and Notification.FLAG_ONGOING_EVENT) != 0
        val isGroupSummary = (n.flags and Notification.FLAG_GROUP_SUMMARY) != 0

        return NotificationPayload(
            key = sbn.key,
            packageName = sbn.packageName,
            postTime = sbn.postTime,
            title = title,
            text = text,
            subText = subText,
            bigText = bigText,
            progress = progress,
            progressMax = progressMax,
            progressIndeterminate = indeterminate,
            showChronometer = showChronometer,
            whenMs = n.`when`,
            isOngoing = isOngoing,
            isGroupSummary = isGroupSummary,
            category = n.category
        )
    }

    companion object {
        fun isListenerPermissionGranted(context: Context): Boolean {
            return try {
                NotificationManagerCompat.getEnabledListenerPackages(context.applicationContext)
                    .contains(context.packageName)
            } catch (_: Throwable) {
                false
            }
        }
    }
}
