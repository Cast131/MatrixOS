package com.matrixos.note60.data

import android.content.Context
import android.util.Log
import com.matrixos.note60.engine.PixelIconId
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

data class NotificationRule(
    val id: String = UUID.randomUUID().toString(),
    val enabled: Boolean = true,
    val label: String,
    val packageName: String = "",
    val contactFilter: String = "",
    val keywordFilter: String = "",
    val iconId: PixelIconId = PixelIconId.BELL,
    val scrollSender: Boolean = true,
    val persistentIndicator: Boolean = false
)

/**
 * Reglas de Notificaciones Inteligentes persistidas en filesDir/notification_rules.json.
 */
class NotificationRulesRepository(context: Context) {

    companion object {
        private const val TAG = "NotificationRulesRepo"
        private const val FILE_NAME = "notification_rules.json"
    }

    private val file = File(context.applicationContext.filesDir, FILE_NAME)
    private val lock = Any()

    private val _rules = MutableStateFlow(loadOrSeed())
    val rules: StateFlow<List<NotificationRule>> = _rules.asStateFlow()

    private fun loadOrSeed(): List<NotificationRule> {
        synchronized(lock) {
            if (!file.exists()) {
                val seeded = defaultSeedRules()
                saveLocked(seeded)
                return seeded
            }
            return try {
                val raw = file.readText()
                val arr = JSONArray(raw)
                val out = mutableListOf<NotificationRule>()
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    out.add(
                        NotificationRule(
                            id = obj.optString("id", UUID.randomUUID().toString()),
                            enabled = obj.optBoolean("enabled", true),
                            label = obj.optString("label", "Regla"),
                            packageName = obj.optString("packageName", ""),
                            contactFilter = obj.optString("contactFilter", ""),
                            keywordFilter = obj.optString("keywordFilter", ""),
                            iconId = PixelIconId.fromId(obj.optString("iconId")),
                            scrollSender = obj.optBoolean("scrollSender", true),
                            persistentIndicator = obj.optBoolean("persistentIndicator", false)
                        )
                    )
                }
                out
            } catch (e: Throwable) {
                Log.w(TAG, "Failed loading notification rules, resetting to defaults", e)
                val seeded = defaultSeedRules()
                saveLocked(seeded)
                seeded
            }
        }
    }

    private fun defaultSeedRules(): List<NotificationRule> = listOf(
        NotificationRule(
            id = "seed_whatsapp",
            enabled = false,
            label = "Mensajes WhatsApp (Ejemplo)",
            packageName = "com.whatsapp",
            contactFilter = "",
            keywordFilter = "",
            iconId = PixelIconId.CHAT,
            scrollSender = true,
            persistentIndicator = true
        ),
        NotificationRule(
            id = "seed_bank_otp",
            enabled = false,
            label = "Banco / Códigos OTP (Ejemplo)",
            packageName = "",
            contactFilter = "",
            keywordFilter = "código,pago,transferencia,otp",
            iconId = PixelIconId.BANK_KEY,
            scrollSender = true,
            persistentIndicator = false
        )
    )

    private fun saveLocked(list: List<NotificationRule>) {
        try {
            val arr = JSONArray()
            list.forEach { r ->
                arr.put(
                    JSONObject().apply {
                        put("id", r.id)
                        put("enabled", r.enabled)
                        put("label", r.label)
                        put("packageName", r.packageName)
                        put("contactFilter", r.contactFilter)
                        put("keywordFilter", r.keywordFilter)
                        put("iconId", r.iconId.id)
                        put("scrollSender", r.scrollSender)
                        put("persistentIndicator", r.persistentIndicator)
                    }
                )
            }
            file.writeText(arr.toString(2))
        } catch (e: Throwable) {
            Log.w(TAG, "Failed saving notification rules", e)
        }
    }

    fun upsertRule(rule: NotificationRule) {
        synchronized(lock) {
            val current = _rules.value.toMutableList()
            val idx = current.indexOfFirst { it.id == rule.id }
            if (idx >= 0) {
                current[idx] = rule
            } else {
                current.add(0, rule)
            }
            saveLocked(current)
            _rules.value = current
        }
    }

    fun toggleRule(id: String, enabled: Boolean) {
        synchronized(lock) {
            val next = _rules.value.map { if (it.id == id) it.copy(enabled = enabled) else it }
            saveLocked(next)
            _rules.value = next
        }
    }

    fun deleteRule(id: String) {
        synchronized(lock) {
            val next = _rules.value.filterNot { it.id == id }
            saveLocked(next)
            _rules.value = next
        }
    }

    fun findMatchingRule(packageName: String, title: String, body: String): NotificationRule? {
        val combinedBody = "$title $body"
        return _rules.value.firstOrNull { rule ->
            if (!rule.enabled) return@firstOrNull false
            if (rule.packageName.isNotBlank() && !rule.packageName.equals(packageName, ignoreCase = true)) {
                return@firstOrNull false
            }
            if (rule.contactFilter.isNotBlank() && !matchesAnyToken(title, rule.contactFilter)) {
                return@firstOrNull false
            }
            if (rule.keywordFilter.isNotBlank() && !matchesAnyToken(combinedBody, rule.keywordFilter)) {
                return@firstOrNull false
            }
            true
        }
    }

    private fun matchesAnyToken(haystack: String, filter: String): Boolean {
        val tokens = filter.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return true
        return tokens.any { haystack.contains(it, ignoreCase = true) }
    }
}
