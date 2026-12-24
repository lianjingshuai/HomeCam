package com.ljs.homecam.viewer

import android.app.Activity
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.MediaController
import android.widget.TextView
import android.widget.VideoView
import com.ljs.homecam.Prefs
import com.ljs.homecam.R
import com.ljs.homecam.audio.EnhancedAudioPlayer
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * 播放远程缓存：
 *  - 视频：VideoView 原样播放（声音不做处理）
 *  - 纯音频（m4a）：下载到临时缓存副本 → 自定义解码播放（自动增益/降噪可开关）→ AudioTrack，不改云端文件
 */
class PlayerActivity : Activity(), MediaController.MediaPlayerControl {
    private var enhanced: EnhancedAudioPlayer? = null
    private var controller: MediaController? = null
    private var msg: TextView? = null
    private var loadThread: Thread? = null
    @Volatile private var destroyed = false
    @Volatile private var dlConn: HttpURLConnection? = null
    private var previewFile: File? = null
    private var controllerShown = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_player)
        val url = intent.getStringExtra("url") ?: ""
        val title = intent.getStringExtra("title") ?: "播放"
        findViewById<TextView>(R.id.txtTitle).text = title
        val video = findViewById<VideoView>(R.id.video)
        val audioPanel = findViewById<LinearLayout>(R.id.audioPanel)
        val msgView = findViewById<TextView>(R.id.txtMsg)
        msg = msgView
        val isAudio = intent.getStringExtra("type") == "audio" || url.endsWith(".m4a", ignoreCase = true)
        if (isAudio) {
            video.visibility = View.GONE
            audioPanel.visibility = View.VISIBLE
            findViewById<TextView>(R.id.txtAudioName).text = title
            val chk = findViewById<CheckBox>(R.id.chkVoiceEnhance)
            chk.isChecked = Prefs.voiceEnhance(this)
            chk.setOnCheckedChangeListener { _, checked ->
                Prefs.setVoiceEnhance(this, checked)
                enhanced?.setEnhanced(checked)
                if (enhanced == null && !destroyed) {
                    msgView.text = if (checked) "下载中…（将使用人声增强）" else "下载中…（原声）"
                }
            }
            val mc = MediaController(this)
            controller = mc
            mc.setAnchorView(audioPanel)
            mc.setMediaPlayer(this)
            mc.setEnabled(true)
            msgView.text = "下载中…\n$url"
            val cache = File(cacheDir, "hc_audio_preview.m4a")
            previewFile = cache
            val t = Thread({ prepareAudio(url, cache) }, "hc-audio-dl")
            t.isDaemon = true
            loadThread = t
            t.start()
            return
        }
        val mc = MediaController(this)
        mc.setAnchorView(video)
        video.setMediaController(mc)
        video.setOnErrorListener { _, what, extra ->
            msgView.text = "播放失败 what=$what extra=$extra\n$url"
            true
        }
        video.setOnPreparedListener { msgView.text = "" }
        video.setOnCompletionListener { msgView.text = "播放结束" }
        msgView.text = "缓冲中…\n$url"
        try {
            video.setVideoURI(Uri.parse(url))
            video.start()
        } catch (e: Exception) {
            msgView.text = "播放失败: ${e.message}"
        }
    }

    private fun uiMsg(text: String) {
        runOnUiThread {
            if (!destroyed) msg?.text = text
        }
    }

    private fun prepareAudio(url: String, cache: File) {
        try {
            val part = File(cache.parentFile, cache.name + ".part")
            if (part.exists()) part.delete()
            val c = URL(url).openConnection() as HttpURLConnection
            dlConn = c
            c.connectTimeout = 12000
            c.readTimeout = 30000
            c.setRequestProperty("Connection", "close")
            val code = c.responseCode
            if (code != 200) {
                uiMsg("下载失败 HTTP $code\n$url")
                return
            }
            val total = try {
                c.contentLengthLong
            } catch (_: Exception) {
                -1L
            }
            var lastPercent = -2
            c.inputStream.use { inp ->
                FileOutputStream(part).use { out ->
                    val buf = ByteArray(64 * 1024)
                    var got = 0L
                    var lastUi = 0L
                    while (!destroyed) {
                        val n = inp.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        got += n
                        if (got - lastUi >= 512 * 1024L) {
                            lastUi = got
                            val pct = if (total > 0) (got * 100 / total).toInt().coerceIn(0, 100) else -1
                            if (pct != lastPercent) {
                                lastPercent = pct
                                uiMsg(if (pct >= 0) "下载中… $pct%" else "下载中… ${got / 1024}KB")
                            }
                        }
                    }
                }
            }
            if (destroyed) {
                try {
                    part.delete()
                } catch (_: Exception) {
                }
                return
            }
            if (cache.exists()) cache.delete()
            if (!part.renameTo(cache)) {
                part.copyTo(cache, overwrite = true)
                part.delete()
            }
            if (cache.length() <= 0L) {
                uiMsg("下载失败：文件为空\n$url")
                return
            }
            uiMsg("加载中…")
            val p = EnhancedAudioPlayer(
                cache, Prefs.voiceEnhance(this),
                object : EnhancedAudioPlayer.Listener {
                    override fun onPreparing(message: String) {
                        uiMsg(message)
                    }

                    override fun onPlaying(message: String) {
                        uiMsg(message)
                        if (!controllerShown) {
                            controllerShown = true
                            try {
                                controller?.show(0)
                            } catch (_: Exception) {
                            }
                        }
                    }

                    override fun onCompleted() {
                        uiMsg("播放结束")
                    }

                    override fun onError(message: String) {
                        uiMsg(message)
                    }
                }
            )
            if (destroyed) {
                p.release()
                return
            }
            enhanced = p
            p.start()
        } catch (e: Exception) {
            if (!destroyed) uiMsg("加载失败: ${e.message}\n$url")
        } finally {
            dlConn = null
        }
    }

    override fun onPause() {
        super.onPause()
        enhanced?.pause()
    }

    override fun onDestroy() {
        destroyed = true
        try {
            dlConn?.disconnect()
        } catch (_: Exception) {
        }
        try {
            loadThread?.interrupt()
        } catch (_: Exception) {
        }
        try {
            controller?.hide()
        } catch (_: Exception) {
        }
        try {
            enhanced?.release()
        } catch (_: Exception) {
        }
        enhanced = null
        try {
            previewFile?.delete()
        } catch (_: Exception) {
        }
        try {
            File(cacheDir, "hc_audio_preview.m4a.part").delete()
        } catch (_: Exception) {
        }
        super.onDestroy()
    }

    // ---------- MediaController.MediaPlayerControl（纯音频播放用，底层为 EnhancedAudioPlayer） ----------
    override fun start() {
        enhanced?.play()
    }

    override fun pause() {
        enhanced?.pause()
    }

    override fun getDuration(): Int = enhanced?.getDurationMs() ?: 0

    override fun getCurrentPosition(): Int = enhanced?.getPositionMs() ?: 0

    override fun seekTo(pos: Int) {
        enhanced?.seekTo(pos)
    }

    override fun isPlaying(): Boolean = enhanced?.isPlaying() ?: false

    override fun getBufferPercentage(): Int = 100

    override fun canPause(): Boolean = true

    override fun canSeekBackward(): Boolean = true

    override fun canSeekForward(): Boolean = true

    override fun getAudioSessionId(): Int = enhanced?.getAudioSessionId() ?: 0
}
