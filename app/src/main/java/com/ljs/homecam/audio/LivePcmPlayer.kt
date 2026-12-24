package com.ljs.homecam.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.SystemClock
import java.io.BufferedInputStream
import java.net.HttpURLConnection
import java.net.URL

/** 实时音频流播放：连录制端 /live.pcm → AudioPipeline（纯 DSP 自动增益/降噪或原声直通）→ AudioTrack（按源采样率） */
class LivePcmPlayer(
    private val urlStr: String,
    private val enhanced: Boolean,
    private val onState: (String) -> Unit,
    private val onKbps: (Int) -> Unit,
    private val onConnected: () -> Unit
) {
    @Volatile private var running = false
    private var thread: Thread? = null
    private var conn: HttpURLConnection? = null

    fun start() {
        if (running) return
        running = true
        val t = Thread({ loop() }, "hc-live-pcm")
        t.isDaemon = true
        thread = t
        t.start()
    }

    fun stop() {
        running = false
        try {
            conn?.disconnect()
        } catch (_: Exception) {
        }
        conn = null
        thread?.interrupt()
        thread = null
    }

    private fun loop() {
        var track: AudioTrack? = null
        var pipeline: AudioPipeline? = null
        try {
            val c = URL(urlStr).openConnection() as HttpURLConnection
            conn = c
            c.connectTimeout = 12000
            c.readTimeout = 15000
            c.setRequestProperty("Connection", "close")
            val code = c.responseCode
            if (code != 200) {
                onState(
                    if (code == 503) "录制端当前没有在录制（HTTP 503）"
                    else "录制端返回 HTTP $code"
                )
                return
            }
            val ct = c.contentType ?: ""
            val rate = Regex("rate=(\\d+)").find(ct)?.groupValues?.get(1)?.toIntOrNull() ?: 22050
            val pipe = AudioPipeline(rate, enhanced)
            pipeline = pipe
            if (!running) return
            val minBuf = AudioTrack.getMinBufferSize(
                rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT
            )
            val tr = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(rate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(maxOf(minBuf * 2, 12288))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            track = tr
            tr.play()
            if (running) onConnected()
            val inp = BufferedInputStream(c.inputStream, 32768)
            val readBuf = ByteArray(8192)
            var carry = 0
            var bytesWin = 0L
            var winStart = SystemClock.elapsedRealtime()
            while (running) {
                val n = inp.read(readBuf, carry, readBuf.size - carry)
                if (n < 0) break
                val total = carry + n
                bytesWin += n
                val usable = total - (total % 2)
                if (usable > 0) {
                    val out = pipe.process(readBuf, 0, usable)
                    var off = 0
                    while (off < out.size && running) {
                        val w = tr.write(out, off, out.size - off)
                        if (w <= 0) break
                        off += w
                    }
                }
                carry = total - usable
                if (carry == 1) readBuf[0] = readBuf[usable]
                val now = SystemClock.elapsedRealtime()
                if (now - winStart >= 1000) {
                    onKbps((bytesWin * 8 / maxOf(now - winStart, 1L)).toInt())
                    bytesWin = 0
                    winStart = now
                }
            }
            if (running) onState("连接已断开，点「重新连接」")
        } catch (e: Exception) {
            if (running) onState("连接失败: ${e.message}\n$urlStr\n点「重新连接」")
        } finally {
            try {
                track?.stop()
            } catch (_: Exception) {
            }
            try {
                track?.release()
            } catch (_: Exception) {
            }
            try {
                pipeline?.close()
            } catch (_: Exception) {
            }
            try {
                conn?.disconnect()
            } catch (_: Exception) {
            }
            conn = null
        }
    }
}
