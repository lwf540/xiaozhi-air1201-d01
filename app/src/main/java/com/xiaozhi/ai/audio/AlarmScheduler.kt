package com.xiaozhi.ai.audio

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaPlayer
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import com.xiaozhi.ai.data.AlarmItem
import com.xiaozhi.ai.data.AlarmRepository
import java.util.Calendar

/**
 * 闹钟调度与响铃：
 * - AlarmManager 精确唤醒（RTC_WAKEUP），断电持久化由系统保证
 * - WakeLock 保证响铃期间 CPU 不休眠
 * - MediaPlayer 播放系统默认闹钟音（不引入额外资源）
 * - 开播 1.5 秒内忽略停铃操作，防误停
 */
class AlarmScheduler(private val context: Context) {
    private val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
    private val repository = AlarmRepository(context)

    fun schedule(alarm: AlarmItem) {
        val intent = Intent(context, AlarmReceiver::class.java).apply {
            action = ACTION_FIRE
            putExtra(EXTRA_ID, alarm.id)
        }
        val pi = PendingIntent.getBroadcast(
            context, alarm.id.toInt(), intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val cal = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, alarm.hour)
            set(Calendar.MINUTE, alarm.minute)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
            if (timeInMillis <= System.currentTimeMillis()) add(Calendar.DAY_OF_YEAR, 1)
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, cal.timeInMillis, pi)
            } else {
                alarmManager.setExact(AlarmManager.RTC_WAKEUP, cal.timeInMillis, pi)
            }
            Log.d(TAG, "闹钟已设置 id=${alarm.id} ${alarm.hour}:${alarm.minute} 重复=${alarm.repeatDescription()}")
        } catch (e: Exception) {
            Log.e(TAG, "闹钟设置失败", e)
        }
    }

    fun cancel(alarm: AlarmItem) {
        val intent = Intent(context, AlarmReceiver::class.java).apply { action = ACTION_FIRE }
        val pi = PendingIntent.getBroadcast(
            context, alarm.id.toInt(), intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        alarmManager.cancel(pi)
    }

    fun rescheduleAll() {
        repository.all().filter { it.enabled }.forEach { schedule(it) }
    }

    companion object {
        private const val TAG = "AlarmScheduler"
        const val ACTION_FIRE = "com.xiaozhi.ai.ALARM_FIRE"
        const val ACTION_STOP = "com.xiaozhi.ai.ALARM_STOP"
        const val EXTRA_ID = "alarm_id"
        const val GUARD_MS = 1500L
    }
}

class AlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            AlarmScheduler.ACTION_FIRE -> {
                val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
                val wakeLock = pm.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
                    "xiaozhi:alarm"
                )
                wakeLock.acquire(10 * 60 * 1000L)
                startRingtone(context)
            }
            AlarmScheduler.ACTION_STOP -> stopRingtone()
        }
    }

    companion object {
        private var player: MediaPlayer? = null
        private var pcmTrack: AudioTrack? = null
        private var startedAt = 0L

        fun startRingtone(context: Context) {
            stopRingtone()
            // 优先播放打包进 assets 的 MI.pcm 自定义铃声（ESP32 原固件同款），
            // 16kHz / 16bit / 单声道；加载失败时回退系统默认闹钟音。
            val pcm = try {
                context.assets.open("MI.pcm").use { it.readBytes() }
            } catch (e: Exception) {
                Log.w("AlarmReceiver", "MI.pcm 不存在，回退系统铃声", e)
                null
            }
            val pcmData = pcm
            if (pcmData != null && pcmData.isNotEmpty()) {
                try {
                    val sampleRate = 16000
                    val minBuf = AudioTrack.getMinBufferSize(
                        sampleRate,
                        AudioFormat.CHANNEL_OUT_MONO,
                        AudioFormat.ENCODING_PCM_16BIT
                    )
                    val track = AudioTrack.Builder()
                        .setAudioAttributes(
                            AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_ALARM)
                                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                                .build()
                        )
                        .setAudioFormat(
                            AudioFormat.Builder()
                                .setSampleRate(sampleRate)
                                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                .build()
                        )
                        .setBufferSizeInBytes(maxOf(minBuf, pcmData.size))
                        .setTransferMode(AudioTrack.MODE_STATIC)
                        .build()
                    track.write(pcmData, 0, pcmData.size)
                    track.setLooping(true)
                    track.play()
                    pcmTrack = track
                    startedAt = System.currentTimeMillis()
                    Log.d("AlarmReceiver", "MI.pcm 闹钟响铃开始: ${pcmData.size} 字节")
                    return
                } catch (e: Exception) {
                    Log.e("AlarmReceiver", "MI.pcm 播放失败，回退系统铃声", e)
                }
            }
            try {
                val uri = Settings.System.DEFAULT_ALARM_ALERT_URI
                    ?: Settings.System.DEFAULT_RINGTONE_URI
                player = MediaPlayer().apply {
                    setDataSource(context, uri)
                    isLooping = true
                    prepare()
                    start()
                }
                startedAt = System.currentTimeMillis()
                Log.d("AlarmReceiver", "系统默认闹钟响铃开始")
            } catch (e: Exception) {
                Log.e("AlarmReceiver", "闹钟播放失败", e)
            }
        }

        /** 返回是否真的停止；1.5 秒内调用会被忽略（防误停）。 */
        fun stopRingtone(force: Boolean = true): Boolean {
            if (!force && System.currentTimeMillis() - startedAt < AlarmScheduler.GUARD_MS) {
                return false
            }
            try {
                pcmTrack?.stop()
            } catch (_: Exception) {}
            pcmTrack?.release()
            pcmTrack = null
            try {
                player?.stop()
            } catch (_: Exception) {}
            player?.release()
            player = null
            return true
        }

        fun isRinging(): Boolean =
            pcmTrack?.state == AudioTrack.STATE_INITIALIZED && pcmTrack?.playState == AudioTrack.PLAYSTATE_PLAYING ||
            player?.isPlaying == true
    }
}
