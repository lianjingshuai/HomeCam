package com.ljs.homecam.viewer

import android.app.Activity
import android.media.AudioManager
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Bundle
import android.os.SystemClock
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.WindowManager
import android.widget.CheckBox
import android.widget.FrameLayout
import android.widget.TextView
import com.ljs.homecam.Prefs
import com.ljs.homecam.R
import com.ljs.homecam.audio.LivePcmPlayer
import java.io.BufferedInputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer

/**
 * 实时画面：/live.h264 复用录制端编码器的 H.264/HEVC 低延迟流（30fps，MediaCodec 硬解到 SurfaceView）
 * + /live.pcm 实时声音（AudioTrack 播放）
 */
class LiveActivity : Activity(), SurfaceHolder.Callback {
    private lateinit var surf: SurfaceView
    private lateinit var videoContainer: FrameLayout
    private lateinit var info: TextView
    @Volatile private var running = false
    private var thread: Thread? = null
    private var conn: HttpURLConnection? = null
    private var videoGen = 0

    private var audioPlayer: LivePcmPlayer? = null
    @Volatile private var audioOk = false
    @Volatile private var audioState = ""
    @Volatile private var audioEnhanced = true
    private var baseUrl = ""

    private data class VideoCfg(val mime: String, val w: Int, val h: Int, val csds: List<ByteArray>)

    // 解码器只由 video 线程喂数据；Surface 回调在 UI 线程，统一用 decLock 保护
    private val decLock = Object()
    private var decoder: MediaCodec? = null
    private var pendingCfg: VideoCfg? = null
    private var decSurface: Surface? = null
    private var decExpectKey = true
    private var decFrames = 0
    private val outInfo = MediaCodec.BufferInfo()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        volumeControlStream = AudioManager.STREAM_MUSIC
        setContentView(R.layout.activity_live)
        surf = findViewById(R.id.surfLive)
        videoContainer = findViewById(R.id.videoContainer)
        info = findViewById(R.id.txtLiveInfo)
        surf.holder.addCallback(this)
        videoContainer.addOnLayoutChangeListener { _, l, t, r, b, _, _, _, _ ->
            fitVideoSize(r - l, b - t)
        }
        findViewById<TextView>(R.id.btnReconnect).setOnClickListener { connect() }
        val chk = findViewById<CheckBox>(R.id.chkVoiceEnhance)
        chk.isChecked = Prefs.voiceEnhance(this)
        chk.setOnCheckedChangeListener { _, checked ->
            Prefs.setVoiceEnhance(this, checked)
            startAudio()
        }
    }

    override fun onResume() {
        super.onResume()
        connect()
    }

    override fun onPause() {
        super.onPause()
        disconnect()
    }

    // ---------- SurfaceView ----------

    /** 视频固定 1080x1920（9:16），按比例适配容器并居中，避免被拉伸/挤压变形 */
    private fun fitVideoSize(cw: Int, ch: Int) {
        if (cw <= 0 || ch <= 0) return
        val videoRatio = 1080f / 1920f
        val containerRatio = cw.toFloat() / ch.toFloat()
        val w: Int
        val h: Int
        if (containerRatio > videoRatio) {
            h = ch
            w = (ch * videoRatio).toInt()
        } else {
            w = cw
            h = (cw / videoRatio).toInt()
        }
        val lp = surf.layoutParams as? FrameLayout.LayoutParams ?: return
        if (lp.width != w || lp.height != h) {
            lp.width = w
            lp.height = h
            lp.gravity = android.view.Gravity.CENTER
            surf.layoutParams = lp
        }
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        try {
            // 编码输出固定 1080x1920 竖屏，按固定尺寸显示避免被拉伸
            holder.setFixedSize(1080, 1920)
        } catch (_: Exception) {
        }
        synchronized(decLock) {
            decSurface = holder.surface
            startDecoderLocked()
        }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        synchronized(decLock) {
            releaseDecoderLocked()
            decSurface = null
        }
    }

    // ---------- 连接管理 ----------

    private fun disconnect() {
        running = false
        videoGen++
        try {
            conn?.disconnect()
        } catch (_: Exception) {
        }
        conn = null
        thread?.interrupt()
        thread = null
        synchronized(decLock) {
            releaseDecoderLocked()
            pendingCfg = null
        }

        stopAudio()
    }

    private fun startAudio() {
        stopAudio()
        val b = baseUrl
        if (b.isEmpty()) return
        audioEnhanced = Prefs.voiceEnhance(this)
        val p = LivePcmPlayer(
            "$b/live.pcm", audioEnhanced,
            onState = { s -> audioState = s },
            onKbps = {},
            onConnected = {
                audioOk = true
                audioState = ""
            }
        )
        audioPlayer = p
        p.start()
    }

    private fun stopAudio() {
        audioPlayer?.stop()
        audioPlayer = null
        audioOk = false
        audioState = ""
    }

    private fun connect() {
        disconnect()
        val base = (intent.getStringExtra("base") ?: "").trimEnd('/')
        if (base.isEmpty()) {
            info.text = "未指定设备地址"
            return
        }
        baseUrl = base
        val who = intent.getStringExtra("title") ?: ""
        val urlStr = "$base/live.h264"
        running = true
        val gen = ++videoGen
        info.text = (if (who.isNotEmpty()) "$who · " else "") + "连接中: $urlStr"
        val t = Thread({ videoLoop(urlStr, gen) }, "hc-live-view")
        t.isDaemon = true
        thread = t
        t.start()

        val chk = findViewById<CheckBox>(R.id.chkVoiceEnhance)
        val want = Prefs.voiceEnhance(this)
        if (chk.isChecked != want) chk.isChecked = want
        startAudio()
    }

    private fun ui(text: String) {
        runOnUiThread {
            if (!isFinishing) info.text = text
        }
    }

    // ---------- 视频流 ----------

    private fun readFully(inp: InputStream, buf: ByteArray, len: Int): Boolean {
        var off = 0
        while (off < len) {
            val n = try {
                inp.read(buf, off, len - off)
            } catch (_: Exception) {
                -1
            }
            if (n <= 0) return false
            off += n
        }
        return true
    }

    private fun videoLoop(urlStr: String, gen: Int) {
        var gotFrame = false
        var localConn: HttpURLConnection? = null
        try {
            val c = URL(urlStr).openConnection() as HttpURLConnection
            localConn = c
            conn = c
            c.connectTimeout = 12000
            c.readTimeout = 15000
            c.setRequestProperty("Connection", "close")
            val code = c.responseCode
            if (gen != videoGen) return
            if (code != 200) {
                ui(
                    when (code) {
                        404 -> "录制端不支持流畅实时流（HTTP 404），请把录制端也升级到 v1.0.23 或更高"
                        503 -> "录制端当前没有在录制，或正处于「仅音频录制」模式，请用「实时音频」"
                        else -> "录制端返回 HTTP $code"
                    }
                )
                return
            }
            val inp = BufferedInputStream(c.inputStream, 65536)
            val hdr = ByteArray(14)
            var lastStatAt = SystemClock.elapsedRealtime()
            var framesInWin = 0
            while (running && gen == videoGen) {
                if (!readFully(inp, hdr, 14)) break
                val type = hdr[0].toInt() and 0xFF
                val len = ((hdr[1].toInt() and 0xFF) shl 24) or ((hdr[2].toInt() and 0xFF) shl 16) or
                        ((hdr[3].toInt() and 0xFF) shl 8) or (hdr[4].toInt() and 0xFF)
                var pts = 0L
                for (k in 0 until 8) pts = (pts shl 8) or (hdr[5 + k].toLong() and 0xFF)
                val flags = hdr[13].toInt() and 0xFF
                if (len < 0 || len > 8 * 1024 * 1024) break
                val data = ByteArray(len)
                if (len > 0 && !readFully(inp, data, len)) break
                if (gen != videoGen) break
                if (type == 1) {
                    val cfg = parseVideoCfg(data)
                    if (cfg != null) configureDecoder(cfg)
                } else if (type == 2) {
                    if (feedFrame(data, pts, (flags and 1) != 0)) {
                        gotFrame = true
                        framesInWin++
                    }
                }
                val now = SystemClock.elapsedRealtime()
                if (now - lastStatAt >= 1000) {
                    val fps = framesInWin * 1000L / (now - lastStatAt)
                    framesInWin = 0
                    lastStatAt = now
                    val tip = when {
                        audioOk -> if (audioEnhanced) "含声音（人声增强）" else "含声音（原声）"
                        audioState.isNotEmpty() -> audioState
                        else -> "声音连接中"
                    }
                    ui("实时画面 ${fps}fps · $tip")
                }
            }
            if (running && gen == videoGen) {
                ui(if (gotFrame) "连接已断开，点「重新连接」" else "未收到画面，点「重新连接」")
            }
        } catch (e: Exception) {
            if (running && gen == videoGen) ui("连接失败: ${e.message}\n$urlStr\n点「重新连接」")
        } finally {
            try {
                localConn?.disconnect()
            } catch (_: Exception) {
            }
            if (conn === localConn) conn = null
        }
    }

    private fun parseVideoCfg(payload: ByteArray): VideoCfg? {
        try {
            val bb = ByteBuffer.wrap(payload)
            val mlen = bb.getShort().toInt() and 0xFFFF
            if (mlen <= 0 || mlen > 64) return null
            val mb = ByteArray(mlen)
            bb.get(mb)
            val mime = String(mb, Charsets.UTF_8)
            val w = bb.getInt()
            val h = bb.getInt()
            val n = bb.get().toInt() and 0xFF
            if (n < 0 || n > 4) return null
            val csds = ArrayList<ByteArray>(n)
            for (i in 0 until n) {
                val l = bb.getInt()
                if (l < 0 || l > bb.remaining()) return null
                val arr = ByteArray(l)
                bb.get(arr)
                csds.add(arr)
            }
            return VideoCfg(mime, w, h, csds)
        } catch (_: Exception) {
            return null
        }
    }

    private fun configureDecoder(cfg: VideoCfg) {
        synchronized(decLock) {
            pendingCfg = cfg
            startDecoderLocked()
        }
    }

    private fun startDecoderLocked() {
        releaseDecoderLocked()
        val cfg = pendingCfg ?: return
        val s = decSurface ?: return
        var d: MediaCodec? = null
        try {
            val fmt = MediaFormat.createVideoFormat(cfg.mime, cfg.w, cfg.h)
            for (i in cfg.csds.indices) fmt.setByteBuffer("csd-$i", ByteBuffer.wrap(cfg.csds[i]))
            fmt.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 1024 * 1024)
            val dec = MediaCodec.createDecoderByType(cfg.mime)
            d = dec
            dec.configure(fmt, s, null, 0)
            dec.start()
            decoder = dec
            decExpectKey = true
            decFrames = 0
        } catch (e: Exception) {
            try {
                d?.release()
            } catch (_: Exception) {
            }
            decoder = null
            ui("解码器启动失败: ${e.message}")
        }
    }

    private fun releaseDecoderLocked() {
        val d = decoder
        decoder = null
        decExpectKey = true
        if (d != null) {
            try {
                d.stop()
            } catch (_: Exception) {
            }
            try {
                d.release()
            } catch (_: Exception) {
            }
        }
    }

    private fun feedFrame(data: ByteArray, ptsUs: Long, isKey: Boolean): Boolean {
        synchronized(decLock) {
            val dec = decoder ?: return false
            if (decExpectKey && !isKey) return false
            if (decExpectKey) decExpectKey = false
            var queued = false
            try {
                val idx = dec.dequeueInputBuffer(0)
                if (idx >= 0) {
                    val ib = dec.getInputBuffer(idx)
                    if (ib != null) {
                        ib.clear()
                        if (ib.remaining() >= data.size) {
                            ib.put(data, 0, data.size)
                            dec.queueInputBuffer(idx, 0, data.size, ptsUs, 0)
                            queued = true
                        }
                    }
                }
            } catch (_: Exception) {
            }
            try {
                while (true) {
                    val oi = dec.dequeueOutputBuffer(outInfo, 0)
                    if (oi >= 0) {
                        dec.releaseOutputBuffer(oi, true)
                        decFrames++
                    } else if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        // 格式变化，忽略
                    } else {
                        break
                    }
                }
            } catch (_: Exception) {
            }
            return queued
        }
    }
}
