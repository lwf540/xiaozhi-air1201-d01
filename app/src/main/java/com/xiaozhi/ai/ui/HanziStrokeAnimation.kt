package com.xiaozhi.ai.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.xiaozhi.ai.data.HanziStrokeRepository
import kotlin.math.sqrt

/**
 * 汉字笔顺动画覆盖层。
 *
 * 对齐 ESP32 原固件 hanzi_view.cc 的行为：整句汉字一次排成网格、并行动画，
 * 写完保留最后一帧直到新提问或点屏收起；而不是只写第一个字、盖一层全黑遮罩。
 * 笔画按等距重采样，保证书写匀速；单点笔画（丶等）画圆点，不再被跳过。
 */
@Composable
fun HanziStrokeAnimation(
    items: List<Pair<Char, HanziStrokeRepository.Glyph>>,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    // 每个字：字符 + 等距重采样后的笔画列表
    val prepared = remember(items) {
        items.map { (ch, glyph) -> ch to glyph.strokes.map { resampleStroke(it, 0.008f) } }
    }
    val boundsList = remember(items) {
        items.map { it.second.bounds ?: floatArrayOf(0f, 0f, 1f, 1f) }
    }
    val maxStrokes = remember(prepared) {
        prepared.maxOfOrNull { it.second.size }?.coerceAtLeast(1) ?: 1
    }

    // 用显式 Compose State 驱动：Animatable.value 在 composition 里读取不会可靠触发重组
    var progress by remember(items) { mutableStateOf(0f) }
    LaunchedEffect(items) {
        val durationMs = (maxStrokes * 420).coerceIn(900, 6000)
        val start = android.os.SystemClock.elapsedRealtime()
        while (true) {
            val elapsed = android.os.SystemClock.elapsedRealtime() - start
            val p = (elapsed.toFloat() / durationMs).coerceIn(0f, 1f)
            progress = p
            if (p >= 1f) break
            kotlinx.coroutines.delay(16L)
        }
        // 动画结束后 progress 保持 1f，保留最后一帧，不复位
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            // 轻遮罩：不再用全黑挡住对话/时钟，但点任意处仍可收起
            .background(Color(0x44000000))
            .clickable(onClick = onDismiss),
        contentAlignment = Alignment.Center
    ) {
        Column(
            modifier = Modifier
                .clip(RoundedCornerShape(20.dp))
                .background(Color(0xFFFBF7EC))
                .padding(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            val rows = prepared.chunked(4)
            rows.forEachIndexed { rowIndex, rowItems ->
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    rowItems.forEachIndexed { colIndex, (_, strokes) ->
                        val index = rowIndex * 4 + colIndex
                        GlyphCell(
                            strokes = strokes,
                            bounds = boundsList[index],
                            progress = progress
                        )
                    }
                }
                if (rowIndex < rows.size - 1) Spacer(Modifier.height(10.dp))
            }
            Spacer(Modifier.height(8.dp))
            Text(
                text = "汉字笔顺 · 轻点任意处收起",
                color = Color(0xFF8A7A5C),
                fontSize = 12.sp,
                textAlign = TextAlign.Center
            )
        }
    }
}

@Composable
private fun GlyphCell(
    strokes: List<List<Pair<Float, Float>>>,
    bounds: FloatArray,
    progress: Float
) {
    Canvas(modifier = Modifier.size(110.dp)) {
        val side = size.minDimension
        val pad = side * 0.08f
        val inner = side - pad * 2

        // 米字格
        drawRect(color = Color(0x55B08040), style = Stroke(width = 2f))
        val dash = Color(0x33B08040)
        drawLine(dash, Offset(0f, side / 2), Offset(side, side / 2), 1f)
        drawLine(dash, Offset(side / 2, 0f), Offset(side / 2, side), 1f)
        drawLine(dash, Offset(0f, 0f), Offset(side, side), 1f)
        drawLine(dash, Offset(side, 0f), Offset(0f, side), 1f)

        val bx0 = bounds[0]; val by0 = bounds[1]
        val spanX = (bounds[2] - bx0).coerceAtLeast(0.01f)
        val spanY = (bounds[3] - by0).coerceAtLeast(0.01f)
        val scale = inner / maxOf(spanX, spanY)
        // 按 bounds 居中，避免窄字偏在左上角
        val offX = pad + (inner - spanX * scale) / 2f - bx0 * scale
        val offY = pad + (inner - spanY * scale) / 2f - by0 * scale
        val strokeWidth = side * 0.032f
        val ink = Color(0xFF1A1A1A)

        val drawn = progress * strokes.size
        for (i in strokes.indices) {
            val strokeProgress = (drawn - i).coerceIn(0f, 1f)
            if (strokeProgress <= 0f) continue
            val pts = strokes[i]
            if (pts.isEmpty()) continue
            val count = (pts.size * strokeProgress).toInt().coerceAtLeast(1)
            if (pts.size == 1 || count == 1) {
                // 单点笔画：画一个墨点，而不是整笔跳过
                val (x, y) = pts[0]
                drawCircle(
                    color = ink,
                    radius = strokeWidth / 2f,
                    center = Offset(offX + x * scale, offY + y * scale)
                )
                continue
            }
            val path = Path()
            pts.take(count).forEachIndexed { idx, (x, y) ->
                val px = offX + x * scale
                val py = offY + y * scale
                if (idx == 0) path.moveTo(px, py) else path.lineTo(px, py)
            }
            drawPath(path = path, color = ink, style = Stroke(width = strokeWidth))
        }
    }
}

/** 按固定间距重采样折线，让按点数推进的动画变成匀速书写。 */
private fun resampleStroke(pts: List<Pair<Float, Float>>, step: Float): List<Pair<Float, Float>> {
    if (pts.size < 2) return pts
    val out = ArrayList<Pair<Float, Float>>(pts.size * 2)
    out.add(pts[0])
    var sinceLast = 0f
    for (i in 1 until pts.size) {
        val x0 = pts[i - 1].first; val y0 = pts[i - 1].second
        val x1 = pts[i].first; val y1 = pts[i].second
        val dx = x1 - x0; val dy = y1 - y0
        val dist = sqrt(dx * dx + dy * dy)
        if (dist < 1e-6f) continue
        var t = (step - sinceLast) / dist
        while (t <= 1f) {
            out.add((x0 + dx * t) to (y0 + dy * t))
            t += step / dist
        }
        sinceLast = (sinceLast + dist) % step
    }
    val last = pts.last()
    if (out.last() != last) out.add(last)
    return out
}
