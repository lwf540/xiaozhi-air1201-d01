package com.xiaozhi.ai.ui

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

/**
 * 待机翻页时钟：全屏 HH:MM:SS 折叠翻页动画 + 底部日期/星期/温度/生肖。
 * 横屏 1024x600 下自适应缩放。
 *
 * 注意：时间必须由 Compose State 驱动。此前版本把时间放在普通 Kotlin 类的普通 var 里，
 * LaunchedEffect 里 tick() 改了值却不会触发重组，界面永远停在构造时的 00:00:00。
 */
@Composable
fun FlipClock(
    modifier: Modifier = Modifier,
    compact: Boolean = false,
    temperature: String = "",
    isDaytime: Boolean = true
) {
    var now by remember { mutableStateOf(Calendar.getInstance()) }

    LaunchedEffect(Unit) {
        while (true) {
            now = Calendar.getInstance()
            // 对齐到整秒边界，避免翻页动画因 delay 抖动出现跳秒/重复秒
            kotlinx.coroutines.delay(1000L - System.currentTimeMillis() % 1000L)
        }
    }

    val time = "%02d:%02d:%02d".format(
        now.get(Calendar.HOUR_OF_DAY),
        now.get(Calendar.MINUTE),
        now.get(Calendar.SECOND)
    )
    val weekday = when (now.get(Calendar.DAY_OF_WEEK)) {
        Calendar.MONDAY -> "星期一"
        Calendar.TUESDAY -> "星期二"
        Calendar.WEDNESDAY -> "星期三"
        Calendar.THURSDAY -> "星期四"
        Calendar.FRIDAY -> "星期五"
        Calendar.SATURDAY -> "星期六"
        else -> "星期日"
    }
    val dateLine = SimpleDateFormat("yyyy年M月d日", Locale.CHINA).format(now.time) + "  " + weekday
    val subLine = buildString {
        if (temperature.isNotBlank()) append(temperature).append("  ")
        append("生肖").append(chineseZodiac(now.get(Calendar.YEAR)))
    }

    val bg = if (isDaytime) Color(0xFFF8F9FF) else Color(0xFF121826)
    val card = if (isDaytime) Color(0xFFFFFFFF) else Color(0xFF1E2638)
    val mainText = if (isDaytime) Color(0xFF1A2340) else Color(0xFFE8EEFF)
    val accent = Color(0xFFE53935) // 本机时间红字
    val subText = if (isDaytime) Color(0xFF6B7280) else Color(0xFF9AA5BD)

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(bg),
        contentAlignment = Alignment.Center
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center
            ) {
                FlipDigit(time[0], card, mainText, compact)
                FlipDigit(time[1], card, mainText, compact)
                Spacer(Modifier.width(if (compact) 4.dp else 8.dp))
                FlipSeparator(":", mainText, compact)
                Spacer(Modifier.width(if (compact) 4.dp else 8.dp))
                FlipDigit(time[3], card, mainText, compact)
                FlipDigit(time[4], card, mainText, compact)
                Spacer(Modifier.width(if (compact) 4.dp else 8.dp))
                FlipSeparator(":", mainText, compact)
                Spacer(Modifier.width(if (compact) 4.dp else 8.dp))
                FlipDigit(time[6], card, accent, compact)
                FlipDigit(time[7], card, accent, compact)
            }

            Spacer(Modifier.height(if (compact) 8.dp else 20.dp))

            Text(
                text = dateLine,
                color = mainText,
                fontSize = if (compact) 14.sp else 20.sp,
                fontWeight = FontWeight.Medium,
                textAlign = TextAlign.Center
            )
            Spacer(Modifier.height(if (compact) 2.dp else 6.dp))
            Text(
                text = subLine,
                color = subText,
                fontSize = if (compact) 12.sp else 16.sp,
                textAlign = TextAlign.Center
            )
        }
    }
}

@Composable
private fun FlipDigit(char: Char, bg: Color, fg: Color, compact: Boolean) {
    // 同样用显式 Compose State 驱动，避免 Animatable.value 在绘制阶段不触发刷新
    var rotation by remember { mutableStateOf(0f) }
    LaunchedEffect(char) {
        val start = android.os.SystemClock.elapsedRealtime()
        while (true) {
            val elapsed = android.os.SystemClock.elapsedRealtime() - start
            val p = (elapsed.toFloat() / 220f).coerceIn(0f, 1f)
            rotation = -90f * (1f - FastOutSlowInEasing.transform(p))
            if (p >= 1f) break
            kotlinx.coroutines.delay(16L)
        }
        rotation = 0f
    }
    val w = if (compact) 28.dp else 52.dp
    val h = if (compact) 40.dp else 76.dp
    Box(
        modifier = Modifier
            .size(width = w, height = h)
            .padding(horizontal = 1.dp)
            .clip(RoundedCornerShape(if (compact) 4.dp else 8.dp))
            .background(bg)
            .graphicsLayer { rotationX = rotation },
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = char.toString(),
            color = fg,
            fontSize = if (compact) 26.sp else 48.sp,
            fontWeight = FontWeight.Bold
        )
    }
}

@Composable
private fun FlipSeparator(text: String, color: Color, compact: Boolean) {
    Text(
        text = text,
        color = color,
        fontSize = if (compact) 20.sp else 38.sp,
        fontWeight = FontWeight.Bold
    )
}

private fun chineseZodiac(year: Int): String {
    val names = arrayOf("鼠", "牛", "虎", "兔", "龙", "蛇", "马", "羊", "猴", "鸡", "狗", "猪")
    return names[((year - 4) % 12 + 12) % 12]
}
