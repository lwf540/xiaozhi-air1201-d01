package com.xiaozhi.ai.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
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
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

/**
 * 待机翻页时钟：全屏 HH:MM:SS 折叠翻页动画 + 底部日期/星期/温度/生肖。
 * 横屏 1024x600 下自适应缩放。
 */
@Composable
fun FlipClock(
    modifier: Modifier = Modifier,
    compact: Boolean = false,
    temperature: String = "",
    isDaytime: Boolean = true
) {
    val timeState = remember { TimeState() }

    LaunchedEffect(Unit) {
        while (true) {
            timeState.tick()
            kotlinx.coroutines.delay(1000)
        }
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
                FlipDigit(timeState.hh1, card, mainText, compact)
                FlipDigit(timeState.hh2, card, mainText, compact)
                Spacer(Modifier.width(if (compact) 4.dp else 8.dp))
                FlipSeparator(":", mainText, compact)
                Spacer(Modifier.width(if (compact) 4.dp else 8.dp))
                FlipDigit(timeState.mm1, card, mainText, compact)
                FlipDigit(timeState.mm2, card, mainText, compact)
                Spacer(Modifier.width(if (compact) 4.dp else 8.dp))
                FlipSeparator(":", mainText, compact)
                Spacer(Modifier.width(if (compact) 4.dp else 8.dp))
                FlipDigit(timeState.ss1, card, accent, compact)
                FlipDigit(timeState.ss2, card, accent, compact)
            }

            Spacer(Modifier.height(if (compact) 8.dp else 20.dp))

            Text(
                text = timeState.dateLine,
                color = mainText,
                fontSize = if (compact) 14.sp else 20.sp,
                fontWeight = FontWeight.Medium,
                textAlign = TextAlign.Center
            )
            Spacer(Modifier.height(if (compact) 2.dp else 6.dp))
            Text(
                text = timeState.subLine(temperature),
                color = subText,
                fontSize = if (compact) 12.sp else 16.sp,
                textAlign = TextAlign.Center
            )
        }
    }
}

@Composable
private fun FlipDigit(char: Char, bg: Color, fg: Color, compact: Boolean) {
    val rotation = remember { Animatable(0f) }
    LaunchedEffect(char) {
        rotation.snapTo(-90f)
        rotation.animateTo(0f, animationSpec = tween(220, easing = FastOutSlowInEasing))
    }
    val w = if (compact) 28.dp else 52.dp
    val h = if (compact) 40.dp else 76.dp
    Box(
        modifier = Modifier
            .size(width = w, height = h)
            .padding(horizontal = 1.dp)
            .clip(RoundedCornerShape(if (compact) 4.dp else 8.dp))
            .background(bg)
            .graphicsLayer { rotationX = rotation.value },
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

/** 依据 Android 系统时间刷新，不依赖网络。 */
private class TimeState {
    var hh1 = '0'; private set
    var hh2 = '0'; private set
    var mm1 = '0'; private set
    var mm2 = '0'; private set
    var ss1 = '0'; private set
    var ss2 = '0'; private set
    var dateLine = ""; private set
    private var weekday = ""
    private var zodiac = ""

    fun tick() {
        val now = Calendar.getInstance()
        val hh = now.get(Calendar.HOUR_OF_DAY)
        val mm = now.get(Calendar.MINUTE)
        val ss = now.get(Calendar.SECOND)
        val t = "%02d:%02d:%02d".format(hh, mm, ss)
        hh1 = t[0]; hh2 = t[1]
        mm1 = t[3]; mm2 = t[4]
        ss1 = t[6]; ss2 = t[7]

        val dateFmt = SimpleDateFormat("yyyy年M月d日", Locale.CHINA)
        weekday = when (now.get(Calendar.DAY_OF_WEEK)) {
            Calendar.MONDAY -> "星期一"
            Calendar.TUESDAY -> "星期二"
            Calendar.WEDNESDAY -> "星期三"
            Calendar.THURSDAY -> "星期四"
            Calendar.FRIDAY -> "星期五"
            Calendar.SATURDAY -> "星期六"
            else -> "星期日"
        }
        dateLine = dateFmt.format(now.time) + "  " + weekday
        zodiac = chineseZodiac(now.get(Calendar.YEAR))
    }

    fun subLine(temperature: String): String = buildString {
        if (temperature.isNotBlank()) append(temperature).append("  ")
        append(zodiac)
    }

    private fun chineseZodiac(year: Int): String {
        val names = arrayOf("鼠", "牛", "虎", "兔", "龙", "蛇", "马", "羊", "猴", "鸡", "狗", "猪")
        return "生肖" + names[((year - 4) % 12 + 12) % 12]
    }
}
