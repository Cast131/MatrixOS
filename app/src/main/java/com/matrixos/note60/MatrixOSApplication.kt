package com.matrixos.note60

import android.app.Application
import com.matrixos.note60.di.MatrixAppContainer
import com.matrixos.note60.service.MatrixForegroundService

class MatrixOSApplication : Application() {
    lateinit var container: MatrixAppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = MatrixAppContainer(this)
        if (container.preferences.settings.value.serviceEnabled) {
            try {
                MatrixForegroundService.start(this)
            } catch (_: Throwable) {
            }
        }
    }
}
