package com.xiaozhi.ai.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.xiaozhi.ai.data.Message
import com.xiaozhi.ai.data.MessageRole
import com.xiaozhi.ai.network.SntpClock
import com.xiaozhi.ai.network.WeatherService
import com.xiaozhi.ai.network.WifiProvisioning
import kotlinx.coroutines.delay

/**
 * 三栏仪表盘：对齐 ESP32 tri_pane_display.cc（800x480 下 172 / 348 / 280 分栏）。
 * - 左栏：地区、红字本机时间、日期、星期、天气、温度、高低温、湿度、空气质量、网络状态（1Hz）
 * - 中栏：小智原生状态 UI / 汉字笔顺页 / 待机翻页时钟（由外部传入）
 * - 右栏：对话气泡，历史永不清除
 * - 昼夜主题：07:00 浅色、17:30 深色，整套背景/文字/气泡/时钟配色随之切换
 */
data class DashboardPalette(
    val leftBg: Color,
    val rightBg: Color,
    val centerBg: Color,
    val divider: Color,
    val muted: Color,
    val strong: Color,
    val accent: Color,
    val clock: Color,
    val userBg: Color,
    val userText: Color,
    val assistantBg: Color,
    val assistantText: Color
) {
    companion object {
        fun day() = DashboardPalette(
            leftBg = Color(0xFFEEF3F8),
            rightBg = Color(0xFFF7F9FC),
            centerBg = Color(0xFFFFFFFF),
            divider = Color(0xFFD5DDE8),
            muted = Color(0xFF5A6675),
            strong = Color(0xFF101820),
            accent = Color(0xFF1B4D8A),
            clock = Color(0xFFD32F2F),
            userBg = Color(0xFFD3E6FF),
            userText = Color(0xFF0B2440),
            assistantBg = Color(0xFFE4E4E4),
            assistantText = Color(0xFF101010)
        )

        fun night() = DashboardPalette(
            leftBg = Color(0xFF1B2029),
            rightBg = Color(0xFF15191F),
            centerBg = Color(0xFF14181F),
            divider = Color(0xFF39424F),
            muted = Color(0xFF98A5B5),
            strong = Color(0xFFEDF2F8),
            accent = Color(0xFF7FB4FF),
            clock = Color(0xFFFF5F5F),
            userBg = Color(0xFF2A4A6E),
            userText = Color(0xFFE8F0FF),
            assistantBg = Color(0xFF2C323B),
            assistantText = Color(0xFFE6EAF0)
        )
    }
}

@Composable
fun TriPaneDashboard(
    isDaytime: Boolean,
    weather: WeatherService.Info,
    wifi: WifiProvisioning.Status,
    messages: List<Message>,
    compact: Boolean,
    center: @Composable (DashboardPalette) -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = if (isDaytime) DashboardPalette.day() else DashboardPalette.night()
    Row(modifier = modifier.fillMaxSize().background(palette.divider)) {
        LeftPane(
            palette = palette,
            weather = weather,
            wifi = wifi,
            compact = compact,
            modifier = Modifier.weight(172f).fillMaxHeight()
        )
        Box(Modifier.width(1.dp).fillMaxHeight().background(palette.divider))
        Box(
            modifier = Modifier
                .weight(348f)
                .fillMaxHeight()
                .background(palette.centerBg)
        ) {
            center(palette)
        }
        Box(Modifier.width(1.dp).fillMaxHeight().background(palette.divider))
        RightPane(
            palette = palette,
            messages = messages,
            compact = compact,
            modifier = Modifier.weight(280f).fillMaxHeight()
        )
    }
}

@Composable
private fun LeftPane(
    palette: DashboardPalette,
    weather: WeatherService.Info,
    wifi: WifiProvisioning.Status,
    compact: Boolean,
    modifier: Modifier = Modifier
) {
    var now by remember { mutableStateOf(SntpClock.calendar()) }
    LaunchedEffect(Unit) {
        while (true) {
            now = SntpClock.calendar()
            delay(1000L - System.currentTimeMillis() % 1000L)
        }
    }
    val synced = SntpClock.isSynced()
    val time = if (synced) "%02d:%02d:%02d".format(
        now.get(java.util.Calendar.HOUR_OF_DAY),
        now.get(java.util.Calendar.MINUTE),
        now.get(java.util.Calendar.SECOND)
    ) else "--:--:--"
    val date = if (synced) "%d/%02d/%02d".format(
        now.get(java.util.Calendar.YEAR),
        now.get(java.util.Calendar.MONTH) + 1,
        now.get(java.util.Calendar.DAY_OF_MONTH)
    ) else "------"
    val week = if (synced) weekShort(now.get(java.util.Calendar.DAY_OF_WEEK)) else "星期--"

    Column(
        modifier = modifier
            .background(palette.leftBg)
            .padding(horizontal = if (compact) 10.dp else 16.dp, vertical = if (compact) 8.dp else 14.dp),
        verticalArrangement = Arrangement.spacedBy(if (compact) 3.dp else 7.dp)
    ) {
        Text(
            text = weather.district,
            color = palette.strong,
            fontSize = if (compact) 14.sp else 18.sp,
            fontWeight = FontWeight.Bold
        )
        Text(
            text = time,
            color = palette.clock,
            fontSize = if (compact) 22.sp else 30.sp,
            fontWeight = FontWeight.Black
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(date, color = palette.muted, fontSize = if (compact) 10.sp else 13.sp)
            Text(week, color = palette.muted, fontSize = if (compact) 10.sp else 13.sp)
        }
        Spacer(Modifier.height(if (compact) 2.dp else 6.dp))
        Text(
            text = weather.condition,
            color = palette.strong,
            fontSize = if (compact) 13.sp else 17.sp,
            fontWeight = FontWeight.Medium
        )
        Text(
            text = weather.temperatureText,
            color = palette.accent,
            fontSize = if (compact) 20.sp else 28.sp,
            fontWeight = FontWeight.Bold
        )
        Text(weather.rangeText, color = palette.muted, fontSize = if (compact) 10.sp else 13.sp)
        Text(weather.humidityText, color = palette.muted, fontSize = if (compact) 10.sp else 13.sp)
        Text(weather.qualityText, color = palette.muted, fontSize = if (compact) 10.sp else 13.sp)
        Spacer(Modifier.weight(1f))
        // WiFi 状态上报：RSSI / 信道 / 信号强弱
        Text(
            text = "WiFi ${wifi.powerSave}: ${wifi.summary}",
            color = palette.muted,
            fontSize = if (compact) 9.sp else 11.sp,
            maxLines = 2
        )
        Text(
            text = if (weather.updated.isBlank()) "等待天气更新" else weather.updated,
            color = palette.muted.copy(alpha = 0.75f),
            fontSize = if (compact) 9.sp else 11.sp
        )
        Text(
            text = if (synced) "SNTP 已校时" else "等待 SNTP 校时",
            color = palette.muted.copy(alpha = 0.75f),
            fontSize = if (compact) 9.sp else 11.sp
        )
    }
}

@Composable
private fun RightPane(
    palette: DashboardPalette,
    messages: List<Message>,
    compact: Boolean,
    modifier: Modifier = Modifier
) {
    val listState = rememberLazyListState()
    val lastContent = messages.lastOrNull()?.content
    LaunchedEffect(messages.size, lastContent) {
        if (messages.isNotEmpty()) listState.animateScrollToItem(messages.size - 1)
    }

    Column(
        modifier = modifier
            .background(palette.rightBg)
            .padding(horizontal = if (compact) 8.dp else 12.dp, vertical = if (compact) 8.dp else 12.dp)
    ) {
        Text(
            text = "对话",
            color = palette.muted,
            fontSize = if (compact) 12.sp else 15.sp,
            fontWeight = FontWeight.Medium
        )
        Spacer(Modifier.height(if (compact) 4.dp else 8.dp))
        // 历史永不清除：不提供清空入口，也不在切换时钟/笔顺时销毁列表
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(if (compact) 6.dp else 10.dp)
        ) {
            items(messages) { message ->
                ChatBubble(message, palette, compact)
            }
        }
    }
}

@Composable
private fun ChatBubble(message: Message, palette: DashboardPalette, compact: Boolean) {
    val isUser = message.role == MessageRole.USER
    val bg = when (message.role) {
        MessageRole.USER -> palette.userBg
        MessageRole.ASSISTANT -> palette.assistantBg
        MessageRole.SYSTEM -> palette.divider
    }
    val fg = when (message.role) {
        MessageRole.USER -> palette.userText
        MessageRole.ASSISTANT -> palette.assistantText
        MessageRole.SYSTEM -> palette.muted
    }
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = if (isUser) Alignment.End else Alignment.Start
    ) {
        Surface(
            color = bg,
            shape = if (isUser) {
                RoundedCornerShape(14.dp, 4.dp, 14.dp, 14.dp)
            } else {
                RoundedCornerShape(4.dp, 14.dp, 14.dp, 14.dp)
            },
            shadowElevation = 1.dp,
            modifier = Modifier.widthIn(max = if (compact) 240.dp else 260.dp)
        ) {
            Text(
                text = message.content,
                modifier = Modifier.padding(
                    horizontal = if (compact) 10.dp else 14.dp,
                    vertical = if (compact) 6.dp else 9.dp
                ),
                color = fg,
                fontSize = if (compact) 11.sp else 13.sp,
                lineHeight = if (compact) 15.sp else 18.sp,
                textAlign = TextAlign.Start
            )
        }
    }
}

private fun weekShort(dayOfWeek: Int): String = when (dayOfWeek) {
    java.util.Calendar.MONDAY -> "周一"
    java.util.Calendar.TUESDAY -> "周二"
    java.util.Calendar.WEDNESDAY -> "周三"
    java.util.Calendar.THURSDAY -> "周四"
    java.util.Calendar.FRIDAY -> "周五"
    java.util.Calendar.SATURDAY -> "周六"
    else -> "周日"
}
