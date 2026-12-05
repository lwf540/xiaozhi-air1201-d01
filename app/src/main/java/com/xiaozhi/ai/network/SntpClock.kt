package com.xiaozhi.ai.network

import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.Calendar
import java.util.TimeZone

/**
 * SNTP 对时：与 ESP32 weather_service.cc 一致，ntp.aliyun.com 是**全机唯一对时来源**。
 *
 * Android 普通应用无法改系统时钟，所以这里保存一个时钟偏移，所有面板时间
 * （三栏仪表、翻页时钟、闹钟判断）统一走 nowMillis()/calendar()，
 * 未成功校时前 isSynced() 为 false，翻页时钟显示 "------" 而不是 1970。
 * 时区固定 Asia/Shanghai（ESP32 里是 setenv("TZ","CST-8")）。
 */
object SntpClock {
    private const val TAG = "SntpClock"
    private const val SERVER = "ntp.aliyun.com"
    private const val PORT = 123
    private const val NTP_TO_UNIX_SECONDS = 2_208_988_800L

    @Volatile private var offsetMs = 0L
    @Volatile private var synced = false
    @Volatile private var lastSyncRealtime = 0L

    val serverName: String get() = SERVER

    fun isSynced(): Boolean = synced
    fun lastSyncRealtime(): Long = lastSyncRealtime
    fun offsetMillis(): Long = offsetMs

    suspend fun sync(): Boolean = withContext(Dispatchers.IO) {
        var socket: DatagramSocket? = null
        try {
            socket = DatagramSocket()
            socket.soTimeout = 5000
            val address = InetAddress.getByName(SERVER)
            val request = ByteArray(48)
            request[0] = 0x1B // LI=0, VN=3, Mode=3 (client)
            socket.send(DatagramPacket(request, request.size, address, PORT))
            val t3 = System.currentTimeMillis()
            val response = DatagramPacket(ByteArray(48), 48)
            socket.receive(response)
            val t4 = System.currentTimeMillis()

            val data = response.data
            val seconds = readUInt32(data, 40)
            val fraction = readUInt32(data, 44)
            val serverMs = (seconds - NTP_TO_UNIX_SECONDS) * 1000L +
                fraction * 1000L / 0x1_0000_0000L
            val rtt = t4 - t3
            offsetMs = serverMs + rtt / 2 - t4
            synced = true
            lastSyncRealtime = SystemClock.elapsedRealtime()
            Log.d(TAG, "SNTP 校时成功 server=$SERVER offset=${offsetMs}ms rtt=${rtt}ms")
            true
        } catch (e: Exception) {
            Log.w(TAG, "SNTP 校时失败: ${e.message}")
            false
        } finally {
            try { socket?.close() } catch (_: Exception) {}
        }
    }

    private fun readUInt32(bytes: ByteArray, offset: Int): Long {
        return ((bytes[offset].toLong() and 0xFFL) shl 24) or
            ((bytes[offset + 1].toLong() and 0xFFL) shl 16) or
            ((bytes[offset + 2].toLong() and 0xFFL) shl 8) or
            (bytes[offset + 3].toLong() and 0xFFL)
    }

    /** 统一时间源：所有 UI 与闹钟判断都用这个。 */
    fun nowMillis(): Long = System.currentTimeMillis() + offsetMs

    fun calendar(): Calendar =
        Calendar.getInstance(TimeZone.getTimeZone("Asia/Shanghai")).apply {
            timeInMillis = nowMillis()
        }
}
