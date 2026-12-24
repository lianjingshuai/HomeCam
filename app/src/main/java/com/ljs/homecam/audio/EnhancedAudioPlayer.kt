package com.ljs.homecam.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Handler
import android.os.Looper
import java.io.File

/**
 * 历史纯音频（m4a）播放器：MediaExtractor + MediaCodec 解 AAC 成 PCM →
 * AudioPipeline（自动增益 + 降噪 / 原声直通）→ AudioTrack（按源采样率）。
 * 只读取本地临时缓存副本，不改动电脑/手机上的原文件。
 */
class EnhancedAudioPlayer(
    private val file: File,
    enhanced: Boolean,
    private val listener: Listener
) {
    interface Listener {
        fun onPreparing(message: String)
        fun onPlaying(message: String)
        fun onCompleted()
        fun onError(message: String)
    }

    private val main = Handler(Looper.getMainLooper())
    private val lock = Object()

    @Volatile private var running = true
    @Volatile private var wantPlay = true
    @Volatile private var completed = false
    @Volatile private var durationMs = 0
    @Volatile private var baseMs = 0L
    @Volatile private var headBaseFrames = 0L
    @Volatile private var enhancedWanted = enhanced
    @Volatile private var trackRate = 48000
    @Volatile private var track: AudioTrack? = null
    @Volatile private var sessionId = 0
    private var seekPendingMs = -1L

    private fun post(f: () -> Unit) {
        main.post { if (running) f() }
    }

    fun start() {
        val t = Thread({ runLoop() }, "hc-audio-play")
        t.isDaemon = true
        t.start()
    }

    fun getDurationMs(): Int = durationMs

    fun getPositionMs(): Int {
        if (completed) return durationMs
        val tr = track ?: return baseMs.toInt()
        return try {
            val head = tr.playbackHeadPosition.toLong() and 0xFFFFFFFFL
            val delta = (head - headBaseFrames).coerceAtLeast(0)
            var p = baseMs + delta * 1000L / trackRate.coerceAtLeast(1)
            if (durationMs > 0 && p > durationMs) p = durationMs.toLong()
            p.toInt()
        } catch (_: Exception) {
            baseMs.toInt()
        }
    }

    fun isPlaying(): Boolean = running && wantPlay && !completed && track != null

    fun getAudioSessionId(): Int = sessionId

    fun play() {
        synchronized(lock) {
            if (completed) {
                seekPendingMs = 0
                completed = false
            }
            wantPlay = true
            lock.notifyAll()
        }
        try {
            track?.play()
        } catch (_: Exception) {
        }
    }

    fun pause() {
        synchronized(lock) {
            wantPlay = false
            lock.notifyAll()
        }
        try {
            track?.pause()
        } catch (_: Exception) {
        }
    }

    fun seekTo(ms: Int) {
        synchronized(lock) {
            val t = ms.coerceAtLeast(0).toLong()
            seekPendingMs = if (durationMs > 0) minOf(t, (durationMs - 1).coerceAtLeast(0).toLong()) else t
            completed = false
            lock.notifyAll()
        }
    }

    fun setEnhanced(on: Boolean) {
        enhancedWanted = on
        synchronized(lock) { lock.notifyAll() }
    }

    fun release() {
        running = false
        synchronized(lock) { lock.notifyAll() }
        try {
            track?.pause()
        } catch (_: Exception) {
        }
    }

    private fun stateText(): String {
        return if (!enhancedWanted) "原声播放" else "人声增强播放（自动放大 + 降噪）"
    }

    private fun runLoop() {
        var extractor: MediaExtractor? = null
        var codec: MediaCodec? = null
        var tr: AudioTrack? = null
        var pipe: AudioPipeline? = null
        var inputDone = false
        var outputDone = false
        var channels = 1
        try {
            extractor = MediaExtractor()
            extractor.setDataSource(file.absolutePath)
            var trackIndex = -1
            var fmt: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: ""
                if (mime.startsWith("audio/")) {
                    trackIndex = i
                    fmt = f
                    break
                }
            }
            if (trackIndex < 0 || fmt == null) {
                post { listener.onError("文件里没有音频轨道") }
                return
            }
            extractor.selectTrack(trackIndex)
            val sampleRate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            channels = if (fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            } else 1
            val durUs = if (fmt.containsKey(MediaFormat.KEY_DURATION)) {
                try {
                    fmt.getLong(MediaFormat.KEY_DURATION)
                } catch (_: Exception) {
                    0L
                }
            } else 0L
            durationMs = (durUs / 1000L).toInt()
            val mime = fmt.getString(MediaFormat.KEY_MIME)!!
            post { listener.onPreparing("准备播放…") }
            val p = AudioPipeline(sampleRate, enhancedWanted)
            pipe = p
            trackRate = sampleRate.coerceAtLeast(1)
            if (!running) return
            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(fmt, null, null, 0)
            codec.start()
            val minBuf = AudioTrack.getMinBufferSize(
                trackRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT
            )
            val t = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(trackRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(maxOf(minBuf * 2, 16384))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            tr = t
            track = t
            sessionId = t.audioSessionId
            val info = MediaCodec.BufferInfo()
            var framesWritten = 0L
            if (wantPlay) {
                try {
                    t.play()
                } catch (_: Exception) {
                }
            }
            post { listener.onPlaying(stateText()) }

            while (running) {
                val wantEnhanced = enhancedWanted
                if (p.isEnabled() != wantEnhanced) {
                    p.setEnabled(wantEnhanced)
                    post { listener.onPlaying(stateText()) }
                }
                var seekTarget = -1L
                synchronized(lock) {
                    if (seekPendingMs >= 0) {
                        seekTarget = seekPendingMs
                        seekPendingMs = -1
                    }
                }
                if (seekTarget >= 0) {
                    try {
                        t.pause()
                    } catch (_: Exception) {
                    }
                    try {
                        t.flush()
                    } catch (_: Exception) {
                    }
                    try {
                        codec.flush()
                    } catch (_: Exception) {
                    }
                    extractor.seekTo(seekTarget * 1000L, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                    p.reset()
                    val actualUs = extractor.sampleTime
                    baseMs = if (actualUs > 0) actualUs / 1000L else seekTarget
                    headBaseFrames = t.playbackHeadPosition.toLong() and 0xFFFFFFFFL
                    framesWritten = 0
                    inputDone = false
                    outputDone = false
                    completed = false
                    if (wantPlay) {
                        try {
                            t.play()
                        } catch (_: Exception) {
                        }
                    }
                    post { listener.onPlaying(stateText()) }
                }
                if (!wantPlay) {
                    try {
                        if (t.playState == AudioTrack.PLAYSTATE_PLAYING) t.pause()
                    } catch (_: Exception) {
                    }
                    synchronized(lock) {
                        if (running && !wantPlay && seekPendingMs < 0) {
                            try {
                                lock.wait(40)
                            } catch (_: InterruptedException) {
                            }
                        }
                    }
                    continue
                }
                try {
                    if (t.playState != AudioTrack.PLAYSTATE_PLAYING) t.play()
                } catch (_: Exception) {
                }
                if (outputDone) {
                    val head = t.playbackHeadPosition.toLong() and 0xFFFFFFFFL
                    val played = head - headBaseFrames
                    if (played >= framesWritten) {
                        completed = true
                        post { listener.onCompleted() }
                        synchronized(lock) {
                            while (running && completed && seekPendingMs < 0) {
                                try {
                                    lock.wait(100)
                                } catch (_: InterruptedException) {
                                }
                            }
                        }
                        if (!running) break
                        continue
                    }
                    try {
                        Thread.sleep(15)
                    } catch (_: InterruptedException) {
                    }
                    continue
                }

                if (!inputDone) {
                    val idx = codec.dequeueInputBuffer(10_000)
                    if (idx >= 0) {
                        val ib = codec.getInputBuffer(idx)
                        if (ib == null) {
                            inputDone = true
                        } else {
                            ib.clear()
                            val size = extractor.readSampleData(ib, 0)
                            if (size < 0) {
                                codec.queueInputBuffer(idx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                val pts = extractor.sampleTime
                                codec.queueInputBuffer(idx, 0, size, pts, 0)
                                extractor.advance()
                            }
                        }
                    }
                }
                val oi = codec.dequeueOutputBuffer(info, 10_000)
                if (oi >= 0) {
                    val ob = codec.getOutputBuffer(oi)
                    var pcm: ByteArray? = null
                    if (info.size > 0 && ob != null) {
                        ob.position(info.offset)
                        ob.limit(info.offset + info.size)
                        pcm = ByteArray(info.size)
                        ob.get(pcm)
                    }
                    val eos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                    codec.releaseOutputBuffer(oi, false)
                    if (pcm != null && pcm.isNotEmpty()) {
                        val mono = if (channels > 1) downmix(pcm, channels) else pcm
                        val outPcm = p.process(mono, 0, mono.size)
                        if (outPcm.isNotEmpty()) {
                            var off = 0
                            var aborted = false
                            while (off < outPcm.size && running && !aborted) {
                                if (seekPendingMs >= 0) {
                                    aborted = true
                                    break
                                }
                                if (!wantPlay) {
                                    synchronized(lock) {
                                        if (running && !wantPlay && seekPendingMs < 0) {
                                            try {
                                                lock.wait(30)
                                            } catch (_: InterruptedException) {
                                            }
                                        }
                                    }
                                    continue
                                }
                                val w = t.write(outPcm, off, outPcm.size - off, AudioTrack.WRITE_NON_BLOCKING)
                                if (w > 0) {
                                    off += w
                                } else {
                                    try {
                                        Thread.sleep(4)
                                    } catch (_: InterruptedException) {
                                    }
                                }
                            }
                            if (off > 0) framesWritten += (off / 2).toLong()
                        }
                    }
                    if (eos) outputDone = true
                }
            }
        } catch (e: Exception) {
            if (running) post { listener.onError("播放失败: ${e.message}") }
        } finally {
            track = null
            try {
                tr?.pause()
            } catch (_: Exception) {
            }
            try {
                tr?.flush()
            } catch (_: Exception) {
            }
            try {
                tr?.release()
            } catch (_: Exception) {
            }
            try {
                codec?.stop()
            } catch (_: Exception) {
            }
            try {
                codec?.release()
            } catch (_: Exception) {
            }
            try {
                pipe?.close()
            } catch (_: Exception) {
            }
            try {
                extractor?.release()
            } catch (_: Exception) {
            }
        }
    }

    private fun downmix(src: ByteArray, channels: Int): ByteArray {
        val frameBytes = 2 * channels
        val frames = src.size / frameBytes
        val out = ByteArray(frames * 2)
        var p = 0
        var o = 0
        for (f in 0 until frames) {
            var sum = 0
            for (c in 0 until channels) {
                val s = ((src[p].toInt() and 0xFF) or (src[p + 1].toInt() shl 8)).toShort().toInt()
                sum += s
                p += 2
            }
            val avg = sum / channels
            out[o++] = (avg and 0xFF).toByte()
            out[o++] = ((avg shr 8) and 0xFF).toByte()
        }
        return out
    }
}
