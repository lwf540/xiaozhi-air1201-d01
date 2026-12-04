package com.xiaozhi.ai.data

import android.content.Context
import android.content.SharedPreferences
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken

/**
 * 闹钟数据：语音设置、断电持久化、重复规则。
 */
data class AlarmItem(
    val id: Long,
    val hour: Int,
    val minute: Int,
    val label: String = "闹钟",
    val repeatDays: Set<Int> = emptySet(), // 1=周日 ... 7=周六；空=单次
    val enabled: Boolean = true
) {
    fun repeatDescription(): String = when {
        repeatDays.isEmpty() -> "单次"
        repeatDays.size == 7 -> "每天"
        repeatDays == setOf(2, 3, 4, 5, 6) -> "工作日"
        repeatDays == setOf(1, 7) -> "周末"
        else -> repeatDays.sorted().joinToString(",") { DAY_NAMES[it - 1] }
    }

    companion object {
        val DAY_NAMES = arrayOf("日", "一", "二", "三", "四", "五", "六")
    }
}

class AlarmRepository(context: Context) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences("xiaozhi_alarms", Context.MODE_PRIVATE)
    private val gson = Gson()

    fun all(): List<AlarmItem> {
        val json = prefs.getString(KEY_ALARMS, null) ?: return emptyList()
        return try {
            val type = object : TypeToken<List<AlarmItem>>() {}.type
            gson.fromJson<List<AlarmItem>>(json, type) ?: emptyList()
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun save(alarms: List<AlarmItem>) {
        prefs.edit().putString(KEY_ALARMS, gson.toJson(alarms)).apply()
    }

    fun add(alarm: AlarmItem): List<AlarmItem> {
        val list = all().toMutableList()
        list.removeAll { it.id == alarm.id }
        list.add(alarm)
        save(list)
        return list
    }

    fun remove(id: Long) {
        save(all().filter { it.id != id })
    }

    companion object {
        private const val KEY_ALARMS = "alarms"
    }
}
