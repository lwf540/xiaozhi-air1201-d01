package com.xiaozhi.ai.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import com.xiaozhi.ai.data.HanziStrokeRepository

/**
 * 汉字笔顺动画覆盖层。
 * 逐笔绘制，写完保留最后一帧（不清空）；点击任意处收起。
 *
 * @param glyph 字形数据（来自 HanziStrokeRepository）
 * @param onDismiss 点击收起回调
 */
@Composable
fun HanziStrokeAnimation(
    glyph: HanziStrokeRepository.Glyph,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    val progress = remember(glyph) { Animatable(0f) }

    LaunchedEffect(glyph) {
        progress.animateTo(
            targetValue = 1f,
            animationSpec = tween(durationMillis = (glyph.strokes.size * 550).coerceAtLeast(900))
        )
        // 动画结束后保留最后一帧，不复位
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Color(0xCC000000))
            .clickable(onClick = onDismiss),
        contentAlignment = Alignment.Center
    ) {
        Box(
            modifier = Modifier
                .size(280.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(Color(0xFFF7F3EA))
                .padding(20.dp),
            contentAlignment = Alignment.Center
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val sizePx = size.minDimension
                val pad = sizePx * 0.06f
                val inner = sizePx - pad * 2
                val b = glyph.bounds ?: floatArrayOf(0f, 0f, 1f, 1f)
                val bx0 = b[0]; val by0 = b[1]; val bx1 = b[2]; val by1 = b[3]
                val spanX = (bx1 - bx0).coerceAtLeast(0.01f)
                val spanY = (by1 - by0).coerceAtLeast(0.01f)
                val scale = inner / maxOf(spanX, spanY)

                val total = glyph.strokes.size
                val drawnStrokes = progress.value * total

                for (i in 0 until total) {
                    val strokeProgress = (drawnStrokes - i).coerceIn(0f, 1f)
                    if (strokeProgress <= 0f) continue
                    val pts = glyph.strokes[i]
                    if (pts.size < 2) continue
                    val path = Path()
                    val count = (pts.size * strokeProgress).toInt().coerceAtLeast(2)
                    pts.take(count).forEachIndexed { idx, (x, y) ->
                        val px = pad + (x - bx0) * scale
                        val py = pad + (y - by0) * scale
                        if (idx == 0) path.moveTo(px, py) else path.lineTo(px, py)
                    }
                    drawPath(
                        path = path,
                        color = Color(0xFF1A1A1A),
                        style = Stroke(width = sizePx * 0.035f)
                    )
                }
            }
        }
    }
}
