package com.ljs.homecam.audio

import android.util.Log
import java.io.Closeable
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * 查看端纯 DSP 音频增强（只在内存处理，不改任何缓存/录像文件，无 AI 模型）：
 *   100Hz 高通去低频轰鸣 → 4 秒滑动最小值估计底噪 → 噪声门 + 自动增益（人声拉到正常响度、静音段压低）
 *   → 平滑增益包络 + 软限幅防削波。
 * 关闭「人声增强」时直通原声，不做任何处理；输入输出采样率一致，不做重采样。
 */
class AudioPipeline(inputRate: Int, enabled: Boolean) : Closeable {
    companion object {
        private const val TARGET_RMS = 0.16f
        private const val MAX_GAIN = 60f
        private const val MIN_GAIN = 0.4f
        private const val GATE_FACTOR = 2.0f
        private const val GATE_FLOOR = 0.0015f
        private const val QUIET_GAIN = 0.2f
        private const val HP_HZ = 100.0
        private const val NOISE_WINDOW_FRAMES = 400
    }

    private var enabled = enabled
    private val frameLen = maxOf(1, inputRate / 100)
    private val hpAlpha: Float
    private val frameBuf = FloatArray(frameLen)
    private var frameFill = 0
    private var hpX1 = 0f
    private var hpY1 = 0f
    private val noiseRing = FloatArray(NOISE_WINDOW_FRAMES)
    private var noiseCount = 0
    private var noiseIdx = 0
    private var gain = 2.0f
    private var prevGain = 2.0f
    private var logFrames = 0
    private var logInSum = 0.0
    private var logOutSum = 0.0
    private var logGainSum = 0.0

    init {
        val rc = 1.0 / (2.0 * Math.PI * HP_HZ)
        val dt = 1.0 / inputRate.coerceAtLeast(1)
        hpAlpha = (rc / (rc + dt)).toFloat()
    }

    fun isEnabled(): Boolean = enabled

    @Synchronized
    fun setEnabled(on: Boolean) {
        if (enabled == on) return
        enabled = on
        resetState()
    }

    @Synchronized
    fun reset() {
        resetState()
    }

    private fun resetState() {
        frameFill = 0
        hpX1 = 0f
        hpY1 = 0f
        noiseCount = 0
        noiseIdx = 0
        gain = 2.0f
        prevGain = 2.0f
        logFrames = 0
        logInSum = 0.0
        logOutSum = 0.0
        logGainSum = 0.0
    }

    @Synchronized
    fun process(pcm: ByteArray, off: Int, len: Int): ByteArray {
        val totalBytes = len - (len % 2)
        if (totalBytes <= 0) return ByteArray(0)
        if (!enabled) return pcm.copyOfRange(off, off + totalBytes)
        val nSamples = totalBytes / 2
        val outFrames = (frameFill + nSamples) / frameLen
        val out = ByteArray(outFrames * frameLen * 2)
        var outPos = 0
        var p = off
        var remaining = nSamples
        while (remaining > 0) {
            val take = minOf(frameLen - frameFill, remaining)
            for (i in 0 until take) {
                val s = ((pcm[p].toInt() and 0xFF) or (pcm[p + 1].toInt() shl 8)).toShort().toInt()
                p += 2
                val x = s / 32768f
                val y = hpAlpha * (hpY1 + x - hpX1)
                hpX1 = x
                hpY1 = y
                frameBuf[frameFill + i] = y
            }
            frameFill += take
            remaining -= take
            if (frameFill == frameLen) {
                processFrame()
                for (i in 0 until frameLen) {
                    var v = (frameBuf[i] * 32767f).roundToInt()
                    if (v > 32767) v = 32767 else if (v < -32768) v = -32768
                    out[outPos] = (v and 0xFF).toByte()
                    out[outPos + 1] = ((v shr 8) and 0xFF).toByte()
                    outPos += 2
                }
                frameFill = 0
            }
        }
        return out
    }

    private fun processFrame() {
        var sum = 0.0
        for (i in 0 until frameLen) {
            val x = frameBuf[i].toDouble()
            sum += x * x
        }
        val rms = sqrt(sum / frameLen).toFloat()

        noiseRing[noiseIdx] = rms
        noiseIdx = (noiseIdx + 1) % NOISE_WINDOW_FRAMES
        if (noiseCount < NOISE_WINDOW_FRAMES) noiseCount++
        var nf = Float.MAX_VALUE
        for (i in 0 until noiseCount) {
            val v = noiseRing[i]
            if (v < nf) nf = v
        }
        val gate = maxOf(nf * GATE_FACTOR, GATE_FLOOR)
        val speech = rms >= gate
        if (speech) {
            val desired = (TARGET_RMS / maxOf(rms, 1e-6f)).coerceIn(MIN_GAIN, MAX_GAIN)
            val coeff = if (desired > gain) 0.35f else 0.04f
            gain += (desired - gain) * coeff
        } else {
            gain += (QUIET_GAIN - gain) * 0.22f
        }

        val g0 = prevGain
        val g1 = gain
        val dg = (g1 - g0) / (frameLen - 1).coerceAtLeast(1)
        var g = g0
        var outSum = 0.0
        for (i in 0 until frameLen) {
            val y = softClip(frameBuf[i] * g)
            frameBuf[i] = y
            outSum += (y * y).toDouble()
            g += dg
        }
        prevGain = g1

        logFrames++
        logInSum += rms.toDouble() * rms
        logOutSum += outSum / frameLen
        logGainSum += g1
        if (logFrames >= 500) {
            val inRms = sqrt(logInSum / logFrames)
            val outRms = sqrt(logOutSum / logFrames)
            Log.i(
                "HomeCamAudio",
                String.format(
                    java.util.Locale.US,
                    "DSP enhancer: inRms=%.4f outRms=%.4f avgGain=%.1f",
                    inRms, outRms, logGainSum / logFrames
                )
            )
            logFrames = 0
            logInSum = 0.0
            logOutSum = 0.0
            logGainSum = 0.0
        }
    }

    private fun softClip(v: Float): Float {
        val a = if (v < 0f) -v else v
        if (a <= 0.75f) return v
        val over = (a - 0.75f) / 0.23f
        val y = 0.75f + 0.23f * tanh(over)
        return if (v < 0f) -y else y
    }

    @Synchronized
    override fun close() {
    }
}
