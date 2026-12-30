package com.matrixos.note60.hardware

import java.io.BufferedReader
import java.io.InputStreamReader

/**
 * Controla `global tran_led_lighting_setting` desde uid=2000 (Daemon ADB o Shizuku)
 * para pausar los efectos nativos de XOS (carga/volumen/notificación) sin apagar el HAL ITranLed.
 */
object XosNativeHelper {
    private const val SETTING_KEY = "tran_led_lighting_setting"

    @Volatile
    private var savedPreviousValue: String? = null

    @Volatile
    private var isPaused: Boolean = false

    @Synchronized
    fun setPaused(paused: Boolean): Boolean {
        return try {
            if (paused) {
                if (!isPaused) {
                    val cur = readSetting()
                    if (cur == "0" || cur == "1") {
                        savedPreviousValue = cur
                    }
                }
                val ok = writeSetting("0")
                if (ok) {
                    isPaused = true
                    // Dar tiempo a que TranLedControllerTOS16 envíe su único comando de desconexión antes de dibujar
                    Thread.sleep(240L)
                }
                ok
            } else {
                val restore = savedPreviousValue ?: "1"
                val ok = writeSetting(restore)
                if (ok) {
                    isPaused = false
                    savedPreviousValue = null
                }
                ok
            }
        } catch (_: Throwable) {
            false
        }
    }

    private fun readSetting(): String? {
        return try {
            val proc = ProcessBuilder("settings", "get", "global", SETTING_KEY)
                .redirectErrorStream(true)
                .start()
            val out = BufferedReader(InputStreamReader(proc.inputStream)).use { it.readText().trim() }
            proc.waitFor()
            if (out == "0" || out == "1") out else null
        } catch (_: Throwable) {
            null
        }
    }

    private fun writeSetting(value: String): Boolean {
        return try {
            val proc = ProcessBuilder("settings", "put", "global", SETTING_KEY, value)
                .redirectErrorStream(true)
                .start()
            proc.waitFor() == 0
        } catch (_: Throwable) {
            false
        }
    }
}
