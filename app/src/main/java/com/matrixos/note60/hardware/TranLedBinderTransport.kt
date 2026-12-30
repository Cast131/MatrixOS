package com.matrixos.note60.hardware

import android.annotation.SuppressLint
import android.os.Build
import android.os.IBinder
import android.os.Parcel

/**
 * Transporte Binder directo hacia vendor.hardware.tranled.ITranLed/default,
 * compartido entre MatrixLedUserService (Shizuku) y MatrixAdbDaemon (app_process uid=2000).
 */
internal object TranLedBinderTransport {
    const val SERVICE_NAME = "vendor.hardware.tranled.ITranLed/default"
    const val DESCRIPTOR = "vendor.hardware.tranled.ITranLed"
    const val TRANSACTION_SET_LIGHTING_EFFECT = 1

    @Volatile
    private var cachedBinder: IBinder? = null

    @SuppressLint("PrivateApi")
    fun resolveBinder(): IBinder? {
        val current = cachedBinder
        if (current != null && current.isBinderAlive) {
            return current
        }
        return try {
            val smClass = Class.forName("android.os.ServiceManager")
            val getService = smClass.getMethod("getService", String::class.java)
            val binder = getService.invoke(null, SERVICE_NAME) as IBinder?
            cachedBinder = binder
            binder
        } catch (_: Throwable) {
            null
        }
    }

    fun isHalAvailable(): Boolean {
        val binder = resolveBinder() ?: return false
        return try {
            binder.pingBinder()
        } catch (_: Throwable) {
            false
        }
    }

    fun transactSetLightingEffect(arr: IntArray): Boolean {
        val remote = resolveBinder() ?: return false
        val data = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Parcel.obtain(remote)
        } else {
            Parcel.obtain()
        }
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(DESCRIPTOR)
            data.writeIntArray(arr)
            val ok = remote.transact(TRANSACTION_SET_LIGHTING_EFFECT, data, reply, 0)
            if (!ok) return false
            reply.readException()
            reply.readBoolean()
        } catch (_: Throwable) {
            cachedBinder = null
            false
        } finally {
            reply.recycle()
            data.recycle()
        }
    }
}
