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
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.xiaozhi.ai.network.SntpClock
import kotlinx.coroutines.delay

/**
 * 待机翻页时钟：对齐 ESP32 最后一版 flip_clock_view.cc，版式按用户提供的预览图实现。
 *
 * - 黑色面板 + 银白圆角细边框，内容整体垂直居中
 * - 6 张 HH MM SS 淡蓝卡片，组内窄缝 / 组间宽缝，无冒号；连续中缝横线贯穿
 * - 粗斜体大号数字；翻页时 scaleY 1 -> 0.08 -> 1，两段各 150ms，折到边缘换数字
 * - 隐藏 active=false 时不跑动画，只保留数值
 * - 底部一条 6 个彩色标签：年 / 月 / 日 / 星期 / 温度 / 生肖年，只显示数值
 * - SNTP 未校时显示 ------，绝不显示误导性的 1970
 * - 时间统一取自 SntpClock，1Hz 整秒对齐
 *
 * 尺寸完全按可用宽高自适应，不再依赖外部传入的 compact 判断。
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

    val blank = "------"
    val year = if (synced) now.get(java.util.Calendar.YEAR).toString() else blank
    val month = if (synced) (now.get(java.util.Calendar.MONTH) + 1).toString() else blank
    val day = if (synced) now.get(java.util.Calendar.DAY_OF_MONTH).toString() else blank
    val week = if (synced) weekdayName(now.get(java.util.Calendar.DAY_OF_WEEK)) else blank
    val zodiac = if (synced) "${chineseZodiac(now.get(java.util.Calendar.YEAR))}年" else blank

    val bg = Color(0xFF08090B)
    val frame = Color(0xFFE6EEF3)
    val card = if (isDaytime) Color(0xFFBEE7F4) else Color(0xFFA6CBDA)
    val ink = Color(0xFF0B0D10)
    val tags = listOf(
        Tag(year, Color(0xFF1C6BE0), Color.White),
        Tag(month, Color(0xFFD23A2E), Color.White),
        Tag(day, card, ink),
        Tag(week, Color(0xFF12A24A), Color.White),
        Tag(if (synced) temperature else blank, Color(0xFF1C6BE0), Color.White),
        Tag(zodiac, Color(0xFF1C6BE0), Color.White)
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
                .padding(if (compact) 12.dp else 16.dp)
                .clip(RoundedCornerShape(20.dp))
                .border(2.dp, frame, RoundedCornerShape(20.dp))
                .padding(horizontal = 22.dp, vertical = 16.dp)
        ) {
            val groupGap = 16.dp
            val digitGap = 6.dp
            val cardW = ((maxWidth - groupGap * 2 - digitGap * 3) / 6).coerceAtLeast(40.dp)
            val tagH = (maxHeight * 0.13f).coerceIn(34.dp, 56.dp)
            val rowGap = (maxHeight * 0.06f).coerceIn(12.dp, 26.dp)
            val cardH = minOf(cardW * 2.05f, maxHeight - tagH - rowGap - 8.dp)
                .coerceAtLeast(90.dp)
            val rowW = cardW * 6 + groupGap * 2 + digitGap * 3

            Column(
                modifier = Modifier.fillMaxSize(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        for (i in 0 until 6) {
                            if (i > 0) {
                                Spacer(
                                    Modifier.width(
                                        if (i == 2 || i == 4) groupGap else digitGap
                                    )
                                )
                            }
                            FlipDigit(
                                char = digits[i],
                                active = active,
                                cardW = cardW,
                                cardH = cardH,
                                card = card,
                                ink = ink
                            )
                        }
                    }
                    // 连续中缝横线：贯穿 6 张卡片与卡片间的空隙
                    Box(
                        modifier = Modifier
                            .width(rowW)
                            .height(2.dp)
                            .background(ink.copy(alpha = 0.62f))
                            .align(Alignment.Center)
                    )
                }
                Spacer(Modifier.height(rowGap))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    tags.forEach { TagChip(it, tagH) }
                }
            }
        }
    }
}

private data class Tag(val value: String, val bg: Color, val fg: Color)

@Composable
private fun TagChip(tag: Tag, height: Dp) {
    Box(
        modifier = Modifier
            .height(height)
            .clip(RoundedCornerShape(12.dp))
            .background(tag.bg)
            .padding(horizontal = height * 0.42f),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = tag.value,
            color = tag.fg,
            fontSize = (height.value * 0.44f).sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            softWrap = false,
            textAlign = TextAlign.Center
        )
    }
}

@Composable
private fun FlipDigit(
    char: Char,
    active: Boolean,
    cardW: Dp,
    cardH: Dp,
    card: Color,
    ink: Color
) {
    // 数字本身按卡片高度取大字号，常态不再纵向放大；
    // 翻页时压扁到 8% 再展开，折到边缘时换数字（对齐 ESP32 的两段 150ms 折叠）
    val fullScale = 1f
    val foldScale = 0.08f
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
            .clip(RoundedCornerShape(14.dp))
            .background(card),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = shown.toString(),
            color = ink,
            fontSize = (cardH.value * 0.74f).sp,
            lineHeight = (cardH.value * 0.80f).sp,
            fontStyle = FontStyle.Italic,
            fontWeight = FontWeight.Black,
            maxLines = 1,
            softWrap = false,
            textAlign = TextAlign.Center,
            modifier = Modifier.graphicsLayer {
                scaleX = 1.10f
                scaleY = foldY
            }
        )
    }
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
