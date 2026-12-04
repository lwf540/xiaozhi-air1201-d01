package com.xiaozhi.ai.data

import android.content.Context
import android.content.SharedPreferences

/** 麦克风工作模式。 */
enum class MicMode(val label: String) {
    AUTO("自动切换"),
    ARRAY("双麦阵列"),
    MONO("单麦克风");

    fun next(): MicMode = when (this) {
        AUTO -> ARRAY
        ARRAY -> MONO
        MONO -> AUTO
    }

    companion object {
        fun from(name: String?): MicMode = values().firstOrNull { it.name == name } ?: AUTO
    }
}

/**
 * 麦克风模式设置：断电持久化。
 * 自动模式下由 EnhancedAudioManager 每帧评估两路信号质量，动态选择阵列合并或单路拾音。
 */
class AudioSettings(context: Context) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences("xiaozhi_audio", Context.MODE_PRIVATE)

    var micMode: MicMode
        get() = MicMode.from(prefs.getString(KEY_MIC_MODE, MicMode.AUTO.name))
        set(value) = prefs.edit().putString(KEY_MIC_MODE, value.name).apply()

    companion object {
        private const val KEY_MIC_MODE = "mic_mode"
    }
}
