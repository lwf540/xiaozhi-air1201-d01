package com.xiaozhi.ai.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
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
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.xiaozhi.ai.data.HanziStrokeRepository
import kotlin.math.sqrt

/**
 * 汉字笔顺页：严格对齐 ESP32 最后一版 hanzi_view.cc。
 *
 * - 数据源是 MCP 工具 self.hanzi.show(text) 传入的**目标字**，不是 TTS 回答文本
 * - 最多 9 字；1 字大格 / 2-4 字 2 列 / 5-9 字 3 列；所有字并行书写
 * - 米字格：纸色 0xF6F1E3、7px 实/7px 虚的十字+对角、墨色 0x22201D
 * - 40ms tick（25Hz）、每笔 420ms（下限 120ms）、笔画按等距重采样匀速落笔
 * - 写完保留最后一帧；只有点屏或真实新用户消息才收起
 * - embedded=true 时只占中栏，左右两栏仪表与对话气泡仍然可见（不是全屏遮罩）
 */
@Composable
fun HanziStrokeAnimation(
    items: List<Pair<Char, HanziStrokeRepository.Glyph>>,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    embedded: Boolean = true
) {
    // 每个字：字符 + 等距重采样后的笔画列表（归一化坐标下 5px 步长，
    // 与 ESP32 的 3px 观感一致，同时控制移动端的每帧绘制点数）
    val prepared = remember(items) {
        items.map { (ch, glyph) -> ch to glyph.strokes.map { resampleStroke(it, 0.005f) } }
    }
    val boundsList = remember(items) {
        items.map { it.second.bounds ?: floatArrayOf(0f, 0f, 1f, 1f) }
    }
    val maxStrokes = remember(prepared) {
        prepared.maxOfOrNull { it.second.size }?.coerceAtLeast(1) ?: 1
    }
    val strokeMs = 420f
    val totalMs = maxStrokes * strokeMs

    // 显式 Compose State 驱动（Animatable.value 在 composition 里读取不会可靠重组）
    var elapsedMs by remember(items) { mutableStateOf(0f) }
    LaunchedEffect(items) {
        val start = android.os.SystemClock.elapsedRealtime()
        while (true) {
            val elapsed = (android.os.SystemClock.elapsedRealtime() - start).toFloat()
            elapsedMs = elapsed.coerceAtMost(totalMs)
            if (elapsed >= totalMs) break
            kotlinx.coroutines.delay(40L) // kTickMs = 40 (25Hz)
        }
        // 结束时不复位，保留最后一帧
    }

    val paper = Color(0xFFF6F1E3)
    val ink = Color(0xFF22201D)
    val hint = Color(0xFF8A7A5C)

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(paper)
            .clip(RoundedCornerShape(if (embedded) 12.dp else 20.dp))
            .clickable(onClick = onDismiss),
        contentAlignment = Alignment.Center
    ) {
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .padding(if (embedded) 10.dp else 16.dp)
        ) {
            val count = prepared.size
            val cols = when {
                count <= 1 -> 1
                count <= 4 -> 2
                else -> 3
            }
            val rows = (count + cols - 1) / cols
            val gap = if (embedded) 8.dp else 10.dp
            val hintHeight = 22.dp
            val cellByWidth = (maxWidth - gap * (cols - 1)) / cols
            val cellByHeight = (maxHeight - hintHeight - gap * (rows - 1)) / rows
            val smaller = if (cellByWidth < cellByHeight) cellByWidth else cellByHeight
            val cell = if (smaller < 48.dp) 48.dp else smaller

            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                val rowsData = prepared.chunked(cols)
                rowsData.forEachIndexed { rowIndex, rowItems ->
                    Row(horizontalArrangement = Arrangement.spacedBy(gap)) {
                        rowItems.forEachIndexed { colIndex, pair ->
                            val index = rowIndex * cols + colIndex
                            GlyphCell(
                                strokes = pair.second,
                                bounds = boundsList[index],
                                drawnStrokes = elapsedMs / strokeMs,
                                cellSize = cell,
                                ink = ink
                            )
                        }
                    }
                    if (rowIndex < rowsData.size - 1) Spacer(Modifier.height(gap))
                }
                Spacer(Modifier.height(6.dp))
                Text(
                    text = "汉字笔顺 · 轻点任意处收起",
                    color = hint,
                    fontSize = 11.sp,
                    textAlign = TextAlign.Center
                )
            }
        }
    }
}

@Composable
private fun GlyphCell(
    strokes: List<List<Pair<Float, Float>>>,
    bounds: FloatArray,
    drawnStrokes: Float,
    cellSize: androidx.compose.ui.unit.Dp,
    ink: Color
) {
    Canvas(modifier = Modifier.size(cellSize)) {
        val side = size.minDimension
        val pad = side * 0.08f
        val inner = side - pad * 2

        // 米字格：外框 + 7px 实/7px 虚的十字与对角
        val dash = PathEffect.dashPathEffect(floatArrayOf(7f, 7f), 0f)
        val grid = Color(0xFF9C8A6A)
        drawRect(color = grid, style = Stroke(width = 2f))
        drawLine(grid, Offset(0f, side / 2), Offset(side, side / 2), 1.5f, pathEffect = dash)
        drawLine(grid, Offset(side / 2, 0f), Offset(side / 2, side), 1.5f, pathEffect = dash)
        drawLine(grid, Offset(0f, 0f), Offset(side, side), 1.5f, pathEffect = dash)
        drawLine(grid, Offset(side, 0f), Offset(0f, side), 1.5f, pathEffect = dash)

        val bx0 = bounds[0]
        val by0 = bounds[1]
        val spanX = (bounds[2] - bx0).coerceAtLeast(0.01f)
        val spanY = (bounds[3] - by0).coerceAtLeast(0.01f)
        val scale = inner / maxOf(spanX, spanY)
        val offX = pad + (inner - spanX * scale) / 2f - bx0 * scale
        val offY = pad + (inner - spanY * scale) / 2f - by0 * scale
        val strokeWidth = side * 0.032f

        for (i in strokes.indices) {
            val strokeProgress = (drawnStrokes - i).coerceIn(0f, 1f)
            if (strokeProgress <= 0f) continue
            val pts = strokes[i]
            if (pts.isEmpty()) continue
            val count = (pts.size * strokeProgress).toInt().coerceAtLeast(1)
            if (pts.size == 1 || count == 1) {
                // 单点笔画（丶等）画墨点，不跳过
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
        val x0 = pts[i - 1].first
        val y0 = pts[i - 1].second
        val x1 = pts[i].first
        val y1 = pts[i].second
        val dx = x1 - x0
        val dy = y1 - y0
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
