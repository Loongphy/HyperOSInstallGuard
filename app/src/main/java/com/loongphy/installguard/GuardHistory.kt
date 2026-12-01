package com.loongphy.installguard

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

enum class GuardHistoryAction(val code: String, val label: String) {
    AUTO_FIX("auto_fix", "自动修复"),
    MANUAL_FIX("manual_fix", "一键修复"),
    MANUAL_CHANGE("manual_change", "手动调整");

    companion object {
        fun fromCode(code: String): GuardHistoryAction =
            entries.firstOrNull { it.code == code } ?: AUTO_FIX
    }
}

data class GuardHistoryEntry(
    val timestamp: Long,
    val action: GuardHistoryAction,
    val source: String,
    val itemKey: String,
    val itemTitle: String,
    val oldSummary: String,
    val newSummary: String,
)

/**
 * 守护操作历史记录存储：记录每次自动修复与手动调整的时间、来源和变更摘要，
 * 并在读写时自动清理超期（30 天）或超量（200 条）记录，严格控制本地体积。
 */
object GuardHistory {
    private const val TAG = "GuardHistory"
    private const val FILE_NAME = "guard_history.json"
    private const val TMP_FILE_NAME = "guard_history.json.tmp"
    const val MAX_AGE_DAYS = 30
    const val MAX_ENTRIES = 200
    private const val MAX_AGE_MS = MAX_AGE_DAYS * 24L * 60L * 60L * 1000L
    private const val MAX_VALUE_LEN = 64

    private val lock = Any()
    private val _revision = MutableStateFlow(0)
    val revision: StateFlow<Int> = _revision.asStateFlow()

    fun record(
        context: Context,
        action: GuardHistoryAction,
        source: String,
        item: WatchItem,
        oldValue: String?,
        newValue: String,
        timestamp: Long = System.currentTimeMillis(),
    ) {
        val entry = GuardHistoryEntry(
            timestamp = timestamp,
            action = action,
            source = source,
            itemKey = item.key,
            itemTitle = item.title,
            oldSummary = summarizeValue(item, oldValue),
            newSummary = summarizeValue(item, newValue),
        )
        synchronized(lock) {
            val current = readUnlocked(context)
            val updated = prune(listOf(entry) + current, timestamp)
            writeUnlocked(context, updated)
        }
        _revision.value += 1
    }

    fun load(context: Context): List<GuardHistoryEntry> {
        synchronized(lock) {
            val raw = readUnlocked(context)
            val pruned = prune(raw, System.currentTimeMillis())
            if (pruned.size != raw.size) {
                writeUnlocked(context, pruned)
            }
            return pruned
        }
    }

    fun clear(context: Context) {
        synchronized(lock) {
            runCatching {
                File(context.filesDir, TMP_FILE_NAME).delete()
                File(context.filesDir, FILE_NAME).delete()
            }.onFailure {
                Log.w(TAG, "clear history failed", it)
            }
        }
        _revision.value += 1
    }

    fun formatTimestamp(timestamp: Long): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date(timestamp))

    private fun summarizeValue(item: WatchItem, raw: String?): String {
        if (item.key == SecureSettings.forbiddenKey.key ||
            item.key == SecureSettings.forbiddenOfflineKey.key
        ) {
            val count = SecureSettings.parseForbidden(raw).size
            return if (count == 0) "已清空" else "$count 条记录"
        }
        return when {
            item.isOk(raw) -> item.onText.ifEmpty { "已防护(${item.expected})" }
            raw?.trim() == item.restore -> "默认(${item.restore})"
            raw.isNullOrBlank() -> "未设置"
            else -> raw.trim().let {
                if (it.length > MAX_VALUE_LEN) it.take(MAX_VALUE_LEN) + "…" else it
            }
        }
    }

    private fun prune(entries: List<GuardHistoryEntry>, now: Long): List<GuardHistoryEntry> {
        val cutoff = now - MAX_AGE_MS
        return entries
            .asSequence()
            .filter { it.timestamp >= cutoff }
            .sortedByDescending { it.timestamp }
            .take(MAX_ENTRIES)
            .toList()
    }

    private fun readUnlocked(context: Context): List<GuardHistoryEntry> {
        val file = File(context.filesDir, FILE_NAME)
        if (!file.exists()) return emptyList()
        return runCatching {
            val arr = JSONArray(file.readText())
            buildList(arr.length()) {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    add(
                        GuardHistoryEntry(
                            timestamp = obj.optLong("ts", 0L),
                            action = GuardHistoryAction.fromCode(obj.optString("act")),
                            source = obj.optString("src", "后台守护"),
                            itemKey = obj.optString("key"),
                            itemTitle = obj.optString("title"),
                            oldSummary = obj.optString("old"),
                            newSummary = obj.optString("new"),
                        ),
                    )
                }
            }
        }.getOrElse {
            Log.w(TAG, "read history failed", it)
            emptyList()
        }
    }

    private fun writeUnlocked(context: Context, entries: List<GuardHistoryEntry>) {
        val arr = JSONArray()
        entries.forEach { entry ->
            arr.put(
                JSONObject().apply {
                    put("ts", entry.timestamp)
                    put("act", entry.action.code)
                    put("src", entry.source)
                    put("key", entry.itemKey)
                    put("title", entry.itemTitle)
                    put("old", entry.oldSummary)
                    put("new", entry.newSummary)
                },
            )
        }
        runCatching {
            val tmp = File(context.filesDir, TMP_FILE_NAME)
            val target = File(context.filesDir, FILE_NAME)
            tmp.writeText(arr.toString())
            if (!tmp.renameTo(target)) {
                target.writeText(arr.toString())
                tmp.delete()
            }
        }.onFailure {
            Log.w(TAG, "write history failed", it)
        }
    }
}
