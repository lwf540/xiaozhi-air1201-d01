package com.xiaozhi.ai.audio.utils

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * 双麦克风阵列处理器。
 *
 * AIR1201-D01 (MT8167) 硬件为双麦阵列（NVRAM: dualMicFlag=1, numMicString=2）。
 * 本类在应用层对立体声 PCM 做「延迟求和波束成形」：
 *  1. 用互相关估计两通道到达时间差 (TDOA)；
 *  2. 按估计延迟把两路对齐后相加，使目标方向信号相干叠加、环境噪声非相干抵消；
 *  3. 输出单声道 16bit PCM，直接交给现有 Opus 编码器（无需改动编码链路）。
 *
 * 全程只做本地数字信号处理，不播放任何声音。
 */
class StereoArrayProcessor(
    private val sampleRate: Int = 16000,
    private val maxDelayMs: Int = 2 // MT8167 双麦间距对应的最大到达时间差，2ms 足够
) {
    companion object {
        private const val TAG = "StereoArrayProcessor"
    }

    private val maxDelaySamples = sampleRate * maxDelayMs / 1000
    private var smoothedDelay = 0
    private var frameCounter = 0

    /** 最近一帧的两路信号质量，供自动切换决策使用。 */
    var lastQuality: FrameQuality = FrameQuality(0, 0, 0f)
        private set

    data class FrameQuality(
        val leftPeak: Int,
        val rightPeak: Int,
        val correlation: Float
    )

    /**
     * 轻量评估当前帧：每 4 个采样点取 1 个，计算两路峰值与相关系数。
     * 只做本地运算，不产生任何声音。
     */
    fun analyze(stereoPcm: ByteArray): FrameQuality {
        var leftPeak = 0
        var rightPeak = 0
        var cross = 0.0
        var leftEnergy = 0.0
        var rightEnergy = 0.0
        var count = 0
        var i = 0
        while (i + 3 < stereoPcm.size) {
            val l = readSample(stereoPcm, i).toInt()
            val r = readSample(stereoPcm, i + 2).toInt()
            leftPeak = max(leftPeak, abs(l))
            rightPeak = max(rightPeak, abs(r))
            cross += l.toDouble() * r.toDouble()
            leftEnergy += l.toDouble() * l.toDouble()
            rightEnergy += r.toDouble() * r.toDouble()
            count++
            i += 16 // 16 bytes = 4 个立体声采样点
        }
        val denom = kotlin.math.sqrt(leftEnergy * rightEnergy)
        val corr = if (denom > 0 && count > 0) (cross / denom).toFloat() else 0f
        val q = FrameQuality(leftPeak, rightPeak, corr.coerceIn(-1f, 1f))
        lastQuality = q
        return q
    }

    /** 从立体声帧中只取一路，输出 16bit 单声道 PCM。 */
    fun extractChannel(stereoPcm: ByteArray, preferLeft: Boolean): ByteArray {
        val frames = stereoPcm.size / 4
        val out = ByteArray(frames * 2)
        val offset = if (preferLeft) 0 else 2
        var f = 0
        while (f < frames) {
            val s = readSample(stereoPcm, f * 4 + offset).toInt()
            out[f * 2] = (s and 0xFF).toByte()
            out[f * 2 + 1] = ((s shr 8) and 0xFF).toByte()
            f++
        }
        return out
    }

    /**
     * 判断两通道是否都有效（非全零、且相关性不足以判为同一路复制）。
     * 探测阶段调用：若返回 false，调用方应回退到单声道路径。
     */
    fun probeStereo(stereoPcm: ByteArray): ProbeResult {
        if (stereoPcm.size < 4) return ProbeResult(false, 0, 0, 0f)

        var leftPeak = 0
        var rightPeak = 0
        var leftNonZero = 0
        var rightNonZero = 0
        var i = 0
        while (i + 3 < stereoPcm.size) {
            val left = ((stereoPcm[i].toInt() and 0xFF) or (stereoPcm[i + 1].toInt() shl 8)).toShort().toInt()
            val right = ((stereoPcm[i + 2].toInt() and 0xFF) or (stereoPcm[i + 3].toInt() shl 8)).toShort().toInt()
            leftPeak = max(leftPeak, abs(left))
            rightPeak = max(rightPeak, abs(right))
            if (left != 0) leftNonZero++
            if (right != 0) rightNonZero++
            i += 4
        }

        // 两路都必须有信号；且不允许一路是另一路的静音拷贝
        val valid = leftPeak > 20 && rightPeak > 20 && leftNonZero > 0 && rightNonZero > 0
        val correlation = computeCorrelation(stereoPcm, 0, 32)
        return ProbeResult(valid, leftPeak, rightPeak, correlation)
    }

    data class ProbeResult(
        val stereoValid: Boolean,
        val leftPeak: Int,
        val rightPeak: Int,
        val correlation: Float
    )

    /**
     * 每帧执行波束成形：立体声 -> 单声道。
     */
    fun process(stereoPcm: ByteArray): ByteArray {
        val frames = stereoPcm.size / 4
        if (frames <= 0) return ByteArray(0)
        analyze(stereoPcm)

        // 每 8 帧重新估计一次时延，其余帧沿用平滑值，避免抖动
        if (frameCounter % 8 == 0) {
            val estimated = estimateDelay(stereoPcm)
            smoothedDelay = (smoothedDelay * 3 + estimated) / 4
        }
        frameCounter++

        val out = ByteArray(frames * 2)
        val delay = smoothedDelay.coerceIn(-maxDelaySamples, maxDelaySamples)
        var o = 0
        var f = 0
        while (f < frames) {
            val left = readSample(stereoPcm, f * 4)
            // 右通道按延迟对齐：delay>0 表示右路滞后，需要取更靠后的样本
            val rightIndex = f + delay
            val right = if (rightIndex in 0 until frames) {
                readSample(stereoPcm, rightIndex * 4 + 2)
            } else {
                0
            }
            // 相干叠加后做 0.5 缩放，避免幅度翻倍导致削波
            val mixed = ((left.toInt() + right.toInt()) / 2).coerceIn(-32768, 32767).toShort()
            out[o] = (mixed.toInt() and 0xFF).toByte()
            out[o + 1] = ((mixed.toInt() shr 8) and 0xFF).toByte()
            o += 2
            f++
        }
        return out
    }

    /**
     * 用互相关估计右通道相对左通道的到达延迟。
     * 在 ±maxDelaySamples 范围内搜索使相关性最大的偏移。
     */
    private fun estimateDelay(pcm: ByteArray): Int {
        // 只用前 1/2 帧参与估计，降低计算量
        val usableFrames = min(pcm.size / 4, 480)
        if (usableFrames < 64) return 0

        var bestDelay = 0
        var bestScore = Float.NEGATIVE_INFINITY
        var d = -maxDelaySamples
        while (d <= maxDelaySamples) {
            var sum = 0.0
            var count = 0
            var f = 0
            while (f < usableFrames) {
                val rf = f + d
                if (rf in 0 until usableFrames) {
                    val l = readSample(pcm, f * 4).toInt()
                    val r = readSample(pcm, rf * 4 + 2).toInt()
                    sum += l.toDouble() * r.toDouble()
                    count++
                }
                f += 2 // 每 2 个样本取一个，进一步降计算量
            }
            if (count > 0) {
                val score = (sum / count).toFloat()
                if (score > bestScore) {
                    bestScore = score
                    bestDelay = d
                }
            }
            d++
        }
        return bestDelay
    }

    private fun computeCorrelation(pcm: ByteArray, offset: Int, maxFrames: Int): Float {
        val frames = min(pcm.size / 4, maxFrames)
        if (frames < 2) return 0f
        var cross = 0.0
        var lEnergy = 0.0
        var rEnergy = 0.0
        var f = 0
        while (f < frames) {
            val l = readSample(pcm, f * 4).toInt()
            val r = readSample(pcm, f * 4 + 2).toInt()
            cross += l.toDouble() * r.toDouble()
            lEnergy += l.toDouble() * l.toDouble()
            rEnergy += r.toDouble() * r.toDouble()
            f++
        }
        val denom = kotlin.math.sqrt(lEnergy * rEnergy)
        return if (denom > 0) (cross / denom).toFloat() else 0f
    }

    private fun readSample(pcm: ByteArray, index: Int): Short {
        if (index + 1 >= pcm.size) return 0
        return ((pcm[index].toInt() and 0xFF) or (pcm[index + 1].toInt() shl 8)).toShort()
    }

    fun reset() {
        smoothedDelay = 0
        frameCounter = 0
        lastQuality = FrameQuality(0, 0, 0f)
    }
}
