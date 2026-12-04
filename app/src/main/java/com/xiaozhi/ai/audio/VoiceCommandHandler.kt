package com.xiaozhi.ai.audio

import android.content.Context
import android.util.Log
import com.xiaozhi.ai.data.AlarmItem
import com.xiaozhi.ai.data.AlarmRepository
import com.xiaozhi.ai.data.AudioSettings
import com.xiaozhi.ai.data.DisplaySettings
import com.xiaozhi.ai.data.MicMode
import java.util.Calendar

/**
 * 本地语音指令：在 STT 文本里识别「关掉屏幕」「叫醒我/设闹钟」「停止闹钟」「切换麦克风」等，
 * 不依赖服务端 MCP，断网也可用。
 */
class VoiceCommandHandler(
    context: Context,
    private val onMicModeChanged: (MicMode) -> Unit = {}
) {
    private val audioSettings = AudioSettings(context)
    private val display = DisplaySettings(context)
    private val alarmRepo = AlarmRepository(context)
    private val scheduler = AlarmScheduler(context)

    /** 返回 true 表示该指令已被本地处理，不应再交给大模型。 */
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
            t.contains("停止闹钟") || t.contains("关闭闹钟") || t.contains("停铃") -> {
                AlarmReceiver.stopRingtone(force = false)
                Log.d(TAG, "语音指令：停铃")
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
            t.contains("闹钟") && (t.contains("点") || t.contains("分") || COMMAND_TIME.matches(t)) -> {
                parseAlarm(t)?.let { (h, m) ->
                    val alarm = AlarmItem(
                        id = System.currentTimeMillis(),
                        hour = h,
                        minute = m,
                        label = "语音闹钟",
                        repeatDays = parseRepeat(t)
                    )
                    alarmRepo.add(alarm)
                    scheduler.schedule(alarm)
                    Log.d(TAG, "语音指令：设置闹钟 ${h}:${m} 重复=${alarm.repeatDescription()}")
                }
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

    private fun parseAlarm(text: String): Pair<Int, Int>? {
        COMMAND_TIME.find(text)?.let { m ->
            val h = m.groupValues[1].toInt()
            val min = m.groupValues[2].toInt()
            if (h in 0..23 && min in 0..59) return h to min
        }
        // 中文数字：如「早上七点半」
        val cn = mapOf("零" to 0, "一" to 1, "二" to 2, "两" to 2, "三" to 3, "四" to 4,
            "五" to 5, "六" to 6, "七" to 7, "八" to 8, "九" to 9, "十" to 10, "十一" to 11, "十二" to 12)
        CN_ALARM.find(text)?.let { m ->
            val hh = cn[m.groupValues[1]] ?: return null
            val mm = when {
                m.groupValues[2] == "半" -> 30
                m.groupValues[2].isNotBlank() -> (cn[m.groupValues[2]] ?: 0) * 10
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

    private fun parseRepeat(text: String): Set<Int> = when {
        text.contains("每天") -> (1..7).toSet()
        text.contains("工作日") -> setOf(2, 3, 4, 5, 6)
        text.contains("周末") -> setOf(1, 7)
        else -> emptySet()
    }

    companion object {
        private const val TAG = "VoiceCommandHandler"
        private val COMMAND_TIME = Regex("(\\d{1,2})[:：](\\d{2})")
        private val CN_ALARM = Regex("([零一二两三四五六七八九十]+)点(半|[零一二三四五六七八九]十)?")
    }
}
