package com.xiaozhi.ai.audio

import android.content.Context
import android.util.Log
import com.xiaozhi.ai.data.AudioSettings
import com.xiaozhi.ai.data.DisplaySettings
import com.xiaozhi.ai.data.MicMode

/**
 * 本地语音指令：在 STT 文本里识别「关掉屏幕」「叫醒我/设闹钟」「别叫了」「切换麦克风」等，
 * 不依赖服务端 MCP，断网也可用。闹钟动作统一走 AlarmService（与 MCP 工具同一套逻辑）。
 */
class VoiceCommandHandler(
    context: Context,
    private val onMicModeChanged: (MicMode) -> Unit = {}
) {
    private val audioSettings = AudioSettings(context)
    private val display = DisplaySettings(context)
    private val alarmService = AlarmService(context)

    /** 返回 true 表示该指令已被本地处理。 */
    fun handle(text: String): Boolean {
        val t = text.trim()
        return when {
            t.contains("关掉屏幕") || t.contains("关闭屏幕") || t.contains("熄屏") -> {
                display.screenOff = true
                Log.d(TAG, "语音指令：关屏")
                true
            }
            t.contains("点亮屏幕") || t.contains("打开屏幕") || t.contains("唤醒屏幕") -> {
                display.wakeUp()
                Log.d(TAG, "语音指令：亮屏")
                true
            }
            t.contains("别叫了") || t.contains("停止闹钟") || t.contains("关闭闹钟") ||
                t.contains("停铃") || t.contains("关掉闹钟声音") || t.contains("安静") -> {
                Log.d(TAG, "语音指令：停铃 -> ${alarmService.stop()}")
                true
            }
            // 麦克风模式切换：自动 / 双麦阵列 / 单麦克风
            t.contains("双麦克风") || t.contains("双麦") || t.contains("阵列麦克风") -> {
                switchMic(MicMode.ARRAY)
            }
            t.contains("单麦克风") || t.contains("单麦") -> {
                switchMic(MicMode.MONO)
            }
            t.contains("自动切换") && t.contains("麦克风") ||
                    t.contains("麦克风自动") || t.contains("自动拾音") -> {
                switchMic(MicMode.AUTO)
            }
            t.contains("切换麦克风") || t.contains("换麦克风") -> {
                switchMic(audioSettings.micMode.next())
            }
            t.contains("闹钟") && (parseAlarm(t) != null || parseRelativeMinutes(t) != null) -> {
                val minutes = parseRelativeMinutes(t)
                val parsed: Pair<Int, Int>? = if (minutes != null) null else parseAlarm(t)
                val timeText = parsed?.let { "%02d:%02d".format(it.first, it.second) } ?: ""
                val result = alarmService.add(
                    timeText = timeText,
                    label = "语音闹钟",
                    repeatText = parseRepeatHint(t),
                    minutes = minutes ?: 0
                )
                Log.d(TAG, "语音指令：设置闹钟 -> $result")
                true
            }
            else -> false
        }
    }

    private fun switchMic(mode: MicMode): Boolean {
        audioSettings.micMode = mode
        onMicModeChanged(mode)
        Log.d(TAG, "语音指令：麦克风模式 -> ${mode.label}")
        return true
    }

    /** 只把明确的重复关键词交给 AlarmService，避免整句里的「七点半」被当成星期。 */
    private fun parseRepeatHint(text: String): String = when {
        text.contains("每天") || text.contains("每日") -> "daily"
        text.contains("工作日") -> "weekdays"
        text.contains("周末") -> "weekends"
        else -> "once"
    }

    private fun parseAlarm(text: String): Pair<Int, Int>? {
        COMMAND_TIME.find(text)?.let { m ->
            val h = m.groupValues[1].toIntOrNull() ?: return@let
            val min = m.groupValues[2].toIntOrNull() ?: return@let
            if (h in 0..23 && min in 0..59) return h to min
        }
        // 中文数字：如「早上七点半」
        val cn = mapOf(
            "零" to 0, "一" to 1, "二" to 2, "两" to 2, "三" to 3, "四" to 4,
            "五" to 5, "六" to 6, "七" to 7, "八" to 8, "九" to 9, "十" to 10,
            "十一" to 11, "十二" to 12
        )
        CN_ALARM.find(text)?.let { m ->
            val hh = cn[m.groupValues[1]] ?: return null
            val mm = when {
                m.groupValues[2] == "半" -> 30
                m.groupValues[2].isNotBlank() -> (cn[m.groupValues[2].replace("十", "")] ?: 0) * 10
                else -> 0
            }
            var hour = hh
            if (text.contains("下午") || text.contains("晚上")) {
                if (hour < 12) hour += 12
            }
            return (hour % 24) to mm
        }
        return null
    }

    /** 「十分钟后」「半小时以后」「5 分钟后」-> 分钟数（1~720）。 */
    private fun parseRelativeMinutes(text: String): Int? {
        if (text.contains("半") && (text.contains("小时") || text.contains("钟"))) return 30
        val m = RELATIVE_MIN.find(text) ?: return null
        val raw = m.groupValues[1]
        val arabic = raw.toIntOrNull()
        val value = arabic ?: chineseNumber(raw) ?: return null
        return value.takeIf { it in 1..720 }
    }

    private fun chineseNumber(raw: String): Int? {
        if (raw.isBlank()) return null
        var total = 0
        var current = 0
        for (ch in raw) {
            when (ch) {
                '零' -> {}
                '一' -> current = 1
                '二', '两' -> current = 2
                '三' -> current = 3
                '四' -> current = 4
                '五' -> current = 5
                '六' -> current = 6
                '七' -> current = 7
                '八' -> current = 8
                '九' -> current = 9
                '十' -> {
                    total += if (current == 0) 10 else current * 10
                    current = 0
                }
                '百' -> {
                    total += if (current == 0) 100 else current * 100
                    current = 0
                }
                else -> return null
            }
        }
        return total + current
    }

    companion object {
        private const val TAG = "VoiceCommandHandler"
        private val COMMAND_TIME = Regex("(\\d{1,2})[:：](\\d{2})")
        private val CN_ALARM = Regex("([零一二两三四五六七八九十]+)点(半|[零一二三四五六七八九]十)?")
        private val RELATIVE_MIN = Regex("([零一二两三四五六七八九十百]+|\\d{1,3})\\s*分钟后")
    }
}
