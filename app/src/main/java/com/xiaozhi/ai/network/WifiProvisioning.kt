package com.xiaozhi.ai.network

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.wifi.ScanResult
import android.net.wifi.WifiManager
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * WiFi 多 AP 全信道扫描 / 状态上报（对齐 ESP32 wifi_board.cc 的行为）。
 *
 * ESP32: 全信道扫描、同名 AP 按 RSSI 全部入队、60 秒超时先整网重扫 2 次再进配网、
 * 省电模式由 MAX 降 MIN、状态上报 RSSI / 信道 / 信号强弱。
 * Android: WifiManager.startScan() 本身就是全信道扫描；扫描周期压到 60 秒
 * （等效 MAX->MIN 省电）；同名 AP 全部保留并按 RSSI 降序；60 秒无结果先重扫 2 次，
 * 仍无结果则标记「需要配网」，由界面提示用户进入系统 WiFi 设置。
 *
 * 注意：Android 8 要求位置权限与位置开关打开才能拿到扫描结果，缺失时 gracefully 降级。
 */
class WifiProvisioning(private val context: Context) {

    companion object {
        private const val TAG = "WifiProvisioning"
        private const val SCAN_ACTION = "android.net.wifi.SCAN_RESULTS"
        private const val RESCAN_PERIOD_MS = 60_000L
        private const val MAX_RESCANS = 2
    }

    data class Ap(
        val ssid: String,
        val bssid: String,
        val rssi: Int,
        val channel: Int,
        val frequency: Int
    ) {
        val strength: String get() = when {
            rssi >= -55 -> "强"
            rssi >= -70 -> "中"
            else -> "弱"
        }
    }

    data class Status(
        val scanning: Boolean = false,
        val aps: List<Ap> = emptyList(),
        val rescanCount: Int = 0,
        val needsProvisioning: Boolean = false,
        val updatedMs: Long = 0L,
        val note: String = "等待扫描",
        // ESP32 会把 WiFi 省电从 MAX_MODEM 降到 MIN_MODEM；Android 由系统管理，
        // 这里把扫描周期压到 60 秒作为等效处理并上报。
        val powerSave: String = "MIN"
    ) {
        val strongest: Ap? get() = aps.firstOrNull()
        val summary: String get() = strongest?.let {
            "${it.ssid} ${it.rssi}dBm ch${it.channel} ${it.strength}"
        } ?: note
    }

    private val _status = MutableStateFlow(Status())
    val status: StateFlow<Status> = _status.asStateFlow()

    private val wifiManager: WifiManager? = try {
        context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
    } catch (e: Exception) {
        null
    }

    private var receiver: BroadcastReceiver? = null
    private var registered = false

    @SuppressLint("MissingPermission")
    fun start(scope: CoroutineScope) {
        registerScanReceiver()
        requestScan()
        scope.launch(Dispatchers.IO) {
            while (true) {
                delay(RESCAN_PERIOD_MS)
                val current = _status.value
                if (current.aps.isNotEmpty()) {
                    // 有可用 AP：保持上报，重置重扫计数
                    _status.value = current.copy(
                        scanning = false,
                        rescanCount = 0,
                        needsProvisioning = false,
                        note = "共 ${current.aps.size} 个 AP"
                    )
                    continue
                }
                if (current.rescanCount < MAX_RESCANS) {
                    val next = current.rescanCount + 1
                    Log.w(TAG, "60 秒无可用 AP，整网重扫第 $next 次")
                    requestScan()
                    _status.value = current.copy(
                        rescanCount = next,
                        note = "整网重扫 $next/$MAX_RESCANS"
                    )
                } else {
                    Log.w(TAG, "重扫 2 次仍无 AP，标记需要配网")
                    _status.value = current.copy(
                        scanning = false,
                        needsProvisioning = true,
                        note = "未找到可用 WiFi，请在设置里配网"
                    )
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun requestScan() {
        _status.value = _status.value.copy(scanning = true, note = "全信道扫描中")
        try {
            val started = wifiManager?.startScan() ?: false
            if (!started) {
                // 部分 ROM 因节流返回 false，仍尝试读一次缓存结果
                publishResults()
            }
        } catch (e: Exception) {
            Log.w(TAG, "startScan 失败: ${e.message}")
            _status.value = _status.value.copy(
                scanning = false,
                note = "扫描受限：需位置权限/位置开关"
            )
        }
    }

    private fun registerScanReceiver() {
        if (registered) return
        receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                if (intent?.action == SCAN_ACTION) publishResults()
            }
        }
        try {
            val target = receiver ?: return
            context.applicationContext.registerReceiver(
                target,
                IntentFilter(SCAN_ACTION)
            )
            registered = true
        } catch (e: Exception) {
            Log.w(TAG, "注册扫描广播失败: ${e.message}")
        }
    }

    @SuppressLint("MissingPermission")
    private fun publishResults() {
        try {
            val results: List<ScanResult> = wifiManager?.scanResults.orEmpty()
            val aps = results
                .filter { !it.SSID.isNullOrBlank() }
                .map {
                    Ap(
                        ssid = it.SSID,
                        bssid = it.BSSID ?: "",
                        rssi = it.level,
                        channel = channelOf(it.frequency),
                        frequency = it.frequency
                    )
                }
                .sortedByDescending { it.rssi }
            _status.value = _status.value.copy(
                scanning = false,
                aps = aps,
                updatedMs = System.currentTimeMillis(),
                note = if (aps.isEmpty()) "扫描需开启位置服务" else "共 ${aps.size} 个 AP"
            )
        } catch (e: Exception) {
            Log.w(TAG, "读取扫描结果失败: ${e.message}")
            _status.value = _status.value.copy(
                scanning = false,
                note = "扫描需开启位置服务"
            )
        }
    }

    private fun channelOf(freq: Int): Int = when {
        freq in 2412..2472 -> (freq - 2412) / 5 + 1
        freq == 2484 -> 14
        freq in 5170..5825 -> (freq - 5180) / 5 + 36
        else -> 0
    }

    fun stop() {
        if (registered) {
            try {
                receiver?.let { context.applicationContext.unregisterReceiver(it) }
            } catch (_: Exception) {}
            registered = false
        }
        receiver = null
    }
}
