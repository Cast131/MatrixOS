package com.matrixos.note60.data

import android.content.Context
import android.util.Log
import com.matrixos.note60.hardware.MatrixSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

data class SavedClip(
    val id: String,
    val name: String,
    val createdAtMs: Long,
    val totalMs: Int,
    val thumbnailGrid: IntArray,
    val frames: List<MatrixFrame>
)

/**
 * Biblioteca local de creaciones procesadas (20x15) guardadas en filesDir/saved_clips/.
 */
class SavedClipsRepository(context: Context) {

    companion object {
        private const val TAG = "SavedClipsRepo"
        private const val DIR_NAME = "saved_clips"
    }

    private val dir = File(context.applicationContext.filesDir, DIR_NAME).apply { mkdirs() }

    private val _clips = MutableStateFlow<List<SavedClip>>(loadAllSync())
    val clips: StateFlow<List<SavedClip>> = _clips.asStateFlow()

    suspend fun saveClip(name: String, frames: List<MatrixFrame>): SavedClip? = withContext(Dispatchers.IO) {
        if (frames.isEmpty()) return@withContext null
        return@withContext try {
            val id = UUID.randomUUID().toString().take(12)
            val cleanName = name.trim().ifEmpty { "Creación" }.take(28)
            val now = System.currentTimeMillis()
            val totalMs = frames.sumOf { it.durationMs }
            val thumb = frames.first().pixels20x15.copyOf()

            val framesArr = JSONArray()
            frames.forEach { f ->
                val pxArr = JSONArray()
                for (i in 0 until MatrixSpec.LOGICAL_PIXELS) {
                    pxArr.put(f.pixels20x15.getOrElse(i) { 0 })
                }
                framesArr.put(
                    JSONObject().apply {
                        put("d", f.durationMs)
                        put("p", pxArr)
                    }
                )
            }
            val root = JSONObject().apply {
                put("id", id)
                put("name", cleanName)
                put("createdAt", now)
                put("totalMs", totalMs)
                put("frames", framesArr)
            }
            File(dir, "$id.json").writeText(root.toString())

            val clip = SavedClip(
                id = id,
                name = cleanName,
                createdAtMs = now,
                totalMs = totalMs,
                thumbnailGrid = thumb,
                frames = frames.map { MatrixFrame(it.durationMs, it.pixels20x15.copyOf()) }
            )
            _clips.value = listOf(clip) + _clips.value
            clip
        } catch (e: Throwable) {
            Log.w(TAG, "Failed saving clip", e)
            null
        }
    }

    suspend fun deleteClip(id: String): Boolean = withContext(Dispatchers.IO) {
        return@withContext try {
            val f = File(dir, "$id.json")
            val deleted = !f.exists() || f.delete()
            if (deleted) {
                _clips.value = _clips.value.filterNot { it.id == id }
            }
            deleted
        } catch (e: Throwable) {
            Log.w(TAG, "Failed deleting clip $id", e)
            false
        }
    }

    private fun loadAllSync(): List<SavedClip> {
        val files = dir.listFiles { f -> f.extension == "json" } ?: return emptyList()
        val list = mutableListOf<SavedClip>()
        for (file in files) {
            try {
                val obj = JSONObject(file.readText())
                val id = obj.optString("id", file.nameWithoutExtension)
                val name = obj.optString("name", "Creación")
                val created = obj.optLong("createdAt", file.lastModified())
                val framesArr = obj.optJSONArray("frames") ?: continue
                val frames = ArrayList<MatrixFrame>(framesArr.length())
                for (i in 0 until framesArr.length()) {
                    val fObj = framesArr.optJSONObject(i) ?: continue
                    val d = fObj.optInt("d", 80).coerceAtLeast(25)
                    val pArr = fObj.optJSONArray("p") ?: continue
                    val grid = IntArray(MatrixSpec.LOGICAL_PIXELS) { idx ->
                        if (idx < pArr.length()) pArr.optInt(idx, 0).coerceIn(0, 255) else 0
                    }
                    frames.add(MatrixFrame(d, grid))
                }
                if (frames.isNotEmpty()) {
                    list.add(
                        SavedClip(
                            id = id,
                            name = name,
                            createdAtMs = created,
                            totalMs = frames.sumOf { it.durationMs },
                            thumbnailGrid = frames.first().pixels20x15.copyOf(),
                            frames = frames
                        )
                    )
                }
            } catch (e: Throwable) {
                Log.w(TAG, "Corrupt saved clip ${file.name}", e)
            }
        }
        return list.sortedByDescending { it.createdAtMs }
    }
}
