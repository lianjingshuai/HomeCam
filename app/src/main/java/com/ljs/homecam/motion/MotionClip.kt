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
 *  - 画面变动事件：前 3 秒 + 变动期间 + 后 3 秒，直接从环形缓冲/实时样本封装成 mp4；
 *  - 最后一次变动后 9 秒没有新变动才结束事件（9 秒内再动会合并），但片段只保存到最后一次变动后 3 秒；
 *  - 持续变动时单个片段最长约 60 秒，到下一个关键帧无缝切分成新片段（不重合、不丢画面），避免临时文件无限增长；
 *  - 直接把原始变动片段保存到 motionDir（不转码、不画框，保留原画质和原声）；
 *  - 原始录像/音频分段完全不受影响。
 */
class MotionClipBuilder(
    private val motionDir: File,
    private val onClipSaved: (File) -> Unit
) {
    companion object {
        private const val TAG = "HomeCamMotion"
        const val PRE_MS = 3000L
        /** 片段结尾保留的变动后余量 */
        const val POST_MS = 3000L
        /** 最后一次变动后多久没有新变动才结束事件（期间再动则继续同一片段） */
        const val END_GAP_MS = 9000L
        /** 持续变动时单个片段的最长时长，达到后在下一个关键帧处切分 */
        const val MAX_CLIP_MS = 60_000L
        private const val CONTINUE_MOTION_WINDOW_US = 1_000_000L
        private const val MAX_KEEP_US = 12_000_000L
        /** 事件等待期样本硬上限：视频异常停流时防止 pending 无限增长 */
        private const val MAX_PENDING_SAMPLES = 4096
    }

    private data class Sample(val relUs: Long, val data: ByteArray, val flags: Int, val key: Boolean)
    private data class PendingSample(val relUs: Long, val video: Boolean, val data: ByteArray, val flags: Int, val key: Boolean)

    private class EventWriter(
        private val muxer: MediaMuxer,
        private val vTrack: Int,
        private val aTrack: Int,
        private val videoBaseRelUs: Long,
        private val rawFile: File
    ) {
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
            // 音频与视频共用同一个时间基准（片段起点关键帧），避免切分后音轨从当前到达点重新归零造成音画偏移
            val pts = (relUs - videoBaseRelUs).coerceAtLeast(0L)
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
    private val pending = ArrayList<PendingSample>()

    private var writer: EventWriter? = null
    private var eventFinalName = ""
    private var eventRawFile: File? = null
    private var eventVideoStartRelUs = 0L
    private var eventLastMotionRelUs = 0L
    /** 当前已到达视频样本的最新时间戳；音频输出常超前于视频，超前部分先暂存等视频追上再写，保证切分点音画对齐 */
    private var videoFrontRelUs = 0L
    private var eventTimeline = ArrayList<MotionBoxPoint>()
    private var eventBox: MotionBox? = null

    @Synchronized
    fun resetSession() {
        finishEventLocked()
        pending.clear()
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
        videoFrontRelUs = relUs
        val s = Sample(relUs, data, flags, isKey)
        videoRing.addLast(s)
        trimRingsLocked()
        if (writer != null) {
            // 持续变动达到最长时长：在关键帧处收尾当前片段并立即用该关键帧开启下一段，首尾相接不重合
            if (isKey && relUs - eventVideoStartRelUs >= MAX_CLIP_MS * 1000L &&
                relUs - eventLastMotionRelUs <= CONTINUE_MOTION_WINDOW_US) {
                // 先把不晚于切分点 S 的样本写入旧片段；超前的音频留在 pending 里归到新片段
                flushPendingLocked(relUs)
                rotateEventLocked(relUs)
            }
            pending.add(PendingSample(relUs, true, data, flags, isKey))
            flushPendingLocked()
            if (relUs >= eventLastMotionRelUs + END_GAP_MS * 1000L) {
                finishEventLocked()
            }
        }
    }

    @Synchronized
    fun onAudioSample(relUs: Long, flags: Int, data: ByteArray) {
        val s = Sample(relUs, data, flags, false)
        audioRing.addLast(s)
        trimAudioLocked()
        val w = writer
        if (w != null) {
            if (relUs >= eventVideoStartRelUs) {
                pending.add(PendingSample(relUs, false, data, flags, false))
                flushPendingLocked()
            }
            if (writer != null && pending.size > MAX_PENDING_SAMPLES) {
                finishEventLocked()
            }
        }
    }

    /**
     * 只写入「最后一次变动 + POST_MS（3 秒）」以内、且时间戳不晚于 [maxRelUs]（默认当前视频前沿）的样本；
     * 超前的音频和等待 9 秒期间的尾部样本先暂存在 pending 里（有硬上限），
     * 期间又有变动则一并写入继续同一片段，没有变动到 END_GAP_MS 结束事件时丢弃 pending，
     * 片段正好截止到最后一次变动后 3 秒。
     */
    private fun flushPendingLocked(maxRelUs: Long = videoFrontRelUs) {
        val w = writer
        if (w == null) {
            pending.clear()
            return
        }
        if (pending.isEmpty()) return
        val cutoff = minOf(eventLastMotionRelUs + POST_MS * 1000L, maxRelUs)
        val ready = ArrayList<PendingSample>()
        val it = pending.iterator()
        while (it.hasNext()) {
            val p = it.next()
            if (p.relUs <= cutoff) {
                ready.add(p)
                it.remove()
            }
        }
        if (ready.isEmpty()) return
        ready.sortWith(compareBy<PendingSample> { it.relUs }.thenBy { if (it.video) 0 else 1 })
        for (p in ready) {
            if (p.video) w.writeVideo(p.relUs, p.flags, p.data, p.key)
            else w.writeAudio(p.relUs, p.flags, p.data)
        }
    }

    private fun trimAudioLocked() {
        val newestAudio = audioRing.lastOrNull()?.relUs
        if (newestAudio != null) {
            // 按音频自身最新时间兜底裁剪：即使视频编码停流，音频环也不会无限增长
            val minKeep = newestAudio - MAX_KEEP_US - 500_000L
            while (audioRing.size > 1 && audioRing.first().relUs < minKeep) audioRing.removeFirst()
        }
        val firstVideo = videoRing.firstOrNull()?.relUs ?: return
        val minRel = firstVideo - 100_000L
        while (audioRing.size > 1 && audioRing.first().relUs < minRel) audioRing.removeFirst()
    }

    private fun trimRingsLocked() {
        val newest = videoRing.lastOrNull()?.relUs ?: return
        while (videoRing.size > 2 && newest - videoRing.first().relUs > MAX_KEEP_US) {
            var idx = 1
            while (idx < videoRing.size && !videoRing[idx].key) idx++
            if (idx >= videoRing.size) {
                // 关键帧异常缺失时按时间硬裁剪，保证环形缓冲有界
                videoRing.removeFirst()
            } else {
                repeat(idx) { videoRing.removeFirst() }
            }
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
            flushPendingLocked()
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
        pending.clear()
        eventVideoStartRelUs = startRelUs
        eventLastMotionRelUs = estRelUs
        eventBox = box
        eventTimeline = ArrayList()
        val firstPts = (estRelUs - startRelUs).coerceAtLeast(0L)
        eventTimeline.add(MotionBoxPoint(firstPts, box))
        val clipStartWall = System.currentTimeMillis() - (estRelUs - startRelUs).coerceAtLeast(0L) / 1000L
        if (!openEventWriterLocked(startRelUs, clipStartWall)) return
        val ew = writer ?: return
        for (s in preVideo) ew.writeVideo(s.relUs, s.flags, s.data, s.key)
        videoFrontRelUs = preVideo.last().relUs
        val cutoff = eventLastMotionRelUs + POST_MS * 1000L
        for (s in audioRing) {
            if (s.relUs < startRelUs) continue
            if (s.relUs <= videoFrontRelUs && s.relUs <= cutoff) {
                ew.writeAudio(s.relUs, s.flags, s.data)
            } else {
                pending.add(PendingSample(s.relUs, false, s.data, s.flags, false))
            }
        }
        flushPendingLocked()
        Log.i(TAG, "motion event start clipStartRel=${startRelUs / 1000L}ms pre=${preVideo.size}v final=$eventFinalName")
    }

    private fun openEventWriterLocked(startRelUs: Long, clipStartWall: Long): Boolean {
        val vf = videoFmt ?: return false
        val base = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).format(Date(clipStartWall)) + "_motion"
        val finalName = uniqueNameLocked(motionDir, base + ".mp4")
        val rawFile = File(motionDir, ".raw_$finalName")
        return try {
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
            writer = EventWriter(mx, vt, at, startRelUs, rawFile)
            eventFinalName = finalName
            eventRawFile = rawFile
            true
        } catch (e: Exception) {
            Log.w(TAG, "motion writer open err: ${e.message}")
            try {
                rawFile.delete()
            } catch (_: Exception) {
            }
            writer = null
            eventRawFile = null
            eventFinalName = ""
            false
        }
    }

    /** 持续变动切分：关闭并保存当前片段，从 newStartRelUs 的关键帧开始一个紧接的新片段 */
    private fun rotateEventLocked(newStartRelUs: Long) {
        val old = writer ?: return
        writer = null
        // 不 clear pending：晚于切分点的超前音频留在其中，随后写入新片段并对齐到同一个时间基准
        val oldRaw = old.close()
        val oldName = eventFinalName
        eventFinalName = ""
        eventRawFile = null
        saveRawClipLocked(oldRaw, oldName)
        eventVideoStartRelUs = newStartRelUs
        if (eventLastMotionRelUs < newStartRelUs) eventLastMotionRelUs = newStartRelUs
        eventBox = null
        eventTimeline = ArrayList()
        eventTimeline.add(MotionBoxPoint(0L, MotionBox(0f, 0f, 1f, 1f)))
        if (openEventWriterLocked(newStartRelUs, System.currentTimeMillis())) {
            Log.i(TAG, "motion event rotate startRel=${newStartRelUs / 1000L}ms final=$eventFinalName")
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
        // 先把「最后变动 + 3 秒」以内且不晚于视频前沿的待写样本写入（避免片段被强制收尾时音轨比画面长出尾巴）
        flushPendingLocked(videoFrontRelUs)
        writer = null
        pending.clear()
        val raw = ew.close()
        val finalName = eventFinalName
        eventFinalName = ""
        eventRawFile = null
        eventTimeline = ArrayList()
        eventBox = null
        saveRawClipLocked(raw, finalName)
    }

    private fun saveRawClipLocked(raw: File?, finalName: String) {
        if (raw == null || finalName.isEmpty()) return
        try {
            if (!raw.exists() || raw.length() <= 1024 || !isValidMp4(raw)) {
                Log.w(TAG, "motion raw invalid: ${raw.name} (${raw.length()})")
                raw.delete()
                return
            }
            var dstName = finalName
            if (File(motionDir, dstName).exists()) {
                val dot = dstName.lastIndexOf('.')
                val b = if (dot > 0) dstName.substring(0, dot) else dstName
                val ext = if (dot > 0) dstName.substring(dot) else ""
                var n = 2
                while (File(motionDir, "${b}_$n$ext").exists()) n++
                dstName = "${b}_$n$ext"
            }
            val dst = File(motionDir, dstName)
            if (raw.renameTo(dst)) {
                Log.i(TAG, "motion clip saved(raw): ${dst.name} (${dst.length()})")
                try {
                    onClipSaved(dst)
                } catch (_: Exception) {
                }
            } else {
                raw.delete()
            }
        } catch (e: Exception) {
            Log.w(TAG, "motion finalize err: ${e.message}")
            try {
                raw.delete()
            } catch (_: Exception) {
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

    /** 关闭变动检测时调用：丢弃正在录制中的未完成事件和环形缓冲，不生成新片段 */
    @Synchronized
    fun abortAndClear() {
        val ew = writer
        writer = null
        pending.clear()
        eventFinalName = ""
        eventRawFile = null
        eventTimeline = ArrayList()
        eventBox = null
        if (ew != null) {
            val raw = ew.close()
            try {
                raw?.delete()
            } catch (_: Exception) {
            }
        }
        videoRing.clear()
        audioRing.clear()
    }
}
