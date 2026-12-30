package com.matrixos.note60.hardware

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.BindException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

/**
 * Daemon TCP loopback ejecutado vía app_process en uid=2000 (shell) sin depender de Shizuku.
 * Escucha exclusivamente en 127.0.0.1:19288 con protocolo binario compacto:
 * - 0x01: lee 290 ints -> setLightingEffect(frame) -> responde 1 byte (1/0)
 * - 0x02: lee 1 int (brightness 0..255) -> comando brillo -> responde 1 byte (1/0)
 * - 0x03: comando apagar matriz -> responde 1 byte (1/0)
 * - 0x04: ping -> responde 1 si IBinder HAL != null (y vivo), 0 si no
 * - 0x05: lee 1 byte (1=pausar XOS nativo, 0=restaurar XOS nativo) -> responde 1/0
 */
object MatrixAdbDaemon {
    const val HOST = "127.0.0.1"
    const val PORT = 19288

    const val CMD_SEND_FRAME = 0x01
    const val CMD_SET_BRIGHTNESS = 0x02
    const val CMD_TURN_OFF = 0x03
    const val CMD_PING = 0x04
    const val CMD_SET_XOS_PAUSED = 0x05

    @JvmStatic
    fun main(args: Array<String>) {
        val server = try {
            ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(InetAddress.getByName(HOST), PORT))
            }
        } catch (_: BindException) {
            println("MatrixAdbDaemon: puerto $HOST:$PORT ya está ocupado; saliendo limpiamente.")
            return
        } catch (t: Throwable) {
            System.err.println("MatrixAdbDaemon: fallo al abrir socket en $HOST:$PORT -> ${t.message}")
            return
        }

        val halReady = TranLedBinderTransport.isHalAvailable()
        println("MatrixAdbDaemon listening on $HOST:$PORT halAvailable=$halReady")
        System.out.flush()

        while (true) {
            val client = try {
                server.accept()
            } catch (t: Throwable) {
                System.err.println("MatrixAdbDaemon accept error: ${t.message}")
                break
            }
            val worker = Thread({ handleClient(client) }, "MatrixAdbDaemon-Client")
            worker.isDaemon = true
            worker.start()
        }
    }

    private fun handleClient(socket: Socket) {
        socket.use { s ->
            try {
                s.tcpNoDelay = true
                val input = DataInputStream(BufferedInputStream(s.getInputStream()))
                val output = DataOutputStream(BufferedOutputStream(s.getOutputStream()))
                val frameBuf = IntArray(MatrixSpec.FRAME_PACKET_SIZE)

                while (true) {
                    val cmd = input.read()
                    if (cmd < 0) break

                    val ok = when (cmd) {
                        CMD_SEND_FRAME -> {
                            for (i in 0 until MatrixSpec.FRAME_PACKET_SIZE) {
                                frameBuf[i] = input.readInt()
                            }
                            synchronized(TranLedBinderTransport) {
                                TranLedBinderTransport.transactSetLightingEffect(frameBuf)
                            }
                        }

                        CMD_SET_BRIGHTNESS -> {
                            val brightness = input.readInt()
                            synchronized(TranLedBinderTransport) {
                                TranLedBinderTransport.transactSetLightingEffect(
                                    MatrixSpec.brightnessCommand(brightness)
                                )
                            }
                        }

                        CMD_TURN_OFF -> {
                            synchronized(TranLedBinderTransport) {
                                TranLedBinderTransport.transactSetLightingEffect(MatrixSpec.OFF_COMMAND)
                            }
                        }

                        CMD_PING -> {
                            TranLedBinderTransport.isHalAvailable()
                        }

                        CMD_SET_XOS_PAUSED -> {
                            val paused = input.readUnsignedByte() == 1
                            XosNativeHelper.setPaused(paused)
                        }

                        else -> {
                            output.writeByte(0)
                            output.flush()
                            break
                        }
                    }

                    output.writeByte(if (ok) 1 else 0)
                    output.flush()
                }
            } catch (_: Throwable) {
                // Cliente desconectado
            }
        }
    }
}
