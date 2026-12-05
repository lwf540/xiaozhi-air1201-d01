package com.xiaozhi.ai.ui

import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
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
import com.xiaozhi.ai.network.SntpClock
import kotlinx.coroutines.delay

/**
 * 待机翻页时钟：对齐 ESP32 最后一版 flip_clock_view.cc。
 *
 * - 6 张 HH MM SS 卡片，银色细边框 0xC9D6E0、卡片 0xBEE7F4、中缝横线、放大数字
 * - 翻页：scaleY 600% -> 40% -> 600%，两段各 150ms，折到边缘时换数字
 * - active=false（隐藏）时不跑动画，只保留数值
 * - 底部 6 个彩色标签：年 / 月 / 日 / 星期 / 温度 / 生肖年
 * - SNTP 未校时显示 "------"，绝不显示误导性的 1970
 * - 时间统一取自 SntpClock（全机唯一对时来源），1Hz 整秒对齐
 */
@Composable
fun FlipClock(
    modifier: Modifier = Modifier,
    compact: Boolean = false,
    temperature: String = "--°C",
    isDaytime: Boolean = true,
    synced: Boolean = true,
    active: Boolean = true
) {
    var now by remember { mutableStateOf(SntpClock.calendar()) }

    LaunchedEffect(active) {
        if (!active) return@LaunchedEffect
        while (true) {
            now = SntpClock.calendar()
            delay(1000L - System.currentTimeMillis() % 1000L)
        }
    }

    val digits = if (synced) {
        "%02d%02d%02d".format(
            now.get(java.util.Calendar.HOUR_OF_DAY),
            now.get(java.util.Calendar.MINUTE),
            now.get(java.util.Calendar.SECOND)
        )
    } else "------"

    val placeholder = "------"
    val year = if (synced) "${now.get(java.util.Calendar.YEAR)}年" else placeholder
    val month = if (synced) "${now.get(java.util.Calendar.MONTH) + 1}月" else placeholder
    val day = if (synced) "${now.get(java.util.Calendar.DAY_OF_MONTH)}日" else placeholder
    val week = if (synced) weekdayName(now.get(java.util.Calendar.DAY_OF_WEEK)) else placeholder
    val zodiac = if (synced) "${chineseZodiac(now.get(java.util.Calendar.YEAR))}年" else placeholder

    val bg = Color(0xFF0A0B0E)
    val frame = Color(0xFFC9D6E0)
    val card = if (isDaytime) Color(0xFFBEE7F4) else Color(0xFF9FC4D2)
    val ink = Color(0xFF0E1013)
    val tags = listOf(
        Tag("年", year, Color(0xFF1C6BE0), Color.White),
        Tag("月", month, Color(0xFFD23A2E), Color.White),
        Tag("日", day, Color(0xFFBEE7F4), ink),
        Tag("星期", week, Color(0xFF12A24A), Color.White),
        Tag("温度", if (synced) temperature else placeholder, Color(0xFF1C6BE0), Color.White),
        Tag("生肖年", zodiac, Color(0xFF1C6BE0), Color.White)
    )

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(bg),
        contentAlignment = Alignment.Center
    ) {
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = if (compact) 12.dp else 24.dp, vertical = 8.dp)
        ) {
            val gap = if (compact) 6.dp else 12.dp
            val sepW = if (compact) 8.dp else 14.dp
            // 6 张卡 + 2 个冒号 = 8 项 / 7 个间隔
            val rawCardW = (maxWidth - gap * 7 - sepW * 2) / 6
            val cardW = if (rawCardW < 36.dp) 36.dp else rawCardW
            val cardH = if (compact) 110.dp else 190.dp
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Row(horizontalArrangement = Arrangement.spacedBy(gap)) {
                    for (i in 0 until 6) {
                        if (i == 2 || i == 4) {
                            FlipSeparator(":", frame, compact)
                        }
                        FlipDigit(
                            char = digits[i],
                            active = active,
                            compact = compact,
                            cardW = cardW,
                            cardH = cardH,
                            card = card,
                            frame = frame,
                            ink = ink
                        )
                    }
                }
                Spacer(Modifier.height(if (compact) 6.dp else 14.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally)
                ) {
                    tags.forEach { tag ->
                        TagChip(tag, compact)
                    }
                }
            }
        }
    }
}

private data class Tag(val label: String, val value: String, val bg: Color, val fg: Color)

@Composable
private fun TagChip(tag: Tag, compact: Boolean) {
    Column(
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(tag.bg)
            .padding(horizontal = if (compact) 8.dp else 14.dp, vertical = if (compact) 4.dp else 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            text = tag.label,
            color = tag.fg.copy(alpha = 0.8f),
            fontSize = if (compact) 9.sp else 12.sp,
            textAlign = TextAlign.Center
        )
        Text(
            text = tag.value,
            color = tag.fg,
            fontSize = if (compact) 12.sp else 18.sp,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center
        )
    }
}

@Composable
private fun FlipDigit(
    char: Char,
    active: Boolean,
    compact: Boolean,
    cardW: androidx.compose.ui.unit.Dp,
    cardH: androidx.compose.ui.unit.Dp,
    card: Color,
    frame: Color,
    ink: Color
) {
    // 常态缩放：ESP32 kDigitScale=600（LVGL 256=100% -> 234%），
    // 折叠时压到 kFoldScale=40（约 16%），折到边缘时换数字。
    val fullScale = 2.34f
    val foldScale = 0.16f
    var shown by remember { mutableStateOf(char) }
    var foldY by remember { mutableStateOf(fullScale) }

    LaunchedEffect(char, active) {
        if (!active || shown == char) {
            shown = char
            foldY = fullScale
            return@LaunchedEffect
        }
        animateScale(fullScale, foldScale, 150L) { foldY = it }
        shown = char
        animateScale(foldScale, fullScale, 150L) { foldY = it }
        foldY = fullScale
    }

    Box(
        modifier = Modifier
            .size(width = cardW, height = cardH)
            .clip(RoundedCornerShape(if (compact) 5.dp else 10.dp))
            .background(card)
            .border(2.dp, frame, RoundedCornerShape(if (compact) 5.dp else 10.dp)),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = shown.toString(),
            color = ink,
            fontSize = if (compact) 32.sp else 44.sp,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center,
            modifier = Modifier.graphicsLayer {
                scaleX = fullScale
                scaleY = foldY
            }
        )
        // 中缝横线
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(3.dp)
                .background(ink.copy(alpha = 0.55f))
                .align(Alignment.Center)
        )
    }
}

@Composable
private fun FlipSeparator(text: String, color: Color, compact: Boolean) {
    Text(
        text = text,
        color = color,
        fontSize = if (compact) 22.sp else 34.sp,
        fontWeight = FontWeight.Bold,
        modifier = Modifier.width(if (compact) 8.dp else 14.dp),
        textAlign = TextAlign.Center
    )
}

private suspend fun animateScale(from: Float, to: Float, durationMs: Long, update: (Float) -> Unit) {
    val start = SystemClock.elapsedRealtime()
    while (true) {
        val elapsed = SystemClock.elapsedRealtime() - start
        val p = (elapsed.toFloat() / durationMs).coerceIn(0f, 1f)
        update(from + (to - from) * p)
        if (p >= 1f) break
        delay(16L)
    }
}

private fun weekdayName(dayOfWeek: Int): String = when (dayOfWeek) {
    java.util.Calendar.MONDAY -> "星期一"
    java.util.Calendar.TUESDAY -> "星期二"
    java.util.Calendar.WEDNESDAY -> "星期三"
    java.util.Calendar.THURSDAY -> "星期四"
    java.util.Calendar.FRIDAY -> "星期五"
    java.util.Calendar.SATURDAY -> "星期六"
    else -> "星期日"
}

private fun chineseZodiac(year: Int): String {
    val names = arrayOf("鼠", "牛", "虎", "兔", "龙", "蛇", "马", "羊", "猴", "鸡", "狗", "猪")
    return names[((year - 4) % 12 + 12) % 12]
}
