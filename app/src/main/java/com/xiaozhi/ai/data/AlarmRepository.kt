package com.xiaozhi.ai.data

import android.content.Context
import android.content.SharedPreferences
import com.google.gson.Gson
import com.google.gson.JsonParser

/**
 * 闹钟数据：对齐 ESP32 alarm_service.cc 的 NVS 结构。
 *
 * weekdayMask 位定义与 Calendar.DAY_OF_WEEK 完全一致：
 *   bit1=周日、bit2=周一 ... bit7=周六
 * 因此 0xFE=每天、0x7C=工作日、0x82=周末。
 * fireAt 是单次闹钟的精确 epoch ms（支持「十分钟后」这种非整分时刻）。
 * 兼容旧版 repeatDays 字段（1=周日..7=周六）的持久化数据。
 */
data class AlarmItem(
    val id: Int,
    val hour: Int,
    val minute: Int,
    val label: String = "闹钟",
    val weekdayMask: Int = 0,
    val fireAt: Long = 0L,
    val enabled: Boolean = true,
    val fired: Boolean = false,
    val lastFiredMin: Long = -1L
) {
    fun repeatDescription(): String = when (weekdayMask) {
        0 -> "只响一次"
        MASK_ALL -> "每天"
        MASK_WEEKDAYS -> "周一至周五"
        MASK_WEEKENDS -> "周六、周日"
        else -> {
            val names = arrayOf("", "周日", "周一", "周二", "周三", "周四", "周五", "周六")
            val parts = (1..7).filter { (weekdayMask and (1 shl it)) != 0 }.map { names[it] }
            if (parts.isEmpty()) "只响一次" else parts.joinToString("、")
        }
    }

    fun format(): String {
        val state = when {
            weekdayMask == 0 && fired -> "已响过"
            !enabled -> "已停用"
            else -> "已启用"
        }
        return "#$id  %02d:%02d  %s（%s%s）".format(hour, minute, label, repeatDescription(), state)
    }

    companion object {
        const val MASK_ALL = 0xFE        // bit1..bit7 = 周日..周六
        const val MASK_WEEKDAYS = 0x7C   // bit2..bit6 = 周一..周五
        const val MASK_WEEKENDS = 0x82   // bit1 + bit7 = 周日 + 周六
    }
}

class AlarmRepository(context: Context) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences("xiaozhi_alarms", Context.MODE_PRIVATE)
    private val gson = Gson()

    companion object {
        private const val KEY_ALARMS = "alarms"
        private const val KEY_NEXT_ID = "next_id"
        const val MAX_ALARMS = 8
        val DAY_NAMES = arrayOf("日", "一", "二", "三", "四", "五", "六")
    }

    fun all(): List<AlarmItem> {
        val json = prefs.getString(KEY_ALARMS, null) ?: return emptyList()
        return try {
            val arr = JsonParser.parseString(json).asJsonArray
            arr.mapNotNull { el ->
                try {
                    val o = el.asJsonObject
                    if (o.has("weekdayMask")) {
                        gson.fromJson(o, AlarmItem::class.java)
                    } else {
                        // 旧格式：id 为 Long、repeatDays 的 1=周日..7=周六
                        val days = o.getAsJsonArray("repeatDays")
                        var mask = 0
                        days?.forEach { d -> mask = mask or (1 shl d.asInt) }
                        AlarmItem(
                            id = (o.get("id")?.asLong ?: 1L).toInt(),
                            hour = o.get("hour")?.asInt ?: 0,
                            minute = o.get("minute")?.asInt ?: 0,
                            label = o.get("label")?.asString ?: "闹钟",
                            weekdayMask = mask,
                            fireAt = o.get("fireAt")?.asLong ?: 0L,
                            enabled = o.get("enabled")?.asBoolean ?: true
                        )
                    }
                } catch (_: Exception) {
                    null
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun save(alarms: List<AlarmItem>) {
        prefs.edit().putString(KEY_ALARMS, gson.toJson(alarms)).apply()
    }

    fun add(alarm: AlarmItem): List<AlarmItem> {
        val list = all().filter { it.id != alarm.id }.toMutableList()
        list.add(alarm)
        save(list)
        return list
    }

    fun remove(id: Int) {
        save(all().filter { it.id != id })
    }

    fun clear() {
        save(emptyList())
    }

    fun update(alarm: AlarmItem) {
        save(all().map { if (it.id == alarm.id) alarm else it })
    }

    fun nextId(): Int {
        val id = (prefs.getInt(KEY_NEXT_ID, 0) + 1).coerceAtLeast(1)
        prefs.edit().putInt(KEY_NEXT_ID, id).apply()
        return id
    }
}
