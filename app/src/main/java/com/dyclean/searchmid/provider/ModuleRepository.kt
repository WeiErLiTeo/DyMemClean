package com.dyclean.searchmid.provider

import android.content.Context
import com.dyclean.searchmid.model.LogEntry
import com.dyclean.searchmid.model.ModuleConfig
import com.dyclean.searchmid.model.RuntimeSnapshot
import org.json.JSONArray
import java.io.File

object ModuleRepository {
    private const val PREFS_NAME = "dyclean_module_prefs"
    private const val KEY_CONFIG = "config_json"
    private const val KEY_STATUS = "status_json"
    private const val LOG_FILE_NAME = "bridge_logs.jsonl"
    private const val MAX_LOG_LINES = 250

    private val configLock = Any()
    private val statusLock = Any()
    private val logLock = Any()

    private fun safeAppContext(context: Context): Context =
        context.applicationContext ?: context

    fun loadConfig(context: Context): ModuleConfig {
        synchronized(configLock) {
            val prefs = safeAppContext(context).getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            return ModuleConfig.fromJson(prefs.getString(KEY_CONFIG, null))
        }
    }

    fun saveConfig(context: Context, config: ModuleConfig) {
        synchronized(configLock) {
            val prefs = safeAppContext(context).getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val existing = ModuleConfig.fromJson(prefs.getString(KEY_CONFIG, null))
            val stamped = config.normalized().let { normalized ->
                // 本体 App 直接保存时确保时间戳单调递增，避免被宿主旧本地缓存反向覆盖
                val ts = maxOf(System.currentTimeMillis(), existing.updatedAt + 1L, normalized.updatedAt + 1L)
                normalized.copy(updatedAt = ts)
            }
            prefs.edit().putString(KEY_CONFIG, stamped.toJson()).apply()
        }
    }

    fun saveConfigJson(context: Context, rawJson: String) {
        val incoming = ModuleConfig.fromJson(rawJson)
        synchronized(configLock) {
            val prefs = safeAppContext(context).getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val existing = ModuleConfig.fromJson(prefs.getString(KEY_CONFIG, null))
            val shouldOverwrite = when {
                existing.updatedAt <= 0L -> true
                incoming.updatedAt <= 0L -> false
                else -> incoming.updatedAt >= existing.updatedAt
            }
            if (shouldOverwrite) {
                prefs.edit().putString(KEY_CONFIG, incoming.toJson()).apply()
            }
        }
    }

    fun loadStatus(context: Context): RuntimeSnapshot {
        synchronized(statusLock) {
            val prefs = safeAppContext(context).getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            return RuntimeSnapshot.fromJson(prefs.getString(KEY_STATUS, null))
        }
    }

    fun saveStatusJson(context: Context, rawJson: String) {
        val trimmed = rawJson.trim()
        if (trimmed.length < 2 || trimmed.first() != '{' || trimmed.last() != '}') return
        // 仅做轻量 JSON 对象合法性校验，避免冗余的 RuntimeSnapshot 反序列化/重序列化往返
        val valid = runCatching { org.json.JSONObject(trimmed) }.isSuccess
        if (!valid) return
        synchronized(statusLock) {
            val prefs = safeAppContext(context).getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs.edit().putString(KEY_STATUS, trimmed).apply()
        }
    }

    fun appendLogJson(context: Context, rawJson: String) {
        val entry = LogEntry.fromJsonLine(rawJson) ?: return
        appendNormalizedLogLines(context, listOf(entry.toJsonObject().toString()))
    }

    fun appendLogsBatch(context: Context, jsonArrayString: String) {
        val newLines = runCatching {
            val arr = JSONArray(jsonArrayString)
            val out = ArrayList<String>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                out.add(LogEntry.fromJsonObject(obj).toJsonObject().toString())
            }
            out
        }.getOrNull() ?: return
        if (newLines.isEmpty()) return
        appendNormalizedLogLines(context, newLines)
    }

    private fun appendNormalizedLogLines(context: Context, newLines: List<String>) {
        val file = File(safeAppContext(context).filesDir, LOG_FILE_NAME)
        synchronized(logLock) {
            runCatching {
                val lines = if (file.exists()) {
                    file.readLines().filterTo(ArrayList(MAX_LOG_LINES + newLines.size)) { it.isNotBlank() }
                } else {
                    ArrayList(newLines.size)
                }
                lines.addAll(newLines)
                val trimmed = if (lines.size > MAX_LOG_LINES) {
                    lines.subList(lines.size - MAX_LOG_LINES, lines.size)
                } else {
                    lines
                }
                file.writeText(trimmed.joinToString("\n"))
            }
        }
    }

    fun readLogs(context: Context): List<LogEntry> {
        val file = File(safeAppContext(context).filesDir, LOG_FILE_NAME)
        synchronized(logLock) {
            if (!file.exists()) return emptyList()
            return runCatching {
                file.readLines()
                    .asReversed()
                    .mapNotNull { LogEntry.fromJsonLine(it) }
            }.getOrDefault(emptyList())
        }
    }

    fun readLogsAsJsonArrayString(context: Context): String {
        val arr = JSONArray()
        readLogs(context).forEach { arr.put(it.toJsonObject()) }
        return arr.toString()
    }

    fun clearLogs(context: Context) {
        val file = File(safeAppContext(context).filesDir, LOG_FILE_NAME)
        synchronized(logLock) {
            runCatching { if (file.exists()) file.delete() }
        }
    }
}
