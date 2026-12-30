package com.matrixos.note60.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.matrixos.note60.MatrixOSApplication

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) return
        val app = context.applicationContext as? MatrixOSApplication ?: return
        if (app.container.preferences.settings.value.serviceEnabled) {
            MatrixForegroundService.start(context)
        }
    }
}
