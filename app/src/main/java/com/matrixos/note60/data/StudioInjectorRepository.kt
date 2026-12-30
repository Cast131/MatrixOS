package com.matrixos.note60.data

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import com.matrixos.note60.hardware.MatrixSpec
import com.matrixos.note60.hardware.MatrixSpec.toHardwareFrame
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

data class MatrixFrame(
    val durationMs: Int,
    val pixels20x15: IntArray
)

data class StudioEmojiEntry(
    val id: Long,
    val ledId: Int,
    val name: String,
    val type: String,
    val category: String,
    val timeMs: Int,
    val bufferSize: Int
)

sealed class StudioInjectResult {
    data class Success(val ledId: Int, val uri: Uri) : StudioInjectResult()
    data class Failure(val reason: String) : StudioInjectResult()
}

/**
 * Backend B (sin root ni Shizuku): consulta e inyecta diseños custom directamente
 * en SharedLedDatabaseProvider de com.transsion.infinixled.
 */
class StudioInjectorRepository(context: Context) {

    companion object {
        val EMOJI_LIST_URI: Uri =
            Uri.parse("content://com.transsion.infinixled.emojiprovider/emoji_list")
        private const val DEFAULT_START_LED_ID = 50001
    }

    private val resolver = context.applicationContext.contentResolver

    suspend fun getNextLedId(): Int = withContext(Dispatchers.IO) {
        var maxLedId = DEFAULT_START_LED_ID - 1
        try {
            resolver.query(
                EMOJI_LIST_URI,
                arrayOf("led_id"),
                null,
                null,
                null
            )?.use { cursor ->
                val colIdx = cursor.getColumnIndex("led_id")
                if (colIdx >= 0) {
                    while (cursor.moveToNext()) {
                        val value = cursor.getInt(colIdx)
                        if (value > maxLedId) maxLedId = value
                    }
                }
            }
        } catch (_: Throwable) {
            return@withContext DEFAULT_START_LED_ID
        }
        (maxLedId + 1).coerceAtLeast(DEFAULT_START_LED_ID)
    }

    suspend fun injectDesign(
        name: String,
        frames: List<MatrixFrame>
    ): StudioInjectResult = withContext(Dispatchers.IO) {
        if (frames.isEmpty()) {
            return@withContext StudioInjectResult.Failure("No hay frames para inyectar")
        }

        return@withContext try {
            val cleanName = name.trim().ifEmpty { "MatrixOS Custom" }
            val nextLedId = getNextLedId()
            // Submuestrear a máx 45 frames manteniendo la duración total si el clip es largo
            val preparedFrames = if (frames.size > 45) {
                val totalDuration = frames.sumOf { it.durationMs.toLong() }.coerceAtLeast(frames.size * 33L)
                val targetCount = 45
                val step = frames.size.toFloat() / targetCount.toFloat()
                val scaledDur = (totalDuration.toFloat() / targetCount.toFloat()).toInt().coerceAtLeast(33)
                List(targetCount) { i ->
                    val srcIdx = (i * step).toInt().coerceIn(0, frames.lastIndex)
                    MatrixFrame(durationMs = scaledDur, pixels20x15 = frames[srcIdx].pixels20x15)
                }
            } else {
                frames
            }
            val isAnimation = preparedFrames.size > 1
            val type = if (isAnimation) "animation" else "static"
            val category = if (isAnimation) "customizeLongChar" else "customize"

            val hardwareFrames = preparedFrames.map { frame ->
                frame.durationMs.coerceAtLeast(16) to frame.pixels20x15.toHardwareFrame()
            }
            val firstFrame = hardwareFrames.first().second
            val bufferBytes = ByteArray(MatrixSpec.FRAME_PACKET_SIZE) { i ->
                firstFrame[i].toByte()
            }
            val totalMs = hardwareFrames.sumOf { it.first }

            val framesJson = JSONArray()
            hardwareFrames.forEachIndexed { index, (duration, hwData) ->
                val dataArray = JSONArray()
                for (v in hwData) dataArray.put(v)
                framesJson.put(
                    JSONObject().apply {
                        put("frame_number", index + 1)
                        put("duration", duration)
                        put("data", dataArray)
                    }
                )
            }

            val rootJson = JSONObject().apply {
                put("effect_name", cleanName)
                put("total_frame_count", hardwareFrames.size)
                put("frame_size", MatrixSpec.FRAME_PACKET_SIZE)
                put("light_type", "led")
                put("auto_loop", 1)
                put("time", totalMs)
                put("frames", framesJson)
            }

            val values = ContentValues().apply {
                put("led_id", nextLedId)
                put("name", cleanName)
                put("type", type)
                put("category", category)
                put("buffer", bufferBytes)
                put("buffer_size", MatrixSpec.FRAME_PACKET_SIZE)
                put("time", totalMs)
                put("thumbnail_light", "")
                put("thumbnail_dark", "")
                put("data", rootJson.toString())
            }

            val insertedUri = resolver.insert(EMOJI_LIST_URI, values)
                ?: return@withContext StudioInjectResult.Failure("El provider devolvió URI nula")
            StudioInjectResult.Success(nextLedId, insertedUri)
        } catch (t: Throwable) {
            StudioInjectResult.Failure(t.message ?: "Error al insertar en Active Matrix Studio")
        }
    }

    suspend fun listCustomEntries(): List<StudioEmojiEntry> = withContext(Dispatchers.IO) {
        val result = mutableListOf<StudioEmojiEntry>()
        try {
            resolver.query(
                EMOJI_LIST_URI,
                arrayOf("_id", "led_id", "name", "type", "category", "time", "buffer_size"),
                "category IN (?, ?)",
                arrayOf("customize", "customizeLongChar"),
                "_id DESC"
            )?.use { cursor ->
                val cId = cursor.getColumnIndex("_id")
                val cLedId = cursor.getColumnIndex("led_id")
                val cName = cursor.getColumnIndex("name")
                val cType = cursor.getColumnIndex("type")
                val cCat = cursor.getColumnIndex("category")
                val cTime = cursor.getColumnIndex("time")
                val cBuf = cursor.getColumnIndex("buffer_size")
                while (cursor.moveToNext()) {
                    result.add(
                        StudioEmojiEntry(
                            id = if (cId >= 0) cursor.getLong(cId) else 0L,
                            ledId = if (cLedId >= 0) cursor.getInt(cLedId) else 0,
                            name = if (cName >= 0) cursor.getString(cName) ?: "" else "",
                            type = if (cType >= 0) cursor.getString(cType) ?: "" else "",
                            category = if (cCat >= 0) cursor.getString(cCat) ?: "" else "",
                            timeMs = if (cTime >= 0) cursor.getInt(cTime) else 0,
                            bufferSize = if (cBuf >= 0) cursor.getInt(cBuf) else 0
                        )
                    )
                }
            }
        } catch (_: Throwable) {
        }
        result
    }

    suspend fun deleteEntry(id: Long): Boolean = withContext(Dispatchers.IO) {
        try {
            val uri = ContentUris.withAppendedId(EMOJI_LIST_URI, id)
            resolver.delete(uri, null, null) > 0
        } catch (_: Throwable) {
            false
        }
    }
}
