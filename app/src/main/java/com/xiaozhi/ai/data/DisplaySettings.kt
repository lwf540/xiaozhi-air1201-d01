package com.xiaozhi.ai.data

import android.content.Context
import android.content.SharedPreferences
import com.xiaozhi.ai.network.SntpClock
import java.util.Calendar

/**
 * 显示与屏幕电源设置：亮度持久化、昼夜主题、息屏时长。
 * 全部落 SharedPreferences，断电持久化。
 */
class DisplaySettings(context: Context) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences("xiaozhi_display", Context.MODE_PRIVATE)

    var brightness: Int
        get() = prefs.getInt(KEY_BRIGHTNESS, 70).coerceIn(0, 100)
        set(value) = prefs.edit().putInt(KEY_BRIGHTNESS, value.coerceIn(0, 100)).apply()

    var screenTimeoutMinutes: Int
        get() = prefs.getInt(KEY_SCREEN_TIMEOUT, 10).coerceIn(1, 60)
        set(value) = prefs.edit().putInt(KEY_SCREEN_TIMEOUT, value.coerceIn(1, 60)).apply()

    var lastInteractionTime: Long
        get() = prefs.getLong(KEY_LAST_INTERACTION, System.currentTimeMillis())
        set(value) = prefs.edit().putLong(KEY_LAST_INTERACTION, value).apply()

    var screenOff: Boolean
        get() = prefs.getBoolean(KEY_SCREEN_OFF, false)
        set(value) = prefs.edit().putBoolean(KEY_SCREEN_OFF, value).apply()

    /**
     * 自动昼夜主题：7:00~17:30 浅色，其余深色。
     */
    fun isDaytimeNow(): Boolean {
        // 统一走 SNTP（全机唯一对时来源，固定 Asia/Shanghai），避免系统时区/本地时钟不一致
        val cal: Calendar = SntpClock.calendar()
        val minutes = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
        return minutes in (7 * 60)..(17 * 60 + 30)
    }

    /**
     * 是否该息屏：距上次交互超时，或被语音/闹钟指令关屏。
     */
    fun shouldSleep(): Boolean {
        if (screenOff) return true
        val idleMs = System.currentTimeMillis() - lastInteractionTime
        return idleMs >= screenTimeoutMinutes * 60 * 1000L
    }

    fun markInteraction() {
        lastInteractionTime = System.currentTimeMillis()
    }

    fun wakeUp() {
        screenOff = false
        markInteraction()
    }

    companion object {
        private const val KEY_BRIGHTNESS = "brightness"
        private const val KEY_SCREEN_TIMEOUT = "screen_timeout_min"
        private const val KEY_LAST_INTERACTION = "last_interaction"
        private const val KEY_SCREEN_OFF = "screen_off"
    }
}
