package com.matrixos.note60.hardware

import com.matrixos.note60.IMatrixLedService

/**
 * Shizuku UserService ejecutado en uid=2000 (shell) para hablar directamente con ITranLed/default.
 */
class MatrixLedUserService : IMatrixLedService.Stub() {

    override fun sendFrame(data: IntArray?): Boolean {
        if (data == null || data.isEmpty()) return false
        return TranLedBinderTransport.transactSetLightingEffect(data)
    }

    override fun setBrightness(level: Int): Boolean {
        return TranLedBinderTransport.transactSetLightingEffect(MatrixSpec.brightnessCommand(level))
    }

    override fun turnOff(): Boolean {
        return TranLedBinderTransport.transactSetLightingEffect(MatrixSpec.OFF_COMMAND)
    }

    override fun isHalAvailable(): Boolean {
        return TranLedBinderTransport.isHalAvailable()
    }

    override fun setXosPaused(paused: Boolean): Boolean {
        return XosNativeHelper.setPaused(paused)
    }
}
