package com.ljs.homecam.viewer

import android.app.Activity
import android.media.AudioManager
import android.os.Bundle
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.TextView
import com.ljs.homecam.Prefs
import com.ljs.homecam.R
import com.ljs.homecam.audio.LivePcmPlayer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 实时音频：只拉录制端 /live.pcm，查看端统一做自动增益 + 降噪（可切回原声），不动录制端存档 */
class AudioActivity : Activity() {
    private lateinit var info: TextView
    private lateinit var chkEnhance: CheckBox
    private var player: LivePcmPlayer? = null
    private var who = ""
    private var urlStr = ""
    private var enhancedNow = true
    @Volatile private var connected = false
    @Volatile private var lastKbps = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        volumeControlStream = AudioManager.STREAM_MUSIC
        setContentView(R.layout.activity_audio)
        info = findViewById(R.id.txtAudioInfo)
        chkEnhance = findViewById(R.id.chkVoiceEnhance)
        chkEnhance.isChecked = Prefs.voiceEnhance(this)
        chkEnhance.setOnCheckedChangeListener { _, checked ->
            Prefs.setVoiceEnhance(this, checked)
            connect()
        }
        findViewById<Button>(R.id.btnAudioReconnect).setOnClickListener { connect() }
    }

    override fun onResume() {
        super.onResume()
        connect()
    }

    override fun onPause() {
        super.onPause()
        disconnect()
    }

    private fun disconnect() {
        connected = false
        player?.stop()
        player = null
    }

    private fun ui(text: String) {
        runOnUiThread {
            if (!isFinishing && !isDestroyed) info.text = text
        }
    }

    private fun renderLive(kbps: Int) {
        val ts = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        val mode = if (enhancedNow) "人声增强" else "原声"
        ui("实时音频 · $ts · 约 ${kbps}kbps · $mode（媒体音量调大）")
    }

    private fun connect() {
        disconnect()
        val base = (intent.getStringExtra("base") ?: "").trimEnd('/')
        if (base.isEmpty()) {
            ui("未指定设备地址")
            return
        }
        who = intent.getStringExtra("title") ?: ""
        enhancedNow = Prefs.voiceEnhance(this)
        if (chkEnhance.isChecked != enhancedNow) chkEnhance.isChecked = enhancedNow
        urlStr = "$base/live.pcm"
        lastKbps = 0
        info.text = (if (who.isNotEmpty()) "$who · " else "") + "连接中: $urlStr"
        val p = LivePcmPlayer(
            urlStr, enhancedNow,
            onState = { s ->
                connected = false
                ui(if (who.isNotEmpty()) "$who · $s" else s)
            },
            onKbps = { k ->
                lastKbps = k
                if (connected) renderLive(k)
            },
            onConnected = {
                connected = true
                renderLive(lastKbps)
            }
        )
        player = p
        p.start()
    }
}
