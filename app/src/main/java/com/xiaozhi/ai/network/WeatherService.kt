package com.xiaozhi.ai.network

import android.util.Log
import com.google.gson.JsonParser
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/**
 * 天气服务：与 ESP32 weather_service.cc 同源同参数。
 * - 广州越秀 city=101280101，30 分钟刷新；失败 30 秒重试（最多 20 次）后回到常规节奏
 * - 拉取成功证明网络就绪后才启动 SNTP；45 秒仍未成功也会兜底启动校时
 * - 输出：天气 / 温度 / 高低温 / 湿度 / 空气质量 / 更新时间 / 城市
 */
class WeatherService {

    companion object {
        private const val TAG = "WeatherService"
        private const val FEED_URL = "http://t.weather.itboy.net/api/weather/city/101280101"
        private const val REFRESH_MS = 30 * 60 * 1000L
        private const val RETRY_MS = 30 * 1000L
        private const val MAX_RETRIES = 20
        private const val DISTRICT = "越秀区"
    }

    data class Info(
        val valid: Boolean = false,
        val district: String = DISTRICT,
        val city: String = "广州",
        val condition: String = "--",
        val tempC: Int = 0,
        val highC: Int = 0,
        val lowC: Int = 0,
        val humidity: Int = 0,
        val quality: String = "--",
        val updated: String = "",
        val lastFetchMs: Long = 0L
    ) {
        val temperatureText: String get() = if (valid) "${tempC}°C" else "--°C"
        val rangeText: String get() = if (valid) "高 ${highC}°  低 ${lowC}°" else "高 --°  低 --°"
        val humidityText: String get() = if (valid) "湿度 $humidity%" else "湿度 --"
        val qualityText: String get() = if (valid) "空气 $quality" else "空气 --"
    }

    private val _info = MutableStateFlow(Info())
    val info: StateFlow<Info> = _info.asStateFlow()

    private val client = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .build()

    fun start(scope: CoroutineScope) {
        scope.launch(Dispatchers.IO) {
            var failures = 0
            var sntpStarted = false
            val bootMs = System.currentTimeMillis()
            while (true) {
                val fetched = fetch()
                if (fetched != null) {
                    failures = 0
                    _info.value = fetched
                    Log.d(
                        TAG,
                        "天气更新: ${fetched.condition} ${fetched.tempC}C ${fetched.city} 湿度${fetched.humidity}% ${fetched.updated}"
                    )
                    // 网络已就绪，启动 SNTP（全机唯一对时来源）
                    SntpClock.sync()
                    sntpStarted = true
                } else {
                    failures++
                    Log.w(TAG, "天气拉取失败，连续 $failures 次")
                }

                // 45 秒兜底：即使天气源一直不可用也要校时
                if (!sntpStarted && System.currentTimeMillis() - bootMs > 45_000L) {
                    SntpClock.sync()
                    sntpStarted = true
                }
                // 每轮刷新时顺带重新校时，抵消长期漂移
                if (SntpClock.isSynced() && fetched != null) SntpClock.sync()

                val wait = if (failures in 1..MAX_RETRIES) RETRY_MS else REFRESH_MS
                delay(wait)
            }
        }
    }

    private fun fetch(): Info? {
        return try {
            val request = Request.Builder().url(FEED_URL).build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    Log.w(TAG, "天气 HTTP ${response.code}")
                    return null
                }
                val body = response.body?.string().orEmpty()
                if (body.isBlank()) return null
                val root = JsonParser.parseString(body).asJsonObject
                val data = root.getAsJsonObject("data") ?: return null
                val cityInfo = root.getAsJsonObject("cityInfo")
                val forecast = data.getAsJsonArray("forecast")
                val today = if (forecast != null && forecast.size() > 0) {
                    forecast[0].asJsonObject
                } else null

                val temp = firstFloat(stringOf(data, "wendu")).toInt()
                Info(
                    valid = true,
                    city = stringOf(cityInfo, "city").ifBlank { "广州" },
                    condition = today?.let { stringOf(it, "type") }?.ifBlank { "--" } ?: "--",
                    tempC = temp,
                    highC = today?.let { firstInt(stringOf(it, "high"), temp) } ?: temp,
                    lowC = today?.let { firstInt(stringOf(it, "low"), temp) } ?: temp,
                    humidity = firstInt(stringOf(data, "shidu"), 0),
                    quality = stringOf(data, "quality").ifBlank { "--" },
                    updated = stringOf(cityInfo, "updateTime"),
                    lastFetchMs = System.currentTimeMillis()
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "天气解析失败: ${e.message}")
            null
        }
    }

    private fun stringOf(obj: com.google.gson.JsonObject?, key: String): String {
        if (obj == null) return ""
        val item = obj.get(key) ?: return ""
        return if (item.isJsonPrimitive) item.asString else ""
    }

    /** "高温 25℃" / "65%" / "25.9" -> 第一个数字。 */
    private fun firstInt(text: String, fallback: Int): Int {
        val match = Regex("-?\\d+").find(text) ?: return fallback
        return match.value.toIntOrNull() ?: fallback
    }

    private fun firstFloat(text: String): Float {
        val match = Regex("-?\\d+(\\.\\d+)?").find(text) ?: return 0f
        return match.value.toFloatOrNull() ?: 0f
    }
}
