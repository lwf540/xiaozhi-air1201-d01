package com.xiaozhi.ai.data

import android.content.Context
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

/**
 * 离线笔顺数据仓库：解析 assets/hanzi.bin（HZ01 格式）。
 *
 * 二进制布局（小端，来自 ESP32 hanzi_data.h）：
 *   [0..3]   magic 'HZ01'
 *   [4..5]   u16 字数
 *   [6..7]   u16 保留
 *   index    count × { u32 codepoint, u32 recordOffset(绝对偏移) }
 *   record   { u8 strokeCount, u8 reserved, u16 x0,y0,x1,y1,
 *              每笔: u8 pointCount, pointCount × { u16 x, u16 y } }
 * 坐标在 1024×1024 网格，原点左上，y 已翻正，渲染时等比缩放即可。
 */
class HanziStrokeRepository(context: Context) {
    private var buffer: ByteBuffer? = null
    private var count = 0
    private var indexOffset = 0

    data class Glyph(
        val strokes: List<List<Pair<Float, Float>>>, // 归一化 0..1 坐标
        val bounds: FloatArray?                     // x0,y0,x1,y1 归一化
    )

    init {
        try {
            val bytes = context.assets.open("hanzi.bin").use { it.readBytes() }
            val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            val magic = byteArrayOf(bb.get(0), bb.get(1), bb.get(2), bb.get(3))
            if (String(magic, StandardCharsets.US_ASCII) != "HZ01") {
                Log.w(TAG, "hanzi.bin magic 不匹配: ${String(magic, StandardCharsets.US_ASCII)}")
            } else {
                count = java.lang.Short.toUnsignedInt(bb.getShort(4))
                indexOffset = 8
                buffer = bb
                Log.d(TAG, "笔顺包已加载: $count 字, ${bytes.size} 字节")
            }
        } catch (e: Exception) {
            Log.e(TAG, "加载 hanzi.bin 失败", e)
        }
    }

    fun isLoaded(): Boolean = buffer != null && count > 0

    /**
     * 按 Unicode 码点取字。找不到返回 null。
     */
    fun get(codepoint: Int): Glyph? {
        val bb = buffer ?: return null
        // 二分查找 index（按 codepoint 升序）
        var lo = 0
        var hi = count - 1
        var recordOffset = -1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val cp = bb.getInt(indexOffset + mid * 8)
            when {
                cp == codepoint -> {
                    recordOffset = bb.getInt(indexOffset + mid * 8 + 4)
                    break
                }
                cp < codepoint -> lo = mid + 1
                else -> hi = mid - 1
            }
        }
        if (recordOffset < 0 || recordOffset + 10 > bb.limit()) return null
        return try {
            val strokeCount = java.lang.Byte.toUnsignedInt(bb.get(recordOffset))
            val x0 = java.lang.Short.toUnsignedInt(bb.getShort(recordOffset + 2))
            val y0 = java.lang.Short.toUnsignedInt(bb.getShort(recordOffset + 4))
            val x1 = java.lang.Short.toUnsignedInt(bb.getShort(recordOffset + 6))
            val y1 = java.lang.Short.toUnsignedInt(bb.getShort(recordOffset + 8))
            var p = recordOffset + 10
            val strokes = ArrayList<List<Pair<Float, Float>>>(strokeCount)
            repeat(strokeCount) {
                if (p >= bb.limit()) return@repeat
                val pointCount = java.lang.Byte.toUnsignedInt(bb.get(p))
                p++
                val points = ArrayList<Pair<Float, Float>>(pointCount)
                repeat(pointCount) {
                    if (p + 3 >= bb.limit()) return@repeat
                    val x = java.lang.Short.toUnsignedInt(bb.getShort(p))
                    val y = java.lang.Short.toUnsignedInt(bb.getShort(p + 2))
                    p += 4
                    points.add(x / 1024f to y / 1024f)
                }
                if (points.isNotEmpty()) strokes.add(points)
            }
            Glyph(
                strokes = strokes,
                bounds = floatArrayOf(x0 / 1024f, y0 / 1024f, x1 / 1024f, y1 / 1024f)
            )
        } catch (e: Exception) {
            Log.w(TAG, "解析字形 U+${Integer.toHexString(codepoint)} 失败", e)
            null
        }
    }

    /** MCP 工具 self.hanzi.show 的选字结果：保留顺序、最多 9 字、记录被跳过的字。 */
    data class Selection(
        val glyphs: List<Pair<Char, Glyph>>,
        val skipped: String
    )

    /**
     * 对齐 ESP32 HanziView::Show：从**工具传入的目标字**里按出现顺序取字，
     * 不去重（「人人」就写两个格子）、最多 limit 个，字库没有的字记入 skipped。
     * 不再从 TTS 回答文本取字——那是「问的字与显示的字不匹配」的根因。
     */
    fun select(text: String, limit: Int = 9): Selection {
        val out = ArrayList<Pair<Char, Glyph>>(limit)
        val skipped = StringBuilder()
        for (ch in text) {
            val cp = ch.code
            if (ch == '\n' || ch == '\r' || ch == ' ' || cp < 0x3400 || cp > 0x9FFF) continue
            val g = get(cp)
            if (g == null || g.strokes.isEmpty()) {
                skipped.append(ch)
                continue
            }
            if (out.size >= limit) {
                skipped.append(ch)
                continue
            }
            out.add(ch to g)
        }
        return Selection(out, skipped.toString())
    }

    /** 兼容旧调用：按出现顺序去重取前 limit 个。 */
    fun glyphsFor(text: String, limit: Int = 6): List<Pair<Char, Glyph>> {
        val out = ArrayList<Pair<Char, Glyph>>(limit)
        val seen = HashSet<Int>()
        for (ch in text) {
            val cp = ch.code
            if (cp < 0x3400 || cp > 0x9FFF) continue
            if (!seen.add(cp)) continue
            val g = get(cp) ?: continue
            if (g.strokes.isEmpty()) continue
            out.add(ch to g)
            if (out.size >= limit) break
        }
        return out
    }

    /** 取字符串中首个可动画的汉字字形（兼容旧调用）。 */
    fun firstGlyph(text: String): Glyph? = glyphsFor(text, 1).firstOrNull()?.second

    companion object {
        private const val TAG = "HanziStrokeRepo"
    }
}
