package com.xiaozhi.ai.audio

import android.content.Context
import android.util.Log
import com.xiaozhi.ai.data.AlarmItem
import com.xiaozhi.ai.data.AlarmRepository
import com.xiaozhi.ai.network.SntpClock
import java.util.Calendar
import java.util.Locale

/**
 * 闹钟业务层：完全对齐 ESP32 alarm_service.cc 的 Add / List / Cancel / Stop / NowText。
 * 由 MCP 工具 self.alarm.* 与本地语音指令共同调用，断网也能用（SNTP + 本地调度）。
 */
class AlarmService(private val context: Context) {

    companion object {
        private const val TAG = "AlarmService"
        private val WEEK_NAMES = arrayOf("日", "一", "二", "三", "四", "五", "六")
    }

    private val repository = AlarmRepository(context)
    private val scheduler = AlarmScheduler(context)

    fun add(timeText: String, label: String, repeatText: String, minutes: Int): String {
        // ESP32: SNTP 未完成时拒绝设闹钟，避免按 1970 计算出荒唐的时间
        if (!SntpClock.isSynced()) {
            return "设备还没完成网络校时，暂时无法设闹钟，请等半分钟再试。"
        }

        val now = SntpClock.nowMillis()
        val nowCal = SntpClock.calendar()
        var hour = 0
        var minute = 0
        val relative = minutes > 0

        if (relative) {
            if (minutes > 720) {
                return "最多只能设 12 小时以内的相对提醒，请直接说具体时刻。"
            }
            val target = Calendar.getInstance(nowCal.timeZone).apply {
                timeInMillis = now + minutes * 60 * 1000L
            }
            hour = target.get(Calendar.HOUR_OF_DAY)
            minute = target.get(Calendar.MINUTE)
        } else {
            val parsed = parseTime(timeText)
            if (parsed == null) {
                return "时间格式不对，请用 24 小时制的 HH:MM，例如 07:30。"
            }
            hour = parsed.first
            minute = parsed.second
        }

        var mask = parseRepeat(repeatText)
            ?: return "没听懂重复规则，可以说「每天」「工作日」「周末」，或者「每周一、三、五」。"
        if (relative && mask != 0) mask = 0 // 「十分钟后」没有星期，保持单次并明确告知

        val fireAt: Long
        val today: Boolean
        if (mask == 0) {
            if (relative) {
                fireAt = now + minutes * 60 * 1000L
                today = true
            } else {
                val target = SntpClock.calendar().apply {
                    set(Calendar.HOUR_OF_DAY, hour)
                    set(Calendar.MINUTE, minute)
                    set(Calendar.SECOND, 0)
                    set(Calendar.MILLISECOND, 0)
                    if (timeInMillis <= now) add(Calendar.DAY_OF_YEAR, 1)
                }
                fireAt = target.timeInMillis
                today = target.get(Calendar.DAY_OF_MONTH) == nowCal.get(Calendar.DAY_OF_MONTH)
            }
        } else {
            fireAt = 0L
            today = true
        }

        if (repository.all().count { it.enabled } >= AlarmRepository.MAX_ALARMS) {
            return "闹钟已经满了（最多 8 个），请先取消一个再设。"
        }

        val alarm = AlarmItem(
            id = repository.nextId(),
            hour = hour,
            minute = minute,
            label = label.take(16).ifBlank { "闹钟" },
            weekdayMask = mask,
            fireAt = fireAt
        )
        repository.add(alarm)
        scheduler.schedule(alarm)
        Log.d(TAG, "新增闹钟 #${alarm.id} %02d:%02d mask=0x%02X relative=%d label=%s".format(hour, minute, mask, if (relative) 1 else 0, alarm.label))

        val name = alarm.label
        return when {
            mask != 0 -> "已设好 %02d:%02d（${alarm.repeatDescription()}）的闹钟「$name」。".format(hour, minute)
            relative -> "已设好 $minutes 分钟后的闹钟「$name」（%02d:%02d，只响一次），到点会响铃。".format(hour, minute)
            else -> "已设好${if (today) "今天" else "明天"} %02d:%02d 的闹钟「$name」，到点会响铃。".format(hour, minute)
        }
    }

    fun list(): String {
        val alarms = repository.all()
        if (alarms.isEmpty()) return "现在没有闹钟。"
        val sb = StringBuilder("当前共 ${alarms.size} 个闹钟：\n")
        alarms.forEach { sb.append(it.format()).append("\n") }
        return sb.toString().trimEnd()
    }

    fun cancel(id: Int): String {
        val alarms = repository.all()
        if (id <= 0) {
            if (alarms.isEmpty()) return "现在没有闹钟，不用取消。"
            alarms.forEach { scheduler.cancel(it.id) }
            repository.clear()
            return "已经把 ${alarms.size} 个闹钟全部取消了。"
        }
        val target = alarms.firstOrNull { it.id == id }
            ?: return "没有编号为 $id 的闹钟。"
        scheduler.cancel(id)
        repository.remove(id)
        return "已取消 ${target.label.ifBlank { "闹钟" }}。"
    }

    fun stop(): String {
        if (!AlarmReceiver.isRinging()) {
            return "现在没有在响的闹钟。"
        }
        val stopped = AlarmReceiver.stopRingtone(force = false)
        return if (stopped) {
            AlarmEvents.banner.value = null
            "铃声已停止。闹钟本身还留着，需要的话也可以让我取消它。"
        } else {
            "铃声刚开始响，稍等一下再停。"
        }
    }

    fun now(): String {
        if (!SntpClock.isSynced()) return "设备还没完成网络校时。"
        val cal = SntpClock.calendar()
        var text = "现在是 %02d:%02d，%d月%d日 星期%s。".format(
            cal.get(Calendar.HOUR_OF_DAY),
            cal.get(Calendar.MINUTE),
            cal.get(Calendar.MONTH) + 1,
            cal.get(Calendar.DAY_OF_MONTH),
            WEEK_NAMES[cal.get(Calendar.DAY_OF_WEEK) - 1]
        )
        if (AlarmReceiver.isRinging()) {
            text += "（另外，闹钟正在响，可以说「别叫了」或者点一下屏幕让它停下。）"
        }
        return text
    }

    fun isRinging(): Boolean = AlarmReceiver.isRinging()

    fun stopRingingOnNewTurn(): Boolean {
        // 下一轮真实新对话自动停铃（覆盖「让小智停下来」这类说法）
        return if (AlarmReceiver.isRinging()) AlarmReceiver.stopRingtone(force = false) else false
    }

    fun rescheduleAll() = scheduler.rescheduleAll()

    /** "7:30" / "07:30" / "0730" 都接受。 */
    private fun parseTime(text: String): Pair<Int, Int>? {
        val m = Regex("(\\d{1,2})[:：](\\d{2})").find(text)
        if (m != null) {
            val h = m.groupValues[1].toIntOrNull() ?: return null
            val min = m.groupValues[2].toIntOrNull() ?: return null
            return if (h in 0..23 && min in 0..59) h to min else null
        }
        val compact = Regex("^(\\d{2})(\\d{2})$").find(text.trim())
        if (compact != null) {
            val h = compact.groupValues[1].toInt()
            val min = compact.groupValues[2].toInt()
            return if (h in 0..23 && min in 0..59) h to min else null
        }
        return null
    }

    /**
     * 重复规则："" / once / 一次 / 不重复 -> 0；daily / 每天 -> 全部；
     * weekdays / 工作日 -> 周一至周五；weekends / 周末 -> 周六周日；
     * "1,3,5" / "1-5" / "周一、三、五" / "mon,wed,fri" -> 显式星期。
     * 返回 null 表示无法识别。
     */
    private fun parseRepeat(text: String): Int? {
        var s = text.lowercase(Locale.ROOT).replace(" ", "").replace("\t", "")
        if (s.isEmpty() || s == "0" || s == "none" || s == "no" ||
            s.contains("once") || s.contains("norepeat") ||
            text.contains("一次") || text.contains("单次") || text.contains("不重复")
        ) return 0
        if (s.contains("daily") || s == "all" || text.contains("每天") || text.contains("每日")) {
            return AlarmItem.MASK_ALL
        }
        if (s.contains("weekday") || s.contains("workday") ||
            text.contains("工作日") || text.contains("上班")
        ) return AlarmItem.MASK_WEEKDAYS
        if (s.contains("weekend") || text.contains("周末")) {
            return AlarmItem.MASK_WEEKENDS
        }

        // 最长匹配优先，避免 "mon" 先把 "monday" 变成 "1day"
        val english = listOf(
            "monday" to '1', "tuesday" to '2', "wednesday" to '3', "thursday" to '4',
            "friday" to '5', "saturday" to '6', "sunday" to '7',
            "tues" to '2', "thur" to '4', "thurs" to '4',
            "mon" to '1', "tue" to '2', "wed" to '3', "thu" to '4',
            "fri" to '5', "sat" to '6', "sun" to '7'
        )
        english.forEach { (word, digit) -> s = s.replace(word, digit.toString()) }
        val chinese = listOf(
            "壹" to '1', "贰" to '2', "叁" to '3', "肆" to '4', "伍" to '5', "陆" to '6',
            "一" to '1', "二" to '2', "三" to '3', "四" to '4', "五" to '5', "六" to '6',
            "七" to '7', "日" to '7', "天" to '7'
        )
        chinese.forEach { (word, digit) -> s = s.replace(word, digit.toString()) }
        s = s.replace("到", "-").replace("至", "-").replace("~", "-")
            .replace("星期", "").replace("礼拜", "").replace("周", "").replace("每", "")
            .replace("、", ",").replace("，", ",")

        var mask = 0
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c !in '1'..'7') {
                i++
                continue
            }
            val first = c - '0'
            var last = first
            if (i + 2 < s.length && s[i + 1] == '-' && s[i + 2] in '1'..'7') {
                last = s[i + 2] - '0'
                i += 2
            }
            val lo = minOf(first, last)
            val hi = maxOf(first, last)
            for (day in lo..hi) mask = mask or (1 shl day)
            i++
        }
        return if (mask != 0) mask else null
    }
}
