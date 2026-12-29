package com.ljs.homecam.motion

import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.max

/** 画面变动检测结果：归一化坐标（左上角原点，0..1） */
data class MotionBox(val l: Float, val t: Float, val r: Float, val b: Float)

/** 变动方框时间线点：ptsUs 为相对变动片段视频起点的微秒 */
data class MotionBoxPoint(val ptsUs: Long, val box: MotionBox)

/**
 * 变动片段构建器（挂在 RecorderEngine 上）：
 *  - 录制中维护最近若干秒已编码的视频/音频样本环形缓冲（从关键帧对齐，不重新编码原视频）；
 *  - 画面变动事件：前 3 秒 + 变动期间 + 后 3 秒，直接从环形缓冲/实时样本封装成临时 mp4；
 *  - 事件结束后交给 MotionClipTranscoder 把方框烧进视频并生成最终文件到 motionDir；
 *  - 原始录像/音频分段完全不受影响。
 */
class MotionClipBuilder(
    private val motionDir: File,
    private val onClipSaved: (File) -> Unit
) {
    companion object {
        private const val TAG = "HomeCamMotion"
        const val PRE_MS = 3000L
        const val POST_MS = 3000L
        private const val MAX_KEEP_US = 12_000_000L
        private const val MOTION_TRANSCODE_BITRATE = 2_000_000
        private val transcodeExec = Executors.newSingleThreadExecutor { r ->
            Thread(r, "hc-motion-transcode").apply { isDaemon = true }
        }
    }

    private data class Sample(val relUs: Long, val data: ByteArray, val flags: Int, val key: Boolean)

    private class EventWriter(
        private val muxer: MediaMuxer,
        private val vTrack: Int,
        private val aTrack: Int,
        private val videoBaseRelUs: Long,
        private val rawFile: File
    ) {
        private var audioBaseRelUs = Long.MIN_VALUE

        fun writeVideo(relUs: Long, flags: Int, data: ByteArray, isKey: Boolean) {
            val pts = (relUs - videoBaseRelUs).coerceAtLeast(0L)
            val bi = MediaCodec.BufferInfo()
            var f = flags and MediaCodec.BUFFER_FLAG_KEY_FRAME
            if (isKey) f = f or MediaCodec.BUFFER_FLAG_KEY_FRAME
            bi.set(0, data.size, pts, f)
            try {
                muxer.writeSampleData(vTrack, ByteBuffer.wrap(data), bi)
            } catch (e: Exception) {
                Log.w(TAG, "event write video err: ${e.message}")
            }
        }

        fun writeAudio(relUs: Long, flags: Int, data: ByteArray) {
            if (aTrack < 0) return
            if (audioBaseRelUs == Long.MIN_VALUE) audioBaseRelUs = relUs
            val pts = (relUs - audioBaseRelUs).coerceAtLeast(0L)
            val bi = MediaCodec.BufferInfo()
            bi.set(0, data.size, pts, flags and 0)
            try {
                muxer.writeSampleData(aTrack, ByteBuffer.wrap(data), bi)
            } catch (e: Exception) {
                Log.w(TAG, "event write audio err: ${e.message}")
            }
        }

        fun close(): File? {
            try {
                muxer.stop()
            } catch (e: Exception) {
                Log.w(TAG, "event muxer.stop err: ${e.message}")
            }
            try {
                muxer.release()
            } catch (_: Exception) {
            }
            return if (rawFile.exists() && rawFile.length() > 2048) rawFile else {
                try {
                    rawFile.delete()
                } catch (_: Exception) {
                }
                null
            }
        }
    }

    private var videoFmt: MediaFormat? = null
    private var audioFmt: MediaFormat? = null
    private val videoRing = ArrayDeque<Sample>()
    private val audioRing = ArrayDeque<Sample>()

    private var writer: EventWriter? = null
    private var eventFinalName = ""
    private var eventRawFile: File? = null
    private var eventVideoStartRelUs = 0L
    private var eventLastMotionRelUs = 0L
    private var eventTimeline = ArrayList<MotionBoxPoint>()
    private var eventBox: MotionBox? = null

    @Synchronized
    fun resetSession() {
        finishEventLocked()
        videoRing.clear()
        audioRing.clear()
        videoFmt = null
        audioFmt = null
    }

    @Synchronized
    fun setVideoFormat(f: MediaFormat) {
        videoFmt = copyFormat(f)
    }

    @Synchronized
    fun setAudioFormat(f: MediaFormat) {
        audioFmt = copyFormat(f)
    }

    private fun copyFormat(f: MediaFormat): MediaFormat {
        val nf = MediaFormat()
        try {
            f.getString(MediaFormat.KEY_MIME)?.let { nf.setString(MediaFormat.KEY_MIME, it) }
        } catch (_: Exception) {
        }
        for (k in arrayOf(
            MediaFormat.KEY_WIDTH, MediaFormat.KEY_HEIGHT,
            MediaFormat.KEY_SAMPLE_RATE, MediaFormat.KEY_CHANNEL_COUNT
        )) {
            try {
                if (f.containsKey(k)) nf.setInteger(k, f.getInteger(k))
            } catch (_: Exception) {
            }
        }
        for (k in arrayOf("csd-0", "csd-1", "csd-2")) {
            try {
                val b = f.getByteBuffer(k) ?: continue
                val d = b.duplicate()
                val arr = ByteArray(d.remaining())
                d.get(arr)
                nf.setByteBuffer(k, ByteBuffer.wrap(arr))
            } catch (_: Exception) {
            }
        }
        return nf
    }

    @Synchronized
    fun onVideoSample(relUs: Long, flags: Int, data: ByteArray, isKey: Boolean) {
        val s = Sample(relUs, data, flags, isKey)
        videoRing.addLast(s)
        trimRingsLocked()
        val w = writer ?: return
        w.writeVideo(relUs, flags, data, isKey)
        if (relUs >= eventLastMotionRelUs + POST_MS * 1000L) {
            finishEventLocked()
        }
    }

    @Synchronized
    fun onAudioSample(relUs: Long, flags: Int, data: ByteArray) {
        val s = Sample(relUs, data, flags, false)
        audioRing.addLast(s)
        trimAudioLocked()
        writer?.writeAudio(relUs, flags, data)
    }

    private fun trimAudioLocked() {
        val firstVideo = videoRing.firstOrNull()?.relUs ?: return
        val minRel = firstVideo - 100_000L
        while (audioRing.size > 1 && audioRing.first().relUs < minRel) audioRing.removeFirst()
    }

    private fun trimRingsLocked() {
        val newest = videoRing.lastOrNull()?.relUs ?: return
        while (videoRing.size > 2 && newest - videoRing.first().relUs > MAX_KEEP_US) {
            var idx = 1
            while (idx < videoRing.size && !videoRing[idx].key) idx++
            if (idx >= videoRing.size) break
            repeat(idx) { videoRing.removeFirst() }
        }
        trimAudioLocked()
    }

    /** 画面变动检测回调（GL 线程）：estRelUs 为会话内时间估算 */
    @Synchronized
    fun onMotionSample(estRelUs: Long, wallMs: Long, motion: Boolean, box: MotionBox?) {
        if (!motion || box == null) return
        val w = writer
        if (w == null) {
            startEventLocked(estRelUs, wallMs, box)
        } else {
            if (estRelUs > eventLastMotionRelUs) eventLastMotionRelUs = estRelUs
            eventBox = box
            val pts = (estRelUs - eventVideoStartRelUs).coerceAtLeast(0L)
            val last = eventTimeline.lastOrNull()
            val moved = last == null ||
                    abs(last.box.l - box.l) > 0.01f || abs(last.box.t - box.t) > 0.01f ||
                    abs(last.box.r - box.r) > 0.01f || abs(last.box.b - box.b) > 0.01f
            if (moved || pts - (last?.ptsUs ?: 0L) > 500_000L) {
                if (eventTimeline.size < 2000) eventTimeline.add(MotionBoxPoint(pts, box))
            } else if (eventTimeline.isNotEmpty()) {
                eventTimeline[eventTimeline.size - 1] = MotionBoxPoint(pts, box)
            }
        }
    }

    private fun startEventLocked(estRelUs: Long, wallMs: Long, box: MotionBox) {
        val vf = videoFmt ?: return
        if (videoRing.isEmpty()) return
        val target = estRelUs - PRE_MS * 1000L
        // 选最接近“变动前 3 秒”的关键帧（不能晚于 target，保证前摇至少 3 秒；没有则取最老关键帧）
        var chosenIndex = -1
        var firstKeyIndex = -1
        var i = 0
        for (s in videoRing) {
            if (s.key) {
                if (firstKeyIndex < 0) firstKeyIndex = i
                if (s.relUs <= target) chosenIndex = i else break
            }
            i++
        }
        if (chosenIndex < 0) chosenIndex = firstKeyIndex
        if (chosenIndex < 0) return
        var startSample: Sample? = null
        var idx = 0
        for (s in videoRing) {
            if (idx == chosenIndex) {
                startSample = s
                break
            }
            idx++
        }
        val start = startSample ?: return
        val startRelUs = start.relUs
        val preVideo = ArrayList<Sample>()
        var collecting = false
        for (s in videoRing) {
            if (s === start) collecting = true
            if (collecting) preVideo.add(s)
        }
        if (preVideo.isEmpty()) return
        eventVideoStartRelUs = startRelUs
        eventLastMotionRelUs = estRelUs
        eventBox = box
        eventTimeline = ArrayList()
        val firstPts = (estRelUs - startRelUs).coerceAtLeast(0L)
        eventTimeline.add(MotionBoxPoint(firstPts, box))
        val clipStartWall = System.currentTimeMillis() - (estRelUs - startRelUs).coerceAtLeast(0L) / 1000L
        val base = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).format(Date(clipStartWall)) + "_motion"
        val finalName = uniqueNameLocked(motionDir, base + ".mp4")
        val rawFile = File(motionDir, ".raw_$finalName")
        try {
            rawFile.delete()
            val mx = MediaMuxer(rawFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val vt = mx.addTrack(copyFormat(vf))
            var at = -1
            val af = audioFmt
            if (af != null) {
                try {
                    at = mx.addTrack(copyFormat(af))
                } catch (_: Exception) {
                    at = -1
                }
            }
            mx.start()
            val ew = EventWriter(mx, vt, at, startRelUs, rawFile)
            writer = ew
            eventFinalName = finalName
            eventRawFile = rawFile
            for (s in preVideo) ew.writeVideo(s.relUs, s.flags, s.data, s.key)
            for (s in audioRing) {
                if (s.relUs >= startRelUs) ew.writeAudio(s.relUs, s.flags, s.data)
            }
            Log.i(TAG, "motion event start clipStartRel=${startRelUs / 1000L}ms pre=${preVideo.size}v final=$finalName")
        } catch (e: Exception) {
            Log.w(TAG, "motion event start err: ${e.message}")
            try {
                rawFile.delete()
            } catch (_: Exception) {
            }
            writer = null
            eventRawFile = null
            eventFinalName = ""
        }
    }

    private fun uniqueNameLocked(dir: File, name: String): String {
        if (!File(dir, name).exists()) return name
        val dot = name.lastIndexOf('.')
        val b = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var n = 2
        while (File(dir, "${b}_$n$ext").exists()) n++
        return "${b}_$n$ext"
    }

    private fun finishEventLocked() {
        val ew = writer ?: return
        writer = null
        val raw = ew.close() ?: return
        val finalName = eventFinalName
        eventFinalName = ""
        eventRawFile = null
        val timeline = ArrayList(eventTimeline)
        eventTimeline = ArrayList()
        if (timeline.isEmpty()) {
            try {
                raw.delete()
            } catch (_: Exception) {
            }
            return
        }
        Log.i(TAG, "motion event raw done: ${raw.name} (${raw.length()}) boxes=${timeline.size}")
        transcodeExec.execute {
            try {
                val outTmp = File(motionDir, ".tmp_$finalName")
                try {
                    outTmp.delete()
                } catch (_: Exception) {
                }
                val ok = try {
                    MotionClipTranscoder.transcode(raw, outTmp, timeline, MOTION_TRANSCODE_BITRATE)
                } catch (e: Exception) {
                    Log.w(TAG, "motion transcode err: ${e.message}")
                    false
                }
                if (ok && outTmp.exists() && outTmp.length() > 1024 && isValidMp4(outTmp)) {
                    val dst = File(motionDir, finalName)
                    if (dst.exists()) dst.delete()
                    if (outTmp.renameTo(dst)) {
                        Log.i(TAG, "motion clip saved(boxed): ${dst.name} (${dst.length()})")
                        try {
                            raw.delete()
                        } catch (_: Exception) {
                        }
                        try {
                            onClipSaved(dst)
                        } catch (_: Exception) {
                        }
                        return@execute
                    }
                }
                try {
                    outTmp.delete()
                } catch (_: Exception) {
                }
                // 转码失败兜底：保留无框变动片段，至少不丢事件
                val fallbackName = if (File(motionDir, finalName).exists()) {
                    val dot = finalName.lastIndexOf('.')
                    val b = if (dot > 0) finalName.substring(0, dot) else finalName
                    val ext = if (dot > 0) finalName.substring(dot) else ""
                    var n = 2
                    while (File(motionDir, "${b}_$n$ext").exists()) n++
                    "${b}_$n$ext"
                } else finalName
                val dst = File(motionDir, fallbackName)
                if (raw.renameTo(dst)) {
                    Log.w(TAG, "motion clip saved(raw fallback): ${dst.name}")
                    try {
                        onClipSaved(dst)
                    } catch (_: Exception) {
                    }
                } else {
                    raw.delete()
                }
            } catch (e: Exception) {
                Log.w(TAG, "motion finalize err: ${e.message}")
            }
        }
    }

    /** 检查 MP4 顶层 box 里是否有 moov 索引（没有 moov 的文件无法播放/拖动） */
    private fun isValidMp4(f: File): Boolean {
        return try {
            java.io.RandomAccessFile(f, "r").use { raf ->
                val len = raf.length()
                var pos = 0L
                val head = ByteArray(16)
                while (pos + 8 <= len) {
                    raf.seek(pos)
                    raf.readFully(head, 0, 8)
                    var size = ((head[0].toLong() and 0xFF) shl 24) or
                            ((head[1].toLong() and 0xFF) shl 16) or
                            ((head[2].toLong() and 0xFF) shl 8) or
                            (head[3].toLong() and 0xFF)
                    val typ = String(head, 4, 4, Charsets.ISO_8859_1)
                    if (typ == "moov") return true
                    if (size == 1L) {
                        raf.readFully(head, 8, 8)
                        size = 0L
                        for (i in 8 until 16) size = (size shl 8) or (head[i].toLong() and 0xFF)
                    } else if (size == 0L) {
                        return false
                    }
                    if (size < 8) return false
                    pos += size
                }
                false
            }
        } catch (_: Exception) {
            false
        }
    }

    @Synchronized
    fun finishActive() {
        finishEventLocked()
    }

    @Synchronized
    fun clearAll() {
        finishEventLocked()
        videoRing.clear()
        audioRing.clear()
    }
}

/**
 * 变动片段转码：把临时 mp4（无框）用硬件解码 -> GL 画方框 -> H.264 重新编码（音频直接复用 AAC），
 * 输出方框已烧进画面的最终 mp4。只在变动事件结束后运行一次，原始录像不受影响。
 */
object MotionClipTranscoder {
    private const val TAG = "HomeCamMotion"

    private data class ASample(val ptsUs: Long, val flags: Int, val data: ByteArray)

    fun transcode(
        raw: File,
        out: File,
        timeline: List<MotionBoxPoint>,
        bitrate: Int = 2_000_000
    ): Boolean {
        var extV: MediaExtractor? = null
        var extA: MediaExtractor? = null
        var dec: MediaCodec? = null
        var enc: MediaCodec? = null
        var mux: MediaMuxer? = null
        var decSt: SurfaceTexture? = null
        var decSurface: Surface? = null
        var encInputSurface: Surface? = null
        var stThread: HandlerThread? = null
        var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
        var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
        var pbuffer: EGLSurface = EGL14.EGL_NO_SURFACE
        var encEgl: EGLSurface = EGL14.EGL_NO_SURFACE
        var texId = 0
        var oesProg = 0
        var colorProg = 0
        try {
            // 先提取音频样本（直接复制 AAC，不重新编码）
            extA = MediaExtractor()
            extA.setDataSource(raw.absolutePath)
            var aIdx = -1
            var aFmt: MediaFormat? = null
            for (i in 0 until extA.trackCount) {
                val f = extA.getTrackFormat(i)
                if (f.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true) {
                    aIdx = i
                    aFmt = f
                    break
                }
            }
            val audioSamples = ArrayList<ASample>()
            if (aIdx >= 0) {
                extA.selectTrack(aIdx)
                val abuf = ByteBuffer.allocate(64 * 1024)
                while (true) {
                    val sz = extA.readSampleData(abuf, 0)
                    if (sz < 0) break
                    val d = ByteArray(sz)
                    abuf.position(0)
                    abuf.get(d)
                    audioSamples.add(ASample(extA.sampleTime, extA.sampleFlags, d))
                    extA.advance()
                }
            }

            if (audioSamples.isEmpty()) aFmt = null

            extV = MediaExtractor()
            extV.setDataSource(raw.absolutePath)
            var vIdx = -1
            var inFmt: MediaFormat? = null
            for (i in 0 until extV.trackCount) {
                val f = extV.getTrackFormat(i)
                if (f.getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true) {
                    vIdx = i
                    inFmt = f
                    break
                }
            }
            if (vIdx < 0 || inFmt == null) return false
            extV.selectTrack(vIdx)
            val vMime = inFmt.getString(MediaFormat.KEY_MIME) ?: return false
            val outW = inFmt.getInteger(MediaFormat.KEY_WIDTH)
            val outH = inFmt.getInteger(MediaFormat.KEY_HEIGHT)
            if (outW <= 0 || outH <= 0) return false

            // ---- EGL / GL ----
            eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            val ver = IntArray(2)
            if (!EGL14.eglInitialize(eglDisplay, ver, 0, ver, 1)) return false
            val cfgAttrs = intArrayOf(
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL_RECORDABLE_ANDROID, 1,
                EGL14.EGL_NONE
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val num = IntArray(1)
            if (!EGL14.eglChooseConfig(eglDisplay, cfgAttrs, 0, configs, 0, 1, num, 0) || num[0] <= 0) return false
            eglContext = EGL14.eglCreateContext(
                eglDisplay, configs[0], EGL14.EGL_NO_CONTEXT,
                intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0
            )
            if (eglContext == EGL14.EGL_NO_CONTEXT) return false
            pbuffer = EGL14.eglCreatePbufferSurface(
                eglDisplay, configs[0],
                intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0
            )
            if (pbuffer == EGL14.EGL_NO_SURFACE) return false
            if (!EGL14.eglMakeCurrent(eglDisplay, pbuffer, pbuffer, eglContext)) return false

            val tex = IntArray(1)
            GLES20.glGenTextures(1, tex, 0)
            texId = tex[0]
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

            stThread = HandlerThread("hc-motion-st").apply { start() }
            val frameLock = Object()
            var frameAvailable = false
            val st = SurfaceTexture(texId)
            decSt = st
            try {
                st.setDefaultBufferSize(outW, outH)
            } catch (_: Exception) {
            }
            st.setOnFrameAvailableListener({
                synchronized(frameLock) {
                    frameAvailable = true
                    frameLock.notifyAll()
                }
            }, Handler(stThread.looper))
            decSurface = Surface(st)

            // ---- 解码器 -> SurfaceTexture ----
            val decFmt = MediaFormat.createVideoFormat(vMime, outW, outH)
            var csd0: ByteArray? = null
            var csd1: ByteArray? = null
            for (k in arrayOf("csd-0", "csd-1", "csd-2")) {
                try {
                    val b = inFmt.getByteBuffer(k) ?: continue
                    val d = b.duplicate()
                    val arr = ByteArray(d.remaining())
                    d.get(arr)
                    if (k == "csd-0") csd0 = arr else if (k == "csd-1") csd1 = arr
                } catch (_: Exception) {
                }
            }
            if (vMime == MediaFormat.MIMETYPE_VIDEO_AVC && csd0 != null && csd1 != null) {
                // MediaExtractor 对 AVC 会拆成 csd-0=SPS、csd-1=PPS；合并成 Annex-B 的 csd-0 才能被解码器正确解析
                val combined = ByteArray(csd0.size + csd1.size)
                System.arraycopy(csd0, 0, combined, 0, csd0.size)
                System.arraycopy(csd1, 0, combined, csd0.size, csd1.size)
                decFmt.setByteBuffer("csd-0", ByteBuffer.wrap(combined))
            } else {
                csd0?.let { decFmt.setByteBuffer("csd-0", ByteBuffer.wrap(it)) }
                csd1?.let { decFmt.setByteBuffer("csd-1", ByteBuffer.wrap(it)) }
            }
            dec = MediaCodec.createDecoderByType(vMime)
            dec.configure(decFmt, decSurface, null, 0)
            dec.start()

            // ---- 编码器（H.264，方框烧进画面）----
            val eFmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, outW, outH)
            eFmt.setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
            )
            eFmt.setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            eFmt.setInteger(MediaFormat.KEY_FRAME_RATE, 30)
            eFmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            try {
                eFmt.setInteger(
                    MediaFormat.KEY_BITRATE_MODE,
                    MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
                )
            } catch (_: Exception) {
            }
            enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            enc.configure(eFmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            encInputSurface = enc.createInputSurface()
            enc.start()
            encEgl = EGL14.eglCreateWindowSurface(
                eglDisplay, configs[0], encInputSurface, intArrayOf(EGL14.EGL_NONE), 0
            )
            if (encEgl == EGL14.EGL_NO_SURFACE) return false

            // ---- shader ----
            oesProg = compileProgram(OES_VERTEX, OES_FRAGMENT)
            colorProg = compileProgram(COLOR_VERTEX, COLOR_FRAGMENT)
            val quadPos = directFloats(floatArrayOf(-1f, -1f, 1f, -1f, 1f, 1f, -1f, 1f))
            val quadTex = directFloats(floatArrayOf(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f))
            val oesPosLoc = GLES20.glGetAttribLocation(oesProg, "aPos")
            val oesTexLoc = GLES20.glGetAttribLocation(oesProg, "aTex")
            val oesTexMatLoc = GLES20.glGetUniformLocation(oesProg, "uTexMat")
            val oesSamplerLoc = GLES20.glGetUniformLocation(oesProg, "sTex")
            val colorPosLoc = GLES20.glGetAttribLocation(colorProg, "aPos")
            val colorLoc = GLES20.glGetUniformLocation(colorProg, "uColor")
            val stMat = FloatArray(16)

            // ---- muxer ----
            mux = MediaMuxer(out.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            var muxerStarted = false
            var vTrack = -1
            var aTrack = -1
            var encFormat: MediaFormat? = null
            val pendingAudio = ArrayDeque<ASample>()
            pendingAudio.addAll(audioSamples)

            fun startMuxerIfReady() {
                if (muxerStarted) return
                val ef = encFormat ?: return
                val m = mux ?: return
                if (aFmt != null) {
                    try {
                        aTrack = m.addTrack(copyFormat(aFmt))
                    } catch (_: Exception) {
                        aTrack = -1
                    }
                }
                vTrack = m.addTrack(copyFormat(ef))
                m.start()
                muxerStarted = true
            }

            fun writeAudio(upToPtsUs: Long, all: Boolean) {
                if (!muxerStarted || aTrack < 0) return
                val m = mux ?: return
                while (pendingAudio.isNotEmpty() && (all || pendingAudio.first().ptsUs <= upToPtsUs)) {
                    val a = pendingAudio.removeFirst()
                    val bi = MediaCodec.BufferInfo()
                    bi.set(0, a.data.size, a.ptsUs.coerceAtLeast(0L), a.flags and 0)
                    try {
                        m.writeSampleData(aTrack, ByteBuffer.wrap(a.data), bi)
                    } catch (e: Exception) {
                        Log.w(TAG, "tx audio write err: ${e.message}")
                    }
                }
            }

            val encInfo = MediaCodec.BufferInfo()
            fun drainEncoder(endOfStream: Boolean) {
                val e = enc ?: return
                val m = mux ?: return
                var idle = 0
                while (true) {
                    val oi = e.dequeueOutputBuffer(encInfo, if (endOfStream) 10_000 else 0)
                    if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        encFormat = copyFormat(e.outputFormat)
                        startMuxerIfReady()
                        continue
                    }
                    if (oi == MediaCodec.INFO_TRY_AGAIN_LATER) {
                        if (!endOfStream) break
                        idle++
                        if (idle > 1000) break
                        continue
                    }
                    if (oi < 0) {
                        if (!endOfStream) break
                        continue
                    }
                    idle = 0
                    val eos = (encInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                    val config = (encInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                    if (!config && encInfo.size > 0) {
                        if (!muxerStarted) {
                            encFormat = copyFormat(e.outputFormat)
                            startMuxerIfReady()
                        }
                        if (muxerStarted && vTrack >= 0) {
                            writeAudio(encInfo.presentationTimeUs, false)
                            val ob = e.getOutputBuffer(oi)
                            if (ob != null) {
                                ob.position(encInfo.offset)
                                ob.limit(encInfo.offset + encInfo.size)
                                try {
                                    m.writeSampleData(vTrack, ob, encInfo)
                                } catch (ex: Exception) {
                                    Log.w(TAG, "tx video write err: ${ex.message}")
                                }
                            }
                        }
                    }
                    e.releaseOutputBuffer(oi, false)
                    if (eos) break
                }
            }

            // ---- 逐帧解码 -> GL(画方框) -> 编码 ----
            val dInfo = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var decodedFrames = 0
            var boxIdx = 0
            var lastBox: MotionBox? = null
            fun boxAt(ptsUs: Long): MotionBox? {
                while (boxIdx < timeline.size && timeline[boxIdx].ptsUs <= ptsUs) {
                    lastBox = timeline[boxIdx].box
                    boxIdx++
                }
                return lastBox
            }

            while (!outputDone) {
                if (!inputDone) {
                    val ii = dec.dequeueInputBuffer(0)
                    if (ii >= 0) {
                        val ib = dec.getInputBuffer(ii)
                        if (ib == null) {
                            dec.queueInputBuffer(ii, 0, 0, 0, 0)
                        } else {
                            ib.clear()
                            val sz = extV.readSampleData(ib, 0)
                            if (sz < 0) {
                                dec.queueInputBuffer(ii, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                val pts = extV.sampleTime
                                val fl = extV.sampleFlags
                                dec.queueInputBuffer(ii, 0, sz, pts, fl)
                                extV.advance()
                            }
                        }
                    }
                }
                val oi = dec.dequeueOutputBuffer(dInfo, 10_000)
                if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) continue
                if (oi == MediaCodec.INFO_TRY_AGAIN_LATER) continue
                if (oi < 0) continue
                val eos = (dInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                if (eos) {
                    try {
                        dec.releaseOutputBuffer(oi, false)
                    } catch (_: Exception) {
                    }
                    outputDone = true
                    break
                }
                val framePtsUs = dInfo.presentationTimeUs
                synchronized(frameLock) { frameAvailable = false }
                dec.releaseOutputBuffer(oi, true)
                var got = false
                synchronized(frameLock) {
                    val t0 = SystemClock.elapsedRealtime()
                    while (!frameAvailable && SystemClock.elapsedRealtime() - t0 < 2000) {
                        try {
                            frameLock.wait(50)
                        } catch (_: InterruptedException) {
                        }
                    }
                    got = frameAvailable
                }
                if (!got) continue
                if (!EGL14.eglMakeCurrent(eglDisplay, encEgl, encEgl, eglContext)) break
                st.updateTexImage()
                st.getTransformMatrix(stMat)
                try {
                    EGLExt.eglPresentationTimeANDROID(eglDisplay, encEgl, framePtsUs * 1000L)
                } catch (_: Exception) {
                }
                GLES20.glViewport(0, 0, outW, outH)
                GLES20.glDisable(GLES20.GL_BLEND)
                GLES20.glDisable(GLES20.GL_SCISSOR_TEST)
                GLES20.glClearColor(0f, 0f, 0f, 1f)
                GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

                GLES20.glUseProgram(oesProg)
                GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
                GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId)
                GLES20.glUniform1i(oesSamplerLoc, 0)
                GLES20.glUniformMatrix4fv(oesTexMatLoc, 1, false, stMat, 0)
                quadPos.position(0)
                GLES20.glVertexAttribPointer(oesPosLoc, 2, GLES20.GL_FLOAT, false, 0, quadPos)
                GLES20.glEnableVertexAttribArray(oesPosLoc)
                quadTex.position(0)
                GLES20.glVertexAttribPointer(oesTexLoc, 2, GLES20.GL_FLOAT, false, 0, quadTex)
                GLES20.glEnableVertexAttribArray(oesTexLoc)
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_FAN, 0, 4)
                GLES20.glDisableVertexAttribArray(oesPosLoc)
                GLES20.glDisableVertexAttribArray(oesTexLoc)

                val box = boxAt(framePtsUs)
                if (box != null) drawBox(colorProg, colorPosLoc, colorLoc, box, outW, outH)

                EGL14.eglSwapBuffers(eglDisplay, encEgl)
                drainEncoder(false)
            }

            // 先收完编码器视频（期间按时间顺序穿插写音频），最后再写剩余音频，保证音视频样本按时间顺序写入
            // （Android 8.1 等老系统的 MediaMuxer 对乱序写入会 stop 失败，导致没有 moov 索引无法播放）
            try {
                enc.signalEndOfInputStream()
            } catch (e: Exception) {
                Log.w(TAG, "tx signalEOS err: ${e.message}")
            }
            drainEncoder(true)
            writeAudio(Long.MAX_VALUE, true)
            var stoppedOk = false
            if (muxerStarted) {
                try {
                    mux.stop()
                    stoppedOk = true
                } catch (e: Exception) {
                    Log.w(TAG, "tx mux stop err: ${e.message}")
                }
                muxerStarted = false
            }
            return stoppedOk && out.exists() && out.length() > 1024
        } catch (e: Exception) {
            Log.w(TAG, "transcode error: ${e.message}")
            return false
        } finally {
            try {
                dec?.stop()
            } catch (_: Exception) {
            }
            try {
                dec?.release()
            } catch (_: Exception) {
            }
            try {
                enc?.stop()
            } catch (_: Exception) {
            }
            try {
                enc?.release()
            } catch (_: Exception) {
            }
            try {
                mux?.release()
            } catch (_: Exception) {
            }
            try {
                extV?.release()
            } catch (_: Exception) {
            }
            try {
                extA?.release()
            } catch (_: Exception) {
            }
            try {
                decSurface?.release()
            } catch (_: Exception) {
            }
            try {
                decSt?.release()
            } catch (_: Exception) {
            }
            try {
                encInputSurface?.release()
            } catch (_: Exception) {
            }
            stThread?.quitSafely()
            if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                try {
                    EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                } catch (_: Exception) {
                }
                if (encEgl != EGL14.EGL_NO_SURFACE) {
                    try {
                        EGL14.eglDestroySurface(eglDisplay, encEgl)
                    } catch (_: Exception) {
                    }
                }
                if (pbuffer != EGL14.EGL_NO_SURFACE) {
                    try {
                        EGL14.eglDestroySurface(eglDisplay, pbuffer)
                    } catch (_: Exception) {
                    }
                }
                if (eglContext != EGL14.EGL_NO_CONTEXT) {
                    try {
                        EGL14.eglDestroyContext(eglDisplay, eglContext)
                    } catch (_: Exception) {
                    }
                }
                try {
                    EGL14.eglTerminate(eglDisplay)
                } catch (_: Exception) {
                }
            }
        }
    }

    private const val EGL_RECORDABLE_ANDROID = 0x3142

    private const val OES_VERTEX = """
        attribute vec4 aPos;
        attribute vec2 aTex;
        uniform mat4 uTexMat;
        varying vec2 vTex;
        void main() {
            gl_Position = aPos;
            vTex = (uTexMat * vec4(aTex, 0.0, 1.0)).xy;
        }
    """
    private const val OES_FRAGMENT = """
        #extension GL_OES_EGL_image_external : require
        precision mediump float;
        varying vec2 vTex;
        uniform samplerExternalOES sTex;
        void main() { gl_FragColor = texture2D(sTex, vTex); }
    """
    private const val COLOR_VERTEX = """
        attribute vec4 aPos;
        void main() { gl_Position = aPos; }
    """
    private const val COLOR_FRAGMENT = """
        precision mediump float;
        uniform vec4 uColor;
        void main() { gl_FragColor = uColor; }
    """

    private fun compileProgram(vs: String, fs: String): Int {
        fun load(type: Int, src: String): Int {
            val s = GLES20.glCreateShader(type)
            GLES20.glShaderSource(s, src)
            GLES20.glCompileShader(s)
            val st = IntArray(1)
            GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, st, 0)
            if (st[0] == 0) throw RuntimeException("shader: " + GLES20.glGetShaderInfoLog(s))
            return s
        }
        val v = load(GLES20.GL_VERTEX_SHADER, vs)
        val f = load(GLES20.GL_FRAGMENT_SHADER, fs)
        val p = GLES20.glCreateProgram()
        GLES20.glAttachShader(p, v)
        GLES20.glAttachShader(p, f)
        GLES20.glLinkProgram(p)
        val st = IntArray(1)
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, st, 0)
        if (st[0] == 0) throw RuntimeException("link: " + GLES20.glGetProgramInfoLog(p))
        GLES20.glDeleteShader(v)
        GLES20.glDeleteShader(f)
        return p
    }

    private fun directFloats(a: FloatArray): FloatBuffer {
        val b = ByteBuffer.allocateDirect(a.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        b.put(a)
        b.position(0)
        return b
    }

    private fun copyFormat(f: MediaFormat): MediaFormat {
        val nf = MediaFormat()
        try {
            f.getString(MediaFormat.KEY_MIME)?.let { nf.setString(MediaFormat.KEY_MIME, it) }
        } catch (_: Exception) {
        }
        for (k in arrayOf(
            MediaFormat.KEY_WIDTH, MediaFormat.KEY_HEIGHT,
            MediaFormat.KEY_SAMPLE_RATE, MediaFormat.KEY_CHANNEL_COUNT
        )) {
            try {
                if (f.containsKey(k)) nf.setInteger(k, f.getInteger(k))
            } catch (_: Exception) {
            }
        }
        for (k in arrayOf("csd-0", "csd-1", "csd-2")) {
            try {
                val b = f.getByteBuffer(k) ?: continue
                val d = b.duplicate()
                val arr = ByteArray(d.remaining())
                d.get(arr)
                nf.setByteBuffer(k, ByteBuffer.wrap(arr))
            } catch (_: Exception) {
            }
        }
        return nf
    }

    private fun drawBox(
        prog: Int,
        posLoc: Int,
        colorLoc: Int,
        box: MotionBox,
        outW: Int,
        outH: Int
    ) {
        val l = box.l.coerceIn(0f, 1f)
        val r = box.r.coerceIn(0f, 1f)
        val t = box.t.coerceIn(0f, 1f)
        val b = box.b.coerceIn(0f, 1f)
        if (r <= l || b <= t) return
        val xL = l * 2f - 1f
        val xR = r * 2f - 1f
        val yT = 1f - t * 2f
        val yB = 1f - b * 2f
        val px = max(4f, outW / 180f)
        val tx = px / outW * 2f
        val ty = px / outH * 2f
        // 边框全部画在框内侧，避免变动区域贴到画面边缘时边框跑到画面外被裁掉
        val xL2 = xL + tx
        val xR2 = xR - tx
        val yT2 = yT - ty
        val yB2 = yB + ty
        val buf = directFloats(
            floatArrayOf(
                // 上边（框内）
                xL, yT, xR, yT, xR, yT2,
                xL, yT, xR, yT2, xL, yT2,
                // 下边（框内）
                xL, yB, xR, yB, xR, yB2,
                xL, yB, xR, yB2, xL, yB2,
                // 左边（框内）
                xL, yB, xL2, yB, xL2, yT,
                xL, yB, xL2, yT, xL, yT,
                // 右边（框内）
                xR2, yB, xR, yB, xR, yT,
                xR2, yB, xR, yT, xR2, yT
            )
        )
        GLES20.glUseProgram(prog)
        GLES20.glUniform4f(colorLoc, 1f, 0.84f, 0.08f, 1f)
        buf.position(0)
        GLES20.glVertexAttribPointer(posLoc, 2, GLES20.GL_FLOAT, false, 0, buf)
        GLES20.glEnableVertexAttribArray(posLoc)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, 24)
        GLES20.glDisableVertexAttribArray(posLoc)
    }
}
