package com.matrixos.note60.service

import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import com.matrixos.note60.MatrixOSApplication

/**
 * Servicio del sistema encargado de interceptar notificaciones activas para:
 * - Notificaciones Inteligentes por reglas (Prioridad 80 / 15)
 * - Barras de Progreso en Vivo (Prioridad 70)
 * - Navegación Paso a Paso de Google Maps (Prioridad 85)
 */
class MatrixNotificationListenerService : NotificationListenerService() {

    companion object {
        private const val TAG = "MatrixNotifListener"
    }

    private fun hub(): NotificationHub? {
        return try {
            (application as? MatrixOSApplication)?.container?.notificationHub
        } catch (e: Throwable) {
            Log.w(TAG, "Unable to access NotificationHub", e)
            null
        }
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        Log.i(TAG, "NotificationListenerService connected")
        try {
            val active = activeNotifications
            hub()?.onListenerConnected(active)
        } catch (e: Throwable) {
            Log.w(TAG, "Error syncing active notifications on connect", e)
            hub()?.onListenerConnected(null)
        }
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        Log.i(TAG, "NotificationListenerService disconnected")
        hub()?.onListenerDisconnected()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        try {
            hub()?.onNotificationPosted(sbn)
        } catch (e: Throwable) {
            Log.w(TAG, "Error handling onNotificationPosted", e)
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        try {
            hub()?.onNotificationRemoved(sbn)
        } catch (e: Throwable) {
            Log.w(TAG, "Error handling onNotificationRemoved", e)
        }
    }
}
