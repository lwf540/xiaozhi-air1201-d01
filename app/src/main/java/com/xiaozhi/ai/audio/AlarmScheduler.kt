package com.xiaozhi.ai.audio

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import com.xiaozhi.ai.data.AlarmItem
import com.xiaozhi.ai.data.AlarmRepository
import com.xiaozhi.ai.network.SntpClock
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.Calendar
import java.util.TimeZone

/**
 * 进程内闹钟事件总线：BroadcastReceiver 与 UI 之间传递「到点提示」和对话忙状态。
 */
object AlarmEvents {
    val banner = MutableStateFlow<String?>(null)

    @Volatile var conversationBusy = false

    fun postBanner(text: String) {
        banner.value = text
    }
}

/**
 * 闹钟调度与响铃（对齐 ESP32 alarm_service.cc）：
 * - AlarmManager 精确唤醒；断电重启由 AlarmBootReceiver 恢复
 * - 一次性闹钟断电 10 分钟内补响，超过 10 分钟只标记失效，不会几小时后补响
 * - 对话中最多延后 30 秒（每秒检查一次），到点强制响
 * - MI.pcm 按 960 样本 / 60ms 分块循环直写 AudioTrack，可随时停止
 * - 开播 1.5 秒内禁止停铃（防幻触误停）
 */
class AlarmScheduler(private val context: Context) {
    private val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
    private val repository = AlarmRepository(context)

    companion object {
        private const val TAG = "AlarmScheduler"
        const val ACTION_FIRE = "com.xiaozhi.ai.ALARM_FIRE"
        const val ACTION_STOP = "com.xiaozhi.ai.ALARM_STOP"
        const val EXTRA_ID = "alarm_id"
        const val GUARD_MS = 1500L
        const val MISSED_GRACE_MS = 10 * 60 * 1000L
        const val MAX_DEFER_SECONDS = 30
    }

    private fun pendingIntent(alarm: AlarmItem): PendingIntent {
        val intent = Intent(context, AlarmReceiver::class.java).apply {
            action = ACTION_FIRE
            putExtra(EXTRA_ID, alarm.id)
        }
        return PendingIntent.getBroadcast(
            context, alarm.id, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    fun schedule(alarm: AlarmItem) {
        val triggerAt = nextTrigger(alarm, SntpClock.nowMillis())
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pendingIntent(alarm))
            } else {
                alarmManager.setExact(AlarmManager.RTC_WAKEUP, triggerAt, pendingIntent(alarm))
            }
            Log.d(TAG, "闹钟已排程 #${alarm.id} ${alarm.hour}:${alarm.minute} ${alarm.repeatDescription()}")
        } catch (e: Exception) {
            Log.e(TAG, "闹钟设置失败", e)
        }
    }

    fun cancel(alarm: AlarmItem) {
        alarmManager.cancel(pendingIntent(alarm))
    }

    fun cancel(id: Int) {
        val intent = Intent(context, AlarmReceiver::class.java).apply { action = ACTION_FIRE }
        val pi = PendingIntent.getBroadcast(
            context, id, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        alarmManager.cancel(pi)
    }

    /** 每个重复闹钟只排最近一次；到点后再由 AlarmReceiver 续排下一次。 */
    private fun nextTrigger(alarm: AlarmItem, now: Long): Long {
        if (alarm.weekdayMask != 0) {
            for (day in 0..7) {
                val cal = Calendar.getInstance(TimeZone.getTimeZone("Asia/Shanghai")).apply {
                    timeInMillis = now
                    add(Calendar.DAY_OF_YEAR, day)
                    set(Calendar.HOUR_OF_DAY, alarm.hour)
                    set(Calendar.MINUTE, alarm.minute)
                    set(Calendar.SECOND, 0)
                    set(Calendar.MILLISECOND, 0)
                }
                val match = (alarm.weekdayMask and (1 shl cal.get(Calendar.DAY_OF_WEEK))) != 0
                if (match && cal.timeInMillis > now) return cal.timeInMillis
            }
            return now + 7 * 24 * 3600_000L
        }
        if (alarm.fireAt > 0L) return maxOf(alarm.fireAt, now)
        // 兼容旧数据：没有 fireAt 时按今天/明天 HH:MM
        val cal = SntpClock.calendar().apply {
            set(Calendar.HOUR_OF_DAY, alarm.hour)
            set(Calendar.MINUTE, alarm.minute)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
            if (timeInMillis <= now) add(Calendar.DAY_OF_YEAR, 1)
        }
        return cal.timeInMillis
    }

    /** 启动时恢复：重复闹钟重新排程；断电错过的一次性闹钟按 10 分钟宽限处理。 */
    fun rescheduleAll() {
        val now = SntpClock.nowMillis()
        val list = repository.all()
        list.forEach { alarm ->
            if (!alarm.enabled) return@forEach
            if (alarm.weekdayMask == 0 && alarm.fireAt > 0L && alarm.fireAt < now) {
                val late = now - alarm.fireAt
                if (late <= MISSED_GRACE_MS) {
                    Log.w(TAG, "闹钟 #${alarm.id} 断电错过 ${late / 1000}s，10 分钟内补响")
                    repository.update(alarm.copy(enabled = false, fired = true))
                    AlarmReceiver.fire(context, alarm.label)
                } else {
                    Log.w(TAG, "闹钟 #${alarm.id} 已过期 ${late / 1000}s，不再补响")
                    repository.update(alarm.copy(enabled = false, fired = true))
                }
                return@forEach
            }
            schedule(alarm)
        }
    }
}

class AlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            AlarmScheduler.ACTION_FIRE -> {
                val id = intent.getIntExtra(AlarmScheduler.EXTRA_ID, 0)
                val label = AlarmRepository(context).all().firstOrNull { it.id == id }?.label ?: "闹钟"
                deferOrFire(context, id, label, 0)
            }
            AlarmScheduler.ACTION_STOP -> stopRingtone(force = false)
        }
    }

    /**
     * 对话中最多延后 30 秒，之后无论如何都响（ESP32 pending_defer_ 逻辑）。
     */
    private fun deferOrFire(context: Context, id: Int, label: String, deferSeconds: Int) {
        if (AlarmEvents.conversationBusy && deferSeconds < AlarmScheduler.MAX_DEFER_SECONDS) {
            Log.d(TAG, "对话忙，闹钟 #$id 延后 ${deferSeconds + 1}s")
            Handler(Looper.getMainLooper()).postDelayed({
                deferOrFire(context.applicationContext, id, label, deferSeconds + 1)
            }, 1000L)
            return
        }
        val item = AlarmRepository(context).all().firstOrNull { it.id == id }
        if (item != null) {
            // 标记已响并续排下一次（重复闹钟保持 enabled）
            if (item.weekdayMask == 0) {
                AlarmRepository(context).update(item.copy(enabled = false, fired = true))
            } else {
                AlarmRepository(context).update(
                    item.copy(lastFiredMin = SntpClock.nowMillis() / 60_000L)
                )
                AlarmScheduler(context).schedule(item)
            }
        }
        fire(context, label)
    }

    companion object {
        private const val TAG = "AlarmReceiver"

        private var pcmTrack: AudioTrack? = null
        private var ringThread: Thread? = null

        @Volatile private var ringing = false
        @Volatile private var startedAt = 0L
        @Volatile private var wakeLock: PowerManager.WakeLock? = null

        fun fire(context: Context, label: String) {
            val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
            try {
                wakeLock?.release()
            } catch (_: Exception) {}
            wakeLock = pm.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
                "xiaozhi:alarm"
            ).apply { acquire(10 * 60 * 1000L) }

            AlarmEvents.postBanner("闹钟：$label 时间到了，点一下屏幕或说「别叫了」停铃")
            startRingtone(context)
        }

        /** MI.pcm：16kHz / 16bit / mono，按 960 样本（60ms）分块循环直写。 */
        fun startRingtone(context: Context) {
            stopRingtone(force = true)
            val pcm = try {
                context.assets.open("MI.pcm").use { it.readBytes() }
            } catch (e: Exception) {
                Log.w(TAG, "MI.pcm 读取失败，回退系统闹钟音", e)
                null
            }
            if (pcm == null || pcm.isEmpty()) {
                Log.w(TAG, "没有可用铃声资源")
                return
            }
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
                    .setBufferSizeInBytes(maxOf(minBuf, 960 * 2 * 4))
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()

                ringing = true
                startedAt = System.currentTimeMillis()
                pcmTrack = track
                track.play()
                ringThread = Thread {
                    val chunk = 960 * 2 // 60ms，与 ESP32 kRingtoneChunkSamples 一致
                    var offset = 0
                    try {
                        while (ringing) {
                            val size = minOf(chunk, pcm.size - offset)
                            val written = track.write(pcm, offset, size)
                            if (written <= 0) break
                            offset += written
                            if (offset >= pcm.size) offset = 0 // 循环播放
                        }
                    } catch (e: Exception) {
                        Log.w(TAG, "铃声写出中断: ${e.message}")
                    } finally {
                        try { track.stop() } catch (_: Exception) {}
                        track.release()
                    }
                }.apply {
                    name = "xiaozhi-ringtone"
                    isDaemon = true
                    start()
                }
                Log.d(TAG, "MI.pcm 分块响铃开始: ${pcm.size} 字节 / 每块 ${960 * 2} 字节")
            } catch (e: Exception) {
                Log.e(TAG, "MI.pcm 播放失败", e)
                ringing = false
            }
        }

        /** 返回是否真的停止；开播 1.5 秒内调用会被忽略（防幻触误停）。 */
        fun stopRingtone(force: Boolean = true): Boolean {
            if (!force && System.currentTimeMillis() - startedAt < AlarmScheduler.GUARD_MS) {
                Log.d(TAG, "开播 1.5 秒内忽略停铃")
                return false
            }
            ringing = false
            try { pcmTrack?.stop() } catch (_: Exception) {}
            pcmTrack = null
            ringThread = null
            try { wakeLock?.release() } catch (_: Exception) {}
            wakeLock = null
            return true
        }

        fun isRinging(): Boolean = ringing
    }
}

/** 断电重启：恢复全部闹钟调度，并处理 10 分钟内错过的一次性闹钟。 */
class AlarmBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        if (action == Intent.ACTION_BOOT_COMPLETED ||
            action == Intent.ACTION_LOCKED_BOOT_COMPLETED ||
            action == "android.intent.action.QUICKBOOT_POWERON"
        ) {
            Log.d("AlarmBootReceiver", "收到开机广播，恢复闹钟: $action")
            try {
                AlarmScheduler(context.applicationContext).rescheduleAll()
            } catch (e: Exception) {
                Log.e("AlarmBootReceiver", "恢复闹钟失败", e)
            }
        }
    }
}
