package com.matrixos.note60

import android.os.Bundle
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.matrixos.note60.ui.MainScreen
import com.matrixos.note60.ui.theme.MatrixOSTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val container = (application as MatrixOSApplication).container
        setContent {
            MatrixOSTheme {
                MainScreen(container = container)
            }
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            val container = (application as MatrixOSApplication).container
            val isUp = keyCode == KeyEvent.KEYCODE_VOLUME_UP
            if (container.arcadeController.handleVolumeKey(isUp)) return true
            if (container.toolsController.handleVolumeKey(isUp)) return true
        }
        return super.onKeyDown(keyCode, event)
    }
}
