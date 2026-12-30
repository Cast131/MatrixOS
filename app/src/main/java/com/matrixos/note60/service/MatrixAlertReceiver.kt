package com.matrixos.note60.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.matrixos.note60.MatrixOSApplication

/**
 * BroadcastReceiver exportado para mostrar alertas externas vía Intent (Tasker, Automate, ADB):
 * Acción: com.matrixos.note60.ACTION_SHOW_ALERT
 * Extras: text (String), icon (String), duration_ms (Long, default 5000L)
 */
class MatrixAlertReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "MatrixAlertReceiver"
        const val ACTION_SHOW_ALERT = "com.matrixos.note60.ACTION_SHOW_ALERT"
        const val EXTRA_TEXT = "text"
        const val EXTRA_ICON = "icon"
        const val EXTRA_DURATION_MS = "duration_ms"
    }

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != ACTION_SHOW_ALERT) return
        val app = context.applicationContext as? MatrixOSApplication ?: return
        val text = intent.getStringExtra(EXTRA_TEXT)
        val icon = intent.getStringExtra(EXTRA_ICON)
        val durationMs = intent.getLongExtra(EXTRA_DURATION_MS, 5000L)

        Log.i(TAG, "Received external alert broadcast icon=$icon text=$text durationMs=$durationMs")
        app.container.webhookServer.showExternalAlert(
            iconName = icon,
            text = text,
            durationMs = durationMs
        )
    }
}
