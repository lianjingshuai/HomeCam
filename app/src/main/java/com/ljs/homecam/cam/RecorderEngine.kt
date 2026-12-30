package com.ljs.homecam.cam

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLUtils
import android.opengl.Matrix
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.util.Range
import android.view.Surface
import com.ljs.homecam.Prefs
import com.ljs.homecam.motion.MotionBox
import com.ljs.homecam.motion.MotionClipBuilder
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 录制端录制引擎：
 *  Camera2 -> SurfaceTexture(OES) -> GL(画时间水印) -> MediaCodec H.264(1080x1920@30) + AAC -> MediaMuxer
 *  - 每 60 秒切成一个 mp4 文件
 *  - 切换前后摄像头不打断录制
 *  - GL 线程同时把画面缩成小图 JPEG 供 /live.mjpg 实时查看
 */
class RecorderEngine(
    private val ctx: Context,
    private val videoDir: File,
    private val audioDir: File,
    private val onSegmentSaved: (File, Long) -> Unit,
    private val onAudioSegmentSaved: (File, Long, Boolean) -> Unit,
    private val audioOnly: Boolean = false,
    motionDir: File? = null,
    onMotionClipSaved: (File) -> Unit = {}
) {
    fun isAudioOnly(): Boolean = audioOnly

    @Volatile var motionEnabled: Boolean = Prefs.motionEnabled(ctx)
        private set

    fun setMotionEnabled(on: Boolean) {
        if (motionEnabled == on) return
        motionEnabled = on
        motionResetRequested = true
        if (!on) {
            encHandler.post {
                if (!motionEnabled) {
                    try {
                        motionBuilder?.abortAndClear()
                    } catch (_: Exception) {
                    }
                }
            }
        }
    }

    private val motionBuilder: MotionClipBuilder? = if (!audioOnly && motionDir != null) {
        try {
            motionDir.mkdirs()
        } catch (_: Exception) {
        }
        MotionClipBuilder(motionDir, onMotionClipSaved)
    } else null

    companion object {
        private const val TAG = "HomeCamRec"
        const val VW = 1080
        const val VH = 1920
        private const val LIVE_W = 288
        private const val LIVE_H = 512
        private const val MOTION_W = 54
        private const val MOTION_H = 96
        private const val MOTION_GX = 9
        private const val MOTION_GY = 16
        private const val MOTION_INTERVAL_MS = 180L
        private const val EGL_RECORDABLE_ANDROID = 0x3142
        private const val WM_W = 344
        private const val WM_H = 50
        // 省流量（原标准）：600kbps / 关键帧 4 秒
        private const val SAVER_HEVC_BITRATE = 600_000
        private const val SAVER_AVC_BITRATE = 600_000
        private const val SAVER_IFRAME_SEC = 4
        // 标准（默认，中间档）：HEVC 1.5Mbps / AVC 2.5Mbps，关键帧 2 秒
        // 码率足够覆盖运动画面、减少拖影，文件比全高清小约 35%–40%
        private const val STD_HEVC_BITRATE = 1_500_000
        private const val STD_AVC_BITRATE = 2_500_000
        private const val STD_IFRAME_SEC = 2
        // 全高清：1080x1920@30 高码率 + 关键帧 2 秒（约 19–30MB/分钟）
        private const val FHD_HEVC_BITRATE = 2_500_000
        private const val FHD_AVC_BITRATE = 4_000_000
        private const val FHD_IFRAME_SEC = 2
        /** 本次进程中 HEVC 封装失败过（MediaMuxer 不接受 HEVC 轨）：之后直接用 AVC，避免反复重试 */
        @Volatile private var hevcBroken = false
    }

    interface Listener {
        fun onStateChanged()
    }

    @Volatile var listener: Listener? = null

    // ---------- 状态（任意线程可读） ----------
    @Volatile var recording = false; private set
    @Volatile var sessionStartMs = 0L; private set
    @Volatile var segmentStartMs = 0L; private set
    @Volatile var facingFront = Prefs.cameraFront(ctx); private set
    @Volatile var lastError = ""; private set
    @Volatile var videoCodecName = ""; private set
    @Volatile var camStreamW = 1920; private set
    @Volatile var camStreamH = 1080; private set
    @Volatile private var frameRotDeg = 90

    // ---------- 实时 JPEG（供 MJPEG 服务） ----------
    private val liveLock = java.lang.Object()
    private var liveJpeg: ByteArray? = null
    private var liveSeq = 0L
    @Volatile private var liveClients = 0
    @Volatile private var liveErrorPub = ""

    fun addLiveClient() {
        liveClients++
    }

    fun removeLiveClient() {
        if (liveClients > 0) liveClients--
    }

    fun liveWatchers(): Int = liveClients
    fun liveStats(): Pair<Long, String> = synchronized(liveLock) { Pair(liveSeq, liveErrorPub) }

    fun awaitLiveFrame(afterSeq: Long, timeoutMs: Long): Pair<Long, ByteArray?> {
        synchronized(liveLock) {
            var remain = timeoutMs
            while (liveSeq == afterSeq && remain > 0) {
                val t0 = SystemClock.elapsedRealtime()
                try {
                    liveLock.wait(remain)
                } catch (_: InterruptedException) {
                }
                remain -= (SystemClock.elapsedRealtime() - t0)
            }
            return if (liveSeq != afterSeq) Pair(liveSeq, liveJpeg) else Pair(afterSeq, null)
        }
    }

    // ---------- 实时音频（供 /live.pcm：24kHz 单声道 16bit PCM，48kHz 原始 PCM 两两平均降采样） ----------
    private val liveAudioLock = java.lang.Object()
    private val liveAudioBuf = ByteArray(64 * 1024)
    private var liveAudioWritePos = 0L
    private var liveDownBuf = ByteArray(4096)
    @Volatile private var liveAudioClients = 0

    fun addLiveAudioClient() {
        liveAudioClients++
    }

    fun removeLiveAudioClient() {
        if (liveAudioClients > 0) liveAudioClients--
    }

    fun liveAudioWatchers(): Int = liveAudioClients

    fun liveAudioPosition(): Long = synchronized(liveAudioLock) { liveAudioWritePos }

    /** 从绝对位置 pos 之后取实时 PCM（最多 maxLen 字节）；没有新数据时最多等 timeoutMs */
    fun awaitLiveAudio(afterPos: Long, maxLen: Int, timeoutMs: Long): Pair<Long, ByteArray?> {
        synchronized(liveAudioLock) {
            var remain = timeoutMs
            while (liveAudioWritePos <= afterPos && remain > 0 && !released) {
                val t0 = SystemClock.elapsedRealtime()
                try {
                    liveAudioLock.wait(remain)
                } catch (_: InterruptedException) {
                }
                remain -= (SystemClock.elapsedRealtime() - t0)
            }
            if (liveAudioWritePos <= afterPos) return Pair(afterPos, null)
            var pos = afterPos
            val oldest = (liveAudioWritePos - liveAudioBuf.size).coerceAtLeast(0)
            if (pos < oldest) pos = oldest
            val n = minOf((liveAudioWritePos - pos).toInt(), maxLen)
            val out = ByteArray(n)
            val idx = (pos % liveAudioBuf.size).toInt()
            val first = minOf(n, liveAudioBuf.size - idx)
            System.arraycopy(liveAudioBuf, idx, out, 0, first)
            if (first < n) System.arraycopy(liveAudioBuf, 0, out, first, n - first)
            return Pair(pos + n, out)
        }
    }

    // ---------- 实时视频（复用录像编码器输出，供 /live.h264 低延迟 30fps 流） ----------
    class LiveVideoPacket(val type: Int, val ptsUs: Long, val flags: Int, val data: ByteArray) {
        companion object {
            const val TYPE_FORMAT = 1
            const val TYPE_FRAME = 2
            const val FLAG_KEY = 1
        }
    }

    class LiveVideoClient {
        internal val lock = java.lang.Object()
        internal val queue = ArrayDeque<LiveVideoPacket>()
        internal var queuedBytes = 0
        internal var closed = false
        @Volatile internal var expectKey = true
    }

    private val liveVideoLock = java.lang.Object()
    private val liveVideoClients = ArrayList<LiveVideoClient>()
    @Volatile private var liveVideoClientCount = 0
    private var liveVideoConfigBytes: ByteArray? = null
    private var liveVideoFmtReadyInSeg = false

    fun liveVideoWatchers(): Int = liveVideoClientCount

    fun subscribeLiveVideo(): LiveVideoClient {
        val c = LiveVideoClient()
        synchronized(liveVideoLock) {
            liveVideoClients.add(c)
            liveVideoClientCount = liveVideoClients.size
            val cfg = liveVideoConfigBytes
            if (liveVideoFmtReadyInSeg && cfg != null) enqueueVideoFormatLocked(c, cfg)
        }
        // 让编码器尽快出一个关键帧，新加入的查看端不用等 4 秒关键帧间隔
        requestSyncFrame()
        return c
    }

    fun unsubscribeLiveVideo(c: LiveVideoClient) {
        synchronized(liveVideoLock) {
            liveVideoClients.remove(c)
            liveVideoClientCount = liveVideoClients.size
        }
        synchronized(c.lock) {
            c.closed = true
            c.queue.clear()
            c.queuedBytes = 0
            c.lock.notifyAll()
        }
    }

    fun isLiveVideoClosed(c: LiveVideoClient): Boolean = synchronized(c.lock) { c.closed }

    fun awaitLiveVideo(c: LiveVideoClient, timeoutMs: Long): LiveVideoPacket? {
        synchronized(c.lock) {
            if (c.queue.isEmpty() && !c.closed) {
                try {
                    c.lock.wait(timeoutMs)
                } catch (_: InterruptedException) {
                }
            }
            if (c.queue.isNotEmpty()) {
                val p = c.queue.removeFirst()
                c.queuedBytes -= p.data.size
                return p
            }
            return null
        }
    }

    private fun enqueueVideoFormatLocked(c: LiveVideoClient, cfg: ByteArray) {
        synchronized(c.lock) {
            if (c.closed) return
            c.queue.clear()
            c.queue.add(LiveVideoPacket(LiveVideoPacket.TYPE_FORMAT, 0L, 0, cfg))
            c.queuedBytes = cfg.size
            c.expectKey = true
            c.lock.notifyAll()
        }
    }

    private fun serializeVideoFormat(format: MediaFormat): ByteArray? {
        return try {
            val mime = format.getString(MediaFormat.KEY_MIME) ?: return null
            val w = try {
                format.getInteger(MediaFormat.KEY_WIDTH)
            } catch (_: Exception) {
                VW
            }
            val h = try {
                format.getInteger(MediaFormat.KEY_HEIGHT)
            } catch (_: Exception) {
                VH
            }
            val csds = ArrayList<ByteArray>()
            for (k in arrayOf("csd-0", "csd-1", "csd-2")) {
                val b = try {
                    format.getByteBuffer(k)
                } catch (_: Exception) {
                    null
                } ?: continue
                val d = b.duplicate()
                val arr = ByteArray(d.remaining())
                d.get(arr)
                if (arr.isNotEmpty()) csds.add(arr)
            }
            val mimeBytes = mime.toByteArray(Charsets.UTF_8)
            val out = ByteBuffer.allocate(2 + mimeBytes.size + 8 + 1 + csds.sumOf { 4 + it.size })
            out.putShort(mimeBytes.size.toShort())
            out.put(mimeBytes)
            out.putInt(w)
            out.putInt(h)
            out.put(csds.size.toByte())
            for (cs in csds) {
                out.putInt(cs.size)
                out.put(cs)
            }
            out.array()
        } catch (_: Exception) {
            null
        }
    }

    private fun publishLiveVideoFormat(format: MediaFormat) {
        val cfg = serializeVideoFormat(format) ?: return
        var hasClients = false
        synchronized(liveVideoLock) {
            liveVideoConfigBytes = cfg
            liveVideoFmtReadyInSeg = true
            if (liveVideoClients.isNotEmpty()) {
                hasClients = true
                for (c in liveVideoClients) enqueueVideoFormatLocked(c, cfg)
            }
        }
        if (hasClients) requestSyncFrame()
    }

    private fun publishLiveVideoFrame(ptsUs: Long, isKey: Boolean, data: ByteArray) {
        if (liveVideoClientCount <= 0) return
        var needKey = false
        synchronized(liveVideoLock) {
            if (liveVideoClients.isEmpty()) return
            val pkt = LiveVideoPacket(
                LiveVideoPacket.TYPE_FRAME, ptsUs,
                if (isKey) LiveVideoPacket.FLAG_KEY else 0, data
            )
            for (c in liveVideoClients) {
                if (c.expectKey) {
                    if (!isKey) continue
                    c.expectKey = false
                }
                var overflow = false
                synchronized(c.lock) {
                    if (!c.closed) {
                        c.queue.add(pkt)
                        c.queuedBytes += data.size
                        if (c.queuedBytes > 3 * 1024 * 1024 || c.queue.size > 240) overflow = true
                        c.lock.notifyAll()
                    }
                }
                if (overflow) {
                    // 查看端太慢：丢掉积压，从下一个关键帧重新开始，避免延迟越积越大
                    c.expectKey = true
                    val cfg = liveVideoConfigBytes
                    if (cfg != null) enqueueVideoFormatLocked(c, cfg)
                    needKey = true
                }
            }
        }
        if (needKey) requestSyncFrame()
    }

    private fun requestSyncFrame() {
        try {
            videoCodec?.setParameters(Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            })
        } catch (_: Exception) {
        }
    }

    // ---------- 线程 ----------
    private val camThread = HandlerThread("hc-cam").apply { start() }
    private val glThread = HandlerThread("hc-gl").apply { start() }
    private val encThread = HandlerThread("hc-enc").apply { start() }
    private val camHandler = Handler(camThread.looper)
    private val glHandler = Handler(glThread.looper)
    private val encHandler = Handler(encThread.looper)
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile private var released = false
    private var started = false

    // ---------- Camera2 ----------
    @Volatile private var cameraDevice: CameraDevice? = null
    @Volatile private var captureSession: CameraCaptureSession? = null
    private var aeFpsRange: Range<Int>? = null
    private var afSupported = false
    private var nrMode: Int? = null

    // ---------- GL ----------
    private var glInited = false
    private var eglDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext = EGL14.EGL_NO_CONTEXT
    private var eglConfig: EGLConfig? = null
    private var pbufferSurface = EGL14.EGL_NO_SURFACE
    private var encEglSurface = EGL14.EGL_NO_SURFACE
    private var prevEglSurface = EGL14.EGL_NO_SURFACE
    private var camTexId = 0
    private var wmTexId = 0
    private var liveTexId = 0
    private var liveFbo = 0
    private var liveBuf: ByteBuffer? = null
    private var camProg = 0
    private var wmProg = 0
    private var camPosLoc = 0
    private var camTexLoc = 0
    private var camPosMatLoc = 0
    private var camTexMatLoc = 0
    private var camSamplerLoc = 0
    private var wmPosLoc = 0
    private var wmTexLoc = 0
    private var wmPosMatLoc = 0
    private var wmSamplerLoc = 0
    private var wmTexMatLoc = 0
    private val identityMat = FloatArray(16).also { Matrix.setIdentityM(it, 0) }
    @Volatile private var inputSurfaceTexture: SurfaceTexture? = null
    @Volatile private var inputSurface: Surface? = null
    private val stMatrix = FloatArray(16)
    private var lastWmSec = -1L
    private var lastLiveMs = 0L
    private var framePending = false
    private val powerManager by lazy { ctx.getSystemService(Context.POWER_SERVICE) as PowerManager }
    private var screenCheckAt = 0L
    private var screenInteractive = true
    @Volatile private var lastFrameAtMs = 0L
    private var cameraOpenInFlight = false
    private var cameraOpenAttemptAt = 0L
    private var cameraGen = 0
    private val frameWatchdog = object : Runnable {
        override fun run() {
            try {
                if (!released) {
                    val now = SystemClock.elapsedRealtime()
                    if (recording && cameraDevice == null) {
                        // 相机被其他应用（如微信视频通话）抢走后没回来：自己定期重开，避免一直黑屏
                        if (!cameraOpenInFlight || now - cameraOpenAttemptAt > 12000) {
                            Log.w(TAG, "cameraDevice null -> reopen")
                            lastError = "摄像头被其他应用占用，自动重试中…"
                            notifyState()
                            lastFrameAtMs = now
                            openCamera()
                        }
                    } else if (recording && cameraDevice != null && lastFrameAtMs > 0 && now - lastFrameAtMs > 15000) {
                        Log.w(TAG, "no frames for ${now - lastFrameAtMs}ms -> reopen camera")
                        lastError = "摄像头无画面，自动重启中…"
                        notifyState()
                        closeCamera()
                        lastFrameAtMs = now
                        openCamera()
                    }
                }
            } catch (_: Exception) {
            }
            if (!released) {
                try {
                    camHandler.postDelayed(this, 5000)
                } catch (_: Exception) {
                }
            }
        }
    }

    private val quadPosBuf: FloatBuffer = directFloats(floatArrayOf(-1f, -1f, 1f, -1f, 1f, 1f, -1f, 1f))
    private val quadTexBuf: FloatBuffer = directFloats(floatArrayOf(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f))
    private val wmPosBuf: FloatBuffer
    private val wmTexBuf: FloatBuffer = directFloats(floatArrayOf(0f, 1f, 1f, 1f, 1f, 0f, 0f, 0f))

    private fun directFloats(a: FloatArray): FloatBuffer {
        val b = ByteBuffer.allocateDirect(a.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        b.put(a)
        b.position(0)
        return b
    }

    init {
        // 小号水印：左下角，离左 26px、离底 26px（1080x1920 内容坐标系）
        val l = -1f + 2f * 26f / VW
        val r = -1f + 2f * (26f + WM_W) / VW
        val b = -1f + 2f * 26f / VH
        val t = -1f + 2f * (26f + WM_H) / VH
        wmPosBuf = directFloats(floatArrayOf(l, b, r, b, r, t, l, t))
    }

    // ---------- 对外接口 ----------

    /** 启动 GL + 摄像头预览（不自动录制，需再调 startRecording）；仅音频模式不开相机/GL */
    fun start() {
        if (started || released) return
        started = true
        if (audioOnly) return
        glHandler.post {
            try {
                initGl()
                createCameraInput()
            } catch (e: Exception) {
                lastError = "GL初始化失败: ${e.message}"
                Log.e(TAG, "initGl", e)
                notifyState()
                return@post
            }
            camHandler.post {
                lastFrameAtMs = SystemClock.elapsedRealtime()
                openCamera()
                camHandler.removeCallbacks(frameWatchdog)
                camHandler.postDelayed(frameWatchdog, 5000)
            }
        }
    }

    fun startRecording() {
        if (released) return
        if (recording) return
        recording = true
        sessionStartMs = System.currentTimeMillis()
        lastError = ""
        notifyState()
        encHandler.post {
            if (recording && !segmentActive) startRecordSession()
        }
    }

    fun stopRecording() {
        if (!recording) return
        recording = false
        sessionStartMs = 0L
        notifyState()
        encHandler.post { endSession(restart = false) }
    }

    fun switchCamera() {
        camHandler.post {
            closeCamera()
            facingFront = !facingFront
            Prefs.setCameraFront(ctx, facingFront)
            motionResetRequested = true
            lastError = ""
            notifyState()
            openCamera()
        }
    }

    /** 录制画质变更：正在视频录制时收尾当前片段并按新画质重开编码器；未录制则下次开始录制时读取新画质 */
    fun restartForQualityChange() {
        if (audioOnly) return
        encHandler.post {
            if (!released && recording && segmentActive && !ending) {
                Log.i(TAG, "restart session for quality change")
                endSession(restart = true)
            }
        }
    }

    fun setPreviewSurface(surface: Surface?) {
        glHandler.post {
            if (prevEglSurface != EGL14.EGL_NO_SURFACE) {
                try {
                    EGL14.eglMakeCurrent(eglDisplay, pbufferSurface, pbufferSurface, eglContext)
                } catch (_: Exception) {
                }
                try {
                    EGL14.eglDestroySurface(eglDisplay, prevEglSurface)
                } catch (_: Exception) {
                }
                prevEglSurface = EGL14.EGL_NO_SURFACE
            }
            if (surface != null && glInited && !released) {
                try {
                    prevEglSurface = EGL14.eglCreateWindowSurface(
                        eglDisplay, eglConfig, surface, intArrayOf(EGL14.EGL_NONE), 0
                    )
                    Log.i(TAG, "preview EGL surface attached: ${prevEglSurface != EGL14.EGL_NO_SURFACE}")
                } catch (e: Exception) {
                    Log.w(TAG, "preview EGL attach err: ${e.message}")
                }
            }
        }
    }

    private fun notifyState() {
        mainHandler.post {
            try {
                listener?.onStateChanged()
            } catch (_: Exception) {
            }
        }
    }

    // ---------- Camera2 ----------

    @SuppressLint("MissingPermission")
    private fun openCamera() {
        if (released || cameraOpenInFlight) return
        cameraOpenInFlight = true
        cameraOpenAttemptAt = SystemClock.elapsedRealtime()
        val gen = ++cameraGen
        val wantFront = facingFront
        try {
            val cm = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val wantFacing =
                if (wantFront) CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK
            var id: String? = null
            for (cid in cm.cameraIdList) {
                val f = try {
                    cm.getCameraCharacteristics(cid).get(CameraCharacteristics.LENS_FACING)
                } catch (_: Exception) {
                    null
                }
                if (f == wantFacing) {
                    id = cid
                    break
                }
            }
            if (id == null) {
                id = cm.cameraIdList.firstOrNull()
                if (id == null) {
                    cameraOpenInFlight = false
                    lastError = "没有可用摄像头"
                    notifyState()
                    scheduleRetry()
                    return
                }
                facingFront = false
                Prefs.setCameraFront(ctx, false)
            }
            val ch = cm.getCameraCharacteristics(id)
            frameRotDeg = ch.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            val map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val sizes = map?.getOutputSizes(SurfaceTexture::class.java)
            val sel = chooseSize(sizes)
            camStreamW = sel?.width ?: 1920
            camStreamH = sel?.height ?: 1080
            Log.i(TAG, "openCamera id=$id f=$wantFacing sizes=${sizes?.joinToString()} -> ${camStreamW}x${camStreamH} rot=${frameRotDeg} af=$afSupported fps=$aeFpsRange")
            aeFpsRange = pickFpsRange(ch.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES))
            val afModes = ch.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)
            afSupported = afModes?.any { it == CameraCharacteristics.CONTROL_AF_MODE_CONTINUOUS_VIDEO } == true
            // 降噪：暗光噪点极耗码率，支持就用 FAST（视频友好，延迟低），否则 HIGH_QUALITY
            try {
                val nrModes = ch.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES)
                nrMode = when {
                    nrModes?.contains(CameraCharacteristics.NOISE_REDUCTION_MODE_FAST) == true ->
                        CameraCharacteristics.NOISE_REDUCTION_MODE_FAST
                    nrModes?.contains(CameraCharacteristics.NOISE_REDUCTION_MODE_HIGH_QUALITY) == true ->
                        CameraCharacteristics.NOISE_REDUCTION_MODE_HIGH_QUALITY
                    else -> null
                }
            } catch (_: Exception) {
                nrMode = null
            }
            val cid = id
            // default buffer size 在 GL 线程里设置好再开相机
            glHandler.post {
                try {
                    inputSurfaceTexture?.setDefaultBufferSize(camStreamW, camStreamH)
                } catch (_: Exception) {
                }
                camHandler.post {
                    if (released || gen != cameraGen) return@post
                    try {
                        cm.openCamera(cid, newDeviceCallback(gen), camHandler)
                    } catch (e: Exception) {
                        cameraOpenInFlight = false
                        lastError = "打开摄像头失败: ${e.message}"
                        notifyState()
                        scheduleRetry()
                    }
                }
            }
        } catch (e: Exception) {
            cameraOpenInFlight = false
            lastError = "打开摄像头异常: ${e.message}"
            notifyState()
            scheduleRetry()
        }
    }

    private fun chooseSize(sizes: Array<android.util.Size>?): android.util.Size? {
        if (sizes == null || sizes.isEmpty()) return null
        if (sizes.any { it.width == 1920 && it.height == 1080 }) return android.util.Size(1920, 1080)
        // 选面积不超过 1080p 的最大尺寸（尽量 16:9）
        val cap = 1920 * 1080
        val under = sizes.filter { it.width * it.height <= cap }
        if (under.isNotEmpty()) {
            return under.maxWithOrNull(compareBy<android.util.Size> {
                if (it.width.toFloat() / it.height in 1.6f..1.85f) 1 else 0
            }.thenBy { it.width * it.height })
        }
        return sizes.maxByOrNull { it.width * it.height }
    }

    private fun pickFpsRange(ranges: Array<Range<Int>>?): Range<Int>? {
        if (ranges == null || ranges.isEmpty()) return null
        return ranges.firstOrNull { it.lower == 30 && it.upper == 30 }
            ?: ranges.filter { it.upper == 30 }.maxByOrNull { it.lower }
            ?: ranges.filter { it.upper <= 30 }.maxByOrNull { it.upper }
            ?: ranges.maxByOrNull { it.upper }
    }

    private fun newDeviceCallback(gen: Int): CameraDevice.StateCallback =
        object : CameraDevice.StateCallback() {
            override fun onOpened(cam: CameraDevice) {
                if (released || gen != cameraGen) {
                    cameraOpenInFlight = false
                    try {
                        cam.close()
                    } catch (_: Exception) {
                    }
                    return
                }
                cameraOpenInFlight = false
                cameraDevice = cam
                startSession(cam)
            }

            override fun onDisconnected(cam: CameraDevice) {
                if (gen != cameraGen) {
                    try {
                        cam.close()
                    } catch (_: Exception) {
                    }
                    return
                }
                cameraOpenInFlight = false
                try {
                    cam.close()
                } catch (_: Exception) {
                }
                if (cameraDevice === cam) {
                    cameraDevice = null
                    captureSession = null
                }
                lastError = "摄像头被其他应用占用，自动重试中…"
                notifyState()
                if (!released) scheduleRetry()
            }

            override fun onError(cam: CameraDevice, error: Int) {
                if (gen != cameraGen) {
                    try {
                        cam.close()
                    } catch (_: Exception) {
                    }
                    return
                }
                cameraOpenInFlight = false
                try {
                    cam.close()
                } catch (_: Exception) {
                }
                if (cameraDevice === cam) {
                    cameraDevice = null
                    captureSession = null
                }
                lastError = "摄像头错误 $error，自动重试中…"
                notifyState()
                if (!released) scheduleRetry()
            }
        }

    private fun startSession(cam: CameraDevice) {
        val surf = inputSurface ?: return
        try {
            cam.createCaptureSession(listOf(surf), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    if (released || cameraDevice !== cam) {
                        try {
                            s.close()
                        } catch (_: Exception) {
                        }
                        return
                    }
                    captureSession = s
                    try {
                        val req = cam.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
                        req.addTarget(surf)
                        req.set(CaptureRequest.CONTROL_MODE, CameraCharacteristics.CONTROL_MODE_AUTO)
                        req.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                        if (afSupported) {
                            req.set(
                                CaptureRequest.CONTROL_AF_MODE,
                                CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO
                            )
                        }
                        nrMode?.let { req.set(CaptureRequest.NOISE_REDUCTION_MODE, it) }
                        aeFpsRange?.let { req.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }
                        s.setRepeatingRequest(req.build(), null, camHandler)
                        lastFrameAtMs = SystemClock.elapsedRealtime()
                        Log.i(TAG, "session configured, repeating request set")
                        lastError = ""
                        notifyState()
                    } catch (e: Exception) {
                        lastError = "启动预览失败: ${e.message}"
                        notifyState()
                        closeCamera()
                        scheduleRetry()
                    }
                }

                override fun onConfigureFailed(s: CameraCaptureSession) {
                    lastError = "相机会话配置失败"
                    Log.w(TAG, "session configure failed")
                    notifyState()
                    closeCamera()
                    scheduleRetry()
                }
            }, camHandler)
        } catch (e: Exception) {
            lastError = "创建相机会话失败: ${e.message}"
            notifyState()
            scheduleRetry()
        }
    }

    private fun scheduleRetry() {
        if (released) return
        camHandler.postDelayed({
            if (!released && cameraDevice == null) openCamera()
        }, 800)
    }

    private fun closeCamera() {
        cameraGen++
        cameraOpenInFlight = false
        try {
            captureSession?.close()
        } catch (_: Exception) {
        }
        captureSession = null
        try {
            cameraDevice?.close()
        } catch (_: Exception) {
        }
        cameraDevice = null
    }

    // ---------- 编码 / 封装 ----------

    private val muxerLock = java.lang.Object()
    private var videoCodec: MediaCodec? = null
    private var encoderSurface: Surface? = null
    private var muxer: MediaMuxer? = null
    private var tmpFile: File? = null
    private var segStartWall = 0L
    private var videoTrackIdx = -1
    private var audioTrackIdx = -1
    private var videoOutputFormat: MediaFormat? = null
    private var audioOutputFormat: MediaFormat? = null
    private var videoFmtReady = false
    private var audioFmtReady = false
    private var audioUnavailable = false
    private var muxerStarted = false
    @Volatile private var segmentActive = false
    private var ending = false
    private var finalizing = false
    private var restartAfterEnd = false
    private var videoDone = false
    private var audioDone = false
    @Volatile private var audioStop = false
    private var videoTsBase = -1L
    private var audioTsBase = -1L
    @Volatile private var dropSegment = false
    private var rotatePending = false
    private var pendingBoundaryWall = 0L
    private var rotateTimer: Runnable? = null
    private var audioMuxer: MediaMuxer? = null
    private var audioTmpFile: File? = null
    private var audioOnlyTrackIdx = -1
    private var audioMuxerStarted = false
    private var audioOnlyTsBase = -1L
    private fun maybeStartAudioMuxerLocked() {
        if (!audioMuxerStarted && audioMuxer != null && audioOnlyTrackIdx >= 0) {
            try {
                audioMuxer!!.start()
                audioMuxerStarted = true
            } catch (e: Exception) {
                Log.w(TAG, "audio muxer.start err: ${e.message}")
            }
        }
    }

    private fun closeCurrentAudioMuxerLocked(): File? {
        val m = audioMuxer
        val tf = audioTmpFile
        try {
            if (audioMuxerStarted && m != null) m.stop()
        } catch (e: Exception) {
            Log.w(TAG, "audio muxer.stop err: ${e.message}")
        }
        try {
            m?.release()
        } catch (_: Exception) {
        }
        audioMuxer = null
        audioTmpFile = null
        audioMuxerStarted = false
        audioOnlyTrackIdx = -1
        return tf
    }

    private fun finishSavedAudioFile(tf: File?, startWall: Long) {
        if (tf == null) return
        if (!dropSegment && tf.exists() && tf.length() > 2048) {
            val dst = uniqueDst(audioDir, tf.name.removePrefix(".tmp_"))
            if (tf.renameTo(dst)) {
                val durMs = (System.currentTimeMillis() - startWall).coerceAtLeast(0)
                Log.i(TAG, "audio segment saved: ${dst.name} (${dst.length()})")
                try {
                    onAudioSegmentSaved(dst, durMs, audioOnly)
                } catch (_: Exception) {
                }
                return
            }
        }
        try {
            tf.delete()
        } catch (_: Exception) {
        }
    }

    private fun maybeStartMuxerLocked() {
        if (!muxerStarted && muxer != null && videoTrackIdx >= 0 && (audioTrackIdx >= 0 || audioUnavailable)) {
            try {
                muxer!!.start()
                muxerStarted = true
            } catch (e: Exception) {
                Log.w(TAG, "muxer.start err: ${e.message}")
            }
        }
    }

    private fun copyMediaFormat(f: MediaFormat): MediaFormat {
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

    private val videoCallback = object : MediaCodec.Callback() {
        override fun onInputBufferAvailable(codec: MediaCodec, index: Int) {}

        override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
            try {
                if (info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                    val rawPts = info.presentationTimeUs
                    val isKey = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                    var liveCopy: ByteArray? = null
                    var savedTmp: File? = null
                    var savedAudioTmp: File? = null
                    var savedStart = 0L
                    var rotated = false
                    synchronized(muxerLock) {
                        // 整分钟切段：编码器不重启，遇到下一个关键帧时先把旧段收尾，再开新段并把这个关键帧写进新段，
                        // 前后帧连续、不漏帧也不重复（方便以后把连续分段拼成长视频）
                        if (rotatePending && isKey && segmentActive && !ending) {
                            val oldStart = segStartWall
                            val oldTmp = closeCurrentMuxerLocked()
                            val oldAudioTmp = closeCurrentAudioMuxerLocked()
                            if (oldTmp != null || oldAudioTmp != null) {
                                savedTmp = oldTmp
                                savedAudioTmp = oldAudioTmp
                                savedStart = oldStart
                            }
                            try {
                                openSegmentFileLocked(pendingBoundaryWall)
                            } catch (e: Exception) {
                                Log.w(TAG, "rotate open err: ${e.message}")
                            }
                            rotatePending = false
                            rotated = true
                        }
                        // Surface 输入的视频时间戳是系统单调时钟（很大），音频从 0 开始：
                        // 两轨各减去自身首帧时间戳，让 MP4 从 0 开始、音视频对齐
                        if (videoTsBase < 0) videoTsBase = rawPts
                        val buf = codec.getOutputBuffer(index)
                        if (buf != null) {
                            buf.position(info.offset)
                            buf.limit(info.offset + info.size)
                            var sampleCopy: ByteArray? = null
                            if (liveVideoClientCount > 0 || (motionBuilder != null && motionEnabled)) {
                                val cp = ByteArray(info.size)
                                buf.get(cp, 0, info.size)
                                sampleCopy = cp
                                if (liveVideoClientCount > 0) liveCopy = cp
                                buf.position(info.offset)
                                buf.limit(info.offset + info.size)
                            }
                            if (muxerStarted && muxer != null && videoTrackIdx >= 0) {
                                info.presentationTimeUs = rawPts - videoTsBase
                                muxer!!.writeSampleData(videoTrackIdx, buf, info)
                            }
                            val mb = motionBuilder
                            val cp = sampleCopy
                            if (mb != null && cp != null && motionEnabled) {
                                if (motionVideoBaseUs < 0) motionVideoBaseUs = rawPts
                                val relUs = rawPts - motionVideoBaseUs
                                lastVideoSessionRelUs = relUs
                                lastVideoSessionWallMs = SystemClock.elapsedRealtime()
                                mb.onVideoSample(relUs, info.flags, cp, isKey)
                            }
                        }
                    }
                    liveCopy?.let { publishLiveVideoFrame(rawPts, isKey, it) }
                    savedTmp?.let { finishSavedFile(it, savedStart) }
                    savedAudioTmp?.let { finishSavedAudioFile(it, savedStart) }
                    if (rotated) scheduleNextBoundary()
                }
            } catch (e: Exception) {
                Log.w(TAG, "video sample err: ${e.message}")
            } finally {
                try {
                    codec.releaseOutputBuffer(index, false)
                } catch (_: Exception) {
                }
            }
            if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                videoDone = true
                maybeFinishSession()
            }
        }

        override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {
            var muxFail = false
            synchronized(muxerLock) {
                videoOutputFormat = copyMediaFormat(format)
                videoFmtReady = true
                try {
                    motionBuilder?.setVideoFormat(copyMediaFormat(format))
                } catch (_: Exception) {
                }
                try {
                    val m = muxer
                    if (m != null && videoTrackIdx < 0) {
                        videoTrackIdx = m.addTrack(copyMediaFormat(format))
                        maybeStartMuxerLocked()
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "video fmt err: ${e.message}")
                    muxFail = true
                }
                Unit
            }
            if (muxFail) {
                // 当前编码器（HEVC）的轨道 MediaMuxer 不接受：标记永久回退 AVC，丢弃本段并整场重开
                if (videoCodecName == "HEVC") hevcBroken = true
                dropSegment = true
                lastError = ""
                encHandler.post { endSession(restart = true) }
            } else {
                publishLiveVideoFormat(format)
            }
        }

        override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) {
            lastError = "视频编码错误: ${e.message}"
            notifyState()
            if (!ending) {
                encHandler.post { endSession(restart = true) }
            } else {
                videoDone = true
                maybeFinishSession()
            }
        }
    }

    /**
     * 视频编码器：优先 H.265/HEVC（同画质约省一半体积），设备不支持 HEVC 或启动失败就回退 H.264。
     * 画质取 Prefs.videoQuality：
     *  - 省流量（原标准）：HEVC/AVC 600kbps，关键帧 4 秒（保持原观感）
     *  - 标准（默认）：HEVC 1.5Mbps / AVC 2.5Mbps，关键帧 2 秒（运动画面少拖影、文件适中）
     *  - 全高清：HEVC 2.5Mbps / AVC 4Mbps，关键帧 2 秒（缓存文件与实时画面同步变清晰）
     */
    private fun createVideoCodec(): Pair<MediaCodec, Surface>? {
        val quality = Prefs.videoQuality(ctx)
        val hevcBitrate = when (quality) {
            Prefs.QUALITY_SAVER -> SAVER_HEVC_BITRATE
            Prefs.QUALITY_FHD -> FHD_HEVC_BITRATE
            else -> STD_HEVC_BITRATE
        }
        val avcBitrate = when (quality) {
            Prefs.QUALITY_SAVER -> SAVER_AVC_BITRATE
            Prefs.QUALITY_FHD -> FHD_AVC_BITRATE
            else -> STD_AVC_BITRATE
        }
        val iFrameSec = when (quality) {
            Prefs.QUALITY_SAVER -> SAVER_IFRAME_SEC
            Prefs.QUALITY_FHD -> FHD_IFRAME_SEC
            else -> STD_IFRAME_SEC
        }
        val candidates = ArrayList<Triple<String, Int, String>>()
        if (!hevcBroken) {
            candidates.add(Triple(MediaFormat.MIMETYPE_VIDEO_HEVC, hevcBitrate, "HEVC"))
        }
        candidates.add(Triple(MediaFormat.MIMETYPE_VIDEO_AVC, avcBitrate, "AVC"))
        for ((mime, bitrate, name) in candidates) {
            var codec: MediaCodec? = null
            try {
                val fmt = MediaFormat.createVideoFormat(mime, VW, VH)
                fmt.setInteger(
                    MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
                )
                fmt.setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                fmt.setInteger(MediaFormat.KEY_FRAME_RATE, 30)
                fmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, iFrameSec)
                try {
                    fmt.setInteger(
                        MediaFormat.KEY_BITRATE_MODE,
                        MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
                    )
                } catch (_: Exception) {
                }
                val c = MediaCodec.createEncoderByType(mime)
                codec = c
                c.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                val surf = c.createInputSurface()
                c.setCallback(videoCallback, encHandler)
                c.start()
                videoCodecName = name
                Log.i(TAG, "video encoder: $name bitrate=$bitrate iframe=${iFrameSec}s quality=$quality")
                return Pair(c, surf)
            } catch (e: Exception) {
                Log.w(TAG, "video encoder $name unavailable: ${e.message}")
                try {
                    codec?.release()
                } catch (_: Exception) {
                }
            }
        }
        return null
    }

    /** 在 muxerLock 内调用：新建分段文件（.tmp 临时名），音视频输出格式已拿到的话直接建轨并启动（轮换时用） */
    private fun openSegmentFileLocked(startWall: Long) {
        val name = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).format(Date(startWall)) + ".mp4"
        val tf = File(videoDir, ".tmp_$name")
        if (tf.exists()) tf.delete()
        val mx = MediaMuxer(tf.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        muxer = mx
        tmpFile = tf
        segStartWall = startWall
        segmentStartMs = startWall
        videoTrackIdx = -1
        audioTrackIdx = -1
        muxerStarted = false
        videoTsBase = -1L
        audioTsBase = -1L
        val vf = videoOutputFormat
        if (vf != null && videoFmtReady) {
            try {
                videoTrackIdx = mx.addTrack(copyMediaFormat(vf))
            } catch (e: Exception) {
                Log.w(TAG, "addTrack(v) err: ${e.message}")
            }
        }
        val af = audioOutputFormat
        if (af != null && audioFmtReady) {
            try {
                audioTrackIdx = mx.addTrack(copyMediaFormat(af))
            } catch (e: Exception) {
                Log.w(TAG, "addTrack(a) err: ${e.message}")
            }
        }
        maybeStartMuxerLocked()
        openAudioOnlySegmentLocked(startWall)
    }

    /** 在 muxerLock 内调用：只建纯音频 m4a 分段（视频模式下复用同一 AAC 编码器输出；仅音频模式直接调用） */
    private fun openAudioOnlySegmentLocked(startWall: Long) {
        try {
            audioDir.mkdirs()
            val aname = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).format(Date(startWall)) + ".m4a"
            val atf = File(audioDir, ".tmp_$aname")
            if (atf.exists()) atf.delete()
            val amx = MediaMuxer(atf.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            audioMuxer = amx
            audioTmpFile = atf
            segStartWall = startWall
            segmentStartMs = startWall
            audioOnlyTrackIdx = -1
            audioMuxerStarted = false
            audioOnlyTsBase = -1L
            val af = audioOutputFormat
            if (af != null && audioFmtReady) {
                try {
                    audioOnlyTrackIdx = amx.addTrack(copyMediaFormat(af))
                } catch (e: Exception) {
                    Log.w(TAG, "addTrack(a-only) err: ${e.message}")
                }
            }
            maybeStartAudioMuxerLocked()
        } catch (e: Exception) {
            Log.w(TAG, "audio muxer open err: ${e.message}")
            audioMuxer = null
            audioTmpFile = null
            audioOnlyTrackIdx = -1
            audioMuxerStarted = false
        }
    }

    /** 在 muxerLock 内调用：收尾并关闭当前 muxer，返回临时文件（由调用方改名保存或删除） */
    private fun closeCurrentMuxerLocked(): File? {
        val m = muxer
        val tf = tmpFile
        try {
            if (muxerStarted && m != null) m.stop()
        } catch (e: Exception) {
            Log.w(TAG, "muxer.stop err: ${e.message}")
        }
        try {
            m?.release()
        } catch (_: Exception) {
        }
        muxer = null
        tmpFile = null
        muxerStarted = false
        videoTrackIdx = -1
        audioTrackIdx = -1
        return tf
    }

    /** 目标文件已存在（同一秒内重启/整分钟边界停启/切换模式造成重名）时加 _2、_3 后缀，避免覆盖之前的片段 */
    private fun uniqueDst(dir: File, name: String): File {
        val first = File(dir, name)
        if (!first.exists()) return first
        val dot = name.lastIndexOf('.')
        val base = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var i = 2
        var f = File(dir, "${base}_$i$ext")
        while (f.exists()) {
            i++
            f = File(dir, "${base}_$i$ext")
        }
        return f
    }

    private fun finishSavedFile(tf: File?, startWall: Long) {
        if (tf == null) return
        if (!dropSegment && tf.exists() && tf.length() > 5000) {
            val dst = uniqueDst(videoDir, tf.name.removePrefix(".tmp_"))
            if (tf.renameTo(dst)) {
                val durMs = (System.currentTimeMillis() - startWall).coerceAtLeast(0)
                Log.i(TAG, "segment saved: ${dst.name} (${dst.length()})")
                try {
                    onSegmentSaved(dst, durMs)
                } catch (_: Exception) {
                }
                return
            }
        }
        try {
            tf.delete()
        } catch (_: Exception) {
        }
    }

    /** 开始一次录制会话：编码器 + 音频采集常驻整场，之后只按整分钟切换 mp4 封装 */
    private fun startRecordSession() {
        if (!recording || released || segmentActive) return
        ending = false
        finalizing = false
        restartAfterEnd = false
        videoDone = false
        audioDone = false
        videoFmtReady = false
        audioFmtReady = false
        audioUnavailable = false
        videoOutputFormat = null
        audioOutputFormat = null
        muxerStarted = false
        videoTrackIdx = -1
        audioTrackIdx = -1
        audioStop = false
        videoTsBase = -1L
        audioTsBase = -1L
        dropSegment = false
        rotatePending = false
        pendingBoundaryWall = 0L
        motionVideoBaseUs = -1L
        motionAudioBaseUs = -1L
        lastVideoSessionRelUs = -1L
        motionPrevBlocks = null
        motionConsecutive = 0
        motionResetRequested = true
        try {
            motionBuilder?.resetSession()
        } catch (_: Exception) {
        }
        synchronized(liveVideoLock) {
            liveVideoFmtReadyInSeg = false
            liveVideoConfigBytes = null
        }
        lastError = ""
        try {
            if (audioOnly) {
                // 仅录音频：不开相机、不建视频编码器/视频 muxer
                audioDir.mkdirs()
                synchronized(muxerLock) {
                    openAudioOnlySegmentLocked(System.currentTimeMillis())
                }
                segmentActive = true
                startAudio()
                scheduleNextBoundary()
                Log.i(TAG, "audio-only session started: start=$segStartWall")
                notifyState()
            } else {
                videoDir.mkdirs()
                synchronized(muxerLock) {
                    openSegmentFileLocked(System.currentTimeMillis())
                }
                val vc = createVideoCodec() ?: throw RuntimeException("没有可用的视频编码器")
                val codec = vc.first
                val surf = vc.second
                videoCodec = codec
                encoderSurface = surf
                segmentActive = true
                segmentStartMs = segStartWall
                glHandler.post { attachEncoderSurface(surf) }
                startAudio()
                scheduleNextBoundary()
                Log.i(TAG, "session started: start=$segStartWall")
                notifyState()
            }
        } catch (e: Exception) {
            lastError = "编码器启动失败: ${e.message}"
            Log.e(TAG, "startRecordSession", e)
            notifyState()
            try {
                videoCodec?.release()
            } catch (_: Exception) {
            }
            videoCodec = null
            try {
                encoderSurface?.release()
            } catch (_: Exception) {
            }
            encoderSurface = null
            synchronized(muxerLock) {
                val tf = closeCurrentMuxerLocked()
                val atf = closeCurrentAudioMuxerLocked()
                try {
                    if (tf != null && tf.exists()) tf.delete()
                } catch (_: Exception) {
                }
                try {
                    if (atf != null && atf.exists()) atf.delete()
                } catch (_: Exception) {
                }
            }
            segmentActive = false
            ending = false
            if (recording && !released) {
                encHandler.postDelayed({ if (recording && !released && !segmentActive) startRecordSession() }, 2000)
            }
        }
    }

    /** 按下一次墙上时钟整分钟（如 21:05:00.000）安排切段 */
    private fun scheduleNextBoundary() {
        rotateTimer?.let { encHandler.removeCallbacks(it) }
        val now = System.currentTimeMillis()
        val boundary = ((now / 60000L) + 1L) * 60000L
        val delay = (boundary - now).coerceAtLeast(1L)
        val t = object : Runnable {
            override fun run() {
                if (!recording || released || !segmentActive || ending) return
                if (audioOnly) {
                    // 仅音频模式：没有视频关键帧，到整分钟直接切 m4a
                    var savedAudioTmp: File? = null
                    var savedStart = 0L
                    var rotated = false
                    synchronized(muxerLock) {
                        if (segmentActive && !ending) {
                            savedStart = segStartWall
                            savedAudioTmp = closeCurrentAudioMuxerLocked()
                            openAudioOnlySegmentLocked(boundary)
                            rotated = true
                        }
                    }
                    savedAudioTmp?.let { finishSavedAudioFile(it, savedStart) }
                    if (rotated) scheduleNextBoundary()
                    return
                }
                rotatePending = true
                pendingBoundaryWall = boundary
                requestSyncFrame()
                // 编码器没及时给关键帧就每秒再请求一次，直到在新段的关键帧处切过去
                encHandler.postDelayed(object : Runnable {
                    override fun run() {
                        if (rotatePending && recording && !released && segmentActive && !ending) {
                            requestSyncFrame()
                            encHandler.postDelayed(this, 1000)
                        }
                    }
                }, 1000)
            }
        }
        rotateTimer = t
        encHandler.postDelayed(t, delay)
    }

    /** 结束本次录制会话：收尾最后一段并停编码器/音频；restart=true 时结束后自动重开（错误恢复 / HEVC 回退） */
    private fun endSession(restart: Boolean) {
        if (ending || !segmentActive) return
        ending = true
        restartAfterEnd = restart
        rotatePending = false
        rotateTimer?.let { encHandler.removeCallbacks(it) }
        rotateTimer = null
        audioStop = true
        if (audioOnly) {
            videoDone = true
            maybeFinishSession()
            return
        }
        glHandler.post {
            detachEncoderSurface()
            encHandler.post { signalVideoEos() }
        }
    }

    private fun signalVideoEos() {
        val codec = videoCodec
        if (codec == null) {
            videoDone = true
            maybeFinishSession()
            return
        }
        try {
            codec.signalEndOfInputStream()
        } catch (e: Exception) {
            videoDone = true
            maybeFinishSession()
        }
    }

    private fun maybeFinishSession() {
        if (!ending || finalizing) return
        if (!videoDone || !audioDone) return
        finalizing = true
        encHandler.post { finalizeSession() }
    }

    private fun finalizeSession() {
        try {
            var savedTmp: File? = null
            var savedAudioTmp: File? = null
            var savedStart = 0L
            synchronized(muxerLock) {
                savedStart = segStartWall
                savedTmp = closeCurrentMuxerLocked()
                savedAudioTmp = closeCurrentAudioMuxerLocked()
            }
            try {
                videoCodec?.stop()
            } catch (_: Exception) {
            }
            try {
                videoCodec?.release()
            } catch (_: Exception) {
            }
            videoCodec = null
            try {
                encoderSurface?.release()
            } catch (_: Exception) {
            }
            encoderSurface = null
            segmentActive = false
            finalizing = false
            ending = false
            synchronized(muxerLock) {
                videoFmtReady = false
                audioFmtReady = false
                audioUnavailable = false
                videoOutputFormat = null
                audioOutputFormat = null
            }
            synchronized(liveVideoLock) {
                liveVideoFmtReadyInSeg = false
                liveVideoConfigBytes = null
            }
            finishSavedFile(savedTmp, savedStart)
            finishSavedAudioFile(savedAudioTmp, savedStart)
            try {
                motionBuilder?.finishActive()
            } catch (_: Exception) {
            }
            segmentStartMs = 0L
            notifyState()
            val doRestart = (restartAfterEnd || recording) && !released
            restartAfterEnd = false
            if (doRestart) {
                encHandler.postDelayed({
                    if (recording && !released && !segmentActive) startRecordSession()
                }, 150)
            }
        } catch (e: Exception) {
            Log.e(TAG, "finalize err", e)
            finalizing = false
            ending = false
            segmentActive = false
            restartAfterEnd = false
            if (recording && !released) {
                encHandler.postDelayed({ if (recording && !released) startRecordSession() }, 1000)
            }
        }
    }

    private fun startAudio() {
        val t = Thread({ audioLoop() }, "hc-audio")
        t.isDaemon = true
        t.start()
    }

    private fun audioLoop() {
        var rec: AudioRecord? = null
        var codec: MediaCodec? = null
        var announced = false
        fun done() {
            if (!announced) {
                announced = true
                encHandler.post {
                    audioDone = true
                    maybeFinishSession()
                }
            }
        }
        try {
            val sampleRate = 48000
            val minBuf = AudioRecord.getMinBufferSize(
                sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
            )
            val bufSize = maxOf(minBuf * 2, 16384)
            var r: AudioRecord? = null
            try {
                r = AudioRecord(
                    MediaRecorder.AudioSource.CAMCORDER, sampleRate,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufSize
                )
            } catch (_: Exception) {
            }
            if (r == null || r.state != AudioRecord.STATE_INITIALIZED) {
                try {
                    r?.release()
                } catch (_: Exception) {
                }
                r = try {
                    AudioRecord(
                        MediaRecorder.AudioSource.MIC, sampleRate,
                        AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufSize
                    )
                } catch (_: Exception) {
                    null
                }
            }
            if (r == null || r.state != AudioRecord.STATE_INITIALIZED) {
                try {
                    r?.release()
                } catch (_: Exception) {
                }
                synchronized(muxerLock) {
                    audioFmtReady = true
                    audioUnavailable = true
                    maybeStartMuxerLocked()
                }
                if (audioOnly) {
                    lastError = "麦克风不可用"
                    notifyState()
                }
                while (!audioStop && !released) {
                    try {
                        Thread.sleep(20)
                    } catch (_: InterruptedException) {
                    }
                }
                done()
                return
            }
            rec = r
            // 取证级存档音轨（48kHz）：不做 AGC/降噪，直接把原始 PCM 编码成最高可用码率的 AAC-LC（优先 256kbps，失败逐级回退）
            var c: MediaCodec? = null
            for (br in intArrayOf(256_000, 192_000, 128_000, 64_000)) {
                var cc: MediaCodec? = null
                try {
                    val fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, 1)
                    fmt.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                    fmt.setInteger(MediaFormat.KEY_BIT_RATE, br)
                    fmt.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
                    val m = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
                    cc = m
                    m.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    m.start()
                    c = m
                    cc = null
                    Log.i(TAG, "audio encoder bitrate=$br")
                    break
                } catch (e: Exception) {
                    try {
                        cc?.release()
                    } catch (_: Exception) {
                    }
                    Log.w(TAG, "audio encoder $br err: ${e.message}")
                }
            }
            if (c == null) throw RuntimeException("没有可用的音频编码器")
            codec = c
            r.startRecording()
            val pcm = ByteArray(4096)
            var totalSamples = 0L
            val info = MediaCodec.BufferInfo()
            var eosSent = false
            while (true) {
                if (audioStop || released) {
                    if (!eosSent) {
                        eosSent = true
                        var sent = false
                        for (k in 0 until 30) {
                            val idx = c.dequeueInputBuffer(10_000)
                            if (idx >= 0) {
                                c.queueInputBuffer(
                                    idx, 0, 0, totalSamples * 1_000_000L / sampleRate,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM
                                )
                                sent = true
                                break
                            }
                        }
                        if (!sent) break
                    }
                    var eos = false
                    var idle = 0
                    while (!eos && idle < 40) {
                        val oi = c.dequeueOutputBuffer(info, 10_000)
                        if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                            audioFormatChanged(c)
                        } else if (oi >= 0) {
                            writeAudio(c, oi, info)
                            c.releaseOutputBuffer(oi, false)
                            if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) eos = true
                            idle = 0
                        } else {
                            idle++
                        }
                    }
                    break
                }
                val n = r.read(pcm, 0, pcm.size)
                if (n > 0) {
                    // 存档与实时推流都用原始 PCM（不做增益/降噪，取证级）；降噪/增益统一在查看端播放时处理
                    publishLiveAudio(pcm, n)
                    var off = 0
                    while (off < n) {
                        val idx = c.dequeueInputBuffer(10_000)
                        if (idx < 0) break
                        val ib = c.getInputBuffer(idx) ?: break
                        ib.clear()
                        val chunk = minOf(ib.remaining(), n - off)
                        ib.put(pcm, off, chunk)
                        c.queueInputBuffer(idx, 0, chunk, totalSamples * 1_000_000L / sampleRate, 0)
                        totalSamples += chunk / 2
                        off += chunk
                    }
                } else if (n < 0) {
                    // 麦克风被其他应用（如微信通话）占用时 read 可能连续报错：稍等重试，避免空转占 CPU
                    try {
                        Thread.sleep(30)
                    } catch (_: InterruptedException) {
                    }
                }
                while (true) {
                    val oi = c.dequeueOutputBuffer(info, 0)
                    if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        audioFormatChanged(c)
                    } else if (oi >= 0) {
                        writeAudio(c, oi, info)
                        c.releaseOutputBuffer(oi, false)
                    } else {
                        break
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "audio err: ${e.message}")
        } finally {
            try {
                rec?.stop()
            } catch (_: Exception) {
            }
            try {
                rec?.release()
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
            done()
        }
    }

    /** 把 48kHz 原始 PCM 两两平均降采样到 24kHz 写入实时音频环形缓冲，供 /live.pcm 推流（原始未处理，查看端再做处理） */
    private fun publishLiveAudio(pcm: ByteArray, len: Int) {
        if (liveAudioClients <= 0) return
        val usable = len - (len % 4)
        if (usable <= 0) return
        val outLen = usable / 2
        if (liveDownBuf.size < outLen) liveDownBuf = ByteArray(outLen)
        var i = 0
        var o = 0
        while (i < usable) {
            val s0 = ((pcm[i].toInt() and 0xFF) or ((pcm[i + 1].toInt() and 0xFF) shl 8)).toShort().toInt()
            val s1 = ((pcm[i + 2].toInt() and 0xFF) or ((pcm[i + 3].toInt() and 0xFF) shl 8)).toShort().toInt()
            val avg = (s0 + s1) / 2
            liveDownBuf[o] = (avg and 0xFF).toByte()
            liveDownBuf[o + 1] = ((avg shr 8) and 0xFF).toByte()
            o += 2
            i += 4
        }
        synchronized(liveAudioLock) {
            var idx = (liveAudioWritePos % liveAudioBuf.size).toInt()
            var src = 0
            var remain = o
            while (remain > 0) {
                val n = minOf(remain, liveAudioBuf.size - idx)
                System.arraycopy(liveDownBuf, src, liveAudioBuf, idx, n)
                src += n
                remain -= n
                idx = 0
            }
            liveAudioWritePos += o
            liveAudioLock.notifyAll()
        }
    }

    private fun audioFormatChanged(c: MediaCodec) {
        val f = c.outputFormat
        synchronized(muxerLock) {
            audioOutputFormat = copyMediaFormat(f)
            audioFmtReady = true
            try {
                motionBuilder?.setAudioFormat(copyMediaFormat(f))
            } catch (_: Exception) {
            }
            try {
                val m = muxer
                if (m != null && audioTrackIdx < 0) {
                    audioTrackIdx = m.addTrack(copyMediaFormat(f))
                    maybeStartMuxerLocked()
                }
            } catch (e: Exception) {
                Log.w(TAG, "audio fmt err: ${e.message}")
            }
            try {
                val am = audioMuxer
                if (am != null && audioOnlyTrackIdx < 0) {
                    audioOnlyTrackIdx = am.addTrack(copyMediaFormat(f))
                    maybeStartAudioMuxerLocked()
                }
            } catch (e: Exception) {
                Log.w(TAG, "audio-only fmt err: ${e.message}")
            }
            Unit
        }
    }

    private fun writeAudio(codec: MediaCodec, oi: Int, info: MediaCodec.BufferInfo) {
        if (info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
            val rawPts = info.presentationTimeUs
            synchronized(muxerLock) {
                val b = try {
                    codec.getOutputBuffer(oi)
                } catch (_: Exception) {
                    null
                }
                if (b != null) {
                    if (muxerStarted && muxer != null && audioTrackIdx >= 0) {
                        if (audioTsBase < 0) audioTsBase = rawPts
                        info.presentationTimeUs = rawPts - audioTsBase
                        try {
                            b.position(info.offset)
                            b.limit(info.offset + info.size)
                            muxer!!.writeSampleData(audioTrackIdx, b, info)
                        } catch (e: Exception) {
                            Log.w(TAG, "audio sample err: ${e.message}")
                        }
                    }
                    if (audioMuxerStarted && audioMuxer != null && audioOnlyTrackIdx >= 0) {
                        if (audioOnlyTsBase < 0) audioOnlyTsBase = rawPts
                        info.presentationTimeUs = rawPts - audioOnlyTsBase
                        try {
                            b.position(info.offset)
                            b.limit(info.offset + info.size)
                            audioMuxer!!.writeSampleData(audioOnlyTrackIdx, b, info)
                        } catch (e: Exception) {
                            Log.w(TAG, "audio-only sample err: ${e.message}")
                        }
                    }
                    val mb = motionBuilder
                    if (mb != null && motionEnabled) {
                        try {
                            b.position(info.offset)
                            b.limit(info.offset + info.size)
                            val cp = ByteArray(info.size)
                            b.get(cp, 0, info.size)
                            if (motionAudioBaseUs < 0) motionAudioBaseUs = rawPts
                            mb.onAudioSample(rawPts - motionAudioBaseUs, info.flags, cp)
                        } catch (_: Exception) {
                        }
                    }
                }
            }
        }
    }

    // ---------- GL ----------

    private val vertexShader = """
        attribute vec4 aPos;
        attribute vec2 aTex;
        uniform mat4 uPosMat;
        uniform mat4 uTexMat;
        varying vec2 vTex;
        void main() {
            gl_Position = uPosMat * aPos;
            vTex = (uTexMat * vec4(aTex, 0.0, 1.0)).xy;
        }
    """.trimIndent()

    private val fragCam = """
        #extension GL_OES_EGL_image_external : require
        precision mediump float;
        varying vec2 vTex;
        uniform samplerExternalOES sTex;
        void main() { gl_FragColor = texture2D(sTex, vTex); }
    """.trimIndent()

    private val fragWm = """
        precision mediump float;
        varying vec2 vTex;
        uniform sampler2D sTex;
        void main() { gl_FragColor = texture2D(sTex, vTex); }
    """.trimIndent()

    private fun initGl() {
        if (glInited) return
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val ver = IntArray(2)
        if (!EGL14.eglInitialize(eglDisplay, ver, 0, ver, 1)) throw RuntimeException("eglInitialize fail")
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
        if (!EGL14.eglChooseConfig(eglDisplay, cfgAttrs, 0, configs, 0, 1, num, 0) || num[0] <= 0) {
            throw RuntimeException("eglChooseConfig fail")
        }
        eglConfig = configs[0]
        eglContext = EGL14.eglCreateContext(
            eglDisplay, eglConfig, EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0
        )
        if (eglContext == EGL14.EGL_NO_CONTEXT) throw RuntimeException("eglCreateContext fail")
        val pb = intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE)
        pbufferSurface = EGL14.eglCreatePbufferSurface(eglDisplay, eglConfig, pb, 0)
        if (pbufferSurface == EGL14.EGL_NO_SURFACE) throw RuntimeException("pbuffer fail")
        if (!EGL14.eglMakeCurrent(eglDisplay, pbufferSurface, pbufferSurface, eglContext)) {
            throw RuntimeException("eglMakeCurrent fail")
        }
        camProg = compileProgram(vertexShader, fragCam)
        wmProg = compileProgram(vertexShader, fragWm)
        camPosLoc = GLES20.glGetAttribLocation(camProg, "aPos")
        camTexLoc = GLES20.glGetAttribLocation(camProg, "aTex")
        camPosMatLoc = GLES20.glGetUniformLocation(camProg, "uPosMat")
        camTexMatLoc = GLES20.glGetUniformLocation(camProg, "uTexMat")
        camSamplerLoc = GLES20.glGetUniformLocation(camProg, "sTex")
        wmPosLoc = GLES20.glGetAttribLocation(wmProg, "aPos")
        wmTexLoc = GLES20.glGetAttribLocation(wmProg, "aTex")
        wmPosMatLoc = GLES20.glGetUniformLocation(wmProg, "uPosMat")
        wmSamplerLoc = GLES20.glGetUniformLocation(wmProg, "sTex")
        wmTexMatLoc = GLES20.glGetUniformLocation(wmProg, "uTexMat")

        val tex = IntArray(1)
        GLES20.glGenTextures(1, tex, 0)
        camTexId = tex[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, camTexId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        GLES20.glGenTextures(1, tex, 0)
        wmTexId = tex[0]
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, wmTexId)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        // live jpeg FBO
        GLES20.glGenTextures(1, tex, 0)
        liveTexId = tex[0]
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, liveTexId)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, LIVE_W, LIVE_H, 0,
            GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null
        )
        val fb = IntArray(1)
        GLES20.glGenFramebuffers(1, fb, 0)
        liveFbo = fb[0]
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, liveFbo)
        GLES20.glFramebufferTexture2D(
            GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
            GLES20.GL_TEXTURE_2D, liveTexId, 0
        )
        val st = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        liveBuf = ByteBuffer.allocateDirect(LIVE_W * LIVE_H * 4).order(ByteOrder.nativeOrder())

        // motion detection FBO
        GLES20.glGenTextures(1, tex, 0)
        motionTexId = tex[0]
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, motionTexId)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, MOTION_W, MOTION_H, 0,
            GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null
        )
        GLES20.glGenFramebuffers(1, fb, 0)
        motionFbo = fb[0]
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, motionFbo)
        GLES20.glFramebufferTexture2D(
            GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
            GLES20.GL_TEXTURE_2D, motionTexId, 0
        )
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        motionPixels = ByteBuffer.allocateDirect(MOTION_W * MOTION_H * 4).order(ByteOrder.nativeOrder())

        glInited = true
        Log.i(TAG, "GL init ok fboStatus=$st")
    }

    private fun compileProgram(vs: String, fs: String): Int {
        val v = loadShader(GLES20.GL_VERTEX_SHADER, vs)
        val f = loadShader(GLES20.GL_FRAGMENT_SHADER, fs)
        val p = GLES20.glCreateProgram()
        GLES20.glAttachShader(p, v)
        GLES20.glAttachShader(p, f)
        GLES20.glLinkProgram(p)
        val st = IntArray(1)
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, st, 0)
        if (st[0] == 0) throw RuntimeException("link fail: " + GLES20.glGetProgramInfoLog(p))
        GLES20.glDeleteShader(v)
        GLES20.glDeleteShader(f)
        return p
    }

    private fun loadShader(type: Int, src: String): Int {
        val s = GLES20.glCreateShader(type)
        GLES20.glShaderSource(s, src)
        GLES20.glCompileShader(s)
        val st = IntArray(1)
        GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, st, 0)
        if (st[0] == 0) throw RuntimeException("shader: " + GLES20.glGetShaderInfoLog(s))
        return s
    }

    @SuppressLint("Recycle")
    private fun createCameraInput() {
        val st = SurfaceTexture(camTexId)
        st.setOnFrameAvailableListener({ onFrameAvailable() }, glHandler)
        inputSurfaceTexture = st
        inputSurface = Surface(st)
        Log.i(TAG, "camera input surface created")
    }

    private fun attachEncoderSurface(surface: Surface) {
        detachEncoderSurface()
        try {
            encEglSurface = EGL14.eglCreateWindowSurface(
                eglDisplay, eglConfig, surface, intArrayOf(EGL14.EGL_NONE), 0
            )
            Log.i(TAG, "encoder EGL surface attached")
        } catch (e: Exception) {
            lastError = "EGL attach fail: ${e.message}"
        }
    }

    private fun detachEncoderSurface() {
        if (encEglSurface != EGL14.EGL_NO_SURFACE) {
            try {
                EGL14.eglMakeCurrent(eglDisplay, pbufferSurface, pbufferSurface, eglContext)
            } catch (_: Exception) {
            }
            try {
                EGL14.eglDestroySurface(eglDisplay, encEglSurface)
            } catch (_: Exception) {
            }
            encEglSurface = EGL14.EGL_NO_SURFACE
        }
    }

    private var frameCount = 0L

    // ---------- 画面变动检测（变动片段） ----------
    private var motionFbo = 0
    private var motionTexId = 0
    private var motionPixels: ByteBuffer? = null
    private var motionPrevBlocks: FloatArray? = null
    private var motionConsecutive = 0
    private var lastMotionSampleAt = 0L
    private var lastMotionFacing = -1
    @Volatile private var motionResetRequested = false
    @Volatile private var lastVideoSessionRelUs = -1L
    @Volatile private var lastVideoSessionWallMs = 0L
    @Volatile private var motionVideoBaseUs = -1L
    @Volatile private var motionAudioBaseUs = -1L

    private fun onFrameAvailable() {
        if (!framePending) {
            framePending = true
            glHandler.post(frameRun)
        }
    }

    private val frameRun = Runnable {
        framePending = false
        if (!glInited || released) return@Runnable
        val st = inputSurfaceTexture ?: return@Runnable
        if (!EGL14.eglMakeCurrent(eglDisplay, pbufferSurface, pbufferSurface, eglContext)) return@Runnable
        try {
            st.updateTexImage()
            st.getTransformMatrix(stMatrix)
        } catch (e: Exception) {
            if (frameCount < 3) Log.w(TAG, "updateTexImage err: ${e.message}")
            return@Runnable
        }
        lastFrameAtMs = SystemClock.elapsedRealtime()
        frameCount++
        if (frameCount <= 3 || frameCount % 150 == 0L) {
            Log.i(TAG, "frame#$frameCount ts=${st.timestamp} rot=$frameRotDeg cam=${camStreamW}x${camStreamH} encSurf=${encEglSurface != EGL14.EGL_NO_SURFACE} prevSurf=${prevEglSurface != EGL14.EGL_NO_SURFACE}")
        }
        val nowMotion = SystemClock.elapsedRealtime()
        if (motionEnabled && motionBuilder != null && recording && segmentActive && !audioOnly && !ending &&
            lastVideoSessionRelUs >= 0L && nowMotion - lastMotionSampleAt >= MOTION_INTERVAL_MS
        ) {
            lastMotionSampleAt = nowMotion
            try {
                runMotionDetection(nowMotion)
            } catch (e: Exception) {
                if (frameCount < 10) Log.w(TAG, "motion detect err: ${e.message}")
            }
        }
        val nowSec = System.currentTimeMillis() / 1000
        if (nowSec != lastWmSec) {
            lastWmSec = nowSec
            try {
                uploadWatermark(
                    SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
                )
            } catch (_: Exception) {
            }
        }
        if (encEglSurface != EGL14.EGL_NO_SURFACE) {
            if (EGL14.eglMakeCurrent(eglDisplay, encEglSurface, encEglSurface, eglContext)) {
                try {
                    GLES20.glViewport(0, 0, VW, VH)
                    drawScene(VW, VH, mirror = facingFront)
                    EGL14.eglSwapBuffers(eglDisplay, encEglSurface)
                } catch (e: Exception) {
                    if (frameCount < 5) Log.w(TAG, "draw enc err: ${e.message}")
                }
            } else if (frameCount < 5) {
                Log.w(TAG, "eglMakeCurrent enc failed: 0x${Integer.toHexString(EGL14.eglGetError())}")
            }
        }
        val nowT = SystemClock.elapsedRealtime()
        if (nowT - screenCheckAt > 500) {
            screenCheckAt = nowT
            screenInteractive = try {
                powerManager.isInteractive
            } catch (_: Exception) {
                true
            }
        }
        // 息屏后不需要给屏幕画预览，省 GPU/CPU
        if (screenInteractive && prevEglSurface != EGL14.EGL_NO_SURFACE) {
            if (EGL14.eglMakeCurrent(eglDisplay, prevEglSurface, prevEglSurface, eglContext)) {
                val w = IntArray(1)
                val h = IntArray(1)
                EGL14.eglQuerySurface(eglDisplay, prevEglSurface, EGL14.EGL_WIDTH, w, 0)
                EGL14.eglQuerySurface(eglDisplay, prevEglSurface, EGL14.EGL_HEIGHT, h, 0)
                if (w[0] > 0 && h[0] > 0) {
                    try {
                        GLES20.glViewport(0, 0, w[0], h[0])
                        drawScene(w[0], h[0], mirror = facingFront)
                        EGL14.eglSwapBuffers(eglDisplay, prevEglSurface)
                    } catch (e: Exception) {
                        if (frameCount < 5) Log.w(TAG, "draw prev err: ${e.message}")
                    }
                }
            } else if (frameCount < 5) {
                Log.w(TAG, "eglMakeCurrent prev failed")
            }
        }
        val nowMs = SystemClock.elapsedRealtime()
        if (nowMs - lastLiveMs >= 250) {
            lastLiveMs = nowMs
            if (liveClients > 0) {
                try {
                    produceLiveJpeg()
                } catch (e: Exception) {
                    liveErrorPub = "run: ${e.message}"
                }
            }
        }
    }

    /** 在 GL 线程按 ~5fps 抓低分辨率画面做帧差检测，输出变动方框（归一化，左上角原点） */
    private fun runMotionDetection(nowMs: Long) {
        val fbo = motionFbo
        val pix = motionPixels ?: return
        if (fbo == 0) return
        // 录制刚开始 1.5 秒内相机曝光/白平衡还在稳定，跳过检测，避免开场误报
        if (lastVideoSessionRelUs < 1_500_000L) {
            motionPrevBlocks = null
            motionConsecutive = 0
            return
        }
        val facing = if (facingFront) 1 else 0
        if (motionResetRequested || lastMotionFacing != facing) {
            motionResetRequested = false
            lastMotionFacing = facing
            motionPrevBlocks = null
            motionConsecutive = 0
        }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo)
        GLES20.glViewport(0, 0, MOTION_W, MOTION_H)
        drawScene(MOTION_W, MOTION_H, mirror = facingFront, withWatermark = false)
        pix.rewind()
        GLES20.glReadPixels(0, 0, MOTION_W, MOTION_H, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pix)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)

        val bw = MOTION_W / MOTION_GX
        val bh = MOTION_H / MOTION_GY
        val blocks = FloatArray(MOTION_GX * MOTION_GY)
        val rowBytes = MOTION_W * 4
        val row = ByteArray(rowBytes)
        for (by in 0 until MOTION_GY) {
            for (bx in 0 until MOTION_GX) {
                var sum = 0f
                for (py in 0 until bh) {
                    val glRow = MOTION_H - 1 - (by * bh + py)
                    pix.position(glRow * rowBytes + bx * bw * 4)
                    pix.get(row, 0, bw * 4)
                    var i = 0
                    while (i < bw * 4) {
                        val r = row[i].toInt() and 0xFF
                        val g = row[i + 1].toInt() and 0xFF
                        val b = row[i + 2].toInt() and 0xFF
                        sum += (0.299f * r + 0.587f * g + 0.114f * b) / 255f
                        i += 4
                    }
                }
                blocks[by * MOTION_GX + bx] = sum / (bw * bh)
            }
        }
        val prev = motionPrevBlocks
        motionPrevBlocks = blocks
        if (prev == null) return

        var deltaSum = 0f
        for (i in blocks.indices) deltaSum += blocks[i] - prev[i]
        val deltaAvg = deltaSum / blocks.size
        var changed = 0
        var minBx = MOTION_GX
        var maxBx = -1
        var minBy = MOTION_GY
        var maxBy = -1
        val thresh = 0.03f
        val changedMask = BooleanArray(MOTION_GX * MOTION_GY)
        for (by in 0 until MOTION_GY) {
            for (bx in 0 until MOTION_GX) {
                val idx = by * MOTION_GX + bx
                val d = kotlin.math.abs(blocks[idx] - prev[idx] - deltaAvg)
                if (d > thresh) {
                    changed++
                    changedMask[idx] = true
                    if (bx < minBx) minBx = bx
                    if (bx > maxBx) maxBx = bx
                    if (by < minBy) minBy = by
                    if (by > maxBy) maxBy = by
                }
            }
        }
        // 小变动通道：相邻（含斜对角）成簇的变动块 ≥3 且连续 2 次采样成立
        val maxCluster = maxChangedCluster(changedMask)
        if (maxCluster >= 3) {
            motionConsecutive++
        } else {
            motionConsecutive = 0
        }
        // 快速通道：单帧大面积变化 ≥14 块直接触发，捕捉不到两帧的快速动作/闪动
        val motion = changed >= 14 || (maxCluster >= 3 && motionConsecutive >= 2)
        if (motion && changed >= 1) {
            // 只加很小余量（旧版每边外扩一整块约 120px，容易顶到画面边缘）；范围限制在画面内
            val mx = 0.012f
            val my = 0.012f
            val l = (minBx.toFloat() / MOTION_GX - mx).coerceIn(0f, 1f)
            val r = ((maxBx + 1).toFloat() / MOTION_GX + mx).coerceIn(0f, 1f)
            val t = (minBy.toFloat() / MOTION_GY - my).coerceIn(0f, 1f)
            val b = ((maxBy + 1).toFloat() / MOTION_GY + my).coerceIn(0f, 1f)
            val est = lastVideoSessionRelUs + (nowMs - lastVideoSessionWallMs).coerceAtLeast(0L) * 1000L
            motionBuilder?.onMotionSample(est, nowMs, true, MotionBox(l, t, r, b))
        }
    }

    /** 计算变动块里最大的 8 邻域连通簇大小（相邻含斜对角），用于过滤孤立噪点并识别小面积连续变动 */
    private fun maxChangedCluster(mask: BooleanArray): Int {
        val w = MOTION_GX
        val h = MOTION_GY
        val seen = BooleanArray(mask.size)
        val stack = IntArray(mask.size)
        var best = 0
        for (i in mask.indices) {
            if (!mask[i] || seen[i]) continue
            var top = 0
            stack[top++] = i
            seen[i] = true
            var size = 0
            while (top > 0) {
                val cur = stack[--top]
                size++
                val cx = cur % w
                val cy = cur / w
                for (dy in -1..1) {
                    val ny = cy + dy
                    if (ny < 0 || ny >= h) continue
                    for (dx in -1..1) {
                        if (dx == 0 && dy == 0) continue
                        val nx = cx + dx
                        if (nx < 0 || nx >= w) continue
                        val ni = ny * w + nx
                        if (mask[ni] && !seen[ni]) {
                            seen[ni] = true
                            stack[top++] = ni
                        }
                    }
                }
            }
            if (size > best) best = size
        }
        return best
    }

    private fun texRotationMatrix(deg: Int): FloatArray {
        val m = FloatArray(16)
        Matrix.setIdentityM(m, 0)
        when (((deg % 360) + 360) % 360) {
            90 -> {
                // 顺时针 90：x' = 1 - v, y' = u
                m[0] = 0f; m[1] = 1f; m[4] = -1f; m[5] = 0f; m[12] = 1f; m[13] = 0f
            }
            180 -> {
                m[0] = -1f; m[5] = -1f; m[12] = 1f; m[13] = 1f
            }
            270 -> {
                // 顺时针 270：x' = v, y' = 1 - u
                m[0] = 0f; m[1] = -1f; m[4] = 1f; m[5] = 0f; m[13] = 1f
            }
        }
        return m
    }

    private fun fitPosMatrix(viewW: Int, viewH: Int, rotDeg: Int): FloatArray {
        val cw = camStreamW.toFloat()
        val ch = camStreamH.toFloat()
        val rotated = (rotDeg % 180) != 0
        val contentW = if (rotated) ch else cw
        val contentH = if (rotated) cw else ch
        val contentAspect = contentW / contentH
        val viewAspect = viewW.toFloat() / viewH.toFloat()
        var sx = 1f
        var sy = 1f
        if (contentAspect > viewAspect) sy = viewAspect / contentAspect else sx = contentAspect / viewAspect
        val m = FloatArray(16)
        Matrix.setIdentityM(m, 0)
        Matrix.scaleM(m, 0, sx, sy, 1f)
        return m
    }

    private fun drawScene(viewW: Int, viewH: Int, mirror: Boolean = false, withWatermark: Boolean = true) {
        GLES20.glDisable(GLES20.GL_SCISSOR_TEST)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        val rot = frameRotDeg
        val texMat = FloatArray(16)
        // 实测 SurfaceTexture 的 transform matrix 已包含让相机画面按手机自然方向(竖屏)转正所需变换，无需再叠加旋转
        System.arraycopy(stMatrix, 0, texMat, 0, 16)
        val posMat = fitPosMatrix(viewW, viewH, rot)
        // 前置摄像头预览水平镜像（自拍视角）：在屏幕坐标上把 X 取反（不是纹理坐标——前置纹理带 90° 旋转，改纹理坐标会变成上下翻转）
        val camPosMat: FloatArray
        if (mirror) {
            camPosMat = posMat.copyOf()
            Matrix.scaleM(camPosMat, 0, -1f, 1f, 1f)
        } else {
            camPosMat = posMat
        }

        GLES20.glUseProgram(camProg)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, camTexId)
        GLES20.glUniform1i(camSamplerLoc, 0)
        GLES20.glUniformMatrix4fv(camPosMatLoc, 1, false, camPosMat, 0)
        GLES20.glUniformMatrix4fv(camTexMatLoc, 1, false, texMat, 0)
        quadPosBuf.position(0)
        GLES20.glVertexAttribPointer(camPosLoc, 2, GLES20.GL_FLOAT, false, 0, quadPosBuf)
        GLES20.glEnableVertexAttribArray(camPosLoc)
        quadTexBuf.position(0)
        GLES20.glVertexAttribPointer(camTexLoc, 2, GLES20.GL_FLOAT, false, 0, quadTexBuf)
        GLES20.glEnableVertexAttribArray(camTexLoc)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_FAN, 0, 4)
        GLES20.glDisableVertexAttribArray(camPosLoc)
        GLES20.glDisableVertexAttribArray(camTexLoc)

        if (withWatermark && wmTexId != 0) {
            GLES20.glEnable(GLES20.GL_BLEND)
            GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA)
            GLES20.glUseProgram(wmProg)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, wmTexId)
            GLES20.glUniform1i(wmSamplerLoc, 0)
            GLES20.glUniformMatrix4fv(wmPosMatLoc, 1, false, posMat, 0)
            GLES20.glUniformMatrix4fv(wmTexMatLoc, 1, false, identityMat, 0)
            wmPosBuf.position(0)
            GLES20.glVertexAttribPointer(wmPosLoc, 2, GLES20.GL_FLOAT, false, 0, wmPosBuf)
            GLES20.glEnableVertexAttribArray(wmPosLoc)
            wmTexBuf.position(0)
            GLES20.glVertexAttribPointer(wmTexLoc, 2, GLES20.GL_FLOAT, false, 0, wmTexBuf)
            GLES20.glEnableVertexAttribArray(wmTexLoc)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_FAN, 0, 4)
            GLES20.glDisableVertexAttribArray(wmPosLoc)
            GLES20.glDisableVertexAttribArray(wmTexLoc)
            GLES20.glDisable(GLES20.GL_BLEND)
        }
    }

    private fun uploadWatermark(text: String) {
        val bmp = makeWatermarkBitmap(text)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, wmTexId)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bmp, 0)
        bmp.recycle()
    }

    private fun makeWatermarkBitmap(text: String): Bitmap {
        val bmp = Bitmap.createBitmap(WM_W, WM_H, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x55000000
            style = Paint.Style.FILL
        }
        c.drawRoundRect(RectF(0f, 0f, WM_W.toFloat(), WM_H.toFloat()), 12f, 12f, bg)
        val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 30f
            typeface = Typeface.DEFAULT_BOLD
            style = Paint.Style.FILL
        }
        val w = fill.measureText(text)
        val x = (WM_W - w) / 2f
        val fm = fill.fontMetrics
        val y = WM_H / 2f - (fm.ascent + fm.descent) / 2f
        c.drawText(text, x, y, fill)
        return bmp
    }

    private fun produceLiveJpeg() {
        if (!glInited) return
        if (liveClients <= 0) return
        val fbo = liveFbo
        val buf = liveBuf ?: return
        if (fbo == 0) return
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo)
        GLES20.glViewport(0, 0, LIVE_W, LIVE_H)
        drawScene(LIVE_W, LIVE_H, mirror = facingFront)
        buf.rewind()
        GLES20.glReadPixels(0, 0, LIVE_W, LIVE_H, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        // 不用 Bitmap.copyPixelsFromBuffer（老系统对非 direct buffer/对齐敏感），直接转 int[] 建 Bitmap
        val pixels = IntArray(LIVE_W * LIVE_H)
        val rowBytes = LIVE_W * 4
        val row = ByteArray(rowBytes)
        var outIdx = 0
        for (y in LIVE_H - 1 downTo 0) {
            buf.position(y * rowBytes)
            buf.get(row, 0, rowBytes)
            var i = 0
            while (i < rowBytes) {
                val r = row[i].toInt() and 0xFF
                val g = row[i + 1].toInt() and 0xFF
                val b = row[i + 2].toInt() and 0xFF
                val a = row[i + 3].toInt() and 0xFF
                pixels[outIdx++] = (a shl 24) or (r shl 16) or (g shl 8) or b
                i += 4
            }
        }
        val bmp = Bitmap.createBitmap(pixels, LIVE_W, LIVE_H, Bitmap.Config.ARGB_8888)
        val baos = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 55, baos)
        bmp.recycle()
        val jpg = baos.toByteArray()
        synchronized(liveLock) {
            liveJpeg = jpg
            liveSeq++
            liveErrorPub = ""
            liveLock.notifyAll()
        }
    }

    // ---------- 释放 ----------

    fun release() {
        if (released) return
        recording = false
        sessionStartMs = 0L
        val done = CountDownLatch(1)
        encHandler.post {
            if (segmentActive) {
                endSession(restart = false)
                val t = Thread {
                    val t0 = SystemClock.elapsedRealtime()
                    while (SystemClock.elapsedRealtime() - t0 < 2000) {
                        if (!segmentActive) break
                        try {
                            Thread.sleep(50)
                        } catch (_: InterruptedException) {
                        }
                    }
                    done.countDown()
                }
                t.isDaemon = true
                t.start()
            } else {
                done.countDown()
            }
        }
        try {
            done.await(2500, TimeUnit.MILLISECONDS)
        } catch (_: Exception) {
        }
        released = true
        try {
            motionBuilder?.finishActive()
        } catch (_: Exception) {
        }
        synchronized(liveAudioLock) { liveAudioLock.notifyAll() }
        val closeClients: List<LiveVideoClient>
        synchronized(liveVideoLock) {
            closeClients = ArrayList(liveVideoClients)
            liveVideoClients.clear()
            liveVideoClientCount = 0
            liveVideoFmtReadyInSeg = false
            liveVideoConfigBytes = null
        }
        for (c in closeClients) {
            synchronized(c.lock) {
                c.closed = true
                c.queue.clear()
                c.queuedBytes = 0
                c.lock.notifyAll()
            }
        }
        camHandler.post {
            closeCamera()
            if (captureSession == null) {
                // already closed
            }
        }
        glHandler.post {
            detachEncoderSurface()
            if (prevEglSurface != EGL14.EGL_NO_SURFACE) {
                try {
                    EGL14.eglDestroySurface(eglDisplay, prevEglSurface)
                } catch (_: Exception) {
                }
                prevEglSurface = EGL14.EGL_NO_SURFACE
            }
            if (glInited) {
                try {
                    EGL14.eglMakeCurrent(
                        eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT
                    )
                } catch (_: Exception) {
                }
                try {
                    if (pbufferSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, pbufferSurface)
                } catch (_: Exception) {
                }
                try {
                    EGL14.eglDestroyContext(eglDisplay, eglContext)
                } catch (_: Exception) {
                }
                try {
                    EGL14.eglTerminate(eglDisplay)
                } catch (_: Exception) {
                }
                glInited = false
            }
            try {
                inputSurface?.release()
            } catch (_: Exception) {
            }
            inputSurface = null
            try {
                inputSurfaceTexture?.release()
            } catch (_: Exception) {
            }
            inputSurfaceTexture = null
        }
        camThread.quitSafely()
        encThread.quitSafely()
        glThread.quitSafely()
    }
}
